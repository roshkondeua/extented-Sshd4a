package com.hardbacknutter.sshd;

import android.content.Context;
import android.util.Log;

import androidx.annotation.NonNull;

import com.hardbacknutter.sshd.settings.Prefs;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Creates (via `su`) the shared home directories used by the "root" and
 * "shell" login roles. See docs/DESIGN-SPEC.md.
 * <p>
 * The "user" role needs none of this - it keeps using the app's own sandbox
 * directory as before.
 * <p>
 * NOTE: this used to ALSO write login-shell wrapper SCRIPTS to
 * /data/local/tmp/Sshd4a/bin/ - that approach was abandoned after on-device
 * testing confirmed Android 10+ blocks executing a file the app wrote itself
 * outside its own signed APK content ("bad interpreter: Permission denied"),
 * even from a directory with otherwise-correct unix permissions. The actual
 * login-shell executables are now compiled into the APK itself and installed
 * into nativeLibraryDir (see su-shell/su-login-shell.c, libsuroot.so /
 * libsushell.so) - only the plain (non-executable) home directories are still
 * created here.
 * <p>
 * Everything here is best-effort: if there is no su binary, or root access is
 * denied, we simply log a warning. The regular "user" role login is completely
 * unaffected either way.
 */
public final class RootProvisioner {

    private static final String TAG = "RootProvisioner";

    static final String BASE_DIR = "/data/local/tmp/Sshd4a";
    static final String ROOT_HOME = BASE_DIR + "/root/home";
    static final String SHELL_HOME = BASE_DIR + "/shell/home";
    static final String BIN_DIR = BASE_DIR + "/bin";
    static final String BUSYBOX_DIR = BASE_DIR + "/busybox";
    static final String ETC_DIR = BASE_DIR + "/etc";
    static final String TMP_DIR = BASE_DIR + "/tmp";
    static final String TMUX_CONF = ETC_DIR + "/tmux.conf";
    // One socket per role: tmux creates the socket owned by the calling uid with
    // mode 700, so root and shell cannot share a single path ("Permission denied").
    static final String TMUX_SOCK_ROOT = TMP_DIR + "/tmux-root.sock";
    static final String TMUX_SOCK_SHELL = TMP_DIR + "/tmux-shell.sock";
    // Pre-1.13.2.27 shared socket; removed during provisioning if present.
    static final String TMUX_SOCK_OLD = TMP_DIR + "/tmux.sock";
    static final String RC_ROOT = ETC_DIR + "/rc-root";
    static final String RC_SHELL = ETC_DIR + "/rc-shell";
    static final String COMMON_RC = ETC_DIR + "/bashrc-common";
    static final String CUSTOM_ROOT = ETC_DIR + "/custom-root";
    static final String CUSTOM_SHELL = ETC_DIR + "/custom-shell";
    static final String PKG_SCRIPT = BIN_DIR + "/pkg";
    static final String SSHD4A_CLI_SCRIPT = BIN_DIR + "/sshd4a";
    static final String VERSION_SCRIPT = BIN_DIR + "/version";
    static final String APP_VERSION_FILE = ETC_DIR + "/app-version";
    static final String RC_USER = ETC_DIR + "/rc-user";
    static final String RC_LIB = ETC_DIR + "/rc-lib";
    static final String RC_TERMUX = ETC_DIR + "/rc-termux";
    static final String ENV_FILE = ETC_DIR + "/env";
    static final String TERMUX_INFO = ETC_DIR + "/termux-info";
    static final String TERMUX_SCRIPT = BIN_DIR + "/termux";
    static final String TMX_SCRIPT = BIN_DIR + "/tmx";
    static final String VER_SCRIPT = BIN_DIR + "/ver";
    static final String HELP_SCRIPT = BIN_DIR + "/help";
    /** Launcher wrappers (assets/launchers.conf); first in PATH. */
    static final String WRAP_DIR = BASE_DIR + "/wrap";
    static final String SUDO_SCRIPT = BIN_DIR + "/sudo";
    static final String TMUX_SOCK_USER = TMP_DIR + "/tmux-user.sock";
    static final String AUTOSTART_DIR_NAME = "autostart.d";
    static final String PKG_REPOS_FILE = ETC_DIR + "/pkg-repos.list";
    static final String PKG_CACHE_DIR = ETC_DIR + "/pkg-cache";
    static final String DEFAULT_PKG_REPO =
            "https://raw.githubusercontent.com/roshkondeua/extented-Sshd4a/main/docs/pkg-index/default.list";

    /**
     * Read a plain-text asset file fully into a String (UTF-8), with a
     * trailing newline guaranteed (needed since callers embed this directly
     * inside a shell heredoc). Returns an empty string on failure (caller's
     * heredoc would then just be empty - not ideal, but never crashes the
     * whole provisioning run over one missing/unreadable asset).
     */
    @NonNull
    private static String readAsset(@NonNull final Context context,
                                    @NonNull final String name) {
        final StringBuilder sb = new StringBuilder();
        try (InputStream is = context.getAssets().open(name);
             BufferedReader br = new BufferedReader(new InputStreamReader(is,
                     StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line).append('\n');
            }
        } catch (@NonNull final IOException e) {
            Log.w(TAG, "readAsset|failed for '" + name + "'", e);
        }
        return sb.toString();
    }

