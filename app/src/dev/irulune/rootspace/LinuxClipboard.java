// SPDX-License-Identifier: GPL-3.0-or-later

package dev.irulune.rootspace;

import android.annotation.TargetApi;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Build;
import android.os.FileObserver;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Log;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Native two-way UTF-8 text clipboard sync between Android and Arch Linux ARM
 * (X11 via xclip/xsel and Wayland via wl-copy/wl-paste).
 *
 * Exchanges text atomically over {@code <linuxHome>/run/clipboard/}
 * (bind-mounted as {@code /run/rootspace/clipboard/} inside PRoot) with a
 * 256 KB cap and SHA-256 loop prevention. Respects Android 10+ background
 * clipboard restrictions: reads/writes occur only while the window is focused
 * or on explicit foreground action, and all watchers stop on pause.
 */
final class LinuxClipboard {
    private static final String TAG = "RootspaceClip";
    private static final String PREFS = "linux";
    private static final String KEY_ENABLED = "clipboard_sync";
    static final String DIR_NAME = "clipboard";
    static final String ANDROID_TO_LINUX = "android_to_linux.txt";
    static final String LINUX_TO_ANDROID = "linux_to_android.txt";
    static final String GUEST_SCRIPT_PATH = "usr/local/bin/rootspace-clipboard";
    static final int MAX_BYTES = 256 * 1024;
    private static final long FALLBACK_POLL_MS = 1500L;
    private static final long PENDING_TIMEOUT_MS = 15_000L;

    private static final Handler ui = new Handler(Looper.getMainLooper());
    private static final AtomicInteger tmpSeq = new AtomicInteger();

    private static Handler io;
    private static WeakReference<Activity> activeRef;
    private static ClipboardManager clipboardManager;
    private static ClipboardManager.OnPrimaryClipChangedListener clipListener;
    private static FileObserver observer;
    private static File clipDir;

    private static boolean applyingFromLinux;
    private static boolean androidDirty;
    private static String lastKnownHash;
    private static String lastPulledSig;

    private static Runnable pendingAction;
    private static long pendingExpiresAt;

    private static final Runnable expirePending = () -> pendingAction = null;

    private static final Runnable pollRunnable = new Runnable() {
        @Override
        public void run() {
            Activity a = activeActivity();
            if (a == null || !isEnabled(a)) return;
            if (a.hasWindowFocus()) {
                pullFromLinuxAsync(a, false);
            }
            ui.postDelayed(this, FALLBACK_POLL_MS);
        }
    };

    private LinuxClipboard() { }

