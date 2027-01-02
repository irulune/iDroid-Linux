// SPDX-License-Identifier: GPL-3.0-or-later

package dev.irulune.rootspace;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioManager;
import android.os.Handler;
import android.os.Looper;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * Native Android media volume controller and lightweight guest bridge for Linux sessions.
 *
 * <p>Syncs Android's {@link AudioManager#STREAM_MUSIC} with {@code /run/rootspace/volume}
 * and watches {@code /run/rootspace/volume.set} so the guest CLI ({@code rootspace-volume})
 * can read or adjust the device's real volume without root.
 */
final class LinuxVolume {
    private static final String ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final long POLL_MS = 750L;

    interface Listener {
        void onVolumeChanged(int percent, boolean muted);
    }

    private static Context appCtx;
    private static BroadcastReceiver receiver;
    private static Listener uiListener;
    private static int savedUnmutedStep = -1;
    private static volatile boolean running;

    private LinuxVolume() { }

    private static AudioManager am(Context c) {
        return (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
    }

    static int getPercent(Context c) {
        AudioManager a = am(c);
        if (a == null) return 0;
        int max = Math.max(1, a.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        int cur = Math.max(0, Math.min(max, a.getStreamVolume(AudioManager.STREAM_MUSIC)));
        return Math.round(cur * 100f / max);
    }

    static boolean isMuted(Context c) {
        AudioManager a = am(c);
        if (a == null) return false;
        return a.isStreamMute(AudioManager.STREAM_MUSIC)
                || a.getStreamVolume(AudioManager.STREAM_MUSIC) == 0;
    }

    static void setPercent(Context c, int percent) {
        AudioManager a = am(c);
        if (a == null) return;
        int clamped = Math.max(0, Math.min(100, percent));
        int max = Math.max(1, a.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        int step = Math.round(clamped * max / 100f);
        if (step > 0) savedUnmutedStep = step;
        try {
            a.setStreamVolume(AudioManager.STREAM_MUSIC, step, 0);
        } catch (SecurityException ignored) { }
        publishState(c);
        notifyUi(c);
    }

    static void step(Context c, int deltaPercent) {
        setPercent(c, getPercent(c) + deltaPercent);
    }

    static void toggleMute(Context c) {
        AudioManager a = am(c);
        if (a == null) return;
        int max = Math.max(1, a.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        int cur = a.getStreamVolume(AudioManager.STREAM_MUSIC);
        try {
            if (cur > 0 && !a.isStreamMute(AudioManager.STREAM_MUSIC)) {
                savedUnmutedStep = cur;
                a.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0);
            } else {
                int restore = savedUnmutedStep > 0 ? Math.min(savedUnmutedStep, max)
                        : Math.max(1, max / 2);
                a.setStreamVolume(AudioManager.STREAM_MUSIC, restore, 0);
            }
        } catch (SecurityException ignored) { }
        publishState(c);
        notifyUi(c);
    }

    static void setListener(Listener listener) {
        uiListener = listener;
    }

    static synchronized void start(Context c) {
        if (running) {
            publishState(c);
            return;
        }
        appCtx = c.getApplicationContext();
        running = true;
        receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent intent) {
                if (ACTION_VOLUME_CHANGED.equals(intent.getAction())) {
                    publishState(ctx);
                    notifyUi(ctx);
                }
            }
        };
        try {
            IntentFilter f = new IntentFilter(ACTION_VOLUME_CHANGED);
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                appCtx.registerReceiver(receiver, f, Context.RECEIVER_NOT_EXPORTED);
            } else {
                appCtx.registerReceiver(receiver, f);
            }
        } catch (Throwable ignored) { }
        publishState(appCtx);
        MAIN.postDelayed(POLL, POLL_MS);
    }

    static synchronized void stop() {
        running = false;
        MAIN.removeCallbacks(POLL);
        if (appCtx != null && receiver != null) {
            try {
                appCtx.unregisterReceiver(receiver);
            } catch (Throwable ignored) { }
        }
        receiver = null;
        uiListener = null;
    }

    private static final Runnable POLL = new Runnable() {
        @Override
        public void run() {
            if (!running || appCtx == null) return;
            checkGuestCommand(appCtx);
            MAIN.postDelayed(this, POLL_MS);
        }
    };

    private static void checkGuestCommand(Context c) {
        File runDir = new File(LinuxMachines.activeHome(c), "run");
        File cmdFile = new File(runDir, "volume.set");
        if (!cmdFile.isFile()) return;
        try {
            String raw = new String(Files.readAllBytes(cmdFile.toPath()), StandardCharsets.UTF_8).trim();
            cmdFile.delete();
            if (raw.isEmpty()) return;
            if ("mute".equalsIgnoreCase(raw) || "toggle".equalsIgnoreCase(raw)) {
                toggleMute(c);
            } else if ("up".equalsIgnoreCase(raw)) {
                step(c, 10);
            } else if ("down".equalsIgnoreCase(raw)) {
                step(c, -10);
            } else if (raw.startsWith("+")) {
                step(c, Integer.parseInt(raw.substring(1).trim()));
            } else if (raw.startsWith("-")) {
                step(c, -Integer.parseInt(raw.substring(1).trim()));
            } else {
                setPercent(c, Integer.parseInt(raw));
            }
        } catch (IOException | NumberFormatException ignored) {
            cmdFile.delete();
        }
    }

    static void publishState(Context c) {
        File runDir = new File(LinuxMachines.activeHome(c), "run");
        if (!runDir.isDirectory() && !runDir.mkdirs()) return;
        File out = new File(runDir, "volume");
        File tmp = new File(runDir, "volume.tmp");
        String line = getPercent(c) + " " + (isMuted(c) ? 1 : 0) + "\n";
        try {
            Files.write(tmp.toPath(), line.getBytes(StandardCharsets.UTF_8));
            if (!tmp.renameTo(out)) {
                Files.write(out.toPath(), line.getBytes(StandardCharsets.UTF_8));
                tmp.delete();
            }
        } catch (IOException ignored) { }
    }

    private static void notifyUi(Context c) {
        Listener l = uiListener;
        if (l != null) {
            final int pct = getPercent(c);
            final boolean muted = isMuted(c);
            MAIN.post(() -> {
                Listener cur = uiListener;
                if (cur != null) cur.onVolumeChanged(pct, muted);
            });
        }
    }
}