    /**
     * Appends the "hand off to bash if a good one is available" tail end of
     * an rc file (rc-root/rc-shell), sourced via $ENV by the always-bare
     * "su UID sh" invocation in su-login-shell.c.
     * <p>
     * This - NOT asking su itself to run bash - is deliberate: on-device
     * testing showed "su UID <path-to-bash>" doesn't actually run bash as
     * the shell at all (su's positional form only recognises known shell
     * *names* like "sh", silently falling back to its own default for an
     * arbitrary file path); and going through su's "-c" mode to work around
     * that loses the controlling tty. A plain `exec` from inside an
     * already-running (and already tty-safe) sh has neither problem.
     * <p>
     * Prefers a full system-provided /system/bin/bash (e.g. a Magisk
     * module's) with --rcfile - confirmed working on-device (GNU bash 5.0,
     * full --rcfile support). Falls back to our own pkg-installed
     * BIN_DIR/bash bare (its --rcfile support is unverified). If neither
     * exists, the rc file simply ends here and plain sh continues as-is.
     */
    private static void appendBashHandoff(@NonNull final StringBuilder script,
                                          @NonNull final String rcFilePath) {
        // Guarded by SSHD4A_SHELL_UPGRADED - without it, bash re-reads this SAME
        // file via --rcfile and would hit this very block again, re-exec'ing
        // itself forever. The exported guard survives the exec (env vars always
        // do), so the second read (by bash itself) just skips straight past.
        script.append("if [ -z \"$SSHD4A_SHELL_UPGRADED\" ]; then\n");
        script.append("    export SSHD4A_SHELL_UPGRADED=1\n");
        script.append("    if [ -x /system/bin/bash ]; then\n");
        script.append("        exec /system/bin/bash --rcfile '").append(rcFilePath).append("'\n");
        script.append("    elif [ -x '").append(BIN_DIR).append("/bash' ]; then\n");
        script.append("        exec '").append(BIN_DIR).append("/bash'\n");
        script.append("    fi\n");
        script.append("fi\n");
    }

    private static void appendBashrc(@NonNull final StringBuilder script,
                                     @NonNull final String home,
                                     @NonNull final String rc,
                                     final boolean chownShell) {
        final String f = home + "/.bashrc";
        script.append("if [ ! -e '").append(f).append("' ] || grep -q SSHD4A_GENERATED '")
              .append(f).append("' 2>/dev/null; then\n");
        script.append("cat > '").append(f).append("' <<'SSHD4A_BASHRC_EOF'\n");
        script.append("# SSHD4A_GENERATED - regenerated on every provisioning run; put your own\n");
        script.append("# additions in etc/custom-root or etc/custom-shell instead.\n");
        script.append("[ -r '").append(rc).append("' ] && . '").append(rc).append("'\n");
        script.append("SSHD4A_BASHRC_EOF\n");
        script.append("chmod 644 '").append(f).append("'\n");
        if (chownShell) {
            script.append("chown 2000:2000 '").append(f).append("'\n");
        }
        script.append("fi\n");
    }

    @NonNull
    private static byte[] readAssetBytes(@NonNull final Context context,
                                         @NonNull final String name) throws IOException {
        try (InputStream is = context.getAssets().open(name)) {
            return is.readAllBytes();
        }
    }

    /** One launcher wrapper (see assets/launchers.conf and docs/TOOL-LAUNCHERS.md). */
    @NonNull
    private static String launcherScript(@NonNull final String name,
                                         @NonNull final String flags,
                                         @NonNull final String defaultOpts,
                                         @NonNull final String env) {
        final String up = name.toUpperCase(java.util.Locale.ROOT).replaceAll("[^A-Z0-9]", "_");
        final StringBuilder w = new StringBuilder();
        w.append("#!/system/bin/sh\n");
        w.append("# Sshd4a launcher for ").append(name)
         .append(" - generated from assets/launchers.conf, do not edit (see docs/TOOL-LAUNCHERS.md).\n");
        w.append("# SSHD4A_").append(up).append("_OPTS replaces the default options; SSHD4A_DEBUG=1 logs to tmp/launcher.log\n");
        w.append("BASE=").append(BASE_DIR).append('\n');
        w.append("REAL=\"$BASE/bin/").append(name).append("\"\n");
        w.append("if [ ! -x \"$REAL\" ]; then\n");
        w.append("    echo \"").append(name).append(": $REAL not found (try: pkg install ")
         .append(name).append(")\" >&2\n");
        w.append("    exit 127\n");
        w.append("fi\n");
        if (flags.contains("private-terminfo")) {
            w.append("# Sshd4a's own terminfo (share/terminfo) when it has an entry for $TERM\n");
            w.append("_ti=\"$BASE/share/terminfo\"\n");
            w.append("if [ -n \"${SSHD4A_TI:-}\" ] && [ \"$SSHD4A_TI\" != sys ]; then _ti=$SSHD4A_TI; fi\n");
            w.append("_c=$(printf %.1s \"$TERM\")\n");
            w.append("if [ \"${SSHD4A_TI:-}\" != sys ] && [ -r \"$_ti/$_c/$TERM\" ]; then\n");
            w.append("    export TERMINFO=\"$_ti\"\n");
            w.append("fi\n");
        }
        for (final String e : env.split("\\s+")) {
            if (!e.isEmpty()) {
                w.append("export ").append(e).append('\n');
            }
        }
        w.append("OPTS=${SSHD4A_").append(up).append("_OPTS-").append(defaultOpts).append("}\n");
        w.append("if [ -n \"${SSHD4A_DEBUG:-}\" ]; then\n");
        w.append("    LOG=\"$BASE/tmp/launcher.log\"\n");
        w.append("    echo \"== $(date) ").append(name)
         .append(" uid=$(id -u) TERM=$TERM TERMINFO=${TERMINFO:-unset} opts=[$OPTS] args=[$*] sh=$0\" >> \"$LOG\" 2>/dev/null\n");
        w.append("    \"$REAL\" $OPTS \"$@\"\n");
        w.append("    rc=$?\n");
        w.append("    echo \"   ").append(name).append(" exit=$rc\" >> \"$LOG\" 2>/dev/null\n");
        w.append("    exit $rc\n");
        w.append("fi\n");
        w.append("exec \"$REAL\" $OPTS \"$@\"\n");
        return w.toString();
    }

