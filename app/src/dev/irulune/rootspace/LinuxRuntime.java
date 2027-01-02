// SPDX-License-Identifier: GPL-3.0-or-later

package dev.irulune.rootspace;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Manages the native Arch Linux ARM runtime:
 *   1. liblinuxdisplay.so  (PanelLink <-> /run/rootspace/fb0.raw + input.sock)
 *   2. libproot.so         (rootless arm64 rootfs launcher with seccomp fast-path)
 */
final class LinuxRuntime {
    private static final String TAG = "RootspaceLinux";
    static final String DISPLAY_BIN = "liblinuxdisplay.so";
    static final String PROOT_BIN = "libproot.so";
    static final String PROOT_LOADER = "libprootloader.so";
    static final String BRIDGE_BIN = "liblinuxbridge.so";
    static final String VIRGL_BIN = "libvirglserver.so";

    private static Process displayProc;
    private static Process guestProc;
    private static Process virglProc;
    private static String runningSignature;

    private LinuxRuntime() { }

    static boolean isRunning() {
        return (guestProc != null && guestProc.isAlive())
                || (displayProc != null && displayProc.isAlive());
    }

    private static String bootSignature(Context c, LinuxDesktop.Environment env,
                                        LinuxDesktop.Resolution res) {
        return LinuxMachines.activeId(c) + "|" + env.id + "|" + res.width + "x" + res.height
                + "|" + LinuxDesktop.waylandHost(c) + "|" + LinuxDesktop.directDisplayLink(c)
                + "|" + LinuxDesktop.sysvipc(c) + "|" + LinuxGpuConfig.virglEnabled(c)
                + "|" + LinuxDesktop.useVulkanZink(c) + "|" + LinuxDesktop.fpsCap(c);
    }