    static boolean isEnabled(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true);
    }

    static void setEnabled(Context c, boolean enabled) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, enabled).apply();
        if (!enabled) {
            stopObserversOnly();
        } else {
            Activity a = activeActivity();
            if (a instanceof MainActivity && Device.current(a).linux()) {
                start((MainActivity) a);
            }
        }
    }

    static synchronized void start(MainActivity activity) {
        if (activity == null || !Device.current(activity).linux()) return;
        stop();
        activeRef = new WeakReference<>(activity);
        clipDir = new File(LinuxMachines.activeHome(activity), "run/" + DIR_NAME);
        if (!isEnabled(activity)) return;

        ensureIo();
        final File dir = clipDir;
        io.post(() -> dir.mkdirs());

        clipboardManager = activity.getSystemService(ClipboardManager.class);
        if (clipboardManager != null) {
            clipListener = LinuxClipboard::onAndroidClipChanged;
            clipboardManager.addPrimaryClipChangedListener(clipListener);
        }

        try {
            if (!dir.exists()) dir.mkdirs();
            observer = createObserver(dir);
            observer.startWatching();
        } catch (RuntimeException e) {
            Log.w(TAG, "Clipboard FileObserver unavailable, relying on foreground poll", e);
            observer = null;
        }

        ui.removeCallbacks(pollRunnable);
        ui.postDelayed(pollRunnable, FALLBACK_POLL_MS);

        if (activity.hasWindowFocus()) {
            onFocus(activity);
        }
    }

    static synchronized void stop() {
        stopObserversOnly();
        ui.removeCallbacks(expirePending);
        pendingAction = null;
        activeRef = null;
        applyingFromLinux = false;
    }

    private static void stopObserversOnly() {
        ui.removeCallbacks(pollRunnable);
        if (observer != null) {
            try { observer.stopWatching(); }
            catch (RuntimeException ignored) { }
            observer = null;
        }
        if (clipboardManager != null && clipListener != null) {
            try { clipboardManager.removePrimaryClipChangedListener(clipListener); }
            catch (RuntimeException ignored) { }
        }
        clipListener = null;
        clipboardManager = null;
    }

    static void onFocus(Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        if (!activity.hasWindowFocus() || !Device.current(activity).linux()) return;

        if (pendingAction != null) {
            Runnable action = pendingAction;
            pendingAction = null;
            ui.removeCallbacks(expirePending);
            if (SystemClock.elapsedRealtime() < pendingExpiresAt) {
                action.run();
                return;
            }
        }

        if (!isEnabled(activity)) return;
        if (activeRef == null || activeRef.get() != activity) return;
        reconcileOnFocus(activity);
    }

    static void syncNow(Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        if (!Device.current(activity).linux()) return;
        runWhenFocused(activity, () -> doSyncNow(activity));
    }

    static void menu(Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        boolean enabled = isEnabled(activity);
        String status = "Auto-sync: " + (enabled ? "On" : "Off") + " (UTF-8 text, max 256 KB)\n"
                + "Requires xclip or xsel (X11) or wl-clipboard (Wayland) inside Linux.";
        String[] items = {
                "Sync now",
                "Send Android \u2192 Linux",
                "Pull Linux \u2192 Android",
                enabled ? "Disable auto-sync" : "Enable auto-sync"
        };
        Dialogs.builder(activity)
                .setTitle("Clipboard")
                .setMessage(status)
                .setItems(items, (dialog, which) -> {
                    if (which == 0) {
                        syncNow(activity);
                    } else if (which == 1) {
                        runWhenFocused(activity, () -> pushFromAndroid(activity, true, true));
                    } else if (which == 2) {
                        runWhenFocused(activity, () -> pullFromLinuxAsync(activity, true));
                    } else if (which == 3) {
                        boolean next = !isEnabled(activity);
                        setEnabled(activity, next);
                        toast(activity, next ? "Clipboard auto-sync enabled" : "Clipboard auto-sync disabled");
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    /** Writes the guest clipboard sync helper into the Arch Linux ARM rootfs. */
    static void writeHostFiles(File root) throws IOException {
        new File(root, "run/rootspace/" + DIR_NAME).mkdirs();
        File script = new File(root, GUEST_SCRIPT_PATH);
        File parent = script.getParentFile();
        if (parent != null) parent.mkdirs();
        LinuxInstaller.writeIfChanged(script, guestScript());
        LinuxInstaller.tryChmod(script.getPath(), 0755);
    }

    /** Returns the guest shell script synced with {@code linux/guest/rootspace-clipboard.sh}. */
    static String guestScript() {
        return "#!/bin/bash\n"
                + "# SPDX-License-Identifier: GPL-3.0-or-later\n"
                + "# Two-way UTF-8 text clipboard bridge between Android and Arch Linux ARM (X11 / Wayland).\n"
                + "set -u\n"
                + "\n"
                + "CLIP_DIR=\"/run/rootspace/clipboard\"\n"
                + "A2L=\"$CLIP_DIR/android_to_linux.txt\"\n"
                + "L2A=\"$CLIP_DIR/linux_to_android.txt\"\n"
                + "PID_FILE=\"/run/rootspace/clipboard.pid\"\n"
                + "MAX_BYTES=" + MAX_BYTES + "\n"
                + "POLL_SECS=\"0.75\"\n"
                + "IDLE_TOOL_SECS=\"5\"\n"
                + "TMP_ROOT=\"${TMPDIR:-/tmp}\"\n"
                + "SCRATCH=\"$TMP_ROOT/rootspace-clip-$$.read\"\n"
                + "STAGE=\"$CLIP_DIR/.linux_to_android.tmp.$$\"\n"
                + "\n"
                + "mkdir -p \"$CLIP_DIR\" \"$TMP_ROOT\"\n"
                + "\n"
                + "# Single-instance guard so session restarts do not leave duplicate pollers.\n"
                + "if [ -f \"$PID_FILE\" ]; then\n"
                + "  OLD_PID=$(cat \"$PID_FILE\" 2>/dev/null || true)\n"
                + "  if [ -n \"$OLD_PID\" ] && [ \"$OLD_PID\" != \"$$\" ] && kill -0 \"$OLD_PID\" 2>/dev/null; then\n"
                + "    kill \"$OLD_PID\" 2>/dev/null || true\n"
                + "    sleep 0.1\n"
                + "  fi\n"
                + "fi\n"
                + "printf '%s\\n' \"$$\" > \"$PID_FILE\"\n"
                + "\n"
                + "cleanup() {\n"
                + "  rm -f \"$SCRATCH\" \"$STAGE\"\n"
                + "  if [ -f \"$PID_FILE\" ] && [ \"$(cat \"$PID_FILE\" 2>/dev/null || true)\" = \"$$\" ]; then\n"
                + "    rm -f \"$PID_FILE\"\n"
                + "  fi\n"
                + "}\n"
                + "trap cleanup EXIT INT TERM\n"
                + "\n"
                + "hash_file() {\n"
                + "  if command -v sha256sum >/dev/null 2>&1; then\n"
                + "    sha256sum \"$1\" 2>/dev/null | awk '{print $1}'\n"
                + "  else\n"
                + "    cksum \"$1\" 2>/dev/null | awk '{print $1\":\"$2}'\n"
                + "  fi\n"
                + "}\n"
                + "\n"
                + "file_sig() {\n"
                + "  stat -c '%i:%y|%s' \"$1\" 2>/dev/null || echo \"\"\n"
                + "}\n"
                + "\n"
                + "file_size() {\n"
                + "  stat -c '%s' \"$1\" 2>/dev/null || wc -c < \"$1\" 2>/dev/null | tr -d ' '\n"
                + "}\n"
                + "\n"
                + "find_wayland_env() {\n"
                + "  if [ -n \"${WAYLAND_DISPLAY:-}\" ]; then\n"
                + "    local base=\"${XDG_RUNTIME_DIR:-/tmp/runtime-0}\"\n"
                + "    if [ -S \"$base/$WAYLAND_DISPLAY\" ]; then\n"
                + "      WL_RUNTIME=\"$base\"\n"
                + "      WL_DISPLAY=\"$WAYLAND_DISPLAY\"\n"
                + "      return 0\n"
                + "    fi\n"
                + "  fi\n"
                + "  local dir sock\n"
                + "  for dir in \"${XDG_RUNTIME_DIR:-/tmp/runtime-0}\" /tmp/runtime-user /tmp/runtime-0; do\n"
                + "    [ -d \"$dir\" ] || continue\n"
                + "    for sock in \"$dir\"/wayland-[0-9]*; do\n"
                + "      [ -S \"$sock\" ] || continue\n"
                + "      WL_RUNTIME=\"$dir\"\n"
                + "      WL_DISPLAY=\"${sock##*/}\"\n"
                + "      return 0\n"
                + "    done\n"
                + "  done\n"
                + "  return 1\n"
                + "}\n"
                + "\n"
                + "run_with_timeout() {\n"
                + "  if command -v timeout >/dev/null 2>&1; then\n"
                + "    timeout 1 \"$@\"\n"
                + "  else\n"
                + "    \"$@\"\n"
                + "  fi\n"
                + "}\n"
                + "\n"
                + "BACKEND=\"\"\n"
                + "PREV_BACKEND=\"\"\n"
                + "WL_RUNTIME=\"\"\n"
                + "WL_DISPLAY=\"\"\n"
                + "\n"
                + "detect_backend() {\n"
                + "  BACKEND=\"\"\n"
                + "  if find_wayland_env && command -v wl-copy >/dev/null 2>&1 && command -v wl-paste >/dev/null 2>&1; then\n"
                + "    BACKEND=\"wayland\"\n"
                + "    return 0\n"
                + "  fi\n"
                + "  if [ -n \"${DISPLAY:-}\" ]; then\n"
                + "    if command -v xclip >/dev/null 2>&1; then\n"
                + "      BACKEND=\"xclip\"\n"
                + "      return 0\n"
                + "    fi\n"
                + "    if command -v xsel >/dev/null 2>&1; then\n"
                + "      BACKEND=\"xsel\"\n"
                + "      return 0\n"
                + "    fi\n"
                + "  fi\n"
                + "  return 1\n"
                + "}\n"
                + "\n"
                + "write_guest_clip() {\n"
                + "  local src=\"$1\"\n"
                + "  case \"$BACKEND\" in\n"
                + "    wayland)\n"
                + "      XDG_RUNTIME_DIR=\"$WL_RUNTIME\" WAYLAND_DISPLAY=\"$WL_DISPLAY\" \\\n"
                + "        wl-copy < \"$src\" >/dev/null 2>&1\n"
                + "      ;;\n"
                + "    xclip)\n"
                + "      xclip -selection clipboard -in < \"$src\" >/dev/null 2>&1\n"
                + "      ;;\n"
                + "    xsel)\n"
                + "      xsel --clipboard --input < \"$src\" >/dev/null 2>&1\n"
                + "      ;;\n"
                + "    *)\n"
                + "      return 1\n"
                + "      ;;\n"
                + "  esac\n"
                + "}\n"
                + "\n"
                + "read_guest_clip() {\n"
                + "  local dst=\"$1\"\n"
                + "  : > \"$dst\"\n"
                + "  case \"$BACKEND\" in\n"
                + "    wayland)\n"
                + "      XDG_RUNTIME_DIR=\"$WL_RUNTIME\" WAYLAND_DISPLAY=\"$WL_DISPLAY\" \\\n"
                + "        run_with_timeout wl-paste --no-newline --type text > \"$dst\" 2>/dev/null\n"
                + "      ;;\n"
                + "    xclip)\n"
                + "      run_with_timeout xclip -selection clipboard -out > \"$dst\" 2>/dev/null\n"
                + "      ;;\n"
                + "    xsel)\n"
                + "      run_with_timeout xsel --clipboard --output > \"$dst\" 2>/dev/null\n"
                + "      ;;\n"
                + "    *)\n"
                + "      return 1\n"
                + "      ;;\n"
                + "  esac\n"
                + "}\n"
                + "\n"
                + "LAST_HASH=\"\"\n"
                + "LAST_A2L_SIG=\"\"\n"
                + "\n"
                + "# Seed from existing L2A so restarting the helper does not re-broadcast stale text.\n"
                + "if [ -f \"$L2A\" ]; then\n"
                + "  _sz=$(file_size \"$L2A\")\n"
                + "  if [ -n \"$_sz\" ] && [ \"$_sz\" -gt 0 ] && [ \"$_sz\" -le \"$MAX_BYTES\" ]; then\n"
                + "    LAST_HASH=$(hash_file \"$L2A\")\n"
                + "  fi\n"
                + "fi\n"
                + "\n"
                + "while :; do\n"
                + "  if ! detect_backend; then\n"
                + "    sleep \"$IDLE_TOOL_SECS\"\n"
                + "    continue\n"
                + "  fi\n"
                + "\n"
                + "  if [ \"$BACKEND\" != \"$PREV_BACKEND\" ]; then\n"
                + "    PREV_BACKEND=\"$BACKEND\"\n"
                + "    LAST_A2L_SIG=\"\"\n"
                + "  fi\n"
                + "\n"
                + "  # 1) Android -> Linux\n"
                + "  if [ -f \"$A2L\" ]; then\n"
                + "    SIG=$(file_sig \"$A2L\")\n"
                + "    if [ -n \"$SIG\" ] && [ \"$SIG\" != \"$LAST_A2L_SIG\" ]; then\n"
                + "      SZ=$(file_size \"$A2L\")\n"
                + "      if [ -n \"$SZ\" ] && [ \"$SZ\" -gt 0 ] && [ \"$SZ\" -le \"$MAX_BYTES\" ]; then\n"
                + "        H=$(hash_file \"$A2L\")\n"
                + "        if [ -n \"$H\" ] && [ \"$H\" != \"$LAST_HASH\" ]; then\n"
                + "          if write_guest_clip \"$A2L\"; then\n"
                + "            LAST_HASH=\"$H\"\n"
                + "            LAST_A2L_SIG=\"$SIG\"\n"
                + "          fi\n"
                + "        else\n"
                + "          LAST_A2L_SIG=\"$SIG\"\n"
                + "        fi\n"
                + "      else\n"
                + "        LAST_A2L_SIG=\"$SIG\"\n"
                + "      fi\n"
                + "    fi\n"
                + "  fi\n"
                + "\n"
                + "  # 2) Linux -> Android\n"
                + "  if read_guest_clip \"$SCRATCH\"; then\n"
                + "    SZ=$(file_size \"$SCRATCH\")\n"
                + "    if [ -n \"$SZ\" ] && [ \"$SZ\" -gt 0 ] && [ \"$SZ\" -le \"$MAX_BYTES\" ]; then\n"
                + "      H=$(hash_file \"$SCRATCH\")\n"
                + "      if [ -n \"$H\" ] && [ \"$H\" != \"$LAST_HASH\" ]; then\n"
                + "        cp -f \"$SCRATCH\" \"$STAGE\" && mv -f \"$STAGE\" \"$L2A\"\n"
                + "        LAST_HASH=\"$H\"\n"
                + "      fi\n"
                + "    fi\n"
                + "  fi\n"
                + "\n"
                + "  # 3) Live window/icon/panel/DPI scale apply (zero extra daemon)\n"
                + "  if [ -f /run/rootspace/scale.pending ]; then\n"
                + "    _DPI=$(cat /run/rootspace/scale.pending 2>/dev/null | tr -cd '0-9')\n"
                + "    rm -f /run/rootspace/scale.pending\n"
                + "    if [ -n \"$_DPI\" ] && [ \"$_DPI\" -ge 96 ] && [ \"$_DPI\" -le 192 ]; then\n"
                + "      _WS=1\n"
                + "      [ \"$_DPI\" -ge 144 ] && _WS=2\n"
                + "      _CS=$(( (24 * _DPI + 48) / 96 ))\n"
                + "      _PS=$(( (26 * _DPI + 48) / 96 ))\n"
                + "      command -v xrdb >/dev/null 2>&1 && [ -f /root/.Xresources ] && xrdb -merge /root/.Xresources >/dev/null 2>&1 || true\n"
                + "      if command -v xfconf-query >/dev/null 2>&1; then\n"
                + "        xfconf-query -c xsettings -p /Xft/DPI -n -t int -s \"$_DPI\" >/dev/null 2>&1 || true\n"
                + "        xfconf-query -c xsettings -p /Gdk/WindowScalingFactor -n -t int -s \"$_WS\" >/dev/null 2>&1 || true\n"
                + "        xfconf-query -c xsettings -p /Gtk/CursorThemeSize -n -t int -s \"$_CS\" >/dev/null 2>&1 || true\n"
                + "        xfconf-query -c xfce4-panel -p /panels/panel-1/size -n -t int -s \"$_PS\" >/dev/null 2>&1 || true\n"
                + "      fi\n"
                + "    fi\n"
                + "  fi\n"
                + "\n"
                + "  sleep \"$POLL_SECS\"\n"
                + "done\n";
    }

    private static synchronized void ensureIo() {
        if (io != null) return;
        HandlerThread t = new HandlerThread("linux-clipboard");
        t.setDaemon(true);
        t.start();
        io = new Handler(t.getLooper());
    }

    private static Activity activeActivity() {
        Activity a = activeRef == null ? null : activeRef.get();
        if (a == null || a.isFinishing() || a.isDestroyed()) return null;
        return a;
    }

    private static void runWhenFocused(Activity a, Runnable action) {
        ui.removeCallbacks(expirePending);
        pendingAction = action;
        pendingExpiresAt = SystemClock.elapsedRealtime() + PENDING_TIMEOUT_MS;
        ui.postDelayed(expirePending, PENDING_TIMEOUT_MS);
        if (a.hasWindowFocus()) {
            onFocus(a);
        }
    }

    private static void onAndroidClipChanged() {
        if (applyingFromLinux) return;
        Activity a = activeActivity();
        if (a == null || !isEnabled(a)) return;
        if (!a.hasWindowFocus()) {
            androidDirty = true;
            return;
        }
        pushFromAndroid(a, false, false);
    }

    private static void reconcileOnFocus(Activity a) {
        String text = readAndroidText(a);
        if (text != null && !text.isEmpty()) {
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            if (bytes.length <= MAX_BYTES) {
                String hash = sha256(bytes);
                if (hash != null && (androidDirty || !hash.equals(lastKnownHash))) {
                    pushBytesAsync(a, bytes, hash, false, false);
                    return;
                }
            }
        }
        androidDirty = false;
        pullFromLinuxAsync(a, false);
    }

    private static void doSyncNow(Activity a) {
        String text = readAndroidText(a);
        if (text != null && !text.isEmpty()) {
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            if (bytes.length > MAX_BYTES) {
                toast(a, "Clipboard text exceeds 256 KB");
                return;
            }
            String hash = sha256(bytes);
            if (hash != null && !hash.equals(lastKnownHash)) {
                pushBytesAsync(a, bytes, hash, true, true);
                return;
            }
        }
        pullFromLinuxAsync(a, true);
    }

    private static void pushFromAndroid(Activity a, boolean force, boolean showToast) {
        if (!a.hasWindowFocus()) {
            androidDirty = true;
            return;
        }
        String text = readAndroidText(a);
        if (text == null || text.isEmpty()) {
            if (showToast) toast(a, "Android clipboard has no text");
            return;
        }
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_BYTES) {
            if (showToast) toast(a, "Clipboard text exceeds 256 KB");
            return;
        }
        String hash = sha256(bytes);
        if (hash == null) return;
        if (!force && !androidDirty && hash.equals(lastKnownHash)) return;
        pushBytesAsync(a, bytes, hash, force, showToast);
    }

    private static void pushBytesAsync(Activity a, byte[] bytes, String hash, boolean force, boolean showToast) {
        final File dir = dirFor(a);
        ensureIo();
        io.post(() -> {
            if (!force && hash.equals(lastKnownHash)) return;
            boolean ok = writeAtomic(dir, ANDROID_TO_LINUX, bytes);
            ui.post(() -> {
                if (ok) {
                    lastKnownHash = hash;
                    androidDirty = false;
                    if (showToast) toast(a, "Sent clipboard to Linux");
                } else if (showToast) {
                    toast(a, "Could not send clipboard to Linux");
                }
            });
        });
    }

    private static void pullFromLinuxAsync(Activity a, boolean showToast) {
        final File dir = dirFor(a);
        ensureIo();
        io.post(() -> {
            File file = new File(dir, LINUX_TO_ANDROID);
            if (!file.isFile()) {
                if (showToast) ui.post(() -> toast(a, "Linux clipboard is empty"));
                return;
            }
            long len = file.length();
            if (len <= 0) {
                if (showToast) ui.post(() -> toast(a, "Linux clipboard is empty"));
                return;
            }
            if (len > MAX_BYTES) {
                if (showToast) ui.post(() -> toast(a, "Linux clipboard exceeds 256 KB"));
                return;
            }
            String sig = file.lastModified() + ":" + len;
            if (!showToast && sig.equals(lastPulledSig)) return;

            byte[] bytes;
            try {
                bytes = Files.readAllBytes(file.toPath());
            } catch (IOException e) {
                if (showToast) ui.post(() -> toast(a, "Could not read Linux clipboard"));
                return;
            }
            if (bytes.length == 0 || bytes.length > MAX_BYTES) {
                if (showToast) ui.post(() -> toast(a, "Linux clipboard exceeds 256 KB"));
                return;
            }
            String hash = sha256(bytes);
            if (hash == null) return;
            if (!showToast && hash.equals(lastKnownHash)) {
                lastPulledSig = sig;
                return;
            }
            final String text;
            try {
                text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            } catch (CharacterCodingException e) {
                if (showToast) ui.post(() -> toast(a, "Linux clipboard is not valid UTF-8 text"));
                return;
            }
            ui.post(() -> {
                if (a.isFinishing() || a.isDestroyed()) return;
                if (!a.hasWindowFocus()) {
                    if (showToast) runWhenFocused(a, () -> applyToAndroid(a, text, hash, sig, true));
                    return;
                }
                applyToAndroid(a, text, hash, sig, showToast);
            });
        });
    }

    private static void applyToAndroid(Activity a, String text, String hash, String sig, boolean showToast) {
        ClipboardManager cm = a.getSystemService(ClipboardManager.class);
        if (cm == null) return;
        lastKnownHash = hash;
        lastPulledSig = sig;
        androidDirty = false;
        applyingFromLinux = true;
        try {
            cm.setPrimaryClip(ClipData.newPlainText("Linux", text));
        } finally {
            applyingFromLinux = false;
        }
        if (showToast) toast(a, "Copied from Linux");
    }

    private static String readAndroidText(Activity a) {
        ClipboardManager cm = a.getSystemService(ClipboardManager.class);
        if (cm == null) return null;
        try {
            ClipData clip = cm.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) return null;
            // Read plain text only; never open content URIs.
            CharSequence seq = clip.getItemAt(0).getText();
            return seq == null ? null : seq.toString();
        } catch (SecurityException e) {
            return null;
        }
    }

    private static File dirFor(Context c) {
        if (clipDir != null) return clipDir;
        File dir = new File(LinuxMachines.activeHome(c), "run/" + DIR_NAME);
        clipDir = dir;
        return dir;
    }

    private static void onLinuxFileEvent() {
        ui.post(() -> {
            Activity a = activeActivity();
            if (a == null || !isEnabled(a) || !a.hasWindowFocus()) return;
            pullFromLinuxAsync(a, false);
        });
    }

    @SuppressWarnings("deprecation")
    private static FileObserver createObserver(File dir) {
        int mask = FileObserver.MOVED_TO | FileObserver.CLOSE_WRITE;
        if (Build.VERSION.SDK_INT >= 29) {
            return createObserverApi29(dir, mask);
        }
        return new FileObserver(dir.getPath(), mask) {
            @Override
            public void onEvent(int event, String path) {
                if (LINUX_TO_ANDROID.equals(path)) onLinuxFileEvent();
            }
        };
    }

    @TargetApi(29)
    private static FileObserver createObserverApi29(File dir, int mask) {
        return new FileObserver(dir, mask) {
            @Override
            public void onEvent(int event, String path) {
                if (LINUX_TO_ANDROID.equals(path)) onLinuxFileEvent();
            }
        };
    }

    private static boolean writeAtomic(File dir, String name, byte[] bytes) {
        if (!dir.exists() && !dir.mkdirs()) return false;
        File tmp = new File(dir, "." + name + ".tmp." + tmpSeq.incrementAndGet());
        File dst = new File(dir, name);
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(bytes);
            out.flush();
        } catch (IOException e) {
            tmp.delete();
            Log.w(TAG, "Failed writing clipboard temp file", e);
            return false;
        }
        try {
            Os.rename(tmp.getPath(), dst.getPath());
            return true;
        } catch (ErrnoException e) {
            if (tmp.renameTo(dst)) return true;
            tmp.delete();
            Log.w(TAG, "Failed renaming clipboard file", e);
            return false;
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            char[] hex = new char[digest.length * 2];
            final char[] digits = "0123456789abcdef".toCharArray();
            for (int i = 0; i < digest.length; i++) {
                int v = digest[i] & 0xff;
                hex[i * 2] = digits[v >>> 4];
                hex[i * 2 + 1] = digits[v & 0x0f];
            }
            return new String(hex);
        } catch (NoSuchAlgorithmException e) {
            return null;
        }
    }

    private static void toast(Activity a, String message) {
        if (a.isFinishing() || a.isDestroyed()) return;
        Toast.makeText(a, message, Toast.LENGTH_SHORT).show();
    }
}
