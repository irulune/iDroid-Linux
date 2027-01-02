// SPDX-License-Identifier: GPL-3.0-or-later

package dev.irulune.rootspace;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Supported Arch Linux ARM desktop environments and runtime display preferences.
 * Stored under shared preferences "linux" so settings survive rootfs reinstalls.
 */
final class LinuxDesktop {
    private static final String PREFS = "linux";
    static final String KEY_DE = "desktop_env";
    static final String KEY_RES = "resolution";
    static final String KEY_FPS_CAP = "fps_cap";
    static final String KEY_WAYLAND_HOST = "wayland_host";
    private static final String KEY_GPU = "vulkan_zink";
    private static final String KEY_NATIVE_BOOT = "native_boot_screen";

    enum Environment {
        XFCE("xfce", "Xfce 4", "Tested. Recommended",
                "xorg-server-xvfb xorg-xauth xfce4 mousepad xterm dbus mesa libxtst ttf-dejavu sudo",
                "dbus-run-session startxfce4", false),
        KDE("kde", "KDE Plasma", "Not tested",
                "xorg-server-xvfb xorg-xauth plasma-desktop konsole dolphin dbus mesa libxtst ttf-dejavu sudo",
                "dbus-run-session startplasma-x11", false),
        SWAY("sway", "Sway", "Not tested",
                "xorg-server-xvfb xorg-xauth sway swaybg foot wofi polkit dbus mesa libxtst ttf-dejavu sudo",
                "export WLR_BACKENDS=x11\nexport WLR_NO_HARDWARE_CURSORS=1\nexport WLR_RENDERER_ALLOW_SOFTWARE=1\nexport WLR_RENDERER=pixman\nexport XDG_SESSION_TYPE=wayland\nexport XDG_CURRENT_DESKTOP=sway\ndbus-run-session sway", true),
        HYPRLAND("hyprland", "Hyprland", "Does not work on Android: needs a graphics device apps cannot use",
                "xorg-server-xvfb xorg-xauth hyprland cage foot wofi polkit dbus mesa libxtst ttf-dejavu sudo",
                "export WLR_BACKENDS=x11\nexport WLR_NO_HARDWARE_CURSORS=1\nexport WLR_RENDERER_ALLOW_SOFTWARE=1\nexport AQ_NO_MODIFIERS=1\nexport AQ_TRACE=1\nexport LIBGL_ALWAYS_SOFTWARE=1\nexport XDG_SESSION_TYPE=wayland\nexport XDG_CURRENT_DESKTOP=Hyprland\nmkdir -p /root/.cache/hyprland /root/.local/share\nif [ ! -e /dev/dri/renderD128 ] && [ ! -e /dev/dri/card0 ]; then\n  echo \"NOTE: No /dev/dri DRM device exposed in this sandbox.\"\n  echo \"NOTE: Hyprland 0.57+ (Aquamarine) requires zwp_linux_dmabuf_v1 + DRM.\"\n  echo \"NOTE: Switch to Sway (tiling Wayland), Xfce 4, or KDE Plasma in Settings.\"\nfi\n(\n  if command -v cage >/dev/null 2>&1; then\n    dbus-run-session cage -d -- Hyprland --i-am-really-stupid\n    _HRC=$?\n    _HLOG=$(ls -t \"$XDG_RUNTIME_DIR\"/hypr/*/hyprland.log 2>/dev/null | head -n 1)\n    if [ \"$_HRC\" -ne 0 ] && [ -n \"$_HLOG\" ]; then\n      echo \"--- tail $_HLOG ---\"\n      tail -n 18 \"$_HLOG\"\n    fi\n    exit \"$_HRC\"\n  else\n    echo \"ERROR: cage missing (needed to nest Hyprland inside Xvfb).\"\n    exit 1\n  fi\n)", true);

        final String id;
        final String label;
        final String description;
        final String packages;
        final String sessionCommand;
        final boolean wayland;

        Environment(String id, String label, String description,
                    String packages, String sessionCommand, boolean wayland) {
            this.id = id;
            this.label = label;
            this.description = description;
            this.packages = packages;
            this.sessionCommand = sessionCommand;
            this.wayland = wayland;
        }

        static Environment fromId(String id) {
            if (id != null) {
                for (Environment e : values()) {
                    if (e.id.equals(id)) return e;
                }
            }
            return XFCE;
        }
    }

    enum Resolution {
        HD("1280x720", 1280, 720, "1280×720 (HD, fast)"),
        WXGA("1280x800", 1280, 800, "1280×800 (Tablet 16:10, fast)"),
        HD_PLUS("1600x900", 1600, 900, "1600×900 (Balanced)"),
        FHD("1920x1080", 1920, 1080, "1920×1080 (Full HD)"),
        WUXGA("1920x1200", 1920, 1200, "1920×1200 (Tablet 16:10)"),
        WQXGA("2560x1600", 2560, 1600, "2560×1600 (Tablet QHD+)"),
        /** The screen's own size, filled in by resolution(). */
        NATIVE("native", 1280, 720, "Native (screen resolution, slower)");

        final String id;
        int width;
        int height;
        final String label;

        Resolution(String id, int width, int height, String label) {
            this.id = id;
            this.width = width;
            this.height = height;
            this.label = label;
        }

        static Resolution fromId(String id) {
            if (id != null) {
                for (Resolution r : values()) {
                    if (r.id.equals(id)) return r;
                }
            }
            return HD;
        }
    }

