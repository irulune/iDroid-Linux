// SPDX-License-Identifier: GPL-3.0-or-later

package dev.irulune.rootspace;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.Settings;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Permission-aware PRoot bind mounting for Android storage inside the Linux guest.
 *
 * <p>Guest paths:
 * <ul>
 *   <li>{@code /mnt/android} — active Android user's shared storage root (e.g.
 *       {@code /storage/emulated/0} or {@code /storage/emulated/10}), resolved dynamically via
 *       {@link Environment#getExternalStorageDirectory()}, including {@code /mnt/android/Download}.
 *       When full shared storage access has not been granted yet, falls back to this app's own
 *       external files directory so the mount point remains usable without failing PRoot boot.</li>
 *   <li>{@code /a} — convenience symlink pointing to {@code /mnt/android}.</li>
 *   <li>GTK 3 bookmark {@code Android (A:)} in {@code /root/.config/gtk-3.0/bookmarks}.</li>
 * </ul>
 *
 * <p>Android filesystem restrictions:
 * <ul>
 *   <li><b>{@code noexec}:</b> Shared storage is mounted with {@code noexec} by Android. Binaries
 *       and {@code ./script} executables cannot run directly from {@code /mnt/android}; invoke
 *       scripts via an interpreter (e.g. {@code sh /mnt/android/script.sh}) or copy executables
 *       into the Linux rootfs (e.g. {@code /root} or {@code /usr/local/bin}).</li>
 *   <li><b>{@code Android/data} &amp; {@code Android/obb}:</b> On Android 11+ (API 30+), scoped
 *       storage restricts access to other apps' {@code Android/data} and {@code Android/obb}
 *       directories even when {@code MANAGE_EXTERNAL_STORAGE} is granted.</li>
 * </ul>
 */
final class AndroidStorageMount {
    private static final String TAG = "RootspaceMount";
    static final String GUEST_MOUNT_PATH = "/mnt/android";
    static final String GUEST_MOUNT_REL = "mnt/android";
    static final String GUEST_ALIAS_REL = "a";
    private static final String BOOKMARK_URI = "file:///mnt/android";
    private static final String BOOKMARK_LINE = BOOKMARK_URI + " Android%20(A:)";

    private AndroidStorageMount() { }

    /**
     * Returns true when this app holds permission to read/write shared Android storage:
     * {@code MANAGE_EXTERNAL_STORAGE} on API 30+, or legacy read/write storage permissions
     * on API 26-29.
     */
    static boolean hasStorageAccess(Context c) {
        if (c == null) return false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return Environment.isExternalStorageManager();
        }
        return c.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED
                && c.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    /**
     * Appends a PRoot {@code -b <host>:/mnt/android} bind mount when a readable storage
     * directory is available. Prefers the active Android user's shared storage when permitted;
     * otherwise falls back to this app's external files directory so {@code /mnt/android} is
     * never left empty or broken.
     */
    static boolean appendBindMounts(Context c, File root, List<String> prootCmd) {
        if (c == null || root == null || prootCmd == null) return false;
        new File(root, GUEST_MOUNT_REL).mkdirs();

        boolean isShared = false;
        File source = null;
        if (hasStorageAccess(c) && isExternalStorageMounted()) {
            File shared = sharedStorageRoot(c);
            if (isReadableDir(shared)) {
                source = shared;
                isShared = true;
            }
        }
        if (source == null) {
            File appExternal = c.getExternalFilesDir(null);
            if (appExternal != null && !appExternal.exists()) {
                appExternal.mkdirs();
            }
            if (isReadableDir(appExternal)) {
                source = appExternal;
            }
        }
        if (source == null) {
            Log.w(TAG, "No readable Android storage directory available; skipping " + GUEST_MOUNT_PATH);
            return false;
        }

        String hostPath = source.getPath();
        // PRoot parses -b host:guest split on ':'.
        if (hostPath.indexOf(':') >= 0) {
            Log.w(TAG, "Skipping Android storage bind mount; path contains ':' : " + hostPath);
            return false;
        }
        prootCmd.add("-b");
        prootCmd.add(hostPath + ":" + GUEST_MOUNT_PATH);
        Log.i(TAG, "Binding " + (isShared ? "shared" : "app-owned")
                + " Android storage: " + hostPath + " -> " + GUEST_MOUNT_PATH);
        return true;
    }

    /**
     * Ensures {@code <root>/mnt/android}, the {@code <root>/a -> /mnt/android} alias symlink,
     * and the {@code Android (A:)} GTK 3 bookmark exist. Safe to call repeatedly.
     */
    static void writeGuestBookmarks(File root) throws IOException {
        if (root == null) return;
        new File(root, GUEST_MOUNT_REL).mkdirs();
        ensureAliasSymlink(new File(root, GUEST_ALIAS_REL));
        ensureGtkBookmark(new File(root, "root/.config/gtk-3.0/bookmarks"));
    }

    /**
     * Builds an {@link Intent} to grant storage access: the per-app All Files Access screen
     * on API 30+ (with fallback to the general list), or App Details settings on API 26-29.
     * Callers should guard {@code startActivity} against {@code ActivityNotFoundException} on
     * stripped-down ROMs.
     */
    static Intent requestAccessIntent(Context c) {
        String pkgUri = "package:" + c.getPackageName();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Intent intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
            intent.setData(Uri.parse(pkgUri));
            if (intent.resolveActivity(c.getPackageManager()) != null) {
                return intent;
            }
            return new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION);
        }
        Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
        intent.setData(Uri.parse(pkgUri));
        return intent;
    }

    static boolean isUsingSharedStorage(Context c) {
        if (!hasStorageAccess(c) || !isExternalStorageMounted()) return false;
        File shared = sharedStorageRoot(c);
        return isReadableDir(shared);
    }

    static String currentBindPath(Context c) {
        if (isUsingSharedStorage(c)) {
            File shared = sharedStorageRoot(c);
            if (shared != null) return shared.getPath();
        }
        File appExternal = c.getExternalFilesDir(null);
        return appExternal != null ? appExternal.getPath() : "Unavailable";
    }

    static void writeUserBookmark(File root, String user) throws IOException {
        if (root == null || user == null || user.isEmpty()) return;
        ensureGtkBookmark(new File(root, "home/" + user + "/.config/gtk-3.0/bookmarks"));
    }

    @SuppressWarnings("deprecation")
    private static File sharedStorageRoot(Context c) {
        File env = Environment.getExternalStorageDirectory();
        if (isReadableDir(env)) return env;
        // Multi-user / secondary profile fallback: derive /storage/emulated/<userId> from /data/user/<id>/.
        if (c != null && c.getFilesDir() != null) {
            String p = c.getFilesDir().getPath();
            if (p.startsWith("/data/user/")) {
                String rest = p.substring("/data/user/".length());
                int slash = rest.indexOf('/');
                String uid = slash > 0 ? rest.substring(0, slash) : rest;
                if (!uid.isEmpty()) {
                    File cand = new File("/storage/emulated/" + uid);
                    if (isReadableDir(cand)) return cand;
                }
            }
        }
        return env;
    }

    private static boolean isExternalStorageMounted() {
        String state = Environment.getExternalStorageState();
        return Environment.MEDIA_MOUNTED.equals(state)
                || Environment.MEDIA_MOUNTED_READ_ONLY.equals(state);
    }

    private static boolean isReadableDir(File dir) {
        return dir != null && dir.isDirectory() && dir.canRead();
    }

    private static void ensureAliasSymlink(File link) {
        Path path = link.toPath();
        if (Files.isSymbolicLink(path)) {
            try {
                if (GUEST_MOUNT_PATH.equals(Os.readlink(link.getPath()))) {
                    return;
                }
            } catch (ErrnoException ignored) { }
            link.delete();
        } else if (link.exists()) {
            // Never overwrite a real file or directory created inside the guest rootfs.
            Log.w(TAG, "Skipping /a symlink; path exists and is not a symlink: " + link);
            return;
        }
        try {
            Os.symlink(GUEST_MOUNT_PATH, link.getPath());
        } catch (ErrnoException e) {
            Log.w(TAG, "Cannot create symlink " + link + " -> " + GUEST_MOUNT_PATH, e);
        }
    }

    private static void ensureGtkBookmark(File bookmarks) throws IOException {
        if (bookmarks.exists()) {
            String existing = new String(Files.readAllBytes(bookmarks.toPath()), StandardCharsets.UTF_8);
            if (hasBookmark(existing)) return;
            String updated;
            if (existing.isEmpty()) {
                updated = BOOKMARK_LINE + "\n";
            } else if (existing.endsWith("\n")) {
                updated = existing + BOOKMARK_LINE + "\n";
            } else {
                updated = existing + "\n" + BOOKMARK_LINE + "\n";
            }
            Files.write(bookmarks.toPath(), updated.getBytes(StandardCharsets.UTF_8));
            return;
        }
        File parent = bookmarks.getParentFile();
        if (parent != null) parent.mkdirs();
        Files.write(bookmarks.toPath(), (BOOKMARK_LINE + "\n").getBytes(StandardCharsets.UTF_8));
    }

    private static boolean hasBookmark(String content) {
        String[] lines = content.split("\n");
        for (String raw : lines) {
            String line = raw.trim();
            if (line.equals(BOOKMARK_URI)
                    || line.startsWith(BOOKMARK_URI + " ")
                    || line.startsWith(BOOKMARK_URI + "\t")) {
                return true;
            }
        }
        return false;
    }
}
