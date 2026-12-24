package com.agy.runtime;

import android.content.Context;
import android.util.Log;

import com.agy.BuildConfig;
import com.agy.install.EnvInstaller;
import com.agy.update.CoreUpdater;
import com.agy.util.AssetUnpacker;
import com.agy.util.FileModeUtil;

import java.io.File;
import java.io.IOException;

/** Phase 1: extract + verify the core runtime and the web UI (fail-closed). */
public final class CoreInstaller {

    private static final String TAG = "CoreInstaller";

    private CoreInstaller() {
    }

    public static void installCore(RuntimeManager rm) {
        Context ctx = rm.appContext();
        File runtimeDir = rm.getRuntimeDir();
        boolean hotUpdatedCore = hasNewerHotUpdatedCore(rm);
        String expectedHash = getAssetManifestHash(ctx);
        boolean upToDate = hotUpdatedCore || isRuntimeUpToDate(rm, expectedHash);

        if (!upToDate) {
            Log.i(TAG, "extracting assets/runtime (first launch or runtime update)");
            try {
                wipe(rm, runtimeDir);
                AssetUnpacker.unpackTree(ctx.getAssets(), RuntimePaths.RUNTIME_ASSET, runtimeDir);
            } catch (IOException e) {
                throw new IllegalStateException(
                        "cannot unpack assets/runtime into " + runtimeDir
                                + ": " + e.getMessage(), e);
            }
            FileModeUtil.recursiveSetReadableExecutable(rm.getBinDir());
            FileModeUtil.recursiveSetReadableExecutable(rm.getLibDir());
            String manifestError = ManifestVerifier.verifyError(ctx, runtimeDir);
            if (manifestError != null) {
                throw new IllegalStateException(
                        "runtime integrity check failed: " + manifestError);
            }
            writeMarker(rm.getRuntimeDir(), RuntimePaths.RUNTIME_MARKER, expectedHash);
            writeMarker(rm.getRuntimeDir(), RuntimePaths.CORE_VERSION_MARKER, BuildConfig.CORE_VERSION);
        } else {
            Log.i(TAG, hotUpdatedCore
                    ? "preserving hot-updated official Google AGY core (v"
                        + CoreUpdater.getActiveCoreVersion(ctx) + ")"
                    : "runtime up to date (manifest hash matched); skipping extract");
        }
        if (!hotUpdatedCore && !isWebExtracted(rm)) {
            try {
                AssetUnpacker.unpackTree(ctx.getAssets(), RuntimePaths.WEB_ASSET, rm.getWebDir());
                writeMarker(rm.getWebDir(), RuntimePaths.WEB_MARKER);
            } catch (IOException e) {
                throw new IllegalStateException(
                        "cannot unpack assets/web into " + rm.getWebDir()
                                + ": " + e.getMessage(), e);
            }
        }
        // Exec bits are set once at extraction (and on every generated bridge), so
        // no recursive chmod is needed on a warm launch.
        rm.writeNetworkConfig();
        rm.startNetworkMonitor();
        OnboardingSeeder.seed(ctx, rm.getAppDataDir(), rm.getProjectsDir());
        // If the env prefix survived a previous launch, ShellBridgeInstaller.install()
        // already ensures fallback bridges & open-url shims in one pass (avoiding
        // duplicate shim writes on every warm launch).
        if (EnvInstaller.isInstalled(ctx)) {
            ShellBridgeInstaller.install(rm);
        } else {
            ShellBridgeInstaller.installFallbackBridges(rm.getBinDir(), ctx);
            ShellBridgeInstaller.installOpenUrlShims(rm.getBinDir(), ctx);
        }
    }

