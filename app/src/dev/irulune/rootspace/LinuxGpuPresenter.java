// SPDX-License-Identifier: GPL-3.0-or-later

package dev.irulune.rootspace;

import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * Direct EGL14 + GLES20 presentation path for Linux framebuffer frames.
 *
 * <p>Replaces the CPU-bound {@code Bitmap.copyPixelsFromBuffer} / {@code Canvas.drawBitmap}
 * upload loop by uploading only the dirty row span {@code [first, first + rows)} directly into a
 * GL texture via {@code glTexSubImage2D} and drawing a textured quad onto the {@link Surface}.
 *
 * <p>Android Surface contract: once {@link EGL14#eglCreateWindowSurface} binds to a {@link Surface},
 * {@link android.view.SurfaceHolder#lockHardwareCanvas()} cannot be called on that same surface
 * until {@link #release()} disconnects the EGL producer. Callers must call {@link #release()}
 * before falling back to Canvas rendering (boot splash, failure screen, or surface teardown).
 *
 * <p>Pure GLES 2.0 / API 26+ / Java 8 compatible.
 */
final class LinuxGpuPresenter {
    private static final String TAG = "RootspaceGpu";
    private static final int MAX_CONSECUTIVE_FAILURES = 3;

    private static final String VERTEX_SHADER =
            "attribute vec2 aPos;\n"
            + "attribute vec2 aTex;\n"
            + "varying vec2 vTex;\n"
            + "void main() {\n"
            + "  gl_Position = vec4(aPos, 0.0, 1.0);\n"
            + "  vTex = aTex;\n"
            + "}\n";

    private static final String FRAGMENT_SHADER =
            "precision mediump float;\n"
            + "varying vec2 vTex;\n"
            + "uniform sampler2D uTex;\n"
            + "void main() {\n"
            + "  gl_FragColor = vec4(texture2D(uTex, vTex).rgb, 1.0);\n"
            + "}\n";

    // Fullscreen quad in NDC for GL_TRIANGLE_STRIP: bottom-left, bottom-right, top-left, top-right.
    private static final float[] QUAD_POS = {
            -1f, -1f,
             1f, -1f,
            -1f,  1f,
             1f,  1f,
    };

    // Texture coordinates for quarter-turns 0..3 matching PanelView's Matrix rotation.
    // Row 0 of the incoming RGBA buffer is the top scanline, so v=0 is top and v=1 is bottom.
    private static final float[][] QUAD_TEX = {
            // 0: upright
            { 0f, 1f,  1f, 1f,  0f, 0f,  1f, 0f },
            // 1: 90 deg CCW (Matrix.postRotate(270))
            { 0f, 0f,  0f, 1f,  1f, 0f,  1f, 1f },
            // 2: 180 deg
            { 1f, 0f,  0f, 0f,  1f, 1f,  0f, 1f },
            // 3: 90 deg CW (Matrix.postRotate(90))
            { 1f, 1f,  1f, 0f,  0f, 1f,  0f, 0f },
    };

    private final Object lock = new Object();
    private final FloatBuffer posBuffer;
    private final FloatBuffer[] texBuffers = new FloatBuffer[4];
    private final int[] surfaceSize = new int[2];

    private volatile boolean attached;
    private volatile boolean disabled;
    private int consecutiveFailures;

    private Surface boundSurface;
    private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLConfig eglConfig;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;

    private int program;
    private int posHandle = -1;
    private int texHandle = -1;
    private int samplerHandle = -1;
    private int textureId;

    private int texWidth;
    private int texHeight;
    private boolean textureAllocated;
    private int lastLinear = -1;
    private int cachedSurfW;
    private int cachedSurfH;
    private int lastDstL = -1, lastDstT = -1, lastDstW = -1, lastDstH = -1, lastQ = -1;
    private Thread currentOwner;
    private String rendererName = "";

    LinuxGpuPresenter() {
        posBuffer = makeFloatBuffer(QUAD_POS);
        for (int i = 0; i < 4; i++) {
            texBuffers[i] = makeFloatBuffer(QUAD_TEX[i]);
        }
    }

    private static FloatBuffer makeFloatBuffer(float[] data) {
        FloatBuffer buf = ByteBuffer.allocateDirect(data.length * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer();
        buf.put(data);
        buf.position(0);
        return buf;
    }

    /** True while an EGL window surface is actively connected to a Surface. */
    boolean isAttached() {
        return attached;
    }

    /** True if EGL initialization failed persistently and callers should stay on Bitmap fallback. */
    boolean isDisabled() {
        return disabled;
    }

    /** True if the incoming framebuffer size differs from the currently allocated GL texture. */
    boolean needsResize(int width, int height) {
        synchronized (lock) {
            return !textureAllocated || texWidth != width || texHeight != height;
        }
    }

    /** Clears a sticky disable flag (for example when retrying after a config change). */
    void reset() {
        synchronized (lock) {
            releaseLocked();
            disabled = false;
            consecutiveFailures = 0;
        }
    }

    /**
     * Uploads changed rows {@code [first, first + rows)} from the full RGBA8888 frame buffer and
     * presents the textured quad onto {@code surface} within {@code (dstLeft, dstTop, dstWidth,
     * dstHeight)} in surface pixel coordinates (top-left origin).
     *
     * <p>When the GL texture is uninitialized or resized, the full {@code [0, height)} buffer is
     * uploaded automatically so {@code pixels} must remain a full frame backing buffer.
     *
     * @return true if the frame was presented by the GPU; false if the caller should fall back to
     *         {@code Bitmap} + {@code Canvas} (any broken EGL state is already released).
     */
    boolean present(Surface surface, int width, int height, ByteBuffer pixels,
                    int first, int rows,
                    int dstLeft, int dstTop, int dstWidth, int dstHeight,
                    int quarterTurns) {
        if (disabled || surface == null || !surface.isValid() || pixels == null) return false;
        if (width <= 0 || height <= 0 || dstWidth <= 0 || dstHeight <= 0) return false;
        if (first < 0 || rows <= 0 || first + rows > height) return false;
        final int fullBytes = width * height * 4;
        if (pixels.capacity() < fullBytes) return false;

        synchronized (lock) {
            if (disabled) return false;
            if (!ensureReadyLocked(surface)) return false;
            boolean ok = false;
            try {
                if (!ensureCurrentLocked()) {
                    recordFailureLocked("eglMakeCurrent failed", EGL14.eglGetError());
                    return false;
                }
                if (!uploadRowsLocked(width, height, pixels, first, rows)) {
                    recordFailureLocked("texture upload failed", GLES20.glGetError());
                    return false;
                }
                ok = drawAndSwapLocked(dstLeft, dstTop, dstWidth, dstHeight, quarterTurns);
                if (ok) {
                    consecutiveFailures = 0;
                }
            } catch (Throwable t) {
                Log.w(TAG, "GPU present exception; falling back to Bitmap", t);
                releaseLocked();
                consecutiveFailures++;
                if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) disabled = true;
                return false;
            } finally {
                if (currentOwner == Thread.currentThread()) unbindCurrentLocked();
            }
            return ok;
        }
    }

    /**
     * Re-draws the last uploaded texture (for surface resizes, rotations, or settle passes)
     * without re-uploading any pixel data.
     *
     * @return true if presented; false if detached, empty, or EGL failed.
     */
    boolean redraw(int dstLeft, int dstTop, int dstWidth, int dstHeight, int quarterTurns) {
        if (disabled || !attached || dstWidth <= 0 || dstHeight <= 0) return false;
        synchronized (lock) {
            if (disabled || !attached || !textureAllocated || boundSurface == null || !boundSurface.isValid()) {
                return false;
            }
            if (eglDisplay == EGL14.EGL_NO_DISPLAY
                    || eglContext == EGL14.EGL_NO_CONTEXT
                    || eglSurface == EGL14.EGL_NO_SURFACE) {
                return false;
            }
            try {
                if (!ensureCurrentLocked()) {
                    recordFailureLocked("eglMakeCurrent failed on redraw", EGL14.eglGetError());
                    return false;
                }
                return drawAndSwapLocked(dstLeft, dstTop, dstWidth, dstHeight, quarterTurns);
            } catch (Throwable t) {
                Log.w(TAG, "GPU redraw exception; releasing", t);
                releaseLocked();
                return false;
            } finally {
                if (currentOwner == Thread.currentThread()) unbindCurrentLocked();
            }
        }
    }

    /** Disconnects EGL from the Surface and frees all GL resources. Safe to call repeatedly. */
    void release() {
        synchronized (lock) {
            releaseLocked();
        }
    }

    private boolean ensureReadyLocked(Surface surface) {
        if (boundSurface != surface) {
            releaseLocked();
        }
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
                Log.w(TAG, "No EGL default display; disabling GPU presenter");
                disabled = true;
                return false;
            }
            int[] version = new int[2];
            if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
                Log.w(TAG, "eglInitialize failed (0x" + Integer.toHexString(EGL14.eglGetError()) + "); disabling");
                eglDisplay = EGL14.EGL_NO_DISPLAY;
                disabled = true;
                return false;
            }
        }
        if (eglConfig == null) {
            int[] attribs = {
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_DEPTH_SIZE, 0,
                    EGL14.EGL_STENCIL_SIZE, 0,
                    EGL14.EGL_NONE
            };
            EGLConfig[] configs = new EGLConfig[1];
            int[] num = new int[1];
            if (!EGL14.eglChooseConfig(eglDisplay, attribs, 0, configs, 0, 1, num, 0)
                    || num[0] <= 0 || configs[0] == null) {
                Log.w(TAG, "eglChooseConfig failed; disabling GPU presenter");
                disabled = true;
                return false;
            }
            eglConfig = configs[0];
        }
        if (eglContext == EGL14.EGL_NO_CONTEXT) {
            int[] ctxAttribs = {
                    EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
                    EGL14.EGL_NONE
            };
            eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0);
            if (eglContext == EGL14.EGL_NO_CONTEXT) {
                Log.w(TAG, "eglCreateContext failed (0x" + Integer.toHexString(EGL14.eglGetError()) + "); disabling");
                disabled = true;
                return false;
            }
        }
        if (eglSurface == EGL14.EGL_NO_SURFACE) {
            int[] surfAttribs = { EGL14.EGL_NONE };
            eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, surfAttribs, 0);
            if (eglSurface == EGL14.EGL_NO_SURFACE) {
                recordFailureLocked("eglCreateWindowSurface failed", EGL14.eglGetError());
                return false;
            }
            boundSurface = surface;
            attached = true;
            if (!makeCurrentLocked()) {
                recordFailureLocked("initial eglMakeCurrent failed", EGL14.eglGetError());
                return false;
            }
            try {
                // Sync presentation to SurfaceFlinger VSYNC (Android BufferQueue is already
                // triple-buffered). Interval 0 causes uneven drops/stutter and tearing on Mali/Adreno.
                EGL14.eglSwapInterval(eglDisplay, 1);
                if (!initGlLocked()) {
                    Log.w(TAG, "GLES20 shader/texture init failed; disabling GPU presenter");
                    releaseLocked();
                    disabled = true;
                    return false;
                }
                rendererName = safeGlString(GLES20.GL_RENDERER);
                Log.i(TAG, "Linux GPU presenter active (GLES20, renderer=" + rendererName + ")");
            } finally {
                unbindCurrentLocked();
            }
        }
        return true;
    }

    private boolean initGlLocked() {
        int vs = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER);
        if (vs == 0) return false;
        int fs = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER);
        if (fs == 0) {
            GLES20.glDeleteShader(vs);
            return false;
        }
        int prog = GLES20.glCreateProgram();
        if (prog == 0) {
            GLES20.glDeleteShader(vs);
            GLES20.glDeleteShader(fs);
            return false;
        }
        GLES20.glAttachShader(prog, vs);
        GLES20.glAttachShader(prog, fs);
        GLES20.glLinkProgram(prog);
        GLES20.glDeleteShader(vs);
        GLES20.glDeleteShader(fs);

        int[] linked = new int[1];
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linked, 0);
        if (linked[0] == 0) {
            Log.w(TAG, "Program link failed: " + GLES20.glGetProgramInfoLog(prog));
            GLES20.glDeleteProgram(prog);
            return false;
        }
        program = prog;
        posHandle = GLES20.glGetAttribLocation(prog, "aPos");
        texHandle = GLES20.glGetAttribLocation(prog, "aTex");
        samplerHandle = GLES20.glGetUniformLocation(prog, "uTex");

        int[] tex = new int[1];
        GLES20.glGenTextures(1, tex, 0);
        textureId = tex[0];
        if (textureId == 0) {
            GLES20.glDeleteProgram(program);
            program = 0;
            return false;
        }
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 4);
        GLES20.glDisable(GLES20.GL_DEPTH_TEST);
        GLES20.glDisable(GLES20.GL_BLEND);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        lastLinear = 1;
        textureAllocated = false;
        texWidth = 0;
        texHeight = 0;
        return posHandle >= 0 && texHandle >= 0 && samplerHandle >= 0;
    }

    private boolean uploadRowsLocked(int width, int height, ByteBuffer pixels, int first, int rows) {
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId);
        final int rowBytes = width * 4;
        ByteBuffer view = pixels.duplicate();
        if (!textureAllocated || texWidth != width || texHeight != height) {
            view.position(0);
            view.limit(rowBytes * height);
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA,
                    width, height, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, view);
            texWidth = width;
            texHeight = height;
            textureAllocated = true;
            return true;
        }
        // Full-width dirty row bands are contiguous in memory, so glTexSubImage2D uploads only
        // changed rows without requiring ES 3.0 GL_UNPACK_ROW_LENGTH.
        final int offset = first * rowBytes;
        final int len = rows * rowBytes;
        view.position(offset);
        view.limit(offset + len);
        GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0,
                0, first, width, rows, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, view);
        return true;
    }

    private boolean drawAndSwapLocked(int dstLeft, int dstTop, int dstWidth, int dstHeight, int quarterTurns) {
        if (cachedSurfW <= 0 || cachedSurfH <= 0 || lastDstL != dstLeft || lastDstT != dstTop
                || lastDstW != dstWidth || lastDstH != dstHeight || lastQ != (quarterTurns & 3)) {
            if (!EGL14.eglQuerySurface(eglDisplay, eglSurface, EGL14.EGL_WIDTH, surfaceSize, 0)
                    || !EGL14.eglQuerySurface(eglDisplay, eglSurface, EGL14.EGL_HEIGHT, surfaceSize, 1)) {
                recordFailureLocked("eglQuerySurface failed", EGL14.eglGetError());
                return false;
            }
            cachedSurfW = surfaceSize[0];
            cachedSurfH = surfaceSize[1];
            lastDstL = dstLeft; lastDstT = dstTop; lastDstW = dstWidth; lastDstH = dstHeight; lastQ = quarterTurns & 3;
        }
        final int surfW = cachedSurfW;
        final int surfH = cachedSurfH;
        if (surfW <= 0 || surfH <= 0) return false;

        final int glY = surfH - (dstTop + dstHeight);
        // Unconditional glClear lets tile-based GPUs (Mali/Adreno) discard prior tile contents
        // instead of loading the previous backbuffer from DRAM before overwriting every pixel.
        GLES20.glViewport(0, 0, surfW, surfH);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

        final int q = quarterTurns & 3;
        final boolean rotated = (q & 1) != 0;
        final int srcW = rotated ? texHeight : texWidth;
        final int srcH = rotated ? texWidth : texHeight;
        final int linear = (dstWidth == srcW && dstHeight == srcH) ? 0 : 1;

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId);
        if (linear != lastLinear) {
            int filter = linear == 0 ? GLES20.GL_NEAREST : GLES20.GL_LINEAR;
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, filter);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, filter);
            lastLinear = linear;
        }

        GLES20.glViewport(dstLeft, glY, dstWidth, dstHeight);

        GLES20.glUseProgram(program);
        GLES20.glUniform1i(samplerHandle, 0);

        posBuffer.position(0);
        GLES20.glEnableVertexAttribArray(posHandle);
        GLES20.glVertexAttribPointer(posHandle, 2, GLES20.GL_FLOAT, false, 0, posBuffer);

        FloatBuffer texBuf = texBuffers[q];
        texBuf.position(0);
        GLES20.glEnableVertexAttribArray(texHandle);
        GLES20.glVertexAttribPointer(texHandle, 2, GLES20.GL_FLOAT, false, 0, texBuf);

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);

        GLES20.glDisableVertexAttribArray(posHandle);
        GLES20.glDisableVertexAttribArray(texHandle);

        if (!EGL14.eglSwapBuffers(eglDisplay, eglSurface)) {
            int err = EGL14.eglGetError();
            recordFailureLocked("eglSwapBuffers failed", err);
            return false;
        }
        return true;
    }

    private boolean ensureCurrentLocked() {
        Thread me = Thread.currentThread();
        if (currentOwner == me) {
            return true;
        }
        boolean ok = makeCurrentLocked();
        if (ok) currentOwner = me;
        return ok;
    }

    private boolean makeCurrentLocked() {
        boolean ok = EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext);
        if (ok) currentOwner = Thread.currentThread();
        return ok;
    }

    private void unbindCurrentLocked() {
        currentOwner = null;
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
        }
    }

    private void recordFailureLocked(String msg, int err) {
        Log.w(TAG, msg + " (0x" + Integer.toHexString(err) + "); releasing EGL surface");
        releaseLocked();
        consecutiveFailures++;
        if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
            Log.w(TAG, "Disabling GPU presenter after " + consecutiveFailures + " consecutive failures");
            disabled = true;
        }
    }

    private void releaseLocked() {
        attached = false;
        if (eglDisplay != EGL14.EGL_NO_DISPLAY && eglContext != EGL14.EGL_NO_CONTEXT
                && eglSurface != EGL14.EGL_NO_SURFACE) {
            if (makeCurrentLocked()) {
                if (textureId != 0) {
                    int[] tex = { textureId };
                    GLES20.glDeleteTextures(1, tex, 0);
                    textureId = 0;
                }
                if (program != 0) {
                    GLES20.glDeleteProgram(program);
                    program = 0;
                }
            }
            unbindCurrentLocked();
        }
        textureId = 0;
        program = 0;
        posHandle = -1;
        texHandle = -1;
        samplerHandle = -1;
        textureAllocated = false;
        texWidth = 0;
        texHeight = 0;
        lastLinear = -1;
        cachedSurfW = 0;
        cachedSurfH = 0;
        lastDstL = -1; lastDstT = -1; lastDstW = -1; lastDstH = -1; lastQ = -1;
        currentOwner = null;

        if (eglDisplay != EGL14.EGL_NO_DISPLAY && eglSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglDestroySurface(eglDisplay, eglSurface);
            eglSurface = EGL14.EGL_NO_SURFACE;
        }
        if (eglDisplay != EGL14.EGL_NO_DISPLAY && eglContext != EGL14.EGL_NO_CONTEXT) {
            EGL14.eglDestroyContext(eglDisplay, eglContext);
            eglContext = EGL14.EGL_NO_CONTEXT;
        }
        // Do NOT call eglTerminate on EGL_DEFAULT_DISPLAY: Android shares it across the process.
        eglConfig = null;
        boundSurface = null;
    }

    private static int compileShader(int type, String source) {
        int shader = GLES20.glCreateShader(type);
        if (shader == 0) return 0;
        GLES20.glShaderSource(shader, source);
        GLES20.glCompileShader(shader);
        int[] compiled = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0);
        if (compiled[0] == 0) {
            Log.w(TAG, "Shader compile failed: " + GLES20.glGetShaderInfoLog(shader));
            GLES20.glDeleteShader(shader);
            return 0;
        }
        return shader;
    }

    private static String safeGlString(int name) {
        String s = GLES20.glGetString(name);
        return s != null ? s : "";
    }
}
