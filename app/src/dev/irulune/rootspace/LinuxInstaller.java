// SPDX-License-Identifier: GPL-3.0-or-later

package dev.irulune.rootspace;

import android.content.Context;
import android.net.Uri;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.GZIPInputStream;

/**
 * Downloads and unpacks an official Arch Linux ARM (aarch64) rootfs tarball into
 * files/linux/arch/root without root or external tar binaries, then writes DNS,
 * host configuration, and the session bootstrap script that installs Xfce 4,
 * KDE Plasma, Sway, or Hyprland via pacman on first boot.
 */
final class LinuxInstaller {
    private static final String TAG = "RootspaceLinux";
    // Official Arch Linux ARM HTTPS mirrors with valid TLS certificates.
    // (os.archlinuxarm.org presents a cert only for archlinuxarm.org / www.archlinuxarm.org.)
    private static final String[] ARCH_URLS = {
            "https://mi.us.mirror.archlinuxarm.org/os/ArchLinuxARM-aarch64-latest.tar.gz",
            "https://ca.us.mirror.archlinuxarm.org/os/ArchLinuxARM-aarch64-latest.tar.gz",
            "https://de3.mirror.archlinuxarm.org/os/ArchLinuxARM-aarch64-latest.tar.gz",
    };
    private static final String ARCHIVE_NAME = "ArchLinuxARM-aarch64-latest.tar.gz";
    static final String MARKER = ".installed";

    enum Phase { IDLE, DOWNLOADING, EXTRACTING, CONFIGURING, DONE, FAILED }

    static final class Status {
        volatile Phase phase = Phase.IDLE;
        volatile long done;
        volatile long total;
        volatile String detail = "";
        volatile String error = "";
    }

    static final Status status = new Status();
    private static volatile boolean running;
    private static volatile boolean stopRequested;

    private LinuxInstaller() { }

    private static volatile String installingMachineId;

    static boolean isRunning() {
        return running;
    }

    static boolean isInstalling(String machineId) {
        return running && machineId != null && machineId.equals(installingMachineId);
    }

    static void stop() {
        stopRequested = true;
    }

    /** Shared tarball download folder so machines reuse the same download cache path. */
    static File archiveFile(Context c) {
        File dir = new File(Device.LINUX_ARCH.home(c), "downloads");
        dir.mkdirs();
        return new File(dir, ARCHIVE_NAME);
    }

    static File rootDir(Context c) {
        return new File(LinuxMachines.activeHome(c), "root");
    }

    static boolean isInstalled(Context c) {
        return isInstalled(LinuxMachines.activeHome(c));
    }

    static boolean isInstalled(Context c, LinuxMachines.Machine m) {
        return isInstalled(LinuxMachines.home(c, m));
    }

    static boolean isInstalled(File home) {
        return home != null && new File(home, MARKER).exists()
                && new File(home, "root/usr/bin/pacman").exists();
    }

    static void startDownloadAndInstall(Context c) {
        startInternal(c.getApplicationContext(), null);
    }

    static void startLocalInstall(Context c, Uri localTarball) {
        startInternal(c.getApplicationContext(), localTarball);
    }

    private static synchronized void startInternal(Context app, Uri localUri) {
        if (running) return;
        final String targetId = LinuxMachines.activeId(app);
        final File targetHome = LinuxMachines.home(app, targetId);
        final LinuxDesktop.Environment targetEnv = LinuxDesktop.environment(app);
        running = true;
        installingMachineId = targetId;
        stopRequested = false;
        status.phase = localUri == null ? Phase.DOWNLOADING : Phase.EXTRACTING;
        status.done = 0;
        status.total = 0;
        status.detail = "";
        status.error = "";

        new Thread(() -> {
            try {
                targetHome.mkdirs();
                File archive = archiveFile(app);
                if (localUri == null) {
                    download(archive);
                }
                if (stopRequested) {
                    status.phase = Phase.IDLE;
                    return;
                }
                File root = new File(targetHome, "root");
                status.phase = Phase.EXTRACTING;
                status.done = 0;
                status.detail = "Preparing root filesystem";
                if (root.exists()) deleteRecursive(root);
                root.mkdirs();

                if (localUri != null) {
                    try (InputStream raw = app.getContentResolver().openInputStream(localUri)) {
                        if (raw == null) throw new IOException("Cannot open selected archive");
                        status.total = 0;
                        extractTarGz(raw, root);
                    }
                } else {
                    status.total = archive.length();
                    try (InputStream raw = new CountingInputStream(new FileInputStream(archive))) {
                        extractTarGz(raw, root);
                    }
                }

                if (stopRequested) {
                    status.phase = Phase.IDLE;
                    return;
                }

                if (!new File(root, "usr/bin/pacman").exists()) {
                    throw new IOException("Unpacking finished, but the Arch files are missing");
                }

                status.phase = Phase.CONFIGURING;
                status.detail = "Configuring Arch Linux ARM";
                configureRootfs(app, root, targetEnv);

                Files.write(new File(targetHome, MARKER).toPath(),
                        "ok\n".getBytes(StandardCharsets.UTF_8));
                // Clean up tarball after successful extraction to reclaim storage.
                if (localUri == null && archive.exists()) archive.delete();

                status.phase = Phase.DONE;
                status.detail = "Ready to start";
            } catch (Exception e) {
                Log.e(TAG, "Linux install failed", e);
                status.error = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                status.phase = Phase.FAILED;
            } finally {
                running = false;
                installingMachineId = null;
            }
        }, "linux-installer").start();
    }