    /**
     * Returns true when a newer official Google AGY core + web bundle was
     * hot-updated on-device (version > BuildConfig.CORE_VERSION) and all
     * required binaries/web files are intact, preventing CoreInstaller from
     * downgrading it back to the older APK-bundled core.
     */
    private static boolean hasNewerHotUpdatedCore(RuntimeManager rm) {
        File coreVerFile = new File(rm.getRuntimeDir(), RuntimePaths.CORE_VERSION_MARKER);
        File core = new File(rm.getBinDir(), RuntimePaths.CORE_NAME);
        File loader = new File(rm.getBinDir(), RuntimePaths.LOADER_NAME);
        File lseCompat = new File(rm.getLibDir(), "liblse_compat.so");
        File webMain = new File(rm.getWebDir(), "generated/main.js");
        if (!coreVerFile.isFile() || !core.isFile() || !loader.isFile()
                || !lseCompat.isFile() || !webMain.isFile()) {
            return false;
        }
        try {
            String installed = com.agy.util.IoUtil
                    .readAll(new java.io.FileInputStream(coreVerFile), "UTF-8").trim();
            return CoreUpdater.compareVersions(installed, BuildConfig.CORE_VERSION) > 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isRuntimeUpToDate(RuntimeManager rm, String expectedHash) {
        if (expectedHash == null || expectedHash.isEmpty()) {
            return false;
        }
        File marker = new File(rm.getRuntimeDir(), RuntimePaths.RUNTIME_MARKER);
        File core = new File(rm.getBinDir(), RuntimePaths.CORE_NAME);
        File loader = new File(rm.getBinDir(), RuntimePaths.LOADER_NAME);
        File lseCompat = new File(rm.getLibDir(), "liblse_compat.so");
        if (!marker.isFile() || !core.isFile() || !loader.isFile() || !lseCompat.isFile()) {
            return false;
        }
        try {
            String actual = com.agy.util.IoUtil.readAll(new java.io.FileInputStream(marker), "UTF-8").trim();
            return expectedHash.equals(actual);
        } catch (Exception e) {
            return false;
        }
    }

    private static String getAssetManifestHash(Context ctx) {
        try (java.io.InputStream in = ctx.getAssets().open(RuntimePaths.MANIFEST_ASSET)) {
            return com.agy.util.Sha256.of(in);
        } catch (Exception e) {
            Log.w(TAG, "cannot hash asset manifest: " + e.getMessage());
            return "";
        }
    }

    private static boolean isWebExtracted(RuntimeManager rm) {
        File marker = new File(rm.getWebDir(), RuntimePaths.WEB_MARKER);
        if (!marker.isFile() || !new File(rm.getWebDir(), "generated/main.js").isFile()) {
            return false;
        }
        try {
            long lastUpdate = rm.appContext().getPackageManager()
                    .getPackageInfo(rm.appContext().getPackageName(), 0).lastUpdateTime;
            if (marker.lastModified() < lastUpdate) {
                Log.i(TAG, "APK updated; refreshing assets/web");
                return false;
            }
        } catch (Exception ignored) {
        }
        return true;
    }

    private static void writeMarker(File dir, String name) {
        writeMarker(dir, name, "1");
    }

    private static void writeMarker(File dir, String name, String content) {
        try {
            com.agy.util.AtomicFileWriter.writeText(new File(dir, name), content + "\n");
        } catch (Exception e) {
            Log.w(TAG, "cannot write marker " + name + ": " + e.getMessage());
        }
    }

    private static void wipe(RuntimeManager rm, File dir) throws IOException {
        assertSafeToWipe(rm, dir);
        if (!dir.exists()) {
            return;
        }
        File[] children = dir.listFiles();
        if (children != null) {
            for (File child : children) {
                wipe(rm, child);
            }
        }
        if (!dir.delete()) {
            throw new IOException("cannot delete " + dir);
        }
    }

    /**
     * Hard safety net: only regenerable state may be wiped. Refuses the app
     * files dir itself, the {@code $HOME/.gemini} user data, any ancestor of it,
     * and anything outside {@code getFilesDir()}.
     */
    private static void assertSafeToWipe(RuntimeManager rm, File dir) throws IOException {
        File files = rm.appContext().getFilesDir();
        String filesPath = files.getCanonicalPath();
        String geminiPath = new File(files, RuntimePaths.GEMINI_DIR).getCanonicalPath();
        String target = dir.getCanonicalPath();
        if (!target.startsWith(filesPath + File.separator)) {
            throw new IOException("refusing to wipe outside filesDir: " + dir);
        }
        if (target.equals(geminiPath)
                || target.startsWith(geminiPath + File.separator)
                || geminiPath.startsWith(target + File.separator)) {
            throw new IOException("refusing to wipe user data under .gemini: " + dir);
        }
    }
}