    static synchronized Kernel.State boot(Context c) {
        if (!LinuxInstaller.isInstalled(c)) return Kernel.State.NO_FIRMWARE;
        LinuxDesktop.Environment desktopEnv = LinuxDesktop.environment(c);
        LinuxDesktop.Resolution res = LinuxDesktop.resolution(c);
        String sig = bootSignature(c, desktopEnv, res);
        if (isRunning()) {
            if (sig.equals(runningSignature)) return Kernel.State.RUNNING;
            Log.i(TAG, "Machine/config changed (" + runningSignature + " -> " + sig + "); restarting runtime");
            stopAndWait();
        }
        long startedMs = System.currentTimeMillis();  // the zero of the guest's TIMING: lines

        File home = LinuxMachines.activeHome(c);
        File root = new File(home, "root");
        File runDir = new File(home, "run");
        File tmpDir = new File(home, "tmp");
        runDir.mkdirs();
        tmpDir.mkdirs();

        String libDir = c.getApplicationInfo().nativeLibraryDir;
        File displayExe = new File(libDir, DISPLAY_BIN);
        File prootExe = new File(libDir, PROOT_BIN);
        File loaderExe = new File(libDir, PROOT_LOADER);
        if (!displayExe.exists()) {
            Log.e(TAG, "Missing " + displayExe);
            return Kernel.State.FAILED;
        }

        File panelSock = PanelLink.socketPath(c);
        File fbFile = new File(runDir, "fb0.raw");
        File inputSock = new File(runDir, "input.sock");

        List<String> dispCmd = new ArrayList<>();
        dispCmd.add(displayExe.getPath());
        dispCmd.add("--panel-socket");
        dispCmd.add(panelSock.getPath());
        dispCmd.add("--fb");
        dispCmd.add(fbFile.getPath());
        dispCmd.add("--input-socket");
        dispCmd.add(inputSock.getPath());
        dispCmd.add("--width");
        dispCmd.add(String.valueOf(res.width));
        dispCmd.add("--height");
        dispCmd.add(String.valueOf(res.height));
        int refreshHz = 60;
        try {
            android.hardware.display.DisplayManager dm = c.getSystemService(android.hardware.display.DisplayManager.class);
            if (dm != null) {
                android.view.Display d = dm.getDisplay(android.view.Display.DEFAULT_DISPLAY);
                if (d != null) {
                    int r = Math.round(d.getRefreshRate());
                    if (r >= 30 && r <= 240) refreshHz = r;
                }
            }
        } catch (Throwable ignored) { }
        dispCmd.add("--refresh");
        dispCmd.add(String.valueOf(refreshHz));
        if (LinuxDesktop.directDisplayLink(c) && DisplayLink.LOADED
                && android.os.Build.VERSION.SDK_INT >= 29) {
            dispCmd.add("--display-link");
        }
        dispCmd.add("--audio-socket");
        dispCmd.add(AudioLink.socketPath(c).getPath());
        dispCmd.add("--audio-fifo");
        dispCmd.add(new File(runDir, "audio.fifo").getPath());

        // Start display relay first so panel.sock and fb0.raw are ready while rootfs config runs.
        try {
            displayProc = new ProcessBuilder(dispCmd)
                    .directory(home)
                    .redirectErrorStream(true)
                    .redirectOutput(new File(home, "linux-display.log"))
                    .start();
        } catch (IOException e) {
            Log.e(TAG, "Cannot start liblinuxdisplay.so", e);
            return Kernel.State.FAILED;
        }

        // Optional host-side VirGL vtest server for unrooted Mali GLES 3D (off by default).
        if (LinuxGpuConfig.virglEnabled(c)) {
            File virglExe = new File(libDir, VIRGL_BIN);
            if (virglExe.exists()) {
                File virglSock = new File(runDir, "virgl.sock");
                virglSock.delete();
                try {
                    virglProc = new ProcessBuilder(virglExe.getPath(),
                            "--socket-path", virglSock.getPath(), "--use-gles")
                            .directory(home)
                            .redirectErrorStream(true)
                            .redirectOutput(new File(home, "linux-virgl.log"))
                            .start();
                    Log.i(TAG, "Started VirGL server on " + virglSock.getPath());
                } catch (IOException e) {
                    Log.w(TAG, "Cannot start " + VIRGL_BIN + "; guest will fall back to software GL", e);
                }
            } else {
                Log.i(TAG, "VirGL enabled but " + virglExe + " is not bundled; guest will fall back to software GL");
            }
        }

        // Refresh session script with currently selected DE / resolution / GPU setting.
        try {
            LinuxInstaller.configureRootfs(c, root, desktopEnv);
        } catch (IOException e) {
            Log.w(TAG, "Failed to refresh Linux session config", e);
        }

        if (!prootExe.exists()) {
            // Keep display daemon running so the user gets a clear message instead of a crash loop.
            Log.e(TAG, "Missing " + prootExe + " (rebuild APK with scripts/build-linux.sh)");
            return Kernel.State.RUNNING;
        }

        File shmDir = new File(tmpDir, "shm");
        shmDir.mkdirs();

        boolean sysvipc = LinuxDesktop.sysvipc(c);
        List<String> cmd = new ArrayList<>();
        cmd.add(prootExe.getPath());
        cmd.add("--kill-on-exit");
        cmd.add("--link2symlink");
        if (sysvipc) cmd.add("--sysvipc");
        cmd.add("-0");
        cmd.add("-r");
        cmd.add(root.getPath());
        cmd.add("-b");
        cmd.add("/dev");
        cmd.add("-b");
        cmd.add("/proc");
        cmd.add("-b");
        cmd.add("/sys");
        cmd.add("-b");
        cmd.add(shmDir.getPath() + ":/dev/shm");
        cmd.add("-b");
        cmd.add(runDir.getPath() + ":/run/rootspace");
        cmd.add("-b");
        cmd.add(tmpDir.getPath() + ":/tmp");
        AndroidStorageMount.appendBindMounts(c, root, cmd);
        cmd.add("-w");
        cmd.add("/root");
        cmd.add("/usr/local/bin/rootspace-linux-session");

        ProcessBuilder pb = new ProcessBuilder(cmd)
                .directory(home)
                .redirectErrorStream(true)
                .redirectOutput(new File(home, "linux-guest.log"));
        Map<String, String> env = pb.environment();
        env.put("PROOT_TMP_DIR", tmpDir.getPath());
        if (loaderExe.exists()) env.put("PROOT_LOADER", loaderExe.getPath());
        // termux/proot disables seccomp whenever PROOT_NO_SECCOMP is present (even "0"),
        // so keep it unset to enable native seccomp mode 2 syscall acceleration.
        env.remove("PROOT_NO_SECCOMP");
        env.put("TERM", "xterm-256color");
        env.put("ROOTSPACE_T0", Long.toString(startedMs));
        env.put("ROOTSPACE_NATIVE_BOOT", "1");
        env.put("ROOTSPACE_DISPLAY_HZ", Integer.toString(refreshHz));
        // Android's TMPDIR is the app's cache directory, which the rootfs does not have.
        env.put("TMPDIR", "/tmp");

        File power = new File(runDir, "power");
        power.delete();

        try {
            guestProc = pb.start();
            runningSignature = sig;
            watchPower(c.getApplicationContext(), guestProc, pb, power);
            Log.i(TAG, "Started Arch Linux ARM (" + desktopEnv.label
                    + ", sysvipc=" + sysvipc + ")");
            return Kernel.State.RUNNING;
        } catch (IOException e) {
            Log.e(TAG, "Cannot start libproot.so", e);
            stop();
            return Kernel.State.FAILED;
        }
    }