    private static HttpURLConnection openWithRedirects(String urlStr, long existing) throws IOException {
        String current = urlStr;
        for (int hop = 0; hop < 6; hop++) {
            HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(20000);
            conn.setReadTimeout(30000);
            conn.setRequestProperty("User-Agent", "Rootspace/1.0");
            if (existing > 0) {
                conn.setRequestProperty("Range", "bytes=" + existing + "-");
            }
            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_MOVED_PERM
                    || code == HttpURLConnection.HTTP_MOVED_TEMP
                    || code == HttpURLConnection.HTTP_SEE_OTHER
                    || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.isEmpty()) {
                    throw new IOException("Redirect without Location header");
                }
                current = new URL(new URL(current), loc).toString();
                continue;
            }
            return conn;
        }
        throw new IOException("Too many redirects downloading Arch Linux ARM");
    }

    private static void download(File dest) throws IOException {
        File part = new File(dest.getPath() + ".part");
        IOException lastError = null;
        for (String mirror : ARCH_URLS) {
            if (stopRequested) return;
            HttpURLConnection conn = null;
            try {
                String host = new URL(mirror).getHost();
                status.detail = "Connecting to " + host;
                long existing = part.exists() ? part.length() : 0L;
                conn = openWithRedirects(mirror, existing);
                int code = conn.getResponseCode();
                if (code == 416 && existing > 0) {
                    // Range past end (stale partial file from an older rolling image): restart cleanly.
                    conn.disconnect();
                    part.delete();
                    existing = 0L;
                    conn = openWithRedirects(mirror, 0L);
                    code = conn.getResponseCode();
                }
                boolean append = (code == HttpURLConnection.HTTP_PARTIAL && existing > 0);
                if (!append && code != HttpURLConnection.HTTP_OK) {
                    throw new IOException("HTTP " + code + " from " + host);
                }
                long contentLen = conn.getContentLengthLong();
                long total = append ? existing + Math.max(0L, contentLen) : Math.max(0L, contentLen);
                status.total = total;
                status.done = append ? existing : 0L;

                byte[] buf = new byte[65536];
                try (InputStream in = new BufferedInputStream(conn.getInputStream());
                     OutputStream out = new FileOutputStream(part, append)) {
                    int n;
                    while ((n = in.read(buf)) >= 0) {
                        if (stopRequested) return;
                        out.write(buf, 0, n);
                        status.done += n;
                        if (total > 0) {
                            status.detail = (status.done * 100 / total) + "% downloaded (" + host + ")";
                        }
                    }
                }
                if (dest.exists()) dest.delete();
                if (!part.renameTo(dest)) {
                    throw new IOException("Cannot move downloaded archive into place");
                }
                return;
            } catch (IOException e) {
                Log.w(TAG, "Mirror failed: " + mirror, e);
                lastError = e;
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        throw lastError != null ? lastError : new IOException("All Arch Linux ARM mirrors failed");
    }

    private static final class CountingInputStream extends InputStream {
        private final InputStream in;

        CountingInputStream(InputStream in) {
            this.in = in;
        }

        @Override
        public int read() throws IOException {
            int b = in.read();
            if (b >= 0) status.done++;
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = in.read(b, off, len);
            if (n > 0) status.done += n;
            return n;
        }

        @Override
        public void close() throws IOException {
            in.close();
        }
    }

    /**
     * Minimal POSIX ustar + GNU longname ('L'/'K') + PAX ('x') tar.gz extractor.
     * Skips block/character device nodes (unprivileged Android forbids mknod).
     */
    private static void extractTarGz(InputStream raw, File destRoot) throws IOException {
        // Not the canonical path: /data/user/0 is a link to /data/data, so no entry would match it.
        Path rootPath = destRoot.toPath().normalize();
        byte[] header = new byte[512];
        byte[] buf = new byte[65536];
        String pendingLongName = null;
        String pendingLongLink = null;
        long files = 0;

        try (GZIPInputStream gz = new GZIPInputStream(new BufferedInputStream(raw, 65536))) {
            while (!stopRequested) {
                if (!readFullyOrEof(gz, header)) break;
                if (isAllZero(header)) break;

                String name = parseString(header, 0, 100);
                String prefix = parseString(header, 345, 155);
                if (!prefix.isEmpty()) name = prefix + "/" + name;
                if (pendingLongName != null) {
                    name = pendingLongName;
                    pendingLongName = null;
                }

                long mode = parseOctal(header, 100, 8);
                long size = parseOctal(header, 124, 12);
                byte type = header[156];
                String linkName = parseString(header, 157, 100);
                if (pendingLongLink != null) {
                    linkName = pendingLongLink;
                    pendingLongLink = null;
                }

                // GNU long name / link extensions
                if (type == 'L' || type == 'K') {
                    byte[] data = readExactBytes(gz, size);
                    skipPadding(gz, size);
                    String str = stripNull(new String(data, StandardCharsets.UTF_8));
                    if (type == 'L') pendingLongName = str;
                    else pendingLongLink = str;
                    continue;
                }
                // PAX extended header: extract path / linkpath if present
                if (type == 'x' || type == 'g') {
                    byte[] data = readExactBytes(gz, size);
                    skipPadding(gz, size);
                    if (type == 'x') {
                        String pax = new String(data, StandardCharsets.UTF_8);
                        String paxPath = findPaxValue(pax, "path");
                        String paxLink = findPaxValue(pax, "linkpath");
                        if (paxPath != null) pendingLongName = paxPath;
                        if (paxLink != null) pendingLongLink = paxLink;
                    }
                    continue;
                }

                String rel = sanitizeRelPath(name);
                if (rel.isEmpty() || type == '3' || type == '4' || type == '6') {
                    skipFully(gz, size);
                    skipPadding(gz, size);
                    continue;
                }

                File outFile = new File(destRoot, rel);
                // Prevent zip-slip outside rootfs directory.
                if (!outFile.toPath().normalize().startsWith(rootPath)) {
                    skipFully(gz, size);
                    skipPadding(gz, size);
                    continue;
                }

                if (type == '5') {
                    outFile.mkdirs();
                    tryChmod(outFile.getPath(), (int) (mode & 0777) | 0700);
                    skipFully(gz, size);
                    skipPadding(gz, size);
                } else if (type == '2') {
                    File parent = outFile.getParentFile();
                    if (parent != null) parent.mkdirs();
                    if (outFile.exists() || isSymlink(outFile)) outFile.delete();
                    try {
                        Os.symlink(linkName, outFile.getPath());
                    } catch (ErrnoException e) {
                        Log.w(TAG, "symlink skipped: " + rel + " -> " + linkName);
                    }
                    skipFully(gz, size);
                    skipPadding(gz, size);
                } else if (type == '1') {
                    File parent = outFile.getParentFile();
                    if (parent != null) parent.mkdirs();
                    File target = new File(destRoot, sanitizeRelPath(linkName));
                    if (outFile.exists() || isSymlink(outFile)) outFile.delete();
                    try {
                        Os.link(target.getPath(), outFile.getPath());
                    } catch (ErrnoException e) {
                        if (target.isFile()) copyFile(target, outFile);
                    }
                    skipFully(gz, size);
                    skipPadding(gz, size);
                } else if (type == '0' || type == 0) {
                    File parent = outFile.getParentFile();
                    if (parent != null) parent.mkdirs();
                    if (outFile.exists() || isSymlink(outFile)) outFile.delete();
                    try (FileOutputStream fos = new FileOutputStream(outFile)) {
                        long remaining = size;
                        while (remaining > 0) {
                            int chunk = (int) Math.min(buf.length, remaining);
                            int n = gz.read(buf, 0, chunk);
                            if (n < 0) throw new EOFException("Truncated tar entry: " + rel);
                            fos.write(buf, 0, n);
                            remaining -= n;
                        }
                    }
                    skipPadding(gz, size);
                    int perm = (int) (mode & 0777);
                    // Ensure owner read/write so unprivileged app can update/remove files later.
                    if (perm != 0) tryChmod(outFile.getPath(), perm | 0600);
                } else {
                    skipFully(gz, size);
                    skipPadding(gz, size);
                }

                if (++files % 250 == 0) {
                    status.detail = "Extracted " + files + " files";
                }
            }
        }
    }

    /** Writes DNS, host files, guest bridge binary, and session launcher script. */
    static void configureRootfs(Context c, File root, LinuxDesktop.Environment env) throws IOException {
        File etc = new File(root, "etc");
        etc.mkdirs();
        new File(root, "run/rootspace").mkdirs();
        new File(root, "tmp").mkdirs();
        new File(root, "mnt/android").mkdirs();

        // Replace symlinked /etc/resolv.conf (systemd-resolved stub) with static DNS.
        File resolv = new File(etc, "resolv.conf");
        if (isSymlink(resolv)) resolv.delete();
        writeIfChanged(resolv, "nameserver 1.1.1.1\nnameserver 8.8.8.8\n");

        writeIfChanged(new File(etc, "hosts"),
                "127.0.0.1 localhost rootspace-linux\n::1 localhost ip6-localhost\n");
        writeIfChanged(new File(etc, "hostname"), "rootspace-linux\n");
        writeIfChanged(new File(etc, "locale.conf"), "LANG=C.UTF-8\n");

        // Copy bundled guest-side glibc display/console bridge only when missing or updated.
        File localBin = new File(root, "usr/local/bin");
        localBin.mkdirs();
        File bundledBridge = new File(c.getApplicationInfo().nativeLibraryDir, "liblinuxbridge.so");
        File guestBridge = new File(localBin, "rootspace-linux-bridge");
        if (bundledBridge.exists()) {
            long srcLen = bundledBridge.length();
            long srcMtime = bundledBridge.lastModified();
            if (!guestBridge.exists() || guestBridge.length() != srcLen
                    || guestBridge.lastModified() != srcMtime) {
                copyFile(bundledBridge, guestBridge);
                tryChmod(guestBridge.getPath(), 0755);
                guestBridge.setLastModified(srcMtime);
            }
        }

        File bundledWlhost = new File(c.getApplicationInfo().nativeLibraryDir, "liblinuxwlhost.so");
        File guestWlhost = new File(localBin, "rootspace-wlhost");
        if (!bundledWlhost.exists()) {
            guestWlhost.delete();
        } else if (!guestWlhost.exists() || guestWlhost.length() != bundledWlhost.length()
                || guestWlhost.lastModified() != bundledWlhost.lastModified()) {
            copyFile(bundledWlhost, guestWlhost);
            tryChmod(guestWlhost.getPath(), 0755);
            guestWlhost.setLastModified(bundledWlhost.lastModified());
        }

        // Patch pacman.conf for rootless proot + fast parallel downloads:
        // - DisableSandbox (uncommenting stock #DisableSandbox)
        // - Comment out DownloadUser = alpm
        // - ParallelDownloads = 8
        // - DisableDownloadTimeout (avoids aborting large packages on mobile networks)
        File pacmanConf = new File(etc, "pacman.conf");
        if (pacmanConf.exists()) {
            String conf = new String(Files.readAllBytes(pacmanConf.toPath()), StandardCharsets.UTF_8);
            String[] lines = conf.split("\n", -1);
            StringBuilder out = new StringBuilder(conf.length() + 256);
            for (int i = 0; i < lines.length; i++) {
                String line = lines[i];
                String trimmed = line.trim();
                if (trimmed.matches("^#?\\s*DisableSandbox(Filesystem|Syscalls)?\\b.*")
                        || trimmed.matches("^#?\\s*ParallelDownloads\\b.*")
                        || trimmed.matches("^#?\\s*DisableDownloadTimeout\\b.*")
                        || trimmed.startsWith("NoExtract = usr/share/man/")) {
                    continue;
                }
                if (trimmed.matches("^#?\\s*DownloadUser\\b.*")) {
                    out.append("# ").append(trimmed.replaceFirst("^#\\s*", "")).append('\n');
                    continue;
                }
                out.append(line);
                if (i + 1 < lines.length) out.append('\n');
                if (trimmed.equals("[options]")) {
                    out.append("DisableSandbox\n");
                    out.append("ParallelDownloads = 8\n");
                    out.append("DisableDownloadTimeout\n");
                    // Fewer files to write through PRoot. English messages stay.
                    out.append("NoExtract = usr/share/man/* usr/share/doc/* usr/share/info/* "
                            + "usr/share/gtk-doc/* usr/share/help/* usr/share/locale/* "
                            + "!usr/share/locale/en* !usr/share/locale/locale.alias\n");
                }
            }
            String patched = out.toString();
            if (!patched.equals(conf)) {
                Files.write(pacmanConf.toPath(), patched.getBytes(StandardCharsets.UTF_8));
            }
        }

        // Probe official Arch Linux ARM mirrors only when the DE is not yet installed
        // or the mirrorlist is missing/empty/stale (>24h), avoiding a 3-6s stall on every boot.
        File mirrorlist = new File(etc, "pacman.d/mirrorlist");
        File deMarker = new File(root, "var/lib/rootspace/.de_" + env.id + "_ready");
        if (shouldRankMirrors(mirrorlist, deMarker)) {
            writeRankedMirrorlist(mirrorlist);
        }

        // GTK's image loaders (glycin) start through bwrap, which fails under PRoot and crashes
        // the desktop. /usr/local/bin comes first in PATH and survives package updates.
        File bwrap = new File(localBin, "bwrap");
        writeIfChanged(bwrap,
                "#!/bin/sh\n"
                + "# Stand-in for bubblewrap: PRoot cannot create namespaces, so run the command unsandboxed.\n"
                + "while [ $# -gt 0 ]; do\n"
                + "  case \"$1\" in\n"
                + "    --ro-bind|--ro-bind-try|--bind|--bind-try|--dev-bind|--dev-bind-try|--symlink|--setenv) shift 3 ;;\n"
                + "    --chdir|--dev|--proc|--tmpfs|--dir|--seccomp|--unsetenv) shift 2 ;;\n"
                + "    --) shift; break ;;\n"
                + "    --*) shift ;;\n"
                + "    *) break ;;\n"
                + "  esac\n"
                + "done\n"
                + "exec \"$@\"\n");
        tryChmod(bwrap.getPath(), 0755);

        LinuxServices.writeHostFiles(root);
        LinuxClipboard.writeHostFiles(root);
        LinuxDesktop.Resolution res = LinuxDesktop.resolution(c);
        int dpi = LinuxScale.dpi(c, res);
        LinuxScale.writeHostConfigs(root, dpi);
        writeDesktopSeeds(root, env, res);
        AndroidStorageMount.writeGuestBookmarks(root);

        writeSessionScript(new File(localBin, "rootspace-linux-session"), env,
                res, LinuxDesktop.useVulkanZink(c), LinuxDesktop.fpsCap(c), dpi,
                true, LinuxDesktop.waylandHost(c), LinuxGpuConfig.virglEnabled(c));
    }

    private static void writeDesktopSeeds(File root, LinuxDesktop.Environment env,
                                          LinuxDesktop.Resolution res) throws IOException {
        File localBin = new File(root, "usr/local/bin");
        localBin.mkdirs();
        File desktopScript = new File(localBin, "rootspace-desktop");
        if (writeIfChanged(desktopScript, env.sessionCommand + "\n")) {
            tryChmod(desktopScript.getPath(), 0755);
        }

        if (env == LinuxDesktop.Environment.XFCE) {
            File xfDir = new File(root, "root/.config/xfce4/xfconf/xfce-perchannel-xml");
            File xfwm = new File(xfDir, "xfwm4.xml");
            if (!xfwm.exists()) {
                xfDir.mkdirs();
                writeIfChanged(xfwm,
                        "<channel name=\"xfwm4\" version=\"1.0\"><property name=\"general\" type=\"empty\">"
                        + "<property name=\"use_compositing\" type=\"bool\" value=\"false\"/></property></channel>\n");
            }
            File autostart = new File(root, "root/.config/autostart");
            autostart.mkdirs();
            for (String app : new String[] {
                    "xfce4-screensaver", "xfce4-power-manager", "polkit-gnome-authentication-agent-1",
                    "xfce4-clipman", "blueman", "nm-applet", "light-locker", "xiccd", "at-spi-dbus-bus" }) {
                File stub = new File(autostart, app + ".desktop");
                if (!stub.exists()) {
                    writeIfChanged(stub, "[Desktop Entry]\nHidden=true\n");
                }
            }
        } else if (env == LinuxDesktop.Environment.SWAY) {
            File swayDir = new File(root, "root/.config/sway");
            File swayConf = new File(swayDir, "config");
            if (!swayConf.exists()) {
                swayDir.mkdirs();
                writeIfChanged(swayConf,
                        "set $mod Mod4\n"
                        + "set $term foot\n"
                        + "set $menu wofi --show drun\n"
                        + "output * resolution " + res.width + "x" + res.height + "\n"
                        + "output * bg #1e2430 solid_color\n"
                        + "default_border pixel 2\n"
                        + "gaps inner 4\n"
                        + "floating_modifier $mod normal\n"
                        + "bindsym $mod+Return exec $term\n"
                        + "bindsym $mod+q exec $term\n"
                        + "bindsym $mod+d exec $menu\n"
                        + "bindsym $mod+r exec $menu\n"
                        + "bindsym $mod+Shift+q kill\n"
                        + "bindsym $mod+c kill\n"
                        + "bindsym $mod+Shift+c reload\n"
                        + "bindsym $mod+Shift+e exit\n"
                        + "bindsym $mod+f fullscreen\n"
                        + "bindsym $mod+Shift+space floating toggle\n"
                        + "bindsym $mod+Left focus left\n"
                        + "bindsym $mod+Down focus down\n"
                        + "bindsym $mod+Up focus up\n"
                        + "bindsym $mod+Right focus right\n"
                        + "bindsym $mod+Shift+Left move left\n"
                        + "bindsym $mod+Shift+Down move down\n"
                        + "bindsym $mod+Shift+Up move up\n"
                        + "bindsym $mod+Shift+Right move right\n"
                        + "bindsym $mod+1 workspace number 1\n"
                        + "bindsym $mod+2 workspace number 2\n"
                        + "bindsym $mod+3 workspace number 3\n"
                        + "bindsym $mod+4 workspace number 4\n"
                        + "bindsym $mod+5 workspace number 5\n"
                        + "bindsym $mod+Shift+1 move container to workspace number 1\n"
                        + "bindsym $mod+Shift+2 move container to workspace number 2\n"
                        + "bindsym $mod+Shift+3 move container to workspace number 3\n"
                        + "bindsym $mod+Shift+4 move container to workspace number 4\n"
                        + "bindsym $mod+Shift+5 move container to workspace number 5\n"
                        + "bar {\n"
                        + "  position top\n"
                        + "  status_command while date +'%Y-%m-%d %H:%M:%S'; do sleep 1; done\n"
                        + "  colors {\n"
                        + "    statusline #e6edf3\n"
                        + "    background #161b22\n"
                        + "    inactive_workspace #161b22 #161b22 #8b949e\n"
                        + "    focused_workspace #388bfd #1f6feb #ffffff\n"
                        + "  }\n"
                        + "}\n");
            }
        } else if (env == LinuxDesktop.Environment.HYPRLAND) {
            File hyprDir = new File(root, "root/.config/hypr");
            File hyprConf = new File(hyprDir, "hyprland.conf");
            if (!hyprConf.exists()) {
                hyprDir.mkdirs();
                writeIfChanged(hyprConf,
                        "monitor=,preferred,auto,1\n"
                        + "general {\n  gaps_in = 4\n  gaps_out = 8\n  border_size = 2\n}\n"
                        + "decoration {\n  rounding = 6\n  blur { enabled = false }\n  shadow { enabled = false }\n}\n"
                        + "animations { enabled = false }\n"
                        + "misc { disable_hyprland_logo = true }\n"
                        + "$mod = SUPER\n"
                        + "bind = $mod, Return, exec, foot\n"
                        + "bind = $mod, Q, exec, foot\n"
                        + "bind = $mod, R, exec, wofi --show drun\n"
                        + "bind = $mod, C, killactive\n"
                        + "bind = $mod, M, exit\n"
                        + "bind = $mod, V, togglefloating\n"
                        + "bind = $mod, F, fullscreen\n");
            }
        }
    }

    private static boolean shouldRankMirrors(File mirrorlist, File deMarker) {
        // Always rank until the DE is installed: the stock rootfs mirrorlist can look "fresh".
        if (!deMarker.exists() || !mirrorlist.exists() || mirrorlist.length() == 0) return true;
        return false;
    }

    static boolean writeIfChanged(File file, String content) throws IOException {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        if (file.exists() && file.length() == bytes.length) {
            byte[] existing = Files.readAllBytes(file.toPath());
            if (java.util.Arrays.equals(existing, bytes)) return false;
        }
        Files.write(file.toPath(), bytes);
        return true;
    }

    // Direct Arch Linux ARM mirrors only (GeoIP redirector mirror.archlinuxarm.org is excluded
    // from probing so a fast 302 can never outrank direct mirrors and stall pacman).
    private static final String[] PROBE_MIRRORS = {
            "https://ca.us.mirror.archlinuxarm.org",
            "https://de3.mirror.archlinuxarm.org",
            "https://mi.us.mirror.archlinuxarm.org",
            "http://va.us.mirror.archlinuxarm.org",
            "http://fl.us.mirror.archlinuxarm.org",
            "http://dk.mirror.archlinuxarm.org",
            "http://fr.mirror.archlinuxarm.org",
            "http://hu.mirror.archlinuxarm.org",
            "http://de4.mirror.archlinuxarm.org",
            "http://de.mirror.archlinuxarm.org",
            "http://gr.mirror.archlinuxarm.org",
            "http://tw2.mirror.archlinuxarm.org",
            "http://tw.mirror.archlinuxarm.org",
    };

    private static void writeRankedMirrorlist(File mirrorlist) throws IOException {
        mirrorlist.getParentFile().mkdirs();
        final java.util.List<String> ranked = new java.util.ArrayList<>();
        try {
            java.util.List<java.util.concurrent.Future<Object[]>> futures = new java.util.ArrayList<>();
            java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(8);
            try {
                for (final String base : PROBE_MIRRORS) {
                    futures.add(pool.submit(() -> {
                        HttpURLConnection conn = null;
                        try {
                            long t0 = System.nanoTime();
                            conn = (HttpURLConnection) new URL(base + "/aarch64/core/core.db").openConnection();
                            conn.setRequestMethod("HEAD");
                            conn.setInstanceFollowRedirects(false);
                            conn.setConnectTimeout(3000);
                            conn.setReadTimeout(3000);
                            conn.setRequestProperty("User-Agent", "Rootspace/1.0");
                            int code = conn.getResponseCode();
                            long ms = (System.nanoTime() - t0) / 1_000_000L;
                            if (code == 200) return new Object[] { base, ms };
                        } catch (Exception ignored) {
                        } finally {
                            if (conn != null) conn.disconnect();
                        }
                        return null;
                    }));
                }
                java.util.List<Object[]> ok = new java.util.ArrayList<>();
                for (java.util.concurrent.Future<Object[]> f : futures) {
                    try {
                        Object[] r = f.get(4000, java.util.concurrent.TimeUnit.MILLISECONDS);
                        if (r != null) ok.add(r);
                    } catch (Exception ignored) { }
                }
                java.util.Collections.sort(ok, (a, b) -> Long.compare((Long) a[1], (Long) b[1]));
                for (int i = 0; i < ok.size() && i < 6; i++) {
                    String base = (String) ok.get(i)[0];
                    long ms = (Long) ok.get(i)[1];
                    Log.i(TAG, "Mirror #" + (i + 1) + ": " + base + " (" + ms + " ms)");
                    ranked.add("# " + ms + " ms\nServer = " + base + "/$arch/$repo");
                }
            } finally {
                pool.shutdownNow();
            }
        } catch (Throwable t) {
            Log.w(TAG, "Mirror ranking skipped, using fallback list", t);
        }

        StringBuilder sb = new StringBuilder();
        sb.append("# Ranked by Rootspace (fastest nearby direct Arch Linux ARM mirrors)\n");
        if (ranked.isEmpty()) {
            sb.append("Server = https://ca.us.mirror.archlinuxarm.org/$arch/$repo\n");
            sb.append("Server = http://va.us.mirror.archlinuxarm.org/$arch/$repo\n");
            sb.append("Server = https://de3.mirror.archlinuxarm.org/$arch/$repo\n");
            sb.append("Server = http://dk.mirror.archlinuxarm.org/$arch/$repo\n");
            sb.append("Server = http://fr.mirror.archlinuxarm.org/$arch/$repo\n");
        } else {
            for (String line : ranked) sb.append(line).append('\n');
        }
        // Keep GeoIP redirector last as a final fallback only.
        sb.append("Server = http://mirror.archlinuxarm.org/$arch/$repo\n");
        Files.write(mirrorlist.toPath(), sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** Shared shell block that creates/prepares the configured desktop user account. */
    private static String ensureUserBlock() {
        return "if [ -f /var/lib/rootspace/newuser ]; then\n"
                + "  IFS=: read -r _U _P < /var/lib/rootspace/newuser\n"
                + "  id \"$_U\" >/dev/null 2>&1 || useradd -m -s /bin/bash \"$_U\"\n"
                + "  if printf '%s:%s\\n' \"$_U\" \"$_P\" | chpasswd; then\n"
                + "    mkdir -p /etc/sudoers.d; echo \"$_U ALL=(ALL:ALL) ALL\" > /etc/sudoers.d/rootspace\n"
                + "    printf %s \"$_U\" > /var/lib/rootspace/user; rm -f /var/lib/rootspace/newuser\n"
                + "  fi\n"
                + "  unset _P\n"
                + "fi\n"
                + "_U=$(cat /var/lib/rootspace/user 2>/dev/null)\n";
    }

    /**
     * Experimental: runs the desktop on rootspace-wlhost instead of Xvfb (docs/wayland-host.md).
     * Falls through to the Xvfb path when the host is missing or does not start.
     */
    private static String waylandBlock(LinuxDesktop.Environment env, LinuxDesktop.Resolution res,
                                       int fps, int dpi) {
        boolean xfce = env == LinuxDesktop.Environment.XFCE;
        if (!xfce && env != LinuxDesktop.Environment.SWAY) return "";
        String neededPkgs = xfce ? "xorg-xwayland wayland libxkbcommon xkeyboard-config"
                : "wayland libxkbcommon xkeyboard-config";
        String checkCmd = xfce ? "command -v Xwayland >/dev/null 2>&1"
                : "[ -d /usr/share/X11/xkb ]";
        String start = xfce
                ? "  rm -f /tmp/.X0-lock /tmp/.X11-unix/X0\n"
                + "  WAYLAND_DISPLAY=wayland-rootspace Xwayland :0 -shm -geometry " + res.width + "x" + res.height
                + " -dpi " + dpi + " -ac -nolisten tcp -noreset 2>>/run/rootspace/wlhost.log &\n"
                + "  X_PID=$!\n"
                + "  for _ in $(seq 1 300); do [ -S /tmp/.X11-unix/X0 ] && break; kill -0 $X_PID 2>/dev/null || break; sleep 0.01; done\n"
                + "  [ -S /tmp/.X11-unix/X0 ] && kill -0 $X_PID 2>/dev/null && WL_OK=1\n"
                : "  WL_OK=1\n";
        String userEnv = xfce
                ? "DISPLAY=:0 HOME=$_H XDG_RUNTIME_DIR=/tmp/runtime-user PULSE_SERVER=unix:/tmp/pulse-native"
                : "WAYLAND_DISPLAY=/tmp/runtime-0/wayland-rootspace WLR_BACKENDS=wayland WLR_RENDERER=pixman "
                + "XDG_SESSION_TYPE=wayland XDG_CURRENT_DESKTOP=sway HOME=$_H XDG_RUNTIME_DIR=/tmp/runtime-user "
                + "PULSE_SERVER=unix:/tmp/pulse-native";
        String userCmd = xfce ? "dbus-run-session startxfce4" : "dbus-run-session sway";
        String rootCmd = xfce
                ? "    dbus-run-session startxfce4\n"
                : "    unset DISPLAY\n"
                + "    WAYLAND_DISPLAY=wayland-rootspace WLR_BACKENDS=wayland WLR_RENDERER=pixman "
                + "XDG_SESSION_TYPE=wayland XDG_CURRENT_DESKTOP=sway dbus-run-session sway\n";
        String preDesktop = xfce
                ? "    (command -v xrdb >/dev/null 2>&1 && [ -f /root/.Xresources ] && xrdb -merge /root/.Xresources) &\n"
                + "    [ -x /usr/local/bin/rootspace-clipboard ] && { /usr/local/bin/rootspace-clipboard & CLIP_PID=$!; }\n"
                : "";
        String fpsArg = fps > 0 ? " --fps " + fps : " --fps \"${ROOTSPACE_DISPLAY_HZ:-60}\"";
        return "if [ -x /usr/local/bin/rootspace-wlhost ]; then\n"
                + "  if ! " + checkCmd + "; then\n"
                + "    rm -f /var/lib/pacman/db.lck\n"
                + "    pacman -S --noconfirm --needed " + neededPkgs + " || true\n"
                + "  fi\n"
                + "  mkdir -p \"$XDG_RUNTIME_DIR\"\n"
                + "  chmod 0755 \"$XDG_RUNTIME_DIR\" 2>/dev/null || true\n"
                + "  rm -f \"$XDG_RUNTIME_DIR/wayland-rootspace\" \"$XDG_RUNTIME_DIR/wayland-rootspace.lock\" /run/rootspace/wlhost.log\n"
                + "  /usr/local/bin/rootspace-wlhost --fb /run/rootspace/fb0.raw --input-socket /run/rootspace/input.sock"
                + fpsArg + " 2>/run/rootspace/wlhost.log &\n"
                + "  WL_PID=$!\n"
                + "  X_PID=\n"
                + "  CLIP_PID=\n"
                + "  WL_OK=\n"
                + "  for _ in $(seq 1 300); do [ -S \"$XDG_RUNTIME_DIR/wayland-rootspace\" ] && break; kill -0 $WL_PID 2>/dev/null || break; sleep 0.01; done\n"
                + "  if [ -S \"$XDG_RUNTIME_DIR/wayland-rootspace\" ] && kill -0 $WL_PID 2>/dev/null; then\n"
                + "    chmod 0666 \"$XDG_RUNTIME_DIR/wayland-rootspace\" 2>/dev/null || true\n"
                + start
                + "  fi\n"
                + "  if [ -n \"$WL_OK\" ]; then\n"
                + "    echo \"TIMING: Wayland host ready after ${SECONDS}s\"\n"
                + LinuxServices.script()
                + "    wl_cleanup() {\n"
                + "      [ -n \"${CLIP_PID:-}\" ] && kill \"$CLIP_PID\" 2>/dev/null || true\n"
                + "      [ -n \"${X_PID:-}\" ] && kill \"$X_PID\" 2>/dev/null || true\n"
                + "      [ -n \"${WL_PID:-}\" ] && kill \"$WL_PID\" 2>/dev/null || true\n"
                + "      stop_console\n"
                + "    }\n"
                + "    trap wl_cleanup EXIT\n"
                + "    stop_console\n"
                + preDesktop
                + "    echo \"TIMING: launching desktop on the Wayland host after ${SECONDS}s\"\n"
                + "    set +e\n"
                + ensureUserBlock()
                + "    if [ -n \"$_U\" ] && id \"$_U\" >/dev/null 2>&1; then\n"
                + "      _H=/home/$_U; mkdir -p \"$_H/.config\" /tmp/runtime-user; chmod 700 /tmp/runtime-user\n"
                + "      if [ ! -f \"$_H/.rootspace_seeded\" ]; then\n"
                + "        cp -rn /root/.config/. \"$_H/.config/\" 2>/dev/null || true\n"
                + "        chown -R \"$_U\" \"$_H/.config\" /tmp/runtime-user 2>/dev/null || true\n"
                + "        touch \"$_H/.rootspace_seeded\"\n"
                + "      fi\n"
                + (xfce ? "" : "      if [ -f /root/.config/sway/config ] && [ ! -f \"$_H/.config/sway/config\" ]; then\n"
                + "        mkdir -p \"$_H/.config/sway\" && cp /root/.config/sway/config \"$_H/.config/sway/config\"\n"
                + "        chown -R \"$_U\" \"$_H/.config/sway\" 2>/dev/null || true\n"
                + "      fi\n"
                + "      if [ -f \"$_H/.config/sway/config\" ]; then\n"
                + "        if grep -q '^output \\* resolution ' \"$_H/.config/sway/config\"; then\n"
                + "          sed -i 's/^output \\* resolution .*/output * resolution " + res.width + "x" + res.height + "/' \"$_H/.config/sway/config\"\n"
                + "        else\n"
                + "          printf '\\noutput * resolution " + res.width + "x" + res.height + "\\n' >> \"$_H/.config/sway/config\"\n"
                + "        fi\n"
                + "        chown \"$_U\" \"$_H/.config/sway/config\" 2>/dev/null || true\n"
                + "      fi\n")
                + "      mkdir -p \"$_H/.config/gtk-3.0\" && (grep -q \"file:///mnt/android\" \"$_H/.config/gtk-3.0/bookmarks\" 2>/dev/null || echo \"file:///mnt/android Android%20(A:)\" >> \"$_H/.config/gtk-3.0/bookmarks\")\n"
                + "      mkdir -p \"$_H/.config/pulse\"\n"
                + "      printf 'default-server = unix:/tmp/pulse-native\\nautospawn = no\\n' > \"$_H/.config/pulse/client.conf\"\n"
                + "      chown \"$_U\" /tmp/runtime-user \"$_H/.config/pulse/client.conf\" 2>/dev/null || true\n"
                + "      if [ -s /run/rootspace/hibernate.apps ]; then\n"
                + "        ( sleep 3; while IFS= read -r _APP; do [ -n \"$_APP\" ] && command -v \"$_APP\" >/dev/null 2>&1 && su \"$_U\" -c \"" + userEnv + " nohup '$_APP' >/dev/null 2>&1 &\"; done < /run/rootspace/hibernate.apps; rm -f /run/rootspace/hibernate.apps /run/rootspace/hibernate.flag ) &\n"
                + "      fi\n"
                + "      su \"$_U\" -c \"" + userEnv + " " + userCmd + "\" || {\n"
                + rootCmd
                + "      }\n"
                + "    else\n"
                + "      if [ -s /run/rootspace/hibernate.apps ]; then\n"
                + "        ( sleep 3; while IFS= read -r _APP; do [ -n \"$_APP\" ] && command -v \"$_APP\" >/dev/null 2>&1 && " + (xfce ? "DISPLAY=:0" : "WAYLAND_DISPLAY=wayland-rootspace") + " nohup \"$_APP\" >/dev/null 2>&1 & done < /run/rootspace/hibernate.apps; rm -f /run/rootspace/hibernate.apps /run/rootspace/hibernate.flag ) &\n"
                + "      fi\n"
                + rootCmd
                + "    fi\n"
                + "    RC=$?\n"
                + "    set -e\n"
                + "    [ -f /run/rootspace/power ] && exit 0\n"
                + "    if [ -s /run/rootspace/wlhost.log ]; then echo \"=== wlhost log ===\"; tail -n 20 /run/rootspace/wlhost.log; fi\n"
                + "    exit $RC\n"
                + "  fi\n"
                + "  echo \"Wayland host did not start; using Xvfb\"\n"
                + "  [ -s /run/rootspace/wlhost.log ] && cat /run/rootspace/wlhost.log\n"
                + "  [ -n \"${X_PID:-}\" ] && kill \"$X_PID\" 2>/dev/null || true; [ -n \"${WL_PID:-}\" ] && kill \"$WL_PID\" 2>/dev/null || true\n"
                + "fi\n";
    }

    static void writeSessionScript(File script, LinuxDesktop.Environment env,
                                   LinuxDesktop.Resolution res, boolean vulkanZink, int fps,
                                   int dpi, boolean nativeBoot, boolean waylandHost) throws IOException {
        writeSessionScript(script, env, res, vulkanZink, fps, dpi, nativeBoot, waylandHost, false);
    }

    static void writeSessionScript(File script, LinuxDesktop.Environment env,
                                   LinuxDesktop.Resolution res, boolean vulkanZink, int fps,
                                   int dpi, boolean nativeBoot, boolean waylandHost,
                                   boolean virgl3d) throws IOException {
        // Only enable Zink when a real hardware Vulkan ICD is present (never lavapipe/swrast,
        // which would stack OpenGL -> Zink -> lavapipe -> CPU double emulation).
        String gpuEnv = LinuxGpuConfig.sessionEnvSnippet(vulkanZink, virgl3d);

        String extraEnsure = env == LinuxDesktop.Environment.HYPRLAND
                ? "if ! command -v cage >/dev/null 2>&1; then\n"
                + "  echo \"[2/3] Installing cage (Wayland host for Hyprland inside Xvfb)...\"\n"
                + "  rm -f /var/lib/pacman/db.lck\n"
                + "  pacman -S --noconfirm --needed cage || true\n"
                + "fi\n"
                : (env == LinuxDesktop.Environment.SWAY
                ? "if ! command -v swaybg >/dev/null 2>&1; then\n"
                + "  echo \"[2/3] Installing swaybg (wallpaper daemon for Sway)...\"\n"
                + "  rm -f /var/lib/pacman/db.lck\n"
                + "  pacman -S --noconfirm --needed swaybg || true\n"
                + "fi\n"
                : "");

        String content = "#!/bin/bash\n"
                + "# SPDX-License-Identifier: GPL-3.0-or-later\n"
                + "# Generated by Rootspace.\n"
                + "set -u\n"
                + "export HOME=/root\n"
                + "export PATH=/usr/local/sbin:/usr/local/bin:/usr/bin:/usr/sbin:/bin:/sbin\n"
                + "export LANG=C.UTF-8\n"
                + "export DISPLAY=:0\n"
                + LinuxScale.sessionEnv(dpi)
                + "export ROOTSPACE_FPS=" + fps + "\n"
                + "export ROOTSPACE_NATIVE_BOOT=" + (nativeBoot ? "1" : "0") + "\n"
                + "export XDG_RUNTIME_DIR=/tmp/runtime-0\n"
                + "export XDG_CACHE_HOME=/root/.cache\n"
                // Disable accessibility bridges & GVFS FUSE to prevent redundant daemons under PRoot.
                + "export NO_AT_BRIDGE=1\n"
                + "export GTK_A11Y=none\n"
                + "export QT_LINUX_ACCESSIBILITY_ALWAYS_ON=0\n"
                + "export GVFS_DISABLE_FUSE=1\n"
                + "export GIO_USE_VFS=local\n"
                + "export MALLOC_ARENA_MAX=2\n"
                + "export LIBGL_DRI3_DISABLE=1\n"
                + (env.wayland ? "" : "export GDK_BACKEND=x11\nexport QT_QPA_PLATFORM=xcb\n")
                // Firefox's process sandbox does not work under PRoot and its tabs crash.
                + "export MOZ_FAKE_NO_SANDBOX=1\n"
                + "export MOZ_DISABLE_CONTENT_SANDBOX=1\n"
                + gpuEnv
                + "mkdir -p \"$XDG_RUNTIME_DIR\" /run/rootspace /dev/shm \"$XDG_CACHE_HOME\"\n"
                + "chmod 700 \"$XDG_RUNTIME_DIR\"\n"
                + "LOG=/run/rootspace/session.log\n"
                + ": > \"$LOG\"\n"
                + "exec >> \"$LOG\" 2>&1\n"
                + "\n"
                + "BRIDGE=/usr/local/bin/rootspace-linux-bridge\n"
                + "CONSOLE_PID=\n"
                + "CONSOLE_ARGS=\n"
                + "[ \"${ROOTSPACE_NATIVE_BOOT:-0}\" = \"1\" ] && CONSOLE_ARGS=\"--console-raw\"\n"
                + "start_console() {\n"
                + "  if [ -x \"$BRIDGE\" ] && [ -z \"${CONSOLE_PID:-}\" ]; then\n"
                + "    \"$BRIDGE\" --console \"$LOG\" $CONSOLE_ARGS --title \"$1\" --fb /run/rootspace/fb0.raw &\n"
                + "    CONSOLE_PID=$!\n"
                + "  fi\n"
                + "}\n"
                + "stop_console() {\n"
                + "  if [ -n \"${CONSOLE_PID:-}\" ]; then\n"
                + "    kill \"$CONSOLE_PID\" 2>/dev/null || true\n"
                + "    wait \"$CONSOLE_PID\" 2>/dev/null || true\n"
                + "    CONSOLE_PID=\n"
                + "  fi\n"
                + "}\n"
                + "start_console \"ARCH LINUX ARM - " + env.label.toUpperCase() + "\"\n"
                + "\n"
                + "echo \"=== Rootspace: Arch Linux ARM (" + env.label + ") ===\"\n"
                // The app's part and PRoot's startup, which SECONDS below does not count.
                + "[ -n \"${ROOTSPACE_T0:-}\" ] && echo \"TIMING: session script started $(( $(date +%s%3N) - ROOTSPACE_T0 )) ms after boot\"\n"
                + "echo \"Top mirror: $(grep -m1 '^Server' /etc/pacman.d/mirrorlist 2>/dev/null || echo default)\"\n"
                + "if [ ! -f /var/lib/rootspace/.keys_ready ]; then\n"
                + "  echo \"[1/3] Initializing pacman keyring...\"\n"
                + "  mkdir -p /var/lib/rootspace\n"
                + "  pacman-key --init || true\n"
                + "  pacman-key --populate archlinuxarm || true\n"
                + "  touch /var/lib/rootspace/.keys_ready\n"
                + "fi\n"
                + "\n"
                + "echo \"TIMING: keyring ready after ${SECONDS}s\"\n"
                + "DE_MARKER=\"/var/lib/rootspace/.de_" + env.id + "_ready\"\n"
                + "if [ ! -f \"$DE_MARKER\" ]; then\n"
                + "  echo \"[2/3] Upgrading system & installing " + env.label + " (parallel=8)...\"\n"
                + "  if [ -e /var/lib/pacman/db.lck ]; then\n"
                + "    echo \"Removing stale /var/lib/pacman/db.lck...\"\n"
                + "    rm -f /var/lib/pacman/db.lck\n"
                + "  fi\n"
                + "  rm -f /var/lib/pacman/sync/*.db /var/lib/pacman/sync/*.part\n"
                // No udev or journal here: these hooks only cost time.
                + "  mkdir -p /etc/pacman.d/hooks\n"
                + "  for h in 30-systemd-hwdb 30-systemd-catalog 90-mkinitcpio-install; do ln -sf /dev/null /etc/pacman.d/hooks/$h.hook; done\n"
                + "  IGNORE=\"linux-aarch64,linux-firmware*,mkinitcpio\"\n"
                + "# An interrupted install leaves records without desc/files: drop them so pacman reinstalls.\n"
                + "  for d in /var/lib/pacman/local/*/; do\n"
                + "    if [ ! -s \"$d/desc\" ] || [ ! -f \"$d/files\" ]; then echo \"Removing broken record $d\"; rm -rf \"$d\"; fi\n"
                + "  done\n"
                + "  if pacman -Syyu --noconfirm --needed --ignore \"$IGNORE\" " + env.packages + "; then\n"
                + "    touch \"$DE_MARKER\"\n"
                + "  else\n"
                + "    # Files left behind by that interrupted install count as conflicts: overwrite them.\n"
                + "    rm -f /var/lib/pacman/db.lck\n"
                + "    if pacman -Syu --noconfirm --needed --overwrite '/usr/*' --ignore \"$IGNORE\" " + env.packages + "; then\n"
                + "      touch \"$DE_MARKER\"\n"
                + "    fi\n"
                + "  fi\n"
                + "fi\n"
                + "\n"
                + "echo \"TIMING: packages ready after ${SECONDS}s\"\n"
                + extraEnsure
                + "\n"
                + (waylandHost ? waylandBlock(env, res, fps, dpi) : "")
                + "if ! command -v Xvfb >/dev/null 2>&1; then\n"
                + "  echo \"ERROR: Xvfb missing; check internet connection and retry.\"\n"
                + "  sleep 60\n"
                + "  exit 1\n"
                + "fi\n"
                + "\n"
                + "echo \"[3/3] Starting Xvfb " + res.width + "x" + res.height + " and " + env.label + "...\"\n"
                + "rm -f /run/rootspace/Xvfb_screen0 /tmp/.X0-lock\n"
                // Cache -crtcs support so we do not spawn Xvfb twice (Xvfb -help) on every boot.
                + "_CRTC_CACHE=/var/lib/rootspace/.xvfb_crtcs\n"
                + "if [ ! -f \"$_CRTC_CACHE\" ]; then\n"
                + "  mkdir -p /var/lib/rootspace\n"
                + "  if Xvfb -help 2>&1 | grep -q -- -crtcs; then echo yes > \"$_CRTC_CACHE\"; else echo no > \"$_CRTC_CACHE\"; fi\n"
                + "fi\n"
                + "_CRTC=\n"
                + "[ \"$(cat \"$_CRTC_CACHE\" 2>/dev/null)\" = yes ] && _CRTC=\"-crtcs 1@" + res.width + "x" + res.height + "\"\n"
                + "Xvfb :0 -screen 0 " + res.width + "x" + res.height + "x24 $_CRTC -fbdir /run/rootspace -ac -nolisten tcp -noreset +extension RANDR -dpi " + dpi + " &\n"
                + "XVFB_PID=$!\n"
                + "for _ in $(seq 1 500); do\n"
                + "  kill -0 \"$XVFB_PID\" 2>/dev/null || break\n"
                + "  [ -s /run/rootspace/Xvfb_screen0 ] && break\n"
                + "  sleep 0.01\n"
                + "done\n"
                + "\n"
                + "if ! kill -0 \"$XVFB_PID\" 2>/dev/null || [ ! -s /run/rootspace/Xvfb_screen0 ]; then\n"
                + "  echo \"ERROR: Xvfb failed to start or create /run/rootspace/Xvfb_screen0.\"\n"
                + "  sleep 60\n"
                + "  exit 1\n"
                + "fi\n"
                + "\n"
                + "echo \"TIMING: Xvfb ready after ${SECONDS}s\"\n"
                + LinuxServices.script()
                + "stop_console\n"
                + "(command -v xrdb >/dev/null 2>&1 && [ -f /root/.Xresources ] && xrdb -merge /root/.Xresources) &\n"
                + "\n"
                + "BRIDGE_PID=\n"
                + "if [ -x \"$BRIDGE\" ]; then\n"
                + "  \"$BRIDGE\" --xvfb /run/rootspace/Xvfb_screen0 --display :0 --fb /run/rootspace/fb0.raw --input-socket /run/rootspace/input.sock &\n"
                + "  BRIDGE_PID=$!\n"
                + "fi\n"
                + "\n"
                + "CLIP_PID=\n"
                + "if [ -x /usr/local/bin/rootspace-clipboard ]; then\n"
                + "  /usr/local/bin/rootspace-clipboard &\n"
                + "  CLIP_PID=$!\n"
                + "fi\n"
                + "\n"
                + "cleanup() {\n"
                + "  [ -n \"${CLIP_PID:-}\" ] && kill \"$CLIP_PID\" 2>/dev/null || true\n"
                + "  [ -n \"${BRIDGE_PID:-}\" ] && kill \"$BRIDGE_PID\" 2>/dev/null || true\n"
                + "  [ -n \"${XVFB_PID:-}\" ] && kill \"$XVFB_PID\" 2>/dev/null || true\n"
                + "  stop_console\n"
                + "}\n"
                + "trap cleanup EXIT\n"
                + "\n"
                + "echo \"[3/3] Launching " + env.label + "...\"\n"
                + "# Still black after 90 s: show the log for a minute, then go back to the desktop.\n"
                + "(\n"
                + "  sleep 90\n"
                + "  if [ -z \"$(tail -c " + (res.width * res.height * 4) + " /run/rootspace/Xvfb_screen0 | tr -d '\\000\\377' | head -c 1 | tr -c '' x)\" ]; then\n"
                + "    echo \"Screen is still black. Running: $(cat /proc/[0-9]*/comm 2>/dev/null | grep -E 'xf|dbus|Xvfb' | sort -u | tr '\\n' ' ')\"\n"
                + "    [ -n \"${BRIDGE_PID:-}\" ] && kill \"$BRIDGE_PID\" 2>/dev/null\n"
                + "    start_console \"BLANK SCREEN - SCREENSHOT THIS LOG\"\n"
                + "    sleep 60\n"
                + "    stop_console\n"
                + "    exec \"$BRIDGE\" --xvfb /run/rootspace/Xvfb_screen0 --display :0 --fb /run/rootspace/fb0.raw --input-socket /run/rootspace/input.sock\n"
                + "  fi\n"
                + ") &\n"
                + "WATCH_PID=$!\n"
                + "# Experiment, off unless /root/.rootspace-boost exists: start the desktop on the fast cores only,\n"
                + "# then give every thread its full set of cores back (idea: iDroid's kernel/launch_boost.h).\n"
                + "FAST_MASK=\n"
                + "if [ -f /root/.rootspace-boost ]; then\n"
                + "  FAST=$(cd /sys/devices/system/cpu && grep -H . cpu[0-9]*/cpufreq/cpuinfo_max_freq 2>/dev/null |\n"
                + "    awk -F'[/:]' '{ f[substr($1,4)] = $NF + 0; if (!low || $NF + 0 < low) low = $NF + 0 }\n"
                + "      END { for (c in f) if (f[c] > low) { s = s sep c; sep = \",\"; n++ } if (n >= 2) print s }')\n"
                + "  ALL_MASK=$(taskset -p $$ 2>/dev/null); ALL_MASK=${ALL_MASK##* }\n"
                + "  if [ -n \"$FAST\" ] && [ -n \"$ALL_MASK\" ] && taskset -pc \"$FAST\" $$ >/dev/null 2>&1; then\n"
                + "    FAST_MASK=$(taskset -p $$); FAST_MASK=${FAST_MASK##* }\n"
                + "    echo \"TIMING: desktop starts on fast cores $FAST\"\n"
                + "  else\n"
                + "    echo \"Fast-core boost skipped: no separate fast cores found, or affinity refused\"\n"
                + "  fi\n"
                + "fi\n"
                + "if [ -n \"$FAST_MASK\" ]; then\n"
                + "  (\n"
                + "    for _ in $(seq 1 30); do grep -qx xfdesktop /proc/[0-9]*/comm 2>/dev/null && break; sleep 1; done\n"
                + "    for _ in 1 2; do\n"
                + "      for t in /proc/[0-9]*/task/[0-9]*; do\n"
                + "        m=$(taskset -p \"${t##*/}\" 2>/dev/null)\n"
                + "        [ \"${m##* }\" = \"$FAST_MASK\" ] && taskset -p \"$ALL_MASK\" \"${t##*/}\" >/dev/null 2>&1\n"
                + "      done\n"
                + "    done\n"
                + "    echo \"TIMING: fast-core boost released after ${SECONDS}s\"\n"
                + "  ) &\n"
                + "fi\n"
                + "echo \"TIMING: launching desktop after ${SECONDS}s\"\n"
                + (env == LinuxDesktop.Environment.XFCE
                        ? "( for _ in $(seq 1 20); do sleep 2; grep -qx xfdesktop /proc/[0-9]*/comm 2>/dev/null && { echo \"TIMING: xfdesktop running after ${SECONDS}s\"; break; }; done ) &\n"
                        : "")
                + "set +e\n"
                // The account asked for in setup; root if there is none or it cannot be used.
                + "if [ -f /var/lib/rootspace/newuser ]; then\n"
                + "  IFS=: read -r _U _P < /var/lib/rootspace/newuser\n"
                + "  id \"$_U\" >/dev/null 2>&1 || useradd -m -s /bin/bash \"$_U\"\n"
                + "  if printf '%s:%s\\n' \"$_U\" \"$_P\" | chpasswd; then\n"
                + "    mkdir -p /etc/sudoers.d; echo \"$_U ALL=(ALL:ALL) ALL\" > /etc/sudoers.d/rootspace\n"
                + "    printf %s \"$_U\" > /var/lib/rootspace/user; rm -f /var/lib/rootspace/newuser\n"
                + "  fi\n"
                + "  unset _P\n"
                + "fi\n"
                + "_U=$(cat /var/lib/rootspace/user 2>/dev/null)\n"
                + "if [ -n \"$_U\" ] && id \"$_U\" >/dev/null 2>&1; then\n"
                + "  _H=/home/$_U; mkdir -p \"$_H/.config\" /tmp/runtime-user; chmod 700 /tmp/runtime-user\n"
                + "  if [ ! -f \"$_H/.rootspace_seeded\" ]; then\n"
                + "    cp -rn /root/.config/. \"$_H/.config/\" 2>/dev/null || true\n"
                + "    chown -R \"$_U\" \"$_H/.config\" /tmp/runtime-user 2>/dev/null || true\n"
                + "    touch \"$_H/.rootspace_seeded\"\n"
                + "  fi\n"
                + "  mkdir -p \"$_H/.config/gtk-3.0\" && (grep -q \"file:///mnt/android\" \"$_H/.config/gtk-3.0/bookmarks\" 2>/dev/null || echo \"file:///mnt/android Android%20(A:)\" >> \"$_H/.config/gtk-3.0/bookmarks\")\n"
                + "  mkdir -p \"$_H/.config/pulse\"\n"
                + "  printf 'default-server = unix:/tmp/pulse-native\\nautospawn = no\\n' > \"$_H/.config/pulse/client.conf\"\n"
                + "  chown \"$_U\" /tmp/runtime-user \"$_H/.config/pulse/client.conf\" 2>/dev/null || true\n"
                + "  if [ -s /run/rootspace/hibernate.apps ]; then\n"
                + "    ( sleep 3; while IFS= read -r _APP; do [ -n \"$_APP\" ] && command -v \"$_APP\" >/dev/null 2>&1 && su \"$_U\" -c \"DISPLAY=:0 HOME=$_H XDG_RUNTIME_DIR=/tmp/runtime-user PULSE_SERVER=unix:/tmp/pulse-native nohup '$_APP' >/dev/null 2>&1 &\"; done < /run/rootspace/hibernate.apps; rm -f /run/rootspace/hibernate.apps /run/rootspace/hibernate.flag ) &\n"
                + "  fi\n"
                + "  su \"$_U\" -c \"HOME=$_H XDG_RUNTIME_DIR=/tmp/runtime-user PULSE_SERVER=unix:/tmp/pulse-native bash /usr/local/bin/rootspace-desktop\" || bash /usr/local/bin/rootspace-desktop\n"
                + "else\n"
                + "  if [ -s /run/rootspace/hibernate.apps ]; then\n"
                + "    ( sleep 3; while IFS= read -r _APP; do [ -n \"$_APP\" ] && command -v \"$_APP\" >/dev/null 2>&1 && nohup \"$_APP\" >/dev/null 2>&1 & done < /run/rootspace/hibernate.apps; rm -f /run/rootspace/hibernate.apps /run/rootspace/hibernate.flag ) &\n"
                + "  fi\n"
                + "  bash /usr/local/bin/rootspace-desktop\n"
                + "fi\n"
                + "RC=$?\n"
                + "kill \"$WATCH_PID\" 2>/dev/null\n"
                + "set -e\n"
                // A shut down or restart: the app takes it from here.
                + "[ -f /run/rootspace/power ] && exit 0\n"
                + "echo \"=== " + env.label + " exited with code $RC ===\"\n"
                + "if [ -n \"${BRIDGE_PID:-}\" ]; then\n"
                + "  kill \"$BRIDGE_PID\" 2>/dev/null || true\n"
                + "  wait \"$BRIDGE_PID\" 2>/dev/null || true\n"
                + "  BRIDGE_PID=\n"
                + "fi\n"
                + "start_console \"SESSION EXITED (code $RC) - LOG\"\n"
                + "sleep 120\n";

        writeIfChanged(script, content);
        tryChmod(script.getPath(), 0755);
    }

    private static boolean readFullyOrEof(InputStream in, byte[] buf) throws IOException {
        int off = 0;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n < 0) {
                if (off == 0) return false;
                throw new EOFException("Unexpected EOF in tar header");
            }
            off += n;
        }
        return true;
    }

    private static byte[] readExactBytes(InputStream in, long len) throws IOException {
        byte[] data = new byte[(int) len];
        int off = 0;
        while (off < data.length) {
            int n = in.read(data, off, data.length - off);
            if (n < 0) throw new EOFException("Unexpected EOF in tar metadata");
            off += n;
        }
        return data;
    }

    private static void skipFully(InputStream in, long n) throws IOException {
        byte[] scratch = new byte[4096];
        while (n > 0) {
            int want = (int) Math.min(scratch.length, n);
            int got = in.read(scratch, 0, want);
            if (got < 0) throw new EOFException("Unexpected EOF skipping tar entry");
            n -= got;
        }
    }

    private static void skipPadding(InputStream in, long size) throws IOException {
        long rem = size % 512;
        if (rem != 0) skipFully(in, 512 - rem);
    }

    private static boolean isAllZero(byte[] b) {
        for (byte v : b) if (v != 0) return false;
        return true;
    }

    private static String parseString(byte[] b, int off, int len) {
        int end = off;
        int limit = off + len;
        while (end < limit && b[end] != 0) end++;
        return new String(b, off, end - off, StandardCharsets.UTF_8);
    }

    private static long parseOctal(byte[] b, int off, int len) {
        long v = 0;
        int limit = off + len;
        for (int i = off; i < limit; i++) {
            byte c = b[i];
            if (c == 0 || c == ' ') {
                if (v > 0) break;
                continue;
            }
            if (c < '0' || c > '7') break;
            v = (v << 3) | (c - '0');
        }
        return v;
    }

    private static String findPaxValue(String pax, String key) {
        String needle = " " + key + "=";
        int at = pax.indexOf(needle);
        if (at < 0) return null;
        int start = at + needle.length();
        int nl = pax.indexOf('\n', start);
        return nl > start ? pax.substring(start, nl) : pax.substring(start);
    }

    private static String sanitizeRelPath(String raw) {
        String s = raw.replace('\\', '/');
        while (s.startsWith("./")) s = s.substring(2);
        while (s.startsWith("/")) s = s.substring(1);
        if (s.equals(".") || s.equals("..")) return "";
        return s;
    }

    private static String stripNull(String s) {
        int idx = s.indexOf('\0');
        return idx >= 0 ? s.substring(0, idx) : s;
    }

    private static boolean isSymlink(File f) {
        return Files.isSymbolicLink(f.toPath());
    }

    static void tryChmod(String path, int mode) {
        try {
            Os.chmod(path, mode);
        } catch (ErrnoException ignored) { }
    }

    private static void copyFile(File src, File dst) throws IOException {
        try (InputStream in = new FileInputStream(src);
             OutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
        }
    }

    static void deleteRecursive(File f) {
        if (f == null) return;
        if (!isSymlink(f) && f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File child : children) deleteRecursive(child);
            }
        }
        f.delete();
    }
}
