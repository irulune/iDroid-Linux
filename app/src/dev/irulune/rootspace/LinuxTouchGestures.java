// SPDX-License-Identifier: GPL-3.0-or-later

package dev.irulune.rootspace;

import android.view.MotionEvent;

/**
 * Multi-touch gesture recognizer for Arch Linux ARM desktops.
 *
 * Emits PanelLink pointer/wheel packets matching the guest bridge X11 convention:
 * buttons bitmask 1=left (X11 button 1), 2=right (X11 button 3), 4=middle (X11 button 2);
 * wheel dy > 0 = scroll up (button 4), dy < 0 = scroll down (button 5),
 * wheel dx > 0 = scroll right (button 7), dx < 0 = scroll left (button 6).
 *
 * Supported gestures (in both trackpad and direct touchscreen modes):
 *   - 1-finger move: relative cursor move (trackpad) or direct absolute move/drag (touchscreen)
 *   - 1-finger tap: left click
 *   - 1-finger double-tap & hold/drag: left button held while dragging (release to drop)
 *   - 1-finger long-press & drag (trackpad mode): left button held while dragging
 *   - 2-finger swipe (vertical & horizontal): smooth natural scroll by default
 *     (swiping fingers down emits wheel-up / button 4; up emits wheel-down / button 5)
 *   - 2-finger tap: right click
 *   - 3-finger tap: middle click
 *
 * Guarantees any held button is released on UP, POINTER_DOWN escalation, or cancellation.
 */
final class LinuxTouchGestures {
    static final int BUTTON_LEFT = 1;
    static final int BUTTON_RIGHT = 2;
    static final int BUTTON_MIDDLE = 4;

    static final long TAP_MAX_MS = 280L;
    static final long MULTI_TAP_MAX_MS = 350L;
    static final long DOUBLE_TAP_MS = 300L;
    static final long LONG_PRESS_DRAG_MS = 450L;
    static final float SCROLL_STEP_DP = 26f;
    static final float SCROLL_SLOP_DP = 3f;
    static final int MAX_NOTCHES_PER_EVENT = 8;

    private static final int MAX_POINTERS = 10;

    interface Sink {
        /** Pointer movement and button state (flags: 0 relative px, PanelLink.POINTER_ABSOLUTE 0..1). */
        void pointer(long nanos, int buttons, int flags, float x, float y);
        /** Wheel notches: dy > 0 scrolls up (button 4), dx > 0 scrolls right (button 7). */
        void wheel(float dy, float dx);
    }

    private enum Mode { IDLE, ONE_FINGER, TWO_FINGER, THREE_PLUS }

    private final Sink sink;
    private final float density;
    private final float tapSlopPx;
    private final float doubleTapSlopPx;
    private final float scrollStepPx;
    private final float scrollSlopPx;

    private boolean trackpad = true;
    private boolean naturalScroll = true;
    private float pointerSpeed = 1.0f;
    private float screenLeft, screenTop, screenWidth, screenHeight;

    private final int[] ptrIds = new int[MAX_POINTERS];
    private final float[] ptrXs = new float[MAX_POINTERS];
    private final float[] ptrYs = new float[MAX_POINTERS];
    private int ptrCount;

    private Mode mode = Mode.IDLE;
    private int primaryId = -1;
    private int scrollIdA = -1;
    private int scrollIdB = -1;

    private float startPrimaryX, startPrimaryY;
    private float lastPrimaryX, lastPrimaryY;
    private float startNormX = 0.5f, startNormY = 0.5f;
    private float lastNormX = 0.5f, lastNormY = 0.5f;
    private float carryX, carryY;
    private long lastMoveMs = -1L;

    private float lastScrollX, lastScrollY;
    private float startMultiX, startMultiY;
    private float scrollTravel;
    private float wheelAccumX, wheelAccumY;

    private long gestureDownMs;
    private int maxFingers;
    private float totalTravel;
    private boolean moved;
    private boolean scrolling;
    private boolean dragging;
    private int buttonsHeld;

    private long lastTapUpMs = -1L;
    private float lastTapX, lastTapY;
    private boolean tapEligibleForDouble;

