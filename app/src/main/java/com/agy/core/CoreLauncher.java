package com.agy.core;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.agy.runtime.RuntimeManager;
import com.agy.util.ProcessUtils;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** Installs (phase 1 + phase 2) then launches the patched core process. */
public final class CoreLauncher {

    private static final String TAG = "CoreLauncher";
    private static final int SIGTERM = 15;

    private CoreLauncher() {
    }

    /**
     * Gracefully terminate any leftover orphan core processes from previous
     * sessions (SIGTERM first so conversations/state flush cleanly to disk,
     * falling back to SIGKILL only after a grace period).
     */
    public static void killOrphanCoreProcesses() {
        List<Integer> pids = findOrphanCorePids();
        if (pids.isEmpty()) {
            return;
        }
        // Step 1: send SIGTERM so language_server can flush conversations/DB cleanly.
        for (int pid : pids) {
            try {
                Log.w(TAG, "Sending SIGTERM to orphan core process (PID " + pid + ")");
                android.os.Process.sendSignal(pid, SIGTERM);
            } catch (Exception ignored) {
            }
        }
        long deadline = System.currentTimeMillis() + 1500;
        while (System.currentTimeMillis() < deadline) {
            if (findOrphanCorePids().isEmpty()) {
                return;
            }
            ProcessUtils.sleep(100);
        }
        // Step 2: force-kill any stubborn survivors.
        List<Integer> survivors = findOrphanCorePids();
        for (int pid : survivors) {
            try {
                Log.w(TAG, "Force-killing stubborn orphan core process (PID " + pid + ")");
                android.os.Process.sendSignal(pid, android.os.Process.SIGNAL_KILL);
            } catch (Exception ignored) {
            }
        }
        if (!survivors.isEmpty()) {
            ProcessUtils.sleep(200);
        }
    }

    private static boolean isAllDigits(String s) {
        if (s == null || s.isEmpty()) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    private static List<Integer> findOrphanCorePids() {
        List<Integer> result = new ArrayList<>();
        int myPid = android.os.Process.myPid();
        File procDir = new File("/proc");
        File[] entries = procDir.listFiles();
        if (entries == null) {
            return result;
        }
        byte[] buf = new byte[512];
        for (File entry : entries) {
            String name = entry.getName();
            if (!isAllDigits(name)) {
                continue;
            }
            try {
                int pid = Integer.parseInt(name);
                if (pid == myPid) {
                    continue;
                }
                File cmdlineFile = new File(entry, "cmdline");
                if (!cmdlineFile.canRead()) {
                    continue;
                }
                int n;
                try (FileInputStream fis = new FileInputStream(cmdlineFile)) {
                    n = fis.read(buf);
                }
                if (n > 0) {
                    String cmdline = new String(buf, 0, n);
                    if (cmdline.contains("language_server") || cmdline.contains("liblanguage_server")) {
                        result.add(pid);
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return result;
    }

    public static Process launch(RuntimeManager runtime, File filesDir) throws IOException {
        // Pre-flight: gracefully stop any orphan core instances to release the fixed loopback port
        killOrphanCoreProcesses();

        // Phase 1 only: extract + verify the core (fail-closed, throws on
        // corruption) and return. Never wait on the ~90 MB bionic env here.
        runtime.installCore();
        // Phase 2: env toolchain + bridges on a daemon thread, deferred
        // by 3500ms to avoid peak disk I/O throttling during startup.
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override
            public void run() {
                runtime.installEnvInBackground();
            }
        }, 3500);
        ProcessBuilder pb = new ProcessBuilder(runtime.coreCommand());
        pb.directory(filesDir);
        pb.redirectErrorStream(true);
        runtime.applyEnvironment(pb);
        Process proc = pb.start();
        // Close stdin immediately (matching official desktop local mode) so
        // language_server never blocks waiting for metadata on stdin.
        try {
            proc.getOutputStream().close();
        } catch (Exception ignored) {
        }
        return proc;
    }
}
