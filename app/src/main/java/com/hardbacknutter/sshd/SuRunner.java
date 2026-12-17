package com.hardbacknutter.sshd;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.File;

/**
 * Finds the su binary for every place that starts one from Java (provisioning, the file logger, the
 * EXEC intent) and holds the list that provisioning publishes as {@code etc/su-path} for the native
 * login shells ({@code su-login-shell.c}) and the shell scripts.
 * <p>
 * Why: the PATH of a dropbear child is short, and on several builds (crDroid/LineageOS with Magisk,
 * KernelSU, APatch) su lives in {@code /product/bin}, {@code /system_ext/bin} or {@code /debug_ramdisk}.
 * Only well-known absolute locations and the directories of $PATH are tried - never a scan of mount
 * points or directories, and never the {@code magisk} binary: guessing which file gets root requests
 * is not something to automate.
 */
final class SuRunner {

    /** Well-known su locations, most common first. Keep in sync with su-login-shell.c. */
    static final String[] CANDIDATES = {
            "/system/bin/su",
            "/system/xbin/su",
            "/product/bin/su",
            "/system_ext/bin/su",
            "/debug_ramdisk/su",
            "/apex/com.android.runtime/bin/su",
            "/sbin/su",
            "/su/bin/su",
            "/vendor/bin/su",
            "/vendor/xbin/su",
            "/odm/bin/su",
    };

    /** Directories appended to the PATH of every session so su (and friends) are found there too. */
    static final String EXTRA_PATH = "/product/bin:/system_ext/bin:/debug_ramdisk";

    @Nullable
    private static volatile String cached;

    private SuRunner() {
    }

    /** Absolute path of an executable su that this process can see, or {@code null}. */
    @Nullable
    static String path() {
        final String c = cached;
        if (c != null && isExecutableFile(c)) {
            return c;
        }
        for (final String candidate : CANDIDATES) {
            if (isExecutableFile(candidate)) {
                cached = candidate;
                return candidate;
            }
        }
        final String pathEnv = System.getenv("PATH");
        if (pathEnv != null) {
            for (final String dir : pathEnv.split(":")) {
                if (dir.isEmpty()) {
                    continue;
                }
                final String candidate = (dir.endsWith("/") ? dir : dir + "/") + "su";
                if (isExecutableFile(candidate)) {
                    cached = candidate;
                    return candidate;
                }
            }
        }
        return null;
    }

    /** Program for {@code ProcessBuilder}: the absolute path, or plain "su" (resolved through PATH). */
    @NonNull
    static String command() {
        final String p = path();
        return p != null ? p : "su";
    }

    /**
     * Shell fragment (runs as root inside the provisioning script) that records the first existing
     * candidate in {@code etc/su-path}. The reader re-checks it with access(X_OK) for ITS uid, so a
     * path root can see but the app cannot is simply skipped there.
     */
    @NonNull
    static String publishScript() {
        final StringBuilder s = new StringBuilder();
        s.append("for c in");
        for (final String candidate : CANDIDATES) {
            s.append(' ').append(candidate);
        }
        s.append("; do\n");
        s.append("  if [ -x \"$c\" ]; then\n");
        s.append("    printf '%s\\n' \"$c\" > '").append(RootProvisioner.ETC_DIR).append("/su-path'\n");
        s.append("    chmod 644 '").append(RootProvisioner.ETC_DIR).append("/su-path'\n");
        s.append("    break\n");
        s.append("  fi\n");
        s.append("done\n");
        return s.toString();
    }

    private static boolean isExecutableFile(@NonNull final String path) {
        final File f = new File(path);
        return f.isFile() && f.canExecute();
    }
}
