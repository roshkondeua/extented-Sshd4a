/*
 * Login-shell helper for the "root" and "shell" login roles (see
 * docs/DESIGN-SPEC.md). Compiled TWICE, once per role, each time with a
 * different SSHD4A_SU_TARGET_UID (0 for root, 2000 for the ADB "shell" UID) -
 * see the two add_executable(libsuroot.so / libsushell.so) targets in
 * app/CMakeLists.txt.
 *
 * dropbear execve()'s this directly as `pw_shell` for that role's session:
 *   - with no extra args for an interactive login (ssh user@host)
 *   - with "-c <command>" for a non-interactive one (ssh user@host "cmd")
 *
 * WHY THIS IS A COMPILED EXECUTABLE, NOT A SHELL SCRIPT WRITTEN AT RUNTIME:
 * Android 10+ blocks execution of files an app wrote itself outside its own
 * signed APK content (confirmed by on-device testing: attempting to exec a
 * script placed under /data/local/tmp gave "bad interpreter: Permission
 * denied", even though its own writable-file permissions were fine, because
 * dropbear's forked child is still running as the app's own (unprivileged)
 * process at that point - su hasn't been invoked yet). Executables that ship
 * inside the APK's own nativeLibraryDir (i.e. anything matching "lib*.so"
 * that Gradle packages from src/main/cpp) are specifically exempt, since
 * they were installed as part of the signed package rather than written at
 * runtime - see also libscp.so/librsync.so/libsftp-server.so, which already
 * use this same trick for a different reason (fake "libEXE.so" command
 * names, see jni-dropbear.c: sshd4a_exe_to_lib).
 *
 * The su invocation uses the positional "su UID sh [-c cmd]" form rather
 * than "su -c cmd", since that's what was confirmed working on-device (some
 * su binaries - notably some 32-bit/older ones - don't support "-c" at all).
 *
 * WHY THE INTERACTIVE PATH DOESN'T USE "su UID sh -c '...'":
 * On-device testing showed that going through su's "-c" mode - even just to
 * chain a `cd` before an `exec sh` - loses the controlling terminal ("No
 * controlling tty" / "won't have full job control"), while a bare
 * interactive "su UID sh" (no -c at all) does NOT have this problem. su
 * apparently treats "-c" invocations as non-interactive and detaches from
 * the session/tty accordingly (likely a setsid() of its own), which we can't
 * control from our side once we've exec'd into it. So for the interactive
 * case we go back to the known-clean bare invocation, and get the `cd` into
 * the home dir a different way: via $ENV, the standard POSIX mechanism an
 * interactive shell uses to source a startup file on its own.
 *
 * WHY THE $ENV RC FILE LIVES UNDER /data/local/tmp/Sshd4a/etc, NOT THE APP'S
 * OWN PRIVATE FILES DIR:
 * Originally written by this binary itself into the app's private files/
 * dir. Worked fine for the "root" role (root bypasses both unix permissions
 * AND SELinux checks in practice, e.g. via an unconfined su domain), but the
 * real "shell" uid 2000 is a genuinely restricted SELinux domain and got
 * denied regardless of unix chmod - Android labels an app's private data
 * with a per-app SELinux category that only that app's own process may
 * access, independent of DAC permission bits. /data/local/tmp isn't part of
 * any app's private sandbox, so it isn't subject to that restriction. The rc
 * files are now pre-created there by RootProvisioner (which already runs as
 * root via su for the home-directory setup) - see RootProvisioner.java,
 * RC_ROOT/RC_SHELL - this binary just points $ENV at the appropriate one.
 */

#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

