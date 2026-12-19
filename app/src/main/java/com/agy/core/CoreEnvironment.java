package com.agy.core;

import android.app.ActivityManager;
import android.content.Context;
import android.util.Log;

import com.agy.runtime.RuntimeManager;

import java.io.File;
import java.util.Map;

/** Builds the environment for the glibc core child process. */
public final class CoreEnvironment {

    private static final String TAG = "CoreEnvironment";

    private CoreEnvironment() {
    }

    public static void apply(RuntimeManager rm, ProcessBuilder pb) {
        Context ctx = rm.appContext();
        File files = ctx.getFilesDir();
        File bin = rm.getBinDir();
        Map<String, String> env = pb.environment();
        // HOME is the app files dir and never a temp dir; it is stable across
        // builds so the core always finds $HOME/.gemini (token, config, chats).
        env.put("HOME", files.getAbsolutePath());
        env.put("TMPDIR", ctx.getCacheDir().getAbsolutePath());
        Log.i(TAG, "core env: HOME=" + files.getAbsolutePath()
                + " appDataDir=" + rm.getAppDataDir().getAbsolutePath()
                + " projectsDir=" + rm.getProjectsDir().getAbsolutePath()
                + " TMPDIR=" + ctx.getCacheDir().getAbsolutePath());
        env.put("SSL_CERT_FILE", rm.getCertFile().getAbsolutePath());
        env.put("CURL_CA_BUNDLE", rm.getCertFile().getAbsolutePath());
        env.put("GIT_SSL_CAINFO", rm.getCertFile().getAbsolutePath());
        String inheritedPath = env.get("PATH");
        env.put("PATH", bin.getAbsolutePath()
                + (inheritedPath == null || inheritedPath.isEmpty() ? "" : ":" + inheritedPath));
        // The core's PTY spawner uses $SHELL (or falls back to /bin/bash, which
        // does not exist on Android). Prefix bash is a Termux bionic binary whose
        // RUNPATH still names com.termux, so it needs $PREFIX/lib on
        // LD_LIBRARY_PATH. The glibc core must keep that variable unset, so
        // point SHELL at the runtime/bin/bash bridge: a /system/bin/sh script
        // that sets the bionic library path for the child only.
        File prefix = new File(files, com.agy.install.EnvPaths.PREFIX_DIR);
        File runtimeBash = new File(bin, "bash");
        if (runtimeBash.isFile() && runtimeBash.canExecute()) {
            env.put("SHELL", runtimeBash.getAbsolutePath());
        } else {
            env.put("SHELL", "/system/bin/sh");
        }
        // PTY children need a terminal type, and the bootstrap prefix ships the
        // terminfo database that resolves it.
        env.put("TERM", "xterm-256color");
        File terminfo = new File(prefix, "share/terminfo");
        if (terminfo.isDirectory()) {
            env.put("TERMINFO", terminfo.getAbsolutePath());
        }
        env.put("LANG", "C.UTF-8");
        env.put("LC_ALL", "C.UTF-8");

        // Go runtime memory & GC tuning for Android: dynamically cap heap based on
        // device RAM (~35%, clamped to 384-2048 MiB) to prevent LMK OOM kills while
        // keeping GC pauses low on high-memory devices.
        if (!env.containsKey("GOMEMLIMIT")) {
            long memLimitMiB = computeGoMemLimitMiB(ctx);
            env.put("GOMEMLIMIT", memLimitMiB + "MiB");
            Log.i(TAG, "tuned Go runtime: GOMEMLIMIT=" + memLimitMiB + "MiB GOGC=80");
        }
        if (!env.containsKey("GOGC")) {
            env.put("GOGC", "80");
        }

        // Pure-Go resolver keeps DNS independent of Android's missing /etc.
        String godebug = env.get("GODEBUG");
        env.put("GODEBUG", godebug == null || godebug.isEmpty()
                ? "netdns=go" : godebug + ",netdns=go");
        // Emits "ANTIGRAVITY_OPEN_URL: <url>" directly to stdout from language_server
        // so OpenUrlWatcher captures the auth URL and opens the external browser reliably.
        env.put("ANTIGRAVITY_VSCODE_HOST", "1");
        // Configure browser and desktop environment so core OAuth/open tools find the browser
        File xdgOpen = new File(bin, "xdg-open");
        env.put("BROWSER", xdgOpen.getAbsolutePath());
        env.put("DISPLAY", ":0");
        env.put("WAYLAND_DISPLAY", "wayland-0");
        env.put("XDG_CURRENT_DESKTOP", "X-Generic");
        env.put("XDG_DATA_DIRS", rm.getRuntimeDir().getAbsolutePath());
        env.put("XDG_DATA_HOME", new File(files, ".local/share").getAbsolutePath());
        env.put("XDG_CONFIG_HOME", new File(files, ".config").getAbsolutePath());
        // The glibc loader resolves libraries via --library-path; keep bionic's out of the way.
        env.remove("LD_LIBRARY_PATH");
        // Do NOT export LD_PRELOAD into the process environment!
        // liblse_compat.so is a GLIBC library; exporting it in env causes Bionic's
        // dynamic linker to crash when executing /system/bin/sh (xdg-open, bridges, termux).
        // RuntimeManager.coreCommand() already preloads it into language_server via the
        // glibc loader's CLI argument: --preload <path>/liblse_compat.so.
        env.remove("LD_PRELOAD");
    }

    private static long computeGoMemLimitMiB(Context context) {
        try {
            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                long totalMiB = mi.totalMem / (1024L * 1024L);
                if (totalMiB > 0) {
                    long target = (totalMiB * 35L) / 100L;
                    return Math.max(384L, Math.min(2048L, target));
                }
            }
        } catch (Exception ignored) {
        }
        return 768L;
    }
}