    /** Snapshot of the Termux installation, as shell variable assignments. */
    @NonNull
    private static String termuxInfo(@NonNull final Context context) {
        final android.content.pm.PackageManager pm = context.getPackageManager();
        try {
            final android.content.pm.PackageInfo pi = pm.getPackageInfo("com.termux", 0);
            String installer = "unknown";
            try {
                final String n = pm.getInstallSourceInfo("com.termux").getInstallingPackageName();
                if (n != null) {
                    installer = n;
                }
            } catch (@NonNull final Exception ignored) {
                // keep "unknown"
            }
            final String ver = pi.versionName != null ? pi.versionName.replace("'", "") : "unknown";
            return "TERMUX_INSTALLED=1\n"
                   + "TERMUX_VERSION='" + ver + "'\n"
                   + "TERMUX_SOURCE='" + installer.replace("'", "") + "'\n"
                   + "TERMUX_UID=" + pi.applicationInfo.uid + "\n";
        } catch (@NonNull final android.content.pm.PackageManager.NameNotFoundException e) {
            return "TERMUX_INSTALLED=0\n";
        }
    }

    /**
     * Run the per-role autostart scripts ({@code <home>/autostart.d/*}). Called
     * on every service start, after provisioning. Scripts are started detached,
     * in name order, via {@code sh <file>} (so no exec permission is needed),
     * with output appended to {@code <home>/autostart.log}.
     * MUST be called from a background thread.
     */
    public static void runAutostart(@NonNull final Context context,
                                    @NonNull final String userHomePath) {
        final boolean needRoot =
                SshdSettings.readAuthorizedUser(context, SshdSettings.ROLE_ROOT) != null;
        final boolean needShell =
                SshdSettings.readAuthorizedUser(context, SshdSettings.ROLE_SHELL) != null;

        if (needRoot || needShell) {
            final StringBuilder sc = new StringBuilder();
            if (needRoot) {
                final String d = ROOT_HOME + "/" + AUTOSTART_DIR_NAME;
                sc.append("for f in '").append(d).append("'/*; do [ -f \"$f\" ] && ")
                  .append("( sh \"$f\" >> '").append(ROOT_HOME).append("/autostart.log' 2>&1 </dev/null & ); done\n");
            }
            if (needShell) {
                final String d = SHELL_HOME + "/" + AUTOSTART_DIR_NAME;
                sc.append("su 2000 <<'SSHD4A_AUTO_EOF'\n");
                sc.append("for f in '").append(d).append("'/*; do [ -f \"$f\" ] && ")
                  .append("( sh \"$f\" >> '").append(SHELL_HOME).append("/autostart.log' 2>&1 </dev/null & ); done\n");
                sc.append("SSHD4A_AUTO_EOF\n");
            }
            // explicit 0: the last `[ -f ] && ...` of an empty folder would otherwise leave status 1
            sc.append("exit 0\n");
            final boolean ok = runAsSu(context, sc.toString());
            FileLogger.log(context, TAG, "runAutostart|root/shell|ok=" + ok);
        }

        // plain app user: in-process, no su involved
        try {
            final java.io.File home = new java.io.File(userHomePath);
            final java.io.File dir = new java.io.File(home, AUTOSTART_DIR_NAME);
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            final java.io.File[] files = dir.listFiles();
            if (files == null) {
                return;
            }
            java.util.Arrays.sort(files);
            final java.io.File log = new java.io.File(home, "autostart.log");
            for (final java.io.File f : files) {
                if (!f.isFile()) {
                    continue;
                }
                new ProcessBuilder("/system/bin/sh", f.getPath())
                        .directory(home)
                        .redirectErrorStream(true)
                        .redirectOutput(ProcessBuilder.Redirect.appendTo(log))
                        .start();
                FileLogger.log(context, TAG, "runAutostart|user|started " + f.getName());
            }
        } catch (@NonNull final Exception e) {
            Log.w(TAG, "runAutostart|user failed", e);
            FileLogger.log(context, TAG, "runAutostart|user failed|" + e);
        }
    }

    /** Exit status and combined stdout/stderr of a script run via su. */
    static final class SuResult {
        final int exit;
        @NonNull
        final String output;

        SuResult(final int exit, @NonNull final String output) {
            this.exit = exit;
            this.output = output;
        }
    }

    /**
     * Like {@link #runAsSu} but returns the output. {@code exit == -1} means su could not
     * be run at all (no su binary, or root access denied).
     * MUST be called from a background thread.
     */
    @NonNull
    static SuResult runAsSuCapture(@NonNull final Context context,
                                   @NonNull final String script) {
        try {
            final Process process = new ProcessBuilder(SuLocator.command())
                    .redirectErrorStream(true)
                    .start();
            try (OutputStream os = process.getOutputStream()) {
                os.write(script.getBytes(StandardCharsets.UTF_8));
                os.flush();
            }
            final String output;
            try (InputStream is = process.getInputStream()) {
                output = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            }
            final int exit = process.waitFor();
            FileLogger.log(context, TAG, "runAsSuCapture|exit=" + exit + "|output=" + output);
            return new SuResult(exit, output);
        } catch (@NonNull final IOException e) {
            FileLogger.log(context, TAG, "runAsSuCapture|IOException|" + e);
            return new SuResult(-1, "su failed: " + e);
        } catch (@NonNull final InterruptedException e) {
            Thread.currentThread().interrupt();
            return new SuResult(-1, "interrupted");
        }
    }

    private RootProvisioner() {
    }