    /** Waits for the desktop to ask for a shut down or a restart. */
    private static void watchPower(Context app, Process guest, ProcessBuilder pb, File power) {
        new Thread(() -> {
            while (guest.isAlive() && !power.exists()) android.os.SystemClock.sleep(500);
            if (!power.exists()) return;
            try {
                // Time for the session to end by itself.
                guest.waitFor(3, java.util.concurrent.TimeUnit.SECONDS);
                String what = new String(java.nio.file.Files.readAllBytes(power.toPath()),
                        java.nio.charset.StandardCharsets.UTF_8).trim();
                if (what.equals("reboot")) {
                    reboot(app, guest, pb, power);
                } else if (current(guest)) {
                    Kernel.shutdown(app);
                    new android.os.Handler(android.os.Looper.getMainLooper())
                            .post(MainActivity::closeTask);
                }
            } catch (IOException | InterruptedException e) {
                Log.e(TAG, "Power request failed", e);
            }
        }, "linux-power").start();
    }

    private static synchronized boolean current(Process guest) {
        return guestProc == guest;
    }

    /** Starts the rootfs again; the display relay, and so the panel, stay up. */
    private static synchronized void reboot(Context app, Process guest, ProcessBuilder pb,
                                            File power) throws IOException {
        if (guestProc != guest) return;  // stopped meanwhile
        guest.destroy();
        power.delete();
        pb.environment().put("ROOTSPACE_T0", Long.toString(System.currentTimeMillis()));
        guestProc = pb.start();
        watchPower(app, guestProc, pb, power);
    }

    private static volatile boolean suspended;

    static boolean isSuspended() {
        return suspended;
    }

    static boolean isHibernated(Context c) {
        return c != null && new File(LinuxMachines.activeHome(c), "run/hibernate.flag").isFile();
    }

    /** Freezes (or thaws) every guest process in RAM (Suspend): the nearest thing to S3 without root. */
    static synchronized void sleep(boolean on) {
        suspended = on;
        java.util.List<Integer> guest = new ArrayList<>();
        java.util.Set<Integer> tree = new java.util.HashSet<>();
        tree.add(android.os.Process.myPid());
        boolean grew = true;
        File[] procs = new File("/proc").listFiles();
        if (procs == null) return;
        while (grew) {
            grew = false;
            for (File p : procs) {
                try {
                    int pid = Integer.parseInt(p.getName());
                    if (tree.contains(pid)) continue;
                    String stat = new String(java.nio.file.Files.readAllBytes(new File(p, "stat").toPath()));
                    int parent = Integer.parseInt(stat.substring(stat.lastIndexOf(')') + 2).split(" ")[1]);
                    if (!tree.contains(parent)) continue;
                    String cmd = new String(java.nio.file.Files.readAllBytes(new File(p, "cmdline").toPath()));
                    if (cmd.contains(DISPLAY_BIN)) continue;
                    tree.add(pid);
                    guest.add(pid);  // parents first: PRoot, the tracer, stops before its tracees
                    grew = true;
                } catch (IOException | NumberFormatException ignored) { }
            }
        }
        int signal = on ? android.system.OsConstants.SIGSTOP : android.system.OsConstants.SIGCONT;
        for (int pass = 0; pass < (on ? 1 : 2); pass++) {
            if (pass == 1) android.os.SystemClock.sleep(200);  // PRoot may pass the old stop on
            for (int pid : guest) {
                try {
                    android.system.Os.kill(pid, signal);
                } catch (android.system.ErrnoException ignored) { }
            }
        }
    }

