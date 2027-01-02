// SPDX-License-Identifier: GPL-3.0-or-later

package dev.irulune.rootspace;

import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Overlay for Arch Linux ARM desktops: one button opens a key row and the Android keyboard.
 * Ctrl, Alt and Super stay on until the next key.
 */
final class LinuxControls extends FrameLayout {
    private static final int[] MODIFIERS = {0xE0, 0xE2, 0xE3};

    private final PanelLinkProvider linkProvider;
    private final LinearLayout dock;
    private final TextView[] modifierKeys = new TextView[3];
    private final boolean[] held = new boolean[3];
    private final LinuxKeyboard keyboard;
    private final TextView toggle;
    private LinearLayout menu;
    private float lastX, lastY, carryX, carryY, travel;
    private int fingers;
    private boolean dragging;
    private View asleep;

    interface PanelLinkProvider {
        PanelLink get();
    }

    LinuxControls(Context c, PanelView panel, PanelLinkProvider linkProvider) {
        super(c);
        this.linkProvider = linkProvider;
        addView(panel, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        keyboard = new LinuxKeyboard(c, this::tap);
        addView(keyboard, new LayoutParams(1, 1));

        LinearLayout keys = new LinearLayout(c);
        addKey(keys, "Esc", "Escape", 0x29);
        addKey(keys, "Tab", "Tab", 0x2B);
        String[] names = {"Ctrl", "Alt", "Super"};
        for (int i = 0; i < 3; i++) {
            final int index = i;
            modifierKeys[i] = key(keys, names[i], names[i]);
            modifierKeys[i].setOnClickListener(v -> setModifier(index, !held[index]));
        }
        addKey(keys, "\u2190", "Left", 0x50);
        addKey(keys, "\u2193", "Down", 0x51);
        addKey(keys, "\u2191", "Up", 0x52);
        addKey(keys, "\u2192", "Right", 0x4F);
        addKey(keys, "Home", "Home", 0x4A);
        addKey(keys, "End", "End", 0x4D);
        addKey(keys, "PgUp", "Page up", 0x4B);
        addKey(keys, "PgDn", "Page down", 0x4E);
        addKey(keys, "Del", "Delete", 0x4C);
        if (LinuxDesktop.environment(c) == LinuxDesktop.Environment.SWAY) {
            key(keys, "Term", "Open terminal (Super+Return)")
                    .setOnClickListener(v -> tapCombo(MODIFIERS[2], 0x28));
            key(keys, "Apps", "Open launcher (Super+D)")
                    .setOnClickListener(v -> tapCombo(MODIFIERS[2], 0x07));
        }
        key(keys, "Settings", "Settings").setOnClickListener(v -> c.startActivity(
                new Intent(c, SettingsActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)));

        HorizontalScrollView scroll = new HorizontalScrollView(c);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.addView(keys);

        dock = new LinearLayout(c);
        dock.setGravity(Gravity.CENTER_VERTICAL);
        dock.setBackgroundColor(ThemePrefs.card(c));
        dock.setPadding(dp(4), dp(4), dp(4), dp(4));
        dock.setVisibility(GONE);
        dock.addView(scroll, new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1));
        android.widget.ImageView close = new android.widget.ImageView(c);
        close.setImageResource(R.drawable.ic_ui_close);
        close.setColorFilter(ThemePrefs.textPrimary(c));
        close.setScaleType(android.widget.ImageView.ScaleType.CENTER_INSIDE);
        close.setContentDescription("Close keyboard");
        int closePad = dp(12);
        close.setPadding(closePad, closePad, closePad, closePad);
        Kit.press(close, ThemePrefs.card(c), 12, v -> setOpen(false));
        dock.addView(close, new LinearLayout.LayoutParams(dp(44), dp(44)));
        addView(dock, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));