    LinuxTouchGestures(float density, int touchSlop, Sink sink) {
        this.sink = sink;
        float d = density > 0f ? density : 1f;
        this.density = d;
        this.tapSlopPx = Math.max(touchSlop, Math.round(10f * d));
        this.doubleTapSlopPx = Math.max(tapSlopPx * 2f, Math.round(36f * d));
        this.scrollStepPx = Math.max(8f, SCROLL_STEP_DP * d);
        this.scrollSlopPx = Math.max(4f, SCROLL_SLOP_DP * d);
    }

    void setTrackpadMode(boolean trackpad) {
        if (this.trackpad != trackpad) {
            cancel(0L);
            this.trackpad = trackpad;
        }
    }

    void setNaturalScroll(boolean naturalScroll) {
        this.naturalScroll = naturalScroll;
    }

    void setPointerSpeed(float speed) {
        this.pointerSpeed = clampFloat(speed, 0.5f, 3.0f);
    }

    void setScreenBounds(float left, float top, float width, float height) {
        this.screenLeft = left;
        this.screenTop = top;
        this.screenWidth = width;
        this.screenHeight = height;
    }

    boolean isNaturalScroll() {
        return naturalScroll;
    }

    boolean isTrackpadMode() {
        return trackpad;
    }

    boolean hasButtonsHeld() {
        return buttonsHeld != 0;
    }

    boolean onTouchEvent(MotionEvent e, float left, float top, float width, float height) {
        setScreenBounds(left, top, width, height);
        int action = e.getActionMasked();
        boolean canceled = action == MotionEvent.ACTION_CANCEL
                || (e.getFlags() & MotionEvent.FLAG_CANCELED) != 0;
        long nanos = e.getEventTime() * 1_000_000L;
        long timeMs = e.getEventTime();

        if (action == MotionEvent.ACTION_CANCEL) {
            cancel(nanos);
            return true;
        }

        switch (action) {
            case MotionEvent.ACTION_DOWN: {
                float x = e.getX(0), y = e.getY(0);
                onDown(nanos, timeMs, e.getPointerId(0), x, y);
                return true;
            }
            case MotionEvent.ACTION_POINTER_DOWN: {
                syncPointers(e);
                int idx = e.getActionIndex();
                onPointerDown(nanos, timeMs, e.getPointerId(idx), e.getX(idx), e.getY(idx));
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                // Only replay intermediate digitizer samples for 2-finger scrolling. For 1-finger
                // cursor movement, sending only the latest sample cuts socket & X11/Wayland
                // round-trips by 4-8x and eliminates cursor lag behind the finger.
                if (mode == Mode.TWO_FINGER) {
                    int history = e.getHistorySize();
                    for (int h = 0; h < history; h++) {
                        syncHistoricalPointers(e, h);
                        processMove(e.getHistoricalEventTime(h) * 1_000_000L, e.getHistoricalEventTime(h));
                    }
                }
                syncPointers(e);
                processMove(nanos, timeMs);
                return true;
            }
            case MotionEvent.ACTION_POINTER_UP: {
                syncPointers(e);
                int idx = e.getActionIndex();
                onPointerUp(nanos, timeMs, e.getPointerId(idx), e.getX(idx), e.getY(idx), canceled);
                return true;
            }
            case MotionEvent.ACTION_UP: {
                syncPointers(e);
                int idx = e.getActionIndex();
                onUp(nanos, timeMs, e.getPointerId(idx), e.getX(idx), e.getY(idx), canceled);
                return true;
            }
            default:
                return true;
        }
    }

    private void syncPointers(MotionEvent e) {
        int count = Math.min(e.getPointerCount(), MAX_POINTERS);
        ptrCount = count;
        for (int i = 0; i < count; i++) {
            ptrIds[i] = e.getPointerId(i);
            ptrXs[i] = e.getX(i);
            ptrYs[i] = e.getY(i);
        }
    }

    private void syncHistoricalPointers(MotionEvent e, int historyIndex) {
        int count = Math.min(e.getPointerCount(), MAX_POINTERS);
        ptrCount = count;
        for (int i = 0; i < count; i++) {
            ptrIds[i] = e.getPointerId(i);
            ptrXs[i] = e.getHistoricalX(i, historyIndex);
            ptrYs[i] = e.getHistoricalY(i, historyIndex);
        }
    }

    private int indexOf(int pointerId) {
        for (int i = 0; i < ptrCount; i++) {
            if (ptrIds[i] == pointerId) return i;
        }
        return -1;
    }

