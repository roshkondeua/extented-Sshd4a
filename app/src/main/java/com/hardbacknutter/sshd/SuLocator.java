package com.hardbacknutter.sshd;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.util.LinkedHashSet;
import java.util.Set;

/** Resolves su independently of `which` and the app's often incomplete PATH. */
final class SuLocator {

    static final String ANDROID_SYSTEM_PATH = "/product/bin:/system_ext/bin:/debug_ramdisk"
            + ":/apex/com.android.runtime/bin:/apex/com.android.art/bin"
            + ":/system/bin:/system/xbin:/vendor/bin:/vendor/xbin:/odm/bin:/bin";

    private static final String[] CANDIDATES = {
            "/product/bin/su", "/system/bin/su", "/system_ext/bin/su",
            "/system/xbin/su", "/debug_ramdisk/su", "/vendor/bin/su",
            "/vendor/xbin/su", "/odm/bin/su", "/apex/com.android.runtime/bin/su",
            "/dev/.magisk/universe/su", "/data/adb/ksu/bin/su",
            "/data/adb/ap/bin/su", "/sbin/su", "/su/bin/su"
    };

    @Nullable
    private static volatile String cachedPath;

    private SuLocator() {
    }

    @Nullable
    static String find() {
        if (isExecutable(cachedPath)) {
            return cachedPath;
        }
        synchronized (SuLocator.class) {
            if (isExecutable(cachedPath)) {
                return cachedPath;
            }
            cachedPath = null;
            for (final String candidate : CANDIDATES) {
                if (isExecutable(candidate)) {
                    cachedPath = candidate;
                    return candidate;
                }
            }
            for (final String dir : mountedSystemBinDirs()) {
                final String candidate = dir + "/su";
                if (isExecutable(candidate)) {
                    cachedPath = candidate;
                    return candidate;
                }
            }
            final String path = System.getenv("PATH");
            if (path != null) {
                for (final String dir : path.split(":")) {
                    if (!dir.isEmpty()) {
                        final String candidate = (dir.endsWith("/") ? dir : dir + "/") + "su";
                        if (isExecutable(candidate)) {
                            cachedPath = candidate;
                            return candidate;
                        }
                    }
                }
            }
            return null;
        }
    }

    @NonNull
    static String command() {
        final String path = find();
        return path != null ? path : "su";
    }

    @NonNull
    static String shellQuote(@NonNull final String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    private static Set<String> mountedSystemBinDirs() {
        final Set<String> dirs = new LinkedHashSet<>();
        try (BufferedReader reader = new BufferedReader(new FileReader("/proc/mounts"))) {
            String line;
            while ((line = reader.readLine()) != null) {
                final String[] fields = line.split(" ");
                if (fields.length < 2) {
                    continue;
                }
                final String mount = fields[1].replace("\\040", " ");
                if (mount.startsWith("/system/") || mount.startsWith("/product/")
                        || mount.startsWith("/system_ext/") || mount.startsWith("/vendor/")
                        || mount.startsWith("/odm/") || mount.startsWith("/debug_ramdisk/")) {
                    dirs.add(mount + "/bin");
                    dirs.add(mount + "/xbin");
                }
            }
        } catch (@NonNull final IOException ignored) {
            // The common absolute locations above remain available.
        }
        return dirs;
    }

    private static boolean isExecutable(@Nullable final String path) {
        if (path == null || !path.startsWith("/")) {
            return false;
        }
        final File file = new File(path);
        return file.isFile() && file.canExecute();
    }
}