        toggle = new TextView(c);
        toggle.setContentDescription("Desktop menu");
        toggle.setTextColor(ThemePrefs.onAccent(c));
        toggle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        toggle.setGravity(Gravity.CENTER);
        toggle.setForeground(c.getDrawable(R.drawable.ic_launcher_foreground));
        Kit.press(toggle, ThemePrefs.accent(c), 28, v -> showMenu(menu.getVisibility() != VISIBLE));
        LayoutParams lp = new LayoutParams(dp(56), dp(56), Gravity.BOTTOM | Gravity.END);
        lp.setMargins(0, 0, dp(16), dp(16));
        addView(toggle, lp);

        menu = new LinearLayout(c);
        menu.setPadding(dp(6), dp(6), dp(6), dp(6));
        menu.setBackground(background(ThemePrefs.card(c), 30));
        menu.setVisibility(GONE);
        item(R.drawable.ic_ui_power, "Power", v -> power());
        item(R.drawable.ic_ui_keyboard, "Keyboard", v -> setOpen(true));
        item(R.drawable.ic_ui_volume, "Volume", v -> showVolumeDialog());
        item(R.drawable.nav_wifi, "Wi-Fi", v -> showWifiDialog());
        item(R.drawable.ic_ui_rotate_ccw, "Reset input", v -> {
            for (int i = 0; i < 3; i++) setModifier(i, false);
            PanelLink link = linkProvider.get();
            if (link != null) link.pointer(System.nanoTime(), 0, 1, 0.5f, 0.5f);
        });
        item(R.drawable.ic_ui_info, "Device info", v -> Dialogs.builder(c).setTitle("Device info")
                .setMessage(Build.MANUFACTURER + " " + Build.MODEL + "\nAndroid " + Build.VERSION.RELEASE
                        + "\nArch Linux ARM, " + LinuxDesktop.environment(c).label
                        + "\n" + LinuxDesktop.resolution(c).width + " \u00D7 " + LinuxDesktop.resolution(c).height
                        + "\nA: " + AndroidStorageMount.currentBindPath(c)
                        + (AndroidStorageMount.isUsingSharedStorage(c) ? " (shared)" : " (app data only)"))
                .setPositiveButton(android.R.string.ok, null).show());
        item(R.drawable.ic_ui_moon, "Sleep", v -> sleep());
        LayoutParams mp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.END);
        mp.setMargins(0, 0, dp(80), dp(16));
        addView(menu, mp);

        if (Build.VERSION.SDK_INT >= 30) {
            // The key row sits on top of the Android keyboard.
            setOnApplyWindowInsetsListener((v, insets) -> {
                LayoutParams at = (LayoutParams) dock.getLayoutParams();
                at.bottomMargin = insets.getInsets(WindowInsets.Type.ime()).bottom;
                dock.setLayoutParams(at);
                return insets;
            });
        }
    }

    private void item(int iconRes, String name, View.OnClickListener click) {
        android.widget.ImageView iv = new android.widget.ImageView(getContext());
        iv.setImageResource(iconRes);
        iv.setColorFilter(ThemePrefs.textPrimary(getContext()));
        iv.setScaleType(android.widget.ImageView.ScaleType.CENTER_INSIDE);
        iv.setContentDescription(name);
        iv.setTooltipText(name);
        int p = dp(12);
        iv.setPadding(p, p, p, p);
        Kit.press(iv, ThemePrefs.card(getContext()), 24, v -> {
            showMenu(false);
            click.onClick(v);
        });
        menu.addView(iv, new LinearLayout.LayoutParams(dp(48), dp(48)));
    }

    private void showMenu(boolean open) {
        menu.animate().cancel();
        if (open) {
            menu.setVisibility(VISIBLE);
            menu.setAlpha(0);
            menu.setTranslationX(dp(24));
            menu.animate().alpha(1).translationX(0).setDuration(160).withEndAction(null).start();
        } else {
            menu.animate().alpha(0).translationX(dp(16)).setDuration(120)
                    .withEndAction(() -> menu.setVisibility(GONE)).start();
        }
    }

    private void showVolumeDialog() {
        Context c = getContext();
        int pad = dp(20);
        LinearLayout box = new LinearLayout(c);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, dp(12), pad, dp(8));

        LinearLayout row = new LinearLayout(c);
        row.setGravity(Gravity.CENTER_VERTICAL);
        android.widget.ImageView icon = new android.widget.ImageView(c);
        icon.setColorFilter(ThemePrefs.textPrimary(c));
        android.widget.TextView pct = new android.widget.TextView(c);
        pct.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        pct.setTypeface(android.graphics.Typeface.MONOSPACE);
        pct.setTextColor(ThemePrefs.textPrimary(c));
        pct.setMinWidth(dp(48));
        pct.setGravity(Gravity.END);

        android.widget.SeekBar bar = new android.widget.SeekBar(c);
        bar.setMax(100);
        int curPct = LinuxVolume.getPercent(c);
        boolean curMuted = LinuxVolume.isMuted(c);
        bar.setProgress(curMuted ? 0 : curPct);
        icon.setImageResource(curMuted ? R.drawable.ic_ui_volume_off : R.drawable.ic_ui_volume);
        pct.setText(curMuted ? "Mute" : curPct + "%");

        bar.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(android.widget.SeekBar s, int progress, boolean fromUser) {
                if (fromUser) LinuxVolume.setPercent(c, progress);
                icon.setImageResource(progress == 0 ? R.drawable.ic_ui_volume_off : R.drawable.ic_ui_volume);
                pct.setText(progress == 0 ? "Mute" : progress + "%");
            }
            @Override public void onStartTrackingTouch(android.widget.SeekBar s) { }
            @Override public void onStopTrackingTouch(android.widget.SeekBar s) { }
        });

        row.addView(icon, new LinearLayout.LayoutParams(dp(24), dp(24)));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f);
        blp.leftMargin = dp(8);
        blp.rightMargin = dp(8);
        row.addView(bar, blp);
        row.addView(pct);
        box.addView(row);

        LinuxVolume.setListener((p, m) -> {
            bar.setProgress(m ? 0 : p);
            icon.setImageResource(m ? R.drawable.ic_ui_volume_off : R.drawable.ic_ui_volume);
            pct.setText(m ? "Mute" : p + "%");
        });

        android.app.Dialog dialog = Dialogs.builder(c)
                .setTitle("Volume")
                .setView(box)
                .setNeutralButton(curMuted ? "Unmute" : "Mute", (d, w) -> LinuxVolume.toggleMute(c))
                .setPositiveButton(android.R.string.ok, null)
                .create();
        dialog.setOnDismissListener(d -> LinuxVolume.setListener(null));
        dialog.show();
    }

    private void showWifiDialog() {
        Context c = getContext();
        LinuxWifi.triggerScan(c);
        LinuxWifi.Snapshot snap = LinuxWifi.snapshot(c);
        StringBuilder msg = new StringBuilder();
        if (!snap.enabled) {
            msg.append("Wi-Fi is turned off on Android.\n");
        } else if (snap.connected) {
            msg.append("Connected: ").append(snap.ssid).append("\n");
            if (!snap.security.isEmpty()) msg.append("Security: ").append(snap.security);
            String band = LinuxWifi.bandLabel(snap.frequencyMhz);
            if (!band.isEmpty()) msg.append("  \u00B7  ").append(band);
            msg.append("\n");
            if (snap.linkSpeedMbps > 0) msg.append("Link: ").append(snap.linkSpeedMbps).append(" Mbps");
            msg.append("  \u00B7  ").append(snap.rssi).append(" dBm (").append(snap.bars).append("/4)\n");
            if (!snap.ipAddress.isEmpty()) msg.append("IP: ").append(snap.ipAddress).append("\n");
        } else {
            msg.append("Wi-Fi enabled, not connected.\n");
        }
        if (!snap.nearby.isEmpty()) {
            msg.append("\nNearby networks:\n");
            int show = Math.min(8, snap.nearby.size());
            for (int i = 0; i < show; i++) {
                LinuxWifi.NetworkEntry n = snap.nearby.get(i);
                msg.append(n.connected ? "\u25CF " : "\u25CB ")
                        .append(n.ssid).append("  (").append(n.bars).append("/4, ")
                        .append(n.security).append(")\n");
            }
        } else if (!snap.hasLocationPermission) {
            msg.append("\nGrant Location permission in Android to see SSID names and nearby scans.\n");
        }
        msg.append("\nUnrooted Android owns the Wi-Fi radio. Inside Linux, run rootspace-wifi.");
        Dialogs.builder(c)
                .setTitle("Wi-Fi")
                .setMessage(msg.toString())
                .setNeutralButton("Android Wi-Fi", (d, w) -> LinuxWifi.openWifiSettings(c))
                .setPositiveButton(android.R.string.ok, null)
                .show();
    }

    private void power() {
        Context c = getContext();
        android.app.Activity a = activity();
        Dialogs.builder(c).setTitle("Power")
                .setItems(new String[] {
                        "Suspend (freeze in RAM)",
                        "Hibernate (save apps & exit)",
                        "Shut down",
                        "Restart",
                        "Leave to Home (keeps running)"
                }, (d, which) -> {
                    if (which == 0) {
                        sleep();
                        return;
                    }
                    if (which == 1) {
                        hibernate();
                        return;
                    }
                    if (which == 4) {
                        c.startActivity(new Intent(c, HomeActivity.class));
                        return;
                    }
                    new Thread(() -> {
                        if (which == 2) Kernel.shutdown(c.getApplicationContext());
                        else Kernel.restart(c.getApplicationContext());
                        post(() -> {
                            if (a == null) return;
                            if (which == 3) a.recreate();
                            else {
                                c.startActivity(new Intent(c, HomeActivity.class));
                                a.finish();
                            }
                        });
                    }).start();
                }).setNegativeButton(android.R.string.cancel, null).show();
    }

    private void hibernate() {
        Context c = getContext();
        android.app.Activity a = activity();
        new Thread(() -> {
            int count = LinuxRuntime.hibernate(c.getApplicationContext());
            Kernel.shutdown(c.getApplicationContext());
            post(() -> {
                android.widget.Toast.makeText(c,
                        "Hibernated (" + count + " app" + (count == 1 ? "" : "s") + " saved)",
                        android.widget.Toast.LENGTH_SHORT).show();
                c.startActivity(new Intent(c, HomeActivity.class));
                if (a != null) a.finish();
            });
        }, "linux-hibernate").start();
    }

    private android.app.Activity activity() {
        Context c = getContext();
        while (c instanceof android.content.ContextWrapper) {
            if (c instanceof android.app.Activity) return (android.app.Activity) c;
            c = ((android.content.ContextWrapper) c).getBaseContext();
        }
        return null;
    }

    private void sleep() {
        TextView cover = new TextView(getContext());
        cover.setText("Suspended (frozen in RAM). Tap to wake.");
        cover.setTextColor(0xFF9AA8B5);
        cover.setBackgroundColor(0xFF000000);
        cover.setGravity(Gravity.CENTER);
        cover.setOnClickListener(v -> wake());
        addView(cover, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        asleep = cover;
        LinuxRuntime.sleep(true);
    }

    private void wake() {
        if (asleep == null) return;
        LinuxRuntime.sleep(false);
        removeView(asleep);
        asleep = null;
    }

    @Override
    protected void onDetachedFromWindow() {
        wake();  // never leave the guest frozen with no way back
        super.onDetachedFromWindow();
    }

    /** Relative pointer: drag moves, tap clicks, two-finger tap right-clicks, hold then drag drags. */
    private boolean trackpad(View v, MotionEvent e) {
        PanelLink link = linkProvider.get();
        if (link == null) return true;
        float x = e.getX(), y = e.getY();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                lastX = x;
                lastY = y;
                travel = 0;
                fingers = 1;
                dragging = false;
                break;
            case MotionEvent.ACTION_POINTER_DOWN:
                fingers = e.getPointerCount();
                break;
            case MotionEvent.ACTION_MOVE: {
                if (!dragging && travel < dp(8) && e.getEventTime() - e.getDownTime() > 450) dragging = true;
                float dx = x - lastX + carryX, dy = y - lastY + carryY;
                travel += Math.abs(x - lastX) + Math.abs(y - lastY);
                carryX = dx - (int) dx;
                carryY = dy - (int) dy;
                lastX = x;
                lastY = y;
                link.pointer(System.nanoTime(), dragging ? 1 : 0, 0, (int) dx, (int) dy);
                break;
            }
            case MotionEvent.ACTION_UP:
                if (dragging) {
                    link.pointer(System.nanoTime(), 0, 0, 0, 0);
                } else if (travel < dp(8)) {
                    link.pointer(System.nanoTime(), fingers > 1 ? 2 : 1, 0, 0, 0);
                    link.pointer(System.nanoTime(), 0, 0, 0, 0);
                }
                break;
            case MotionEvent.ACTION_CANCEL:
                link.pointer(System.nanoTime(), 0, 0, 0, 0);
                break;
            default:
                break;
        }
        return true;
    }

    private void setOpen(boolean open) {
        dock.setVisibility(open ? VISIBLE : GONE);
        toggle.setVisibility(open ? GONE : VISIBLE);
        if (open) {
            keyboard.show();
        } else {
            for (int i = 0; i < 3; i++) setModifier(i, false);
            keyboard.hide();
        }
    }

    private void addKey(LinearLayout row, String label, String name, int usage) {
        key(row, label, name).setOnClickListener(v -> tap(PanelLink.PAGE_KEYBOARD, usage, false));
    }

    private TextView key(LinearLayout row, String label, String name) {
        TextView key = new TextView(getContext());
        key.setText(label);
        key.setContentDescription(name);
        key.setTextColor(ThemePrefs.textPrimary(getContext()));
        key.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        key.setGravity(Gravity.CENTER);
        key.setMinWidth(dp(48));
        key.setMinHeight(dp(48));
        key.setPadding(dp(8), 0, dp(8), 0);
        key.setBackground(background(ThemePrefs.line(getContext()), 24));
        key.setFocusable(true);
        android.graphics.drawable.StateListDrawable over = new android.graphics.drawable.StateListDrawable();
        over.addState(new int[] {android.R.attr.state_pressed}, background(0x55808890, 24));
        over.addState(new int[] {android.R.attr.state_hovered}, background(0x33808890, 24));
        over.addState(new int[] {android.R.attr.state_focused}, background(0x33808890, 24));
        key.setForeground(over);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(2), 0, dp(2), 0);
        row.addView(key, lp);
        return key;
    }

    private GradientDrawable background(int color, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radius));
        return d;
    }

    private void setModifier(int i, boolean on) {
        if (held[i] == on) return;
        held[i] = on;
        PanelLink link = linkProvider.get();
        if (link != null) link.hidKey(PanelLink.PAGE_KEYBOARD, MODIFIERS[i], on);
        modifierKeys[i].setBackground(background(on ? ThemePrefs.accent(getContext())
                : ThemePrefs.line(getContext()), 24));
        modifierKeys[i].setTextColor(on ? ThemePrefs.onAccent(getContext())
                : ThemePrefs.textPrimary(getContext()));
        modifierKeys[i].setSelected(on);
    }

    private void tap(int page, int usage, boolean shift) {
        PanelLink link = linkProvider.get();
        if (link == null) return;
        if (shift) link.hidKey(PanelLink.PAGE_KEYBOARD, 0xE1, true);
        link.keyPair(page, usage, true, usage, false);
        if (shift) link.hidKey(PanelLink.PAGE_KEYBOARD, 0xE1, false);
        for (int i = 0; i < 3; i++) setModifier(i, false);
    }

    private void tapCombo(int modUsage, int keyUsage) {
        PanelLink link = linkProvider.get();
        if (link == null) return;
        for (int i = 0; i < 3; i++) setModifier(i, false);
        link.hidKey(PanelLink.PAGE_KEYBOARD, modUsage, true);
        link.keyPair(PanelLink.PAGE_KEYBOARD, keyUsage, true, keyUsage, false);
        link.hidKey(PanelLink.PAGE_KEYBOARD, modUsage, false);
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