/* ---------------------------------------------------------------------------------------------
 * FINDING su (1.13.2.45):
 * The PATH of a dropbear child is short (no /product/bin, /system_ext/bin, /debug_ramdisk ...), and on
 * several builds (crDroid/LineageOS with Magisk, KernelSU, APatch) that is exactly where su lives, so a
 * bare execlp("su") found nothing and the root/shell login failed. We now try, in this order:
 *   1. the path published by provisioning in etc/su-path (first line, must be absolute + executable
 *      for THIS uid - the app's own - which is checked with access());
 *   2. a fixed list of well-known absolute locations;
 *   3. the old way, execlp("su") through $PATH.
 * Deliberately NOT done: scanning directories or mount points, and treating "magisk" as su - guessing
 * which file to hand a root login to is not something to automate.
 * The calling form stays "su UID sh [-c cmd]" (see above for why).
 * ------------------------------------------------------------------------------------------- */

#ifndef SSHD4A_SU_PATH_FILE
#define SSHD4A_SU_PATH_FILE "/data/local/tmp/Sshd4a/etc/su-path"
#endif

#ifndef SSHD4A_SU_TARGET_UID
#error "SSHD4A_SU_TARGET_UID must be defined at compile time (see app/CMakeLists.txt)"
#endif
#ifndef SSHD4A_HOME_DIR
#error "SSHD4A_HOME_DIR must be defined at compile time (see app/CMakeLists.txt)"
#endif
#ifndef SSHD4A_RC_FILE
#error "SSHD4A_RC_FILE must be defined at compile time (see app/CMakeLists.txt)"
#endif
#ifndef SSHD4A_DEBUG_LOG
#error "SSHD4A_DEBUG_LOG must be defined at compile time (see app/CMakeLists.txt)"
#endif
#ifndef SSHD4A_BIN_DIR
#error "SSHD4A_BIN_DIR must be defined at compile time (see app/CMakeLists.txt)"
#endif

#define SSHD4A_STRINGIFY(x) #x
#define SSHD4A_TOSTRING(x) SSHD4A_STRINGIFY(x)
#define SSHD4A_TARGET_UID_STR SSHD4A_TOSTRING(SSHD4A_SU_TARGET_UID)
/* SSHD4A_HOME_DIR / SSHD4A_RC_FILE are passed in already-quoted from CMake
 * (SSHD4A_HOME_DIR="/some/path"), used directly as string literals below -
 * NOT run through SSHD4A_TOSTRING (that's only for the numeric UID). */