    /**
     * Ensure the shared home directories exist, if (and only if) the "root"
     * and/or "shell" role currently has credentials configured.
     * Runs `su` synchronously - MUST be called from a background thread.
     *
     * @param context Current context
     *
     * @return {@code true} on success or if nothing needed to be done;
     *         {@code false} if provisioning was needed but failed
     */
    public static boolean provisionIfNeeded(@NonNull final Context context) {
        final boolean needRoot =
                SshdSettings.readAuthorizedUser(context, SshdSettings.ROLE_ROOT) != null;
        final boolean needShell =
                SshdSettings.readAuthorizedUser(context, SshdSettings.ROLE_SHELL) != null;

        Log.i(TAG, "provisionIfNeeded|ENTER|needRoot=" + needRoot + "|needShell=" + needShell);
        FileLogger.log(context, TAG, "provisionIfNeeded|ENTER|needRoot=" + needRoot
                                     + "|needShell=" + needShell);

        if (!needRoot && !needShell) {
            // nothing configured -> nothing to provision, and no need to ever invoke su
            return true;
        }

        final StringBuilder script = new StringBuilder();
        script.append("echo SSHD4A_STEP mkdir_base\n");
        script.append("mkdir -p '").append(BIN_DIR).append("' '").append(ETC_DIR)
              .append("' '").append(TMP_DIR).append("'\n");
        script.append("chmod 755 '").append(BASE_DIR).append("' '")
              .append(BIN_DIR).append("' '").append(ETC_DIR).append("'\n");
        final String suPath = SuLocator.find();
        if (suPath != null) {
            final String quotedSu = SuLocator.shellQuote(suPath);
            script.append("printf '%s\\n' ").append(quotedSu).append(" > '")
                  .append(ETC_DIR).append("/su-path'\n");
            script.append("chmod 644 '").append(ETC_DIR).append("/su-path'\n");
            // Use a symlink rather than an app-generated executable script.
            script.append("ln -sf ").append(quotedSu).append(" '")
                  .append(BIN_DIR).append("/su'\n");
        } else {
            script.append("rm -f '").append(ETC_DIR).append("/su-path' '")
                  .append(BIN_DIR).append("/su'\n");
        }
        // Real /tmp equivalent - many unix tools (tmux, various daemons/sockets)
        // assume it exists and fail cryptically otherwise ("no suitable socket
        // path" etc. - Android has no /tmp at all). Sticky bit (the leading 1),
        // same as a real /tmp, so root and shell (different uids) can both
        // create their own tmux-$UID/whatever subdirs here without being able
        // to delete each other's.
        script.append("chmod 1777 '").append(TMP_DIR).append("'\n");
        script.append("rm -f '").append(TMUX_SOCK_OLD).append("'\n");

        // Common config sourced by BOTH rc-root and rc-shell (real-Linux style
        // /etc/bash.bashrc equivalent) - aliases/settings shared by every
        // privileged role. Seeded once with a starter example; never
        // overwritten afterward so the user's own edits stick (same pattern
        // as pkg-repos.list below).
        script.append("if [ ! -e '").append(COMMON_RC).append("' ]; then\n");
        script.append("  cat > '").append(COMMON_RC).append("' <<'SSHD4A_RC_EOF'\n");
        script.append("# Sshd4a extented - shared config for ALL privileged roles (root + shell).\n");
        script.append("# Sourced by both etc/rc-root and etc/rc-shell before their own per-role\n");
        script.append("# settings (home dir, prompt) are applied. Edit freely - never overwritten\n");
        script.append("# by the app once this file exists.\n");
        script.append("alias ll='ls -la'\n");
        script.append("alias la='ls -A'\n");
        script.append("SSHD4A_RC_EOF\n");
        script.append("  chmod 644 '").append(COMMON_RC).append("'\n");
        script.append("fi\n");

        // Shared tmux config (one file for both root and shell, per user's request -
        // real-Linux /etc/tmux.conf equivalent). Seeded once, then left alone.
        script.append("if [ ! -e '").append(TMUX_CONF).append("' ]; then\n");
        script.append("  cat > '").append(TMUX_CONF).append("' <<'SSHD4A_RC_EOF'\n");
        script.append("# Sshd4a extented - shared tmux config for ALL privileged roles.\n");
        script.append("# Loaded explicitly (via -f) by the 'tmux' alias in etc/rc-root and\n");
        script.append("# etc/rc-shell - edit freely, never overwritten by the app.\n");
        script.append("set -g mouse on\n");
        script.append("SSHD4A_RC_EOF\n");
        script.append("  chmod 644 '").append(TMUX_CONF).append("'\n");
        script.append("fi\n");

        // Same idea, but per-role - lets you have a different alias/PS1/whatever
        // for root vs shell specifically, on top of the shared common file above.
        // Sourced near the end of rc-root/rc-shell (see below), so it can override
        // anything the app itself set, and persists across every provisioning run
        // exactly like bashrc-common does.
        if (needRoot) {
            script.append("if [ ! -e '").append(CUSTOM_ROOT).append("' ]; then\n");
            script.append("  cat > '").append(CUSTOM_ROOT).append("' <<'SSHD4A_RC_EOF'\n");
            script.append("# Sshd4a extented - your OWN settings for the root role specifically.\n");
            script.append("# Sourced near the end of etc/rc-root (after PATH/PS1/HOME are set, before\n");
            script.append("# handing off to bash) - never overwritten by the app once this exists.\n");
            script.append("SSHD4A_RC_EOF\n");
            script.append("  chmod 644 '").append(CUSTOM_ROOT).append("'\n");
            script.append("fi\n");
        }
        if (needShell) {
            script.append("if [ ! -e '").append(CUSTOM_SHELL).append("' ]; then\n");
            script.append("  cat > '").append(CUSTOM_SHELL).append("' <<'SSHD4A_RC_EOF'\n");
            script.append("# Sshd4a extented - your OWN settings for the shell (ADB) role specifically.\n");
            script.append("# Sourced near the end of etc/rc-shell (after PATH/PS1/HOME are set, before\n");
            script.append("# handing off to bash) - never overwritten by the app once this exists.\n");
            script.append("SSHD4A_RC_EOF\n");
            script.append("  chown 2000:2000 '").append(CUSTOM_SHELL).append("'\n");
            script.append("  chmod 644 '").append(CUSTOM_SHELL).append("'\n");
            script.append("fi\n");
        }

        if (needRoot) {
            script.append("echo SSHD4A_STEP mkdir_root_home\n");
            script.append("mkdir -p '").append(ROOT_HOME).append("'\n");
            // 701, not 700: dropbear itself tries to chdir() here BEFORE su
            // escalation happens (still the unprivileged app uid at that
            // point) - execute-only for "other" lets that succeed (so the
            // session starts in the right cwd from the very start, no rc-file
            // tricks needed) while still blocking listing (no r) or writing
            // (no w) by anyone but root.
            script.append("chmod 701 '").append(ROOT_HOME).append("'\n");
            // $ENV startup file for plain sh, and --rcfile for bash (see
            // su-login-shell.c) - lives here (not in the app's own private files
            // dir) because that dir's SELinux per-app category blocks the "shell"
            // uid regardless of unix permissions; /data/local/tmp isn't subject
            // to that restriction. World readable is fine, no secrets in it.
            script.append("echo SSHD4A_STEP write_rc_root\n");
            script.append("cat > '").append(RC_ROOT).append("' <<'SSHD4A_RC_EOF'\n");
            script.append(". '").append(COMMON_RC).append("' 2>/dev/null\n");
            script.append(". '").append(RC_LIB).append("' 2>/dev/null\n");
            script.append("cd '").append(ROOT_HOME).append("' 2>/dev/null\n");
            script.append("export HOME='").append(ROOT_HOME).append("'\n");
            script.append("export TMPDIR='").append(TMP_DIR).append("'\n");
            script.append("export TMUX_TMPDIR='").append(TMP_DIR).append("'\n");
            script.append("export TERMINFO=/system/usr/share/terminfo\n");
            script.append("alias tmux=\"'").append(BIN_DIR).append("/tmux' -S '")
                  .append(TMUX_SOCK_ROOT).append("' -f '").append(TMUX_CONF).append("'\"\n");
            script.append("export HISTFILE=\"$HOME/.bash_history\"\n");
            script.append("export HISTSIZE=1000\n");
            script.append("export HISTFILESIZE=2000\n");
            script.append("case \":$PATH:\" in *':").append(WRAP_DIR).append(":'*) ;; *) export PATH=\"")
                  .append(WRAP_DIR).append(":$PATH:").append(BIN_DIR).append("\" ;; esac\n");
            script.append("case \":$PATH:\" in *':/product/bin:'*) ;; *) export PATH=\"")
                  .append(SuLocator.ANDROID_SYSTEM_PATH).append(":$PATH\" ;; esac\n");
            script.append("export PS1='$PWD # '\n");
            script.append(". '").append(CUSTOM_ROOT).append("' 2>/dev/null\n");
            appendBashHandoff(script, RC_ROOT);
            script.append("SSHD4A_RC_EOF\n");
            script.append("chmod 644 '").append(RC_ROOT).append("'\n");
        }
        if (needShell) {
            script.append("echo SSHD4A_STEP mkdir_shell_home\n");
            script.append("mkdir -p '").append(SHELL_HOME).append("'\n");
            // Owned by root:root by default (created via su) - the real "shell" uid (2000)
            // can't cd/write there otherwise, even after correctly escalating via su.
            script.append("chown 2000:2000 '").append(SHELL_HOME).append("'\n");
            // see the ROOT_HOME comment above - same reasoning.
            script.append("chmod 701 '").append(SHELL_HOME).append("'\n");
            script.append("echo SSHD4A_STEP write_rc_shell\n");
            script.append("cat > '").append(RC_SHELL).append("' <<'SSHD4A_RC_EOF'\n");
            script.append(". '").append(COMMON_RC).append("' 2>/dev/null\n");
            script.append(". '").append(RC_LIB).append("' 2>/dev/null\n");
            // Nested `su` from inside a shell-role session: the root sh it spawns
            // inherits ENV=rc-shell and would otherwise get shell's prompt, home and
            // tmux socket while being uid 0. Detect that and apply the root profile.
            script.append("if [ \"$(id -u 2>/dev/null)\" = 0 ] && [ -f '").append(RC_ROOT).append("' ]; then\n");
            script.append("  unset SSHD4A_SHELL_UPGRADED\n");
            script.append("  . '").append(RC_ROOT).append("'\n");
            script.append("else\n");
            script.append("cd '").append(SHELL_HOME).append("' 2>/dev/null\n");
            script.append("export HOME='").append(SHELL_HOME).append("'\n");
            script.append("export TMPDIR='").append(TMP_DIR).append("'\n");
            script.append("export TMUX_TMPDIR='").append(TMP_DIR).append("'\n");
            script.append("export TERMINFO=/system/usr/share/terminfo\n");
            script.append("alias tmux=\"'").append(BIN_DIR).append("/tmux' -S '")
                  .append(TMUX_SOCK_SHELL).append("' -f '").append(TMUX_CONF).append("'\"\n");
            script.append("export HISTFILE=\"$HOME/.bash_history\"\n");
            script.append("export HISTSIZE=1000\n");
            script.append("export HISTFILESIZE=2000\n");
            script.append("case \":$PATH:\" in *':").append(WRAP_DIR).append(":'*) ;; *) export PATH=\"")
                  .append(WRAP_DIR).append(":$PATH:").append(BIN_DIR).append("\" ;; esac\n");
            script.append("case \":$PATH:\" in *':/product/bin:'*) ;; *) export PATH=\"")
                  .append(SuLocator.ANDROID_SYSTEM_PATH).append(":$PATH\" ;; esac\n");
            script.append("export PS1='$PWD şҥ '\n");
            script.append(". '").append(CUSTOM_SHELL).append("' 2>/dev/null\n");
            appendBashHandoff(script, RC_SHELL);
            script.append("fi\n");
            script.append("SSHD4A_RC_EOF\n");
            script.append("chmod 644 '").append(RC_SHELL).append("'\n");
            // pre-create + chown the history file - bash creates it lazily itself
            // otherwise, as root (from THIS script), which the real shell uid then
            // can't write to.
            script.append("touch '").append(SHELL_HOME).append("/.bash_history'\n");
            script.append("chown 2000:2000 '").append(SHELL_HOME).append("/.bash_history'\n");
        }

        script.append("echo SSHD4A_STEP verify\n");
        script.append("ls -la '").append(BASE_DIR).append("' '").append(ETC_DIR).append("'\n");

        // pkg manager - written unconditionally whenever this whole block runs (i.e. whenever
        // at least root or shell is configured), regardless of which specific role triggered it.
        script.append("echo SSHD4A_STEP write_pkg\n");
        script.append("cat > '").append(PKG_SCRIPT).append("' <<'SSHD4A_PKG_EOF'\n");
        script.append(readAsset(context, "pkg"));
        script.append("SSHD4A_PKG_EOF\n");
        script.append("chmod 755 '").append(PKG_SCRIPT).append("'\n");
        script.append("mkdir -p '").append(PKG_CACHE_DIR).append("'\n");
        // Root and the shell role (uid/gid 2000) both need to refresh the shared index.
        // Keep the rest of etc/ root-owned and non-writable by shell.
        script.append("chown 0:2000 '").append(PKG_CACHE_DIR).append("'\n");
        script.append("chmod 2775 '").append(PKG_CACHE_DIR).append("'\n");
        // seed the default repo once - idempotent, never overwrites repos the user has since
        // added/removed via `pkg repo add/remove`.
        script.append("if [ ! -e '").append(PKG_REPOS_FILE).append("' ]; then\n");
        script.append("  echo '").append(DEFAULT_PKG_REPO).append("' > '")
              .append(PKG_REPOS_FILE).append("'\n");
        script.append("fi\n");
        script.append("chown 0:2000 '").append(PKG_REPOS_FILE).append("'\n");
        script.append("chmod 664 '").append(PKG_REPOS_FILE).append("'\n");

        // sshd4a CLI + version - always regenerated (infrastructure, not user
        // customization), same reasoning as rc-root/rc-shell.
        script.append("echo SSHD4A_STEP write_sshd4a_cli\n");
        script.append("echo '").append(BuildConfig.VERSION_NAME)
              .append(" (").append(BuildConfig.VERSION_CODE).append(")' > '")
              .append(APP_VERSION_FILE).append("'\n");
        script.append("chmod 644 '").append(APP_VERSION_FILE).append("'\n");
        script.append("cat > '").append(SSHD4A_CLI_SCRIPT).append("' <<'SSHD4A_CLI_EOF'\n");
        script.append(readAsset(context, "sshd4a"));
        script.append("SSHD4A_CLI_EOF\n");
        script.append("chmod 755 '").append(SSHD4A_CLI_SCRIPT).append("'\n");
        // short "version" alias - a separate tiny script rather than a shell
        // alias, so it also works from ssh's one-shot command form
        // (ssh user@host version), not just inside an interactive session.
        script.append("cat > '").append(VERSION_SCRIPT).append("' <<'SSHD4A_CLI_EOF'\n");
        script.append("#!/system/bin/sh\n");
        script.append("exec /system/bin/sh '").append(SSHD4A_CLI_SCRIPT).append("' --version\n");
        script.append("SSHD4A_CLI_EOF\n");
        script.append("chmod 755 '").append(VERSION_SCRIPT).append("'\n");

        // ---- 1.13.2.29 additions ----
        script.append("echo SSHD4A_STEP write_extras\n");
        final int appUid = context.getApplicationInfo().uid;

        // rc-lib: su-switching function + help - always regenerated, sourced by
        // rc-root / rc-shell / rc-user.
        script.append("cat > '").append(RC_LIB).append("' <<'SSHD4A_LIB_EOF'\n");
        script.append("# Sshd4a extented - shared functions (regenerated on every provisioning run).\n");
        script.append("# su            -> root          su root|r\n");
        script.append("# su shell|s    -> shell (2000)\n");
        script.append("# su user|u     -> the app's own uid (sandbox)\n");
        script.append("# anything else is passed to the system su unchanged (e.g. su 0).\n");
        script.append("su() {\n");
        script.append("  case \"$1\" in\n");
        script.append("    ''|root|r)  SSHD4A_SHELL_UPGRADED= ENV='").append(RC_ROOT)
              .append("' command su ;;\n");
        script.append("    shell|s)    SSHD4A_SHELL_UPGRADED= ENV='").append(RC_SHELL)
              .append("' command su -g 2000 -G 3003 2000 ;;\n");
        script.append("    2000)       shift; SSHD4A_SHELL_UPGRADED= ENV='").append(RC_SHELL)
              .append("' command su -g 2000 -G 3003 2000 \"$@\" ;;\n");
        script.append("    user|u)     SSHD4A_SHELL_UPGRADED= ENV='").append(RC_USER)
              .append("' command su ").append(appUid).append(" sh ;;\n");
        script.append("    *)          command su \"$@\" ;;\n");
        script.append("  esac\n");
        script.append("}\n");
        script.append("ver() { /system/bin/sh '").append(SSHD4A_CLI_SCRIPT)
              .append("' --version \"$@\"; }\n");
        script.append("help() { /system/bin/sh '").append(SSHD4A_CLI_SCRIPT)
              .append("' help \"$@\"; }\n");
        script.append("SSHD4A_LIB_EOF\n");
        script.append("chmod 644 '").append(RC_LIB).append("'\n");

        // rc-user: profile for the plain app-sandbox user (read via $ENV by sh).
        script.append("cat > '").append(RC_USER).append("' <<'SSHD4A_USERRC_EOF'\n");
        script.append(". '").append(RC_LIB).append("' 2>/dev/null\n");
        script.append("case \":$PATH:\" in *':").append(WRAP_DIR).append(":'*) ;; *) export PATH=\"")
              .append(WRAP_DIR).append(":$PATH:").append(BIN_DIR).append("\" ;; esac\n");
        script.append("case \":$PATH:\" in *':/product/bin:'*) ;; *) export PATH=\"")
              .append(SuLocator.ANDROID_SYSTEM_PATH).append(":$PATH\" ;; esac\n");
        script.append("export TMPDIR='").append(TMP_DIR).append("'\n");
        script.append("export TMUX_TMPDIR='").append(TMP_DIR).append("'\n");
        script.append("export TERMINFO=/system/usr/share/terminfo\n");
        script.append("alias tmux=\"'").append(BIN_DIR).append("/tmux' -S '").append(TMUX_SOCK_USER)
              .append("' -f '").append(TMUX_CONF).append("'\"\n");
        script.append("export PS1='$PWD $ '\n");
        script.append("[ -r \"$HOME/.shrc-user\" ] && . \"$HOME/.shrc-user\"\n");
        script.append("SSHD4A_USERRC_EOF\n");
        script.append("chmod 644 '").append(RC_USER).append("'\n");

        // env: for external terminals/apps ( . etc/env ) - PATH only, deliberately
        // does not touch TMPDIR/TERMINFO/HOME so it cannot break e.g. Termux.
        script.append("cat > '").append(ENV_FILE).append("' <<'SSHD4A_ENV_EOF'\n");
        script.append("# Sshd4a extented - environment for external terminals/apps.\n");
        script.append("# Use:  . ").append(ENV_FILE).append("\n");
        script.append("SSHD4A_BASE='").append(BASE_DIR).append("'; export SSHD4A_BASE\n");
        script.append("case \":$PATH:\" in *':").append(WRAP_DIR).append(":'*) ;; *) PATH=\"")
              .append(WRAP_DIR).append(":$PATH:").append(BIN_DIR).append("\"; export PATH ;; esac\n");
        script.append("SSHD4A_ENV_EOF\n");
        script.append("chmod 644 '").append(ENV_FILE).append("'\n");

        // Termux: info snapshot (from PackageManager), login profile, commands.
        script.append("cat > '").append(TERMUX_INFO).append("' <<'SSHD4A_INFO_EOF'\n");
        script.append(termuxInfo(context));
        script.append("SSHD4A_INFO_EOF\n");
        script.append("chmod 644 '").append(TERMUX_INFO).append("'\n");
        script.append("cat > '").append(RC_TERMUX).append("' <<'SSHD4A_TMXRC_EOF'\n");
        script.append(readAsset(context, "rc-termux"));
        script.append("SSHD4A_TMXRC_EOF\n");
        script.append("chmod 644 '").append(RC_TERMUX).append("'\n");
        script.append("cat > '").append(TERMUX_SCRIPT).append("' <<'SSHD4A_TMX_EOF'\n");
        script.append(readAsset(context, "termux"));
        script.append("SSHD4A_TMX_EOF\n");
        script.append("chmod 755 '").append(TERMUX_SCRIPT).append("'\n");
        script.append("cat > '").append(TMX_SCRIPT).append("' <<'SSHD4A_TMX_EOF'\n");
        script.append("#!/system/bin/sh\nexec '").append(TERMUX_SCRIPT).append("' \"$@\"\n");
        script.append("SSHD4A_TMX_EOF\n");
        script.append("chmod 755 '").append(TMX_SCRIPT).append("'\n");

        // ver / help one-shot scripts (work from `ssh host ver` too)
        script.append("cat > '").append(VER_SCRIPT).append("' <<'SSHD4A_CLI_EOF'\n");
        script.append("#!/system/bin/sh\nexec /system/bin/sh '").append(SSHD4A_CLI_SCRIPT).append("' --version\n");
        script.append("SSHD4A_CLI_EOF\n");
        script.append("chmod 755 '").append(VER_SCRIPT).append("'\n");
        script.append("cat > '").append(HELP_SCRIPT).append("' <<'SSHD4A_CLI_EOF'\n");
        script.append("#!/system/bin/sh\nexec /system/bin/sh '").append(SSHD4A_CLI_SCRIPT).append("' help \"$@\"\n");
        script.append("SSHD4A_CLI_EOF\n");
        script.append("chmod 755 '").append(HELP_SCRIPT).append("'\n");

        // listening port, for `sshd4a status`
        script.append("echo '").append(Prefs.getPort(Prefs.getSharedPreferences(context)))
              .append("' > '").append(ETC_DIR).append("/sshd-port'\n");
        script.append("chmod 644 '").append(ETC_DIR).append("/sshd-port'\n");

        // Own terminfo entries for mc. The static mc only finds terminfo via $TERMINFO, and the
        // system's xterm entries declare the mouse prefix as ESC[< (SGR), which makes mc 4.8.33
        // treat SGR clicks as X10 ones and type the rest into the command line. These entries are
        // the same xterm descriptions with kmous=ESC[M, which works with both X10 and SGR
        // terminals. Deliberately conservative: no extended capabilities and a plain
        // smcup/rmcup (without the "ESC[22;0;0t" title push/pop that modern xterm entries add -
        // KiTTY dropped the connection on it). Used only by the `mc` function in rc-lib.
        final String tiDir = BASE_DIR + "/share/terminfo/x";
        script.append("mkdir -p '").append(tiDir).append("'\n");
        for (final String ti : new String[]{"xterm", "xterm-256color"}) {
            try {
                final String b64 = android.util.Base64.encodeToString(
                        readAssetBytes(context, "ti-" + ti), android.util.Base64.NO_WRAP);
                script.append("base64 -d > '").append(tiDir).append('/').append(ti)
                      .append("' <<'SSHD4A_TI_EOF'\n").append(b64).append("\nSSHD4A_TI_EOF\n");
            } catch (@NonNull final IOException e) {
                Log.w(TAG, "terminfo asset " + ti + " missing", e);
            }
        }
        script.append("chmod 755 '").append(BASE_DIR).append("/share' '").append(BASE_DIR)
              .append("/share/terminfo' '").append(tiDir).append("'\n");
        script.append("chmod 644 '").append(tiDir).append("'/*\n");

        // launcher wrappers (assets/launchers.conf) and sudo
        script.append("mkdir -p '").append(WRAP_DIR).append("'\n");
        script.append("chmod 755 '").append(WRAP_DIR).append("'\n");
        try {
            for (final String line : readAsset(context, "launchers.conf").split("\n")) {
                final String l = line.trim();
                if (l.isEmpty() || l.startsWith("#")) {
                    continue;
                }
                final String[] f = l.split("\\|", -1);
                if (f.length < 3 || f[0].trim().isEmpty()) {
                    continue;
                }
                final String name = f[0].trim();
                final String file = WRAP_DIR + "/" + name;
                script.append("cat > '").append(file).append("' <<'SSHD4A_LAUNCH_EOF'\n")
                      .append(launcherScript(name, f[1].trim(), f[2].trim(),
                                             f.length > 3 ? f[3].trim() : ""))
                      .append("SSHD4A_LAUNCH_EOF\n");
                script.append("chmod 755 '").append(file).append("'\n");
            }
        } catch (@NonNull final Exception e) {
            Log.w(TAG, "launchers.conf not processed", e);
        }
        script.append("cat > '").append(SUDO_SCRIPT).append("' <<'SSHD4A_SUDO_EOF'\n");
        script.append(readAsset(context, "sudo"));
        script.append("SSHD4A_SUDO_EOF\n");
        script.append("chmod 755 '").append(SUDO_SCRIPT).append("'\n");

        // help text, in the app's UI language (Russian when the app locale is ru, else English)
        final String lang = context.getResources().getConfiguration().getLocales().get(0).getLanguage();
        script.append("cat > '").append(ETC_DIR).append("/help.txt' <<'SSHD4A_HELP_EOF'\n");
        script.append(readAsset(context, "ru".equals(lang) ? "help-ru" : "help-en"));
        script.append("SSHD4A_HELP_EOF\n");
        script.append("chmod 644 '").append(ETC_DIR).append("/help.txt'\n");

        // Give the bundled multicall ELF a path whose basename is `busybox`.
        // BusyBox dispatches applets from argv[0]; invoking it as libbusybox.so
        // produces "libbusybox.so: applet not found" instead of running wget/md5sum.
        script.append("mkdir -p '").append(BUSYBOX_DIR).append("'\n");
        script.append("ln -sf '").append(context.getApplicationInfo().nativeLibraryDir)
              .append("/libbusybox.so' '").append(BUSYBOX_DIR).append("/busybox'\n");
        // Short `busybox` command for every role. Never replaces a real busybox installed via pkg.
        script.append("if [ ! -e '").append(BIN_DIR).append("/busybox' ] || grep -q SSHD4A_BUSYBOX_WRAPPER '")
              .append(BIN_DIR).append("/busybox' 2>/dev/null; then\n");
        script.append("cat > '").append(BIN_DIR).append("/busybox' <<'SSHD4A_BB_EOF'\n");
        script.append("#!/system/bin/sh\n");
        script.append("# SSHD4A_BUSYBOX_WRAPPER - regenerated on every provisioning run\n");
        script.append("exec '").append(BUSYBOX_DIR).append("/busybox' \"$@\"\n");
        script.append("SSHD4A_BB_EOF\n");
        script.append("chmod 755 '").append(BIN_DIR).append("/busybox'\n");
        script.append("fi\n");

        // A bare `bash` (our bin/bash, used when /system/bin/bash does not exist) does not read
        // $ENV, only ~/.bashrc - so without this the aliases/prompt/su function never load.
        // Only (re)written if absent or generated by us (a user-edited one is left alone).
        if (needRoot) {
            appendBashrc(script, ROOT_HOME, RC_ROOT, false);
        }
        if (needShell) {
            appendBashrc(script, SHELL_HOME, RC_SHELL, true);
        }

        // per-role autostart folders (scripts run when the service starts)
        if (needRoot) {
            script.append("mkdir -p '").append(ROOT_HOME).append('/').append(AUTOSTART_DIR_NAME).append("'\n");
            script.append("chmod 700 '").append(ROOT_HOME).append('/').append(AUTOSTART_DIR_NAME).append("'\n");
        }
        if (needShell) {
            script.append("mkdir -p '").append(SHELL_HOME).append('/').append(AUTOSTART_DIR_NAME).append("'\n");
            script.append("chown 2000:2000 '").append(SHELL_HOME).append('/').append(AUTOSTART_DIR_NAME).append("'\n");
            script.append("chmod 700 '").append(SHELL_HOME).append('/').append(AUTOSTART_DIR_NAME).append("'\n");
        }

        script.append("echo SSHD4A_STEP done\n");
        script.append("exit\n");

        final boolean ok = runAsSu(context, script.toString());
        Log.i(TAG, "provisionIfNeeded|DONE|needRoot=" + needRoot
                   + "|needShell=" + needShell
                   + "|ok=" + ok);
        FileLogger.log(context, TAG, "provisionIfNeeded|DONE|needRoot=" + needRoot
                                     + "|needShell=" + needShell
                                     + "|ok=" + ok);
        return ok;
    }