    /**
     * Hibernates the Linux desktop: snapshots running user apps to {@code /run/rootspace/hibernate.apps},
     * marks {@code hibernate.flag}, and cleanly shuts down guest processes (0 MB RAM / 0% CPU).
     * Note: kernel-level CRIU full-memory page dumps are blocked on unrooted Android + PRoot.
     */
    static synchronized int hibernate(Context c) {
        if (c == null) return 0;
        File runDir = new File(LinuxMachines.activeHome(c), "run");
        runDir.mkdirs();
        java.util.LinkedHashSet<String> apps = collectUserApps();
        try {
            StringBuilder sb = new StringBuilder();
            for (String app : apps) sb.append(app).append('\n');
            java.nio.file.Files.write(new File(runDir, "hibernate.apps").toPath(),
                    sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            java.nio.file.Files.write(new File(runDir, "hibernate.flag").toPath(),
                    String.valueOf(System.currentTimeMillis()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.w(TAG, "Failed writing hibernate state", e);
        }
        suspended = false;
        stop();
        Log.i(TAG, "Hibernated Linux session (" + apps.size() + " apps saved)");
        return apps.size();
    }

    private static java.util.LinkedHashSet<String> collectUserApps() {
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
        java.util.Set<String> known = new java.util.HashSet<>(java.util.Arrays.asList(
                "firefox", "firefox-esr", "chromium", "google-chrome", "brave",
                "xfce4-terminal", "xterm", "konsole", "foot", "alacritty", "kitty",
                "thunar", "dolphin", "nautilus", "mousepad", "geany", "code", "vlc", "mpv", "gimp"));
        java.util.Set<Integer> tree = new java.util.HashSet<>();
        tree.add(android.os.Process.myPid());
        File[] procs = new File("/proc").listFiles();
        if (procs == null) return out;
        boolean grew = true;
        while (grew) {
            grew = false;
            for (File p : procs) {
                try {
                    int pid = Integer.parseInt(p.getName());
                    if (tree.contains(pid)) continue;
                    String stat = new String(java.nio.file.Files.readAllBytes(new File(p, "stat").toPath()));
                    int parent = Integer.parseInt(stat.substring(stat.lastIndexOf(')') + 2).split(" ")[1]);
                    if (!tree.contains(parent)) continue;
                    String cmd = new String(java.nio.file.Files.readAllBytes(new File(p, "cmdline").toPath()));
                    if (cmd.contains(DISPLAY_BIN)) continue;
                    tree.add(pid);
                    grew = true;
                    String[] parts = cmd.split("\0");
                    if (parts.length > 0 && !parts[0].isEmpty()) {
                        String base = new File(parts[0]).getName();
                        if (known.contains(base)) out.add(base);
                    }
                } catch (IOException | NumberFormatException ignored) { }
            }
        }
        return out;
    }

    private static synchronized void stopAndWait() {
        Process g = guestProc;
        Process d = displayProc;
        Process v = virglProc;
        stop();
        awaitExit(g, 1500);
        awaitExit(d, 500);
        awaitExit(v, 500);
    }

    private static void awaitExit(Process p, long timeoutMs) {
        if (p == null) return;
        try {
            if (!p.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                p.destroyForcibly();
                p.waitFor(300, java.util.concurrent.TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    static synchronized void stop() {
        suspended = false;
        runningSignature = null;
        if (guestProc != null) {
            guestProc.destroy();
            guestProc = null;
        }
        if (displayProc != null) {
            displayProc.destroy();
            displayProc = null;
        }
        if (virglProc != null) {
            virglProc.destroy();
            virglProc = null;
        }
    }

    /** Sends a single HID key tap into the guest session (used by LinuxControls toolbar). */
    static void sendKeyTap(PanelLink link, int hidUsage) {
        if (link == null) return;
        link.keyPair(PanelLink.PAGE_KEYBOARD, hidUsage, true, hidUsage, false);
    }

    /** True when an executable name belongs to the native Linux runtime (for Kernel.killAll). */
    static boolean isLinuxExecutable(String exe) {
        return exe.endsWith("/" + DISPLAY_BIN)
                || exe.endsWith("/" + PROOT_BIN)
                || exe.endsWith("/" + PROOT_LOADER)
                || exe.endsWith("/" + BRIDGE_BIN)
                || exe.endsWith("/" + VIRGL_BIN);
    }
}