    private void putPointer(int pointerId, float x, float y) {
        int i = indexOf(pointerId);
        if (i >= 0) {
            ptrXs[i] = x;
            ptrYs[i] = y;
        } else if (ptrCount < MAX_POINTERS) {
            ptrIds[ptrCount] = pointerId;
            ptrXs[ptrCount] = x;
            ptrYs[ptrCount] = y;
            ptrCount++;
        }
    }

    private void removePointer(int pointerId) {
        int i = indexOf(pointerId);
        if (i < 0) return;
        ptrCount--;
        if (i < ptrCount) {
            ptrIds[i] = ptrIds[ptrCount];
            ptrXs[i] = ptrXs[ptrCount];
            ptrYs[i] = ptrYs[ptrCount];
        }
    }

    void onDown(long nanos, long timeMs, int pointerId, float x, float y) {
        if (buttonsHeld != 0) releaseButtons(nanos);
        ptrCount = 0;
        putPointer(pointerId, x, y);

        mode = Mode.ONE_FINGER;
        primaryId = pointerId;
        scrollIdA = -1;
        scrollIdB = -1;
        startPrimaryX = lastPrimaryX = x;
        startPrimaryY = lastPrimaryY = y;
        carryX = carryY = 0f;
        lastMoveMs = timeMs;
        wheelAccumX = wheelAccumY = 0f;
        scrollTravel = 0f;
        totalTravel = 0f;
        gestureDownMs = timeMs;
        maxFingers = 1;
        moved = false;
        scrolling = false;
        dragging = false;

        boolean doubleTap = tapEligibleForDouble
                && lastTapUpMs >= 0L
                && (timeMs - lastTapUpMs) >= 0L
                && (timeMs - lastTapUpMs) <= DOUBLE_TAP_MS
                && Math.hypot(x - lastTapX, y - lastTapY) <= doubleTapSlopPx;
        tapEligibleForDouble = false;

        if (!trackpad) {
            startNormX = lastNormX = normX(x);
            startNormY = lastNormY = normY(y);
            if (doubleTap) {
                dragging = true;
                emitPointer(nanos, BUTTON_LEFT, PanelLink.POINTER_ABSOLUTE, startNormX, startNormY);
            } else {
                // Position cursor immediately; defer press so a second finger can scroll or right-click.
                emitPointer(nanos, 0, PanelLink.POINTER_ABSOLUTE, startNormX, startNormY);
            }
        } else if (doubleTap) {
            dragging = true;
            emitPointer(nanos, BUTTON_LEFT, 0, 0f, 0f);
        }
    }

    void onPointerDown(long nanos, long timeMs, int pointerId, float x, float y) {
        putPointer(pointerId, x, y);
        if (mode == Mode.IDLE) {
            onDown(nanos, timeMs, pointerId, x, y);
            return;
        }
        tapEligibleForDouble = false;
        if (buttonsHeld != 0) {
            releaseButtons(nanos);
            dragging = false;
        }
        if (ptrCount > maxFingers) maxFingers = ptrCount;

        if (ptrCount == 2 && mode == Mode.ONE_FINGER) {
            mode = Mode.TWO_FINGER;
            scrollIdA = ptrIds[0];
            scrollIdB = ptrIds[1];
            lastScrollX = (ptrXs[0] + ptrXs[1]) * 0.5f;
            lastScrollY = (ptrYs[0] + ptrYs[1]) * 0.5f;
            startMultiX = lastScrollX;
            startMultiY = lastScrollY;
            scrollTravel = 0f;
            wheelAccumX = wheelAccumY = 0f;
            scrolling = false;
        } else if (ptrCount >= 3) {
            mode = Mode.THREE_PLUS;
            scrolling = false;
            float sx = 0f, sy = 0f;
            for (int i = 0; i < ptrCount; i++) {
                sx += ptrXs[i];
                sy += ptrYs[i];
            }
            startMultiX = sx / ptrCount;
            startMultiY = sy / ptrCount;
        }
    }

    void onMove(long nanos, long timeMs, int pointerId, float x, float y) {
        putPointer(pointerId, x, y);
        processMove(nanos, timeMs);
    }