    private LinuxDesktop() { }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static Environment environment(Context c) {
        return Environment.fromId(prefs(c).getString(KEY_DE, Environment.XFCE.id));
    }

    static void setEnvironment(Context c, Environment env) {
        prefs(c).edit().putString(KEY_DE, env.id).apply();
    }

    static Resolution resolution(Context c) {
        Resolution res = Resolution.fromId(prefs(c).getString(KEY_RES, Resolution.HD.id));
        if (res == Resolution.NATIVE) {
            android.view.Display.Mode mode = c.getSystemService(android.hardware.display.DisplayManager.class)
                    .getDisplay(android.view.Display.DEFAULT_DISPLAY).getMode();
            int w = mode.getPhysicalWidth();
            int h = mode.getPhysicalHeight();
            // Landscape, even, and within the framebuffer's 4096 limit (rootspace_linux_proto.h).
            res.width = Math.min(Math.max(w, h), 4096) & ~1;
            res.height = Math.min(Math.min(w, h), 4096) & ~1;
        }
        return res;
    }

    static void setResolution(Context c, Resolution res) {
        prefs(c).edit().putString(KEY_RES, res.id).apply();
    }

    static boolean trackpad(Context c) {
        // The default for new setups; an install from before keeps direct touch.
        return prefs(c).getBoolean("trackpad",
                !c.getSharedPreferences("setup", Context.MODE_PRIVATE).getBoolean("done", false));
    }

    static boolean naturalScroll(Context c) {
        return prefs(c).getBoolean("natural_scroll", true);
    }

    static void setNaturalScroll(Context c, boolean enabled) {
        prefs(c).edit().putBoolean("natural_scroll", enabled).apply();
    }

    static int fpsCap(Context c) {
        return prefs(c).getInt("fps_cap", 0);
    }

    private static final String KEY_DIRECT_DL = "direct_display_link";

    static boolean directDisplayLink(Context c) {
        return prefs(c).getBoolean(KEY_DIRECT_DL, false);
    }

    static void setDirectDisplayLink(Context c, boolean enabled) {
        prefs(c).edit().putBoolean(KEY_DIRECT_DL, enabled).apply();
    }

    static boolean waylandHost(Context c) {
        return prefs(c).getBoolean("wayland_host", false);
    }

    static void setWaylandHost(Context c, boolean enabled) {
        prefs(c).edit().putBoolean("wayland_host", enabled).apply();
    }

    private static final String KEY_SYSVIPC = "sysvipc";

    /** Whether PRoot's built-in System V IPC emulation (--sysvipc) is enabled. */
    static boolean sysvipc(Context c) {
        return prefs(c).getBoolean(KEY_SYSVIPC, true);
    }

    static void setSysvipc(Context c, boolean enabled) {
        prefs(c).edit().putBoolean(KEY_SYSVIPC, enabled).apply();
    }

    static final String KEY_CAPS_LOCK_MODE = "caps_lock_mode";
    static final String KEY_CUSTOM_SUPER_KEY = "custom_super_key";
    static final String KEY_CUSTOM_ALT_KEY = "custom_alt_key";

    /** Remaps physical Caps Lock for tablet keyboards without a Super/Meta key. */
    static String capsLockMode(Context c) {
        return prefs(c).getString(KEY_CAPS_LOCK_MODE, "normal");
    }

    static void setCapsLockMode(Context c, String mode) {
        prefs(c).edit().putString(KEY_CAPS_LOCK_MODE, mode).apply();
    }

    /** Encoded custom key binding: scanCode (>0) or -keyCode (<0), 0 = disabled. */
    static int customSuperKey(Context c) {
        return prefs(c).getInt(KEY_CUSTOM_SUPER_KEY, 0);
    }

    static void setCustomSuperKey(Context c, int encoded) {
        prefs(c).edit().putInt(KEY_CUSTOM_SUPER_KEY, encoded).apply();
    }

    static int customAltKey(Context c) {
        return prefs(c).getInt(KEY_CUSTOM_ALT_KEY, 0);
    }

    static void setCustomAltKey(Context c, int encoded) {
        prefs(c).edit().putInt(KEY_CUSTOM_ALT_KEY, encoded).apply();
    }

    static int encodeHardwareKey(int keyCode, int scanCode) {
        if (scanCode > 0) return scanCode;
        return keyCode > 0 ? -keyCode : 0;
    }

    static boolean matchesEncodedKey(int encoded, int keyCode, int scanCode) {
        if (encoded == 0) return false;
        return encoded > 0 ? scanCode == encoded : keyCode == -encoded;
    }

    static String describeEncodedKey(int encoded) {
        if (encoded == 0) return "None";
        if (encoded > 0) return "Scan code " + encoded;
        return android.view.KeyEvent.keyCodeToString(-encoded);
    }

    static boolean useVulkanZink(Context c) {
        // On for new setups; an install from before keeps software drawing.
        return prefs(c).getBoolean(KEY_GPU, !c.getSharedPreferences("setup", Context.MODE_PRIVATE).getBoolean("done", false));
    }

    static void setVulkanZink(Context c, boolean enabled) {
        prefs(c).edit().putBoolean(KEY_GPU, enabled).apply();
    }

    static boolean nativeBootScreen(Context c) {
        return true;
    }

    static void setNativeBootScreen(Context c, boolean enabled) {
        prefs(c).edit().putBoolean(KEY_NATIVE_BOOT, true).apply();
    }
}