    /**
     * Pipe {@code script} into an interactively-spawned `su` process' stdin -
     * the most broadly-compatible way to run root commands from Java, since it
     * doesn't depend on whichever `su -c`/positional argument style that
     * particular su binary supports.
     *
     * @return {@code true} if su exited with status 0
     */
    private static boolean runAsSu(@NonNull final Context context,
                                   @NonNull final String script) {
        try {
            final Process process = new ProcessBuilder(SuLocator.command())
                    .redirectErrorStream(true)
                    .start();

            try (OutputStream os = process.getOutputStream()) {
                os.write(script.getBytes(StandardCharsets.UTF_8));
                os.flush();
            }

            final String output;
            try (InputStream is = process.getInputStream()) {
                output = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            }

            final int exit = process.waitFor();
            if (exit != 0) {
                Log.w(TAG, "runAsSu|exit=" + exit + "|output=" + output);
            } else if (BuildConfig.DEBUG) {
                Log.d(TAG, "runAsSu|exit=0|output=" + output);
            }
            FileLogger.log(context, TAG, "runAsSu|exit=" + exit + "|output=" + output);
            return exit == 0;

        } catch (@NonNull final IOException e) {
            Log.w(TAG, "runAsSu|failed - no su binary, or root access denied", e);
            FileLogger.log(context, TAG, "runAsSu|IOException|" + e);
            return false;
        } catch (@NonNull final InterruptedException e) {
            Thread.currentThread().interrupt();
            Log.w(TAG, "runAsSu|interrupted", e);
            FileLogger.log(context, TAG, "runAsSu|InterruptedException|" + e);
            return false;
        }
    }
}