    private void processMove(long nanos, long timeMs) {
        if (mode == Mode.ONE_FINGER) {
            int i = indexOf(primaryId);
            if (i < 0) return;
            float x = ptrXs[i], y = ptrYs[i];
            float dx = x - lastPrimaryX;
            float dy = y - lastPrimaryY;
            lastPrimaryX = x;
            lastPrimaryY = y;
            totalTravel += Math.abs(dx) + Math.abs(dy);
            if (!moved && Math.hypot(x - startPrimaryX, y - startPrimaryY) > tapSlopPx) {
                moved = true;
            }

            if (trackpad) {
                if (!dragging && !moved && (timeMs - gestureDownMs) >= LONG_PRESS_DRAG_MS) {
                    dragging = true;
                    emitPointer(nanos, BUTTON_LEFT, 0, 0f, 0f);
                }
                long dtMs = (lastMoveMs >= 0L && timeMs > lastMoveMs) ? (timeMs - lastMoveMs) : 16L;
                lastMoveMs = timeMs;
                float distDp = (float) Math.hypot(dx, dy) / density;
                float speedDpPerMs = distDp / Math.max(4f, Math.min(dtMs, 100f));
                float gain = pointerSpeed * (1.25f + Math.min(2.0f, speedDpPerMs * 0.9f));
                float fx = dx * gain + carryX;
                float fy = dy * gain + carryY;
                int ix = (int) fx;
                int iy = (int) fy;
                carryX = fx - ix;
                carryY = fy - iy;
                if (ix != 0 || iy != 0) {
                    emitPointer(nanos, dragging ? BUTTON_LEFT : 0, 0, ix, iy);
                }
            } else {
                float u = normX(x);
                float v = normY(y);
                if (!dragging && moved) {
                    dragging = true;
                    emitPointer(nanos, BUTTON_LEFT, PanelLink.POINTER_ABSOLUTE, startNormX, startNormY);
                }
                if (dragging && (u != lastNormX || v != lastNormY)) {
                    lastNormX = u;
                    lastNormY = v;
                    emitPointer(nanos, BUTTON_LEFT, PanelLink.POINTER_ABSOLUTE, u, v);
                }
            }
        } else if (mode == Mode.TWO_FINGER) {
            int ia = indexOf(scrollIdA);
            int ib = indexOf(scrollIdB);
            if (ia < 0 || ib < 0) return;
            float cx = (ptrXs[ia] + ptrXs[ib]) * 0.5f;
            float cy = (ptrYs[ia] + ptrYs[ib]) * 0.5f;
            float dx = cx - lastScrollX;
            float dy = cy - lastScrollY;
            lastScrollX = cx;
            lastScrollY = cy;
            scrollTravel += (float) Math.hypot(dx, dy);

            if (!moved && Math.hypot(cx - startMultiX, cy - startMultiY) > tapSlopPx) {
                moved = true;
            }
            if (!scrolling) {
                if (scrollTravel < scrollSlopPx) return;
                scrolling = true;
                moved = true;
            }

            // Natural scroll (default): fingers down (dy > 0) -> wheel up (ev.wy > 0 -> X11 btn 4);
            // fingers right (dx > 0) -> wheel left (ev.wx < 0 -> X11 btn 6).
            float vDelta = naturalScroll ? dy : -dy;
            float hDelta = naturalScroll ? -dx : dx;

            // Stream continuous fractional scroll units directly instead of quantizing to
            // integer notches or discarding progress on direction reversals. The guest bridge
            // maintains a signed float accumulator so sub-notch motion is never lost.
            float fracY = clampFloat(vDelta / scrollStepPx, -MAX_NOTCHES_PER_EVENT, MAX_NOTCHES_PER_EVENT);
            float fracX = clampFloat(hDelta / scrollStepPx, -MAX_NOTCHES_PER_EVENT, MAX_NOTCHES_PER_EVENT);
            if (fracY != 0f || fracX != 0f) {
                sink.wheel(fracY, fracX);
            }
        } else if (mode == Mode.THREE_PLUS && !moved && ptrCount > 0) {
            float sx = 0f, sy = 0f;
            for (int i = 0; i < ptrCount; i++) {
                sx += ptrXs[i];
                sy += ptrYs[i];
            }
            float cx = sx / ptrCount;
            float cy = sy / ptrCount;
            if (Math.hypot(cx - startMultiX, cy - startMultiY) > tapSlopPx) {
                moved = true;
            }
        }
    }