/* Well-known su locations, most common first. All absolute; checked with access(X_OK). */
static const char *const su_candidates[] = {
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

static char su_from_file[512];

/* Returns an absolute path of an executable su, or NULL (then the caller falls back to $PATH). */
static const char *find_su(void) {
    FILE *f = fopen(SSHD4A_SU_PATH_FILE, "r");
    if (f != NULL) {
        char *got = fgets(su_from_file, sizeof(su_from_file), f);
        fclose(f);
        if (got != NULL) {
            su_from_file[strcspn(su_from_file, "\r\n")] = '\0';
            if (su_from_file[0] == '/' && access(su_from_file, X_OK) == 0) {
                return su_from_file;
            }
        }
    }
    for (size_t i = 0; i < sizeof(su_candidates) / sizeof(su_candidates[0]); i++) {
        if (access(su_candidates[i], X_OK) == 0) {
            return su_candidates[i];
        }
    }
    return NULL;
}

static void debug_log(const char *msg) {
    /* Written to the app's own private files dir - fine here, this is only
     * ever read back by the app's own process (via adb/su cat), never by
     * the "shell"-uid shell itself, so the SELinux per-app restriction that
     * bit us for the rc file above doesn't matter for this. */
    FILE *f = fopen(SSHD4A_DEBUG_LOG, "a");
    if (f == NULL) {
        return;
    }
    fprintf(f, "[su-login-shell uid=" SSHD4A_TARGET_UID_STR "] %s\n", msg);
    fclose(f);
}

int main(int argc, char **argv) {
    if (argc >= 2 && strcmp(argv[1], "-c") == 0) {
        /* Non-interactive: dropbear calls us as "<argv0> -c <command>".
         * No tty involved here, so su's own "-c" session handling doesn't
         * matter - chain the cd directly. */
        const char *cmd = (argc >= 3) ? argv[2] : "";
        debug_log("command-mode");
        char full_cmd[4096];
        snprintf(full_cmd, sizeof(full_cmd),
                 "cd '" SSHD4A_HOME_DIR "' 2>/dev/null; %s", cmd);
        const char *su = find_su();
        if (su != NULL) {
            debug_log(su);
            execl(su, "su", SSHD4A_TARGET_UID_STR, "sh", "-c", full_cmd, (char *) NULL);
            debug_log("exec of the located su FAILED, trying $PATH");
        }
        execlp("su", "su", SSHD4A_TARGET_UID_STR, "sh", "-c", full_cmd, (char *) NULL);

    } else {
        /* Interactive login: bare "su UID sh" - the ONE form confirmed, by
         * repeated on-device testing, to have neither tty/session issues
         * nor silent misbehaviour.
         *
         * IMPORTANT - HISTORY, so nobody re-tries any of this blindly:
         * - "su UID bash_path [flags...]" (any flags, or none at all) does
         *   NOT actually run bash as the shell - confirmed by testing:
         *   `su 0 /path/to/bash` escalates fine (whoami says root) but the
         *   PROMPT never changes - this su implementation's positional form
         *   only recognises known shell *names* (like "sh") that it looks
         *   up itself, and silently ignores an arbitrary file path,
         *   falling back to its own default shell instead. So this can
         *   never work, for any bash build, no matter how it's flagged.
         * - Going through su's "-c" mode instead (so we COULD pass an exec
         *   command) was tried earlier and loses the controlling tty
         *   ("No controlling tty"/"won't have full job control") - su
         *   appears to do something session-related internally for -c
         *   invocations specifically.
         *
         * The fix: never ask SU to run bash. Ask plain (bare, tty-safe) sh
         * to `exec` into bash itself, once it's already running - see the
         * rc file (SSHD4A_RC_FILE, written by RootProvisioner) sourced via
         * $ENV below, which ends with exactly that "exec bash-if-available"
         * step. A plain `exec` from within an already-interactive shell
         * doesn't create a new session or touch the controlling terminal,
         * so it doesn't have the tty problem the su-side "-c" does - and
         * since it happens *after* su, not *through* it, environment
         * variables the rc file exports (HOME, PATH, PS1, HISTFILE) survive
         * into bash untouched by whatever su itself does to the environment
         * before that point.
         *
         * "Starts in the right directory" is handled independently at the
         * permission level (RootProvisioner.java chmods home dirs 701, so
         * dropbear's own pre-escalation chdir() already succeeds before any
         * of this runs).
         */
        debug_log("interactive-mode, setenv ENV, about to exec bare su -> sh");
        setenv("ENV", SSHD4A_RC_FILE, 1);
        const char *su = find_su();
        if (su != NULL) {
            debug_log(su);
            execl(su, "su", SSHD4A_TARGET_UID_STR, "sh", (char *) NULL);
            debug_log("exec of the located su FAILED, trying $PATH");
        }
        execlp("su", "su", SSHD4A_TARGET_UID_STR, "sh", (char *) NULL);
    }

    /* execlp() only returns on failure. */
    debug_log("exec of su FAILED");
    fprintf(stderr, "su-login-shell(uid=" SSHD4A_TARGET_UID_STR "): exec of 'su' failed: %s\n",
            strerror(errno));
    fprintf(stderr, "  tried: " SSHD4A_SU_PATH_FILE ", the usual absolute locations, then $PATH (%s)\n",
            getenv("PATH") != NULL ? getenv("PATH") : "unset");
    fprintf(stderr, "  fix: put the absolute path of your su into " SSHD4A_SU_PATH_FILE " (first line)\n");
    return 127;
}