    void onPointerUp(long nanos, long timeMs, int pointerId, float x, float y, boolean canceled) {
        if (canceled) {
            cancel(nanos);
            return;
        }
        putPointer(pointerId, x, y);
        processMove(nanos, timeMs);
        removePointer(pointerId);
        if (mode == Mode.ONE_FINGER && pointerId == primaryId) {
            finishGesture(nanos, timeMs, x, y);
        }
        // In TWO_FINGER / THREE_PLUS mode, wait until the final finger lifts (onUp)
        // so lifting fingers slightly out of sync never jumps the cursor or fires a stray click.
    }

    void onUp(long nanos, long timeMs, int pointerId, float x, float y, boolean canceled) {
        if (canceled) {
            cancel(nanos);
            return;
        }
        putPointer(pointerId, x, y);
        processMove(nanos, timeMs);
        finishGesture(nanos, timeMs, x, y);
    }

    private void finishGesture(long nanos, long timeMs, float x, float y) {
        long duration = timeMs - gestureDownMs;
        if (dragging || buttonsHeld != 0) {
            releaseButtons(nanos);
            tapEligibleForDouble = false;
        } else if (!moved && !scrolling) {
            if (maxFingers == 1 && duration <= TAP_MAX_MS) {
                click(nanos, BUTTON_LEFT, startNormX, startNormY);
                lastTapUpMs = timeMs;
                lastTapX = x;
                lastTapY = y;
                tapEligibleForDouble = true;
            } else if (maxFingers == 2 && duration <= MULTI_TAP_MAX_MS) {
                click(nanos, BUTTON_RIGHT, normX(startMultiX), normY(startMultiY));
                tapEligibleForDouble = false;
            } else if (maxFingers == 3 && duration <= MULTI_TAP_MAX_MS) {
                click(nanos, BUTTON_MIDDLE, normX(startMultiX), normY(startMultiY));
                tapEligibleForDouble = false;
            } else {
                tapEligibleForDouble = false;
            }
        } else {
            tapEligibleForDouble = false;
        }
        resetGestureState();
    }

    void cancel(long nanos) {
        if (buttonsHeld != 0) {
            releaseButtons(nanos);
        }
        tapEligibleForDouble = false;
        resetGestureState();
    }

    private void resetGestureState() {
        ptrCount = 0;
        mode = Mode.IDLE;
        primaryId = -1;
        scrollIdA = -1;
        scrollIdB = -1;
        carryX = carryY = 0f;
        lastMoveMs = -1L;
        wheelAccumX = wheelAccumY = 0f;
        scrollTravel = 0f;
        totalTravel = 0f;
        maxFingers = 0;
        moved = false;
        scrolling = false;
        dragging = false;
    }

    private void click(long nanos, int buttonMask, float u, float v) {
        if (trackpad) {
            emitPointer(nanos, buttonMask, 0, 0f, 0f);
            emitPointer(nanos, 0, 0, 0f, 0f);
        } else {
            emitPointer(nanos, buttonMask, PanelLink.POINTER_ABSOLUTE, u, v);
            emitPointer(nanos, 0, PanelLink.POINTER_ABSOLUTE, u, v);
        }
    }

    private void releaseButtons(long nanos) {
        if (trackpad) {
            emitPointer(nanos, 0, 0, 0f, 0f);
        } else {
            emitPointer(nanos, 0, PanelLink.POINTER_ABSOLUTE, lastNormX, lastNormY);
        }
    }

    private void emitPointer(long nanos, int buttons, int flags, float x, float y) {
        buttonsHeld = buttons;
        sink.pointer(nanos, buttons, flags, x, y);
    }

    private float normX(float px) {
        if (screenWidth <= 0f) return 0.5f;
        return clamp01((px - screenLeft) / screenWidth);
    }

    private float normY(float py) {
        if (screenHeight <= 0f) return 0.5f;
        return clamp01((py - screenTop) / screenHeight);
    }

    private static float clamp01(float v) {
        return v < 0f ? 0f : v > 1f ? 1f : v;
    }

    private static int clampNotches(int n) {
        if (n > MAX_NOTCHES_PER_EVENT) return MAX_NOTCHES_PER_EVENT;
        if (n < -MAX_NOTCHES_PER_EVENT) return -MAX_NOTCHES_PER_EVENT;
        return n;
    }

    private static float clampFloat(float v, float lo, float hi) {
        if (v < lo) return lo;
        if (v > hi) return hi;
        return v;
    }
}
