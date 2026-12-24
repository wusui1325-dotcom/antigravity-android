package com.agy.update;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import android.widget.Toast;

import com.agy.BuildConfig;
import com.agy.core.CoreServerService;
import com.agy.runtime.RuntimePaths;
import com.agy.ui.MainActivity;
import com.agy.util.AtomicFileWriter;
import com.agy.util.FileModeUtil;
import com.agy.util.IoUtil;
import com.agy.util.Sha256;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Hot-updater for the native official Google Antigravity core
 * (liblanguage_server.so + patched official web UI).
 *
 * Checks immediately on app launch:
 * 1. Compares the active on-device Google AGY core version against the latest
 *    verified core-update bundle published by CI (agy-core-manifest.json).
 * 2. When a newer core is found, notifies {@link ProgressListener} so the UI
 *    switches to the full-screen centered-logo update progress screen and
 *    streams real-time percentage + status updates throughout download,
 *    SHA-256 verification, extraction, atomic hot-swap, and core restart.
 */
public final class CoreUpdater {

    public interface ProgressListener {
        void onUpdateStarted(String remoteVersion);
        void onProgress(String statusText, int percent, boolean indeterminate);
        void onUpdateFinished(boolean updated, String errorMessage);
    }

    private static final String TAG = "CoreUpdater";
    private static final String RELEASES_API =
            "https://api.github.com/repos/wusui1325-dotcom/antigravity-android/releases?per_page=10";
    private static final String MANIFEST_ASSET_NAME = "agy-core-manifest.json";
    private static final String ZIP_ASSET_NAME = "agy-core-update.zip";
    private static final String USER_AGENT =
            "Antigravity-Android/" + BuildConfig.APP_VERSION_NAME
                    + " (Core/" + BuildConfig.CORE_VERSION + ")";
    private static final int CHECK_CONNECT_TIMEOUT_MS = 5_000;
    private static final int CHECK_READ_TIMEOUT_MS = 8_000;
    private static final int DOWNLOAD_CONNECT_TIMEOUT_MS = 12_000;
    private static final int DOWNLOAD_READ_TIMEOUT_MS = 45_000;
    private static final int MAX_REDIRECTS = 6;
    private static final int BUFFER_SIZE = 65_536;
    private static final long PROGRESS_THROTTLE_MS = 100L;

    private static final AtomicBoolean LAUNCH_CHECK_STARTED = new AtomicBoolean(false);
    private static final AtomicBoolean CHECK_IN_PROGRESS = new AtomicBoolean(false);
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private CoreUpdater() {
    }

    /** Returns the active on-device Google Antigravity core version. */
    public static String getActiveCoreVersion(Context context) {
        try {
            RuntimePaths paths = new RuntimePaths(context.getApplicationContext());
            File marker = new File(paths.getRuntimeDir(), RuntimePaths.CORE_VERSION_MARKER);
            if (marker.isFile()) {
                String v = IoUtil.readAll(new FileInputStream(marker), "UTF-8").trim();
                if (!v.isEmpty()) {
                    return v;
                }
            }
        } catch (Exception ignored) {
        }
        return BuildConfig.CORE_VERSION;
    }

    /** Called immediately on app launch from MainActivity. */
    public static void checkOnLaunch(Activity activity) {
        checkOnLaunch(activity, activity instanceof MainActivity
                ? ((MainActivity) activity).getCoreUpdateListener() : null);
    }

    /** Called immediately on app launch with a full-screen progress listener. */
    public static void checkOnLaunch(Activity activity, ProgressListener listener) {
        if (activity == null) {
            return;
        }
        if (!LAUNCH_CHECK_STARTED.compareAndSet(false, true)) {
            return;
        }
        startCheck(activity, false, listener);
    }

    /** Triggered manually from settings or bridge. */
    public static void checkManually(Activity activity) {
        if (activity == null) {
            return;
        }
        ProgressListener listener = activity instanceof MainActivity
                ? ((MainActivity) activity).getCoreUpdateListener() : null;
        startCheck(activity, true, listener);
    }

    private static void startCheck(
            Activity activity, final boolean userInitiated, final ProgressListener listener) {
        if (!CHECK_IN_PROGRESS.compareAndSet(false, true)) {
            if (userInitiated) {
                showToast(activity.getApplicationContext(), "正在檢查 Google Antigravity 核心更新…");
            }
            return;
        }
        final Context appCtx = activity.getApplicationContext();

        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                boolean[] updateStarted = new boolean[]{false};
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT);
                    boolean updated = runCheckAndHotUpdate(
                            appCtx, userInitiated, listener, updateStarted);
                    if (updateStarted[0] && listener != null) {
                        postFinished(listener, updated, null);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "Core auto-update failed: " + t.getMessage(), t);
                    if (updateStarted[0] && listener != null) {
                        postFinished(listener, false, t.getMessage());
                    } else if (userInitiated) {
                        showToast(appCtx, "檢查核心更新失敗，請稍後再試");
                    }
                } finally {
                    CHECK_IN_PROGRESS.set(false);
                }
            }
        }, "AgyCoreUpdater");
        worker.setDaemon(true);
        worker.start();
    }

    private static boolean runCheckAndHotUpdate(
            Context appCtx,
            boolean userInitiated,
            final ProgressListener listener,
            boolean[] updateStartedFlag) throws Exception {
        String currentCore = getActiveCoreVersion(appCtx);
        ReleaseAssets assets = findLatestCoreAssets();
        if (assets == null) {
            Log.i(TAG, "No core-update bundle found in releases yet (active=" + currentCore + ")");
            if (userInitiated) {
                showToast(appCtx, "Google Antigravity 核心已是最新版本 (v" + currentCore + ")");
            }
            return false;
        }

        String manifestJson = httpGetString(
                assets.manifestUrl, "application/json",
                CHECK_CONNECT_TIMEOUT_MS, CHECK_READ_TIMEOUT_MS);
        if (manifestJson == null || manifestJson.isEmpty()) {
            return false;
        }
        JSONObject manifest = new JSONObject(manifestJson);
        final String remoteCore = manifest.optString("core_version", "").trim();
        String expectedZipSha = manifest.optString("zip_sha256", "").trim().toLowerCase(Locale.US);
        String expectedCoreSha = manifest.optString("core_sha256", "").trim().toLowerCase(Locale.US);

        if (remoteCore.isEmpty() || compareVersions(remoteCore, currentCore) <= 0) {
            Log.i(TAG, "Official Google AGY core up to date (active=" + currentCore
                    + ", remote=" + remoteCore + ")");
            if (userInitiated) {
                showToast(appCtx, "Google Antigravity 核心已是最新版本 (v" + currentCore + ")");
            }
            return false;
        }

        Log.i(TAG, "New official Google AGY core available: " + currentCore + " -> " + remoteCore);
        updateStartedFlag[0] = true;
        if (listener != null) {
            postStarted(listener, remoteCore);
            postProgress(listener,
                    "發現 Google Antigravity 核心新版 v" + remoteCore + "，準備下載…",
                    0, true);
        } else {
            showToast(appCtx, "發現 Google Antigravity 核心新版 v" + remoteCore + "，正在更新…");
        }

        File cacheDir = new File(appCtx.getCacheDir(), "core_updates");
        if (!cacheDir.exists() && !cacheDir.mkdirs()) {
            throw new IOException("Cannot create core_updates cache dir");
        }
        cleanupOldFiles(cacheDir, "agy-core-" + remoteCore + ".zip");

        File zipFile = new File(cacheDir, "agy-core-" + remoteCore + ".zip");
        boolean cachedValid = false;
        if (zipFile.isFile()) {
            if (listener != null) {
                postProgress(listener, "正在驗證已下載的核心更新檔…", 0, true);
            }
            cachedValid = verifyFileSha256(zipFile, expectedZipSha);
        }

        if (!cachedValid) {
            File partFile = new File(cacheDir, "agy-core-" + remoteCore + ".zip.part");
            String actualZipSha = downloadWithSha256(assets.zipUrl, partFile, remoteCore, listener);
            if (listener != null) {
                postProgress(listener, "正在驗證更新封包完整性…", 100, true);
            }
            if (!expectedZipSha.isEmpty() && !expectedZipSha.equalsIgnoreCase(actualZipSha)) {
                partFile.delete();
                throw new IOException("Core update zip SHA-256 mismatch");
            }
            if (zipFile.exists()) {
                zipFile.delete();
            }
            if (!partFile.renameTo(zipFile)) {
                throw new IOException("Failed to finalize downloaded core update zip");
            }
        }

        // Stage extraction into private filesDir staging directory
        RuntimePaths paths = new RuntimePaths(appCtx);
        File stagingRoot = new File(appCtx.getFilesDir(), "core_update_staging");
        deleteRecursive(stagingRoot);
        if (!stagingRoot.mkdirs()) {
            throw new IOException("Cannot create staging dir");
        }

        try {
            if (listener != null) {
                postProgress(listener, "正在解壓縮核心與介面資源…", 0, true);
            }
            extractZipSafely(zipFile, stagingRoot, listener);

            if (listener != null) {
                postProgress(listener, "正在校驗核心執行檔簽章…", 100, true);
            }

            File stagedCore = new File(stagingRoot, "runtime/bin/" + RuntimePaths.CORE_NAME);
            File stagedManifest = new File(stagingRoot, "runtime/manifest.json");
            File stagedWeb = new File(stagingRoot, "web");

            if (!stagedCore.isFile() || stagedCore.length() < 1024 * 1024) {
                throw new IOException("Staged language_server binary missing or truncated");
            }
            if (!isValidElf64Aarch64(stagedCore)) {
                throw new IOException("Staged binary is not a valid ELF64 AArch64 executable");
            }
            if (!expectedCoreSha.isEmpty() && !verifyFileSha256(stagedCore, expectedCoreSha)) {
                throw new IOException("Staged language_server SHA-256 mismatch");
            }
            if (!stagedWeb.isDirectory() || !new File(stagedWeb, "generated/main.js").isFile()) {
                throw new IOException("Staged web assets incomplete");
            }

            FileModeUtil.setExec(stagedCore);

            if (listener != null) {
                postProgress(listener, "正在套用核心更新 v" + remoteCore + "…", 100, true);
            }

            // Stop running core service before replacing the executable & web directory
            appCtx.stopService(new Intent(appCtx, CoreServerService.class));
            try {
                Thread.sleep(500);
            } catch (InterruptedException ignored) {
            }

            // 1. Atomic swap of liblanguage_server.so
            File liveCore = new File(paths.getBinDir(), RuntimePaths.CORE_NAME);
            File backupCore = new File(paths.getBinDir(), RuntimePaths.CORE_NAME + ".bak");
            if (backupCore.exists()) {
                backupCore.delete();
            }
            if (liveCore.exists() && !liveCore.renameTo(backupCore)) {
                throw new IOException("Failed to back up existing core binary");
            }
            if (!stagedCore.renameTo(liveCore)) {
                if (backupCore.exists()) {
                    backupCore.renameTo(liveCore);
                }
                throw new IOException("Failed to move new core binary into place");
            }
            FileModeUtil.setExec(liveCore);
            if (backupCore.exists()) {
                backupCore.delete();
            }

            // 2. Update runtime/manifest.json if included
            if (stagedManifest.isFile()) {
                File liveManifest = new File(paths.getRuntimeDir(), "manifest.json");
                if (liveManifest.exists()) {
                    liveManifest.delete();
                }
                stagedManifest.renameTo(liveManifest);
            }

            // 3. Atomic swap of files/web/
            File liveWeb = paths.getWebDir();
            File oldWeb = new File(appCtx.getFilesDir(), "web_old");
            deleteRecursive(oldWeb);
            if (liveWeb.exists() && !liveWeb.renameTo(oldWeb)) {
                throw new IOException("Failed to move old web dir aside");
            }
            if (!stagedWeb.renameTo(liveWeb)) {
                if (oldWeb.exists()) {
                    oldWeb.renameTo(liveWeb);
                }
                throw new IOException("Failed to move new web dir into place");
            }
            deleteRecursive(oldWeb);

            // 4. Persist version & installation markers so CoreInstaller preserves this core
            AtomicFileWriter.writeText(
                    new File(paths.getRuntimeDir(), RuntimePaths.CORE_VERSION_MARKER),
                    remoteCore + "\n");
            AtomicFileWriter.writeText(
                    new File(liveWeb, RuntimePaths.WEB_MARKER),
                    remoteCore + "\n");

            // Clean up downloaded archive
            zipFile.delete();

            Log.i(TAG, "Successfully hot-updated official Google AGY core to v" + remoteCore);
            if (listener != null) {
                postProgress(listener,
                        "核心已更新至 v" + remoteCore + "，正在啟動服務…",
                        100, true);
            } else {
                showToast(appCtx, "Google Antigravity 核心已更新至 v" + remoteCore + "，正在重新載入…");
            }

            // Restart CoreServerService -> bumps CoreRuntimeState.readyGeneration -> MainActivity loads new core
            Intent svc = new Intent(appCtx, CoreServerService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                appCtx.startForegroundService(svc);
            } else {
                appCtx.startService(svc);
            }
            return true;
        } finally {
            deleteRecursive(stagingRoot);
        }
    }

    private static ReleaseAssets findLatestCoreAssets() throws Exception {
        String body = httpGetString(
                RELEASES_API, "application/vnd.github+json",
                CHECK_CONNECT_TIMEOUT_MS, CHECK_READ_TIMEOUT_MS);
        if (body == null || body.isEmpty()) {
            return null;
        }
        JSONArray releases = new JSONArray(body);
        for (int i = 0; i < releases.length(); i++) {
            JSONObject rel = releases.optJSONObject(i);
            if (rel == null || rel.optBoolean("draft", false)) {
                continue;
            }
            JSONArray assets = rel.optJSONArray("assets");
            if (assets == null) {
                continue;
            }
            String manifestUrl = null;
            String zipUrl = null;
            for (int j = 0; j < assets.length(); j++) {
                JSONObject asset = assets.optJSONObject(j);
                if (asset == null) {
                    continue;
                }
                String name = asset.optString("name", "");
                String url = asset.optString("browser_download_url", "");
                if (url.isEmpty()) {
                    continue;
                }
                if (MANIFEST_ASSET_NAME.equals(name)) {
                    manifestUrl = url;
                } else if (ZIP_ASSET_NAME.equals(name)) {
                    zipUrl = url;
                }
            }
            if (manifestUrl != null && zipUrl != null) {
                return new ReleaseAssets(manifestUrl, zipUrl);
            }
        }
        return null;
    }

    private static String httpGetString(
            String urlStr, String accept, int connectTimeoutMs, int readTimeoutMs) throws IOException {
        HttpURLConnection conn = openWithRedirects(urlStr, accept, connectTimeoutMs, readTimeoutMs);
        try {
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                Log.w(TAG, "HTTP " + code + " from " + urlStr);
                return null;
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            try (InputStream in = conn.getInputStream()) {
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            conn.disconnect();
        }
    }

    private static String downloadWithSha256(
            String urlStr, File dest, String remoteCore, ProgressListener listener) throws Exception {
        HttpURLConnection conn = openWithRedirects(
                urlStr, "application/octet-stream",
                DOWNLOAD_CONNECT_TIMEOUT_MS, DOWNLOAD_READ_TIMEOUT_MS);
        try {
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new IOException("Download failed with HTTP " + code);
            }
            long totalBytes = parseContentLength(conn);
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[BUFFER_SIZE];
            long downloaded = 0L;
            long lastNotifyAt = 0L;
            int lastPercent = -1;

            try (InputStream in = new BufferedInputStream(conn.getInputStream(), BUFFER_SIZE);
                 FileOutputStream out = new FileOutputStream(dest)) {
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                    md.update(buf, 0, n);
                    downloaded += n;

                    if (listener != null) {
                        long now = SystemClock.uptimeMillis();
                        if (totalBytes > 0) {
                            int pct = (int) Math.min(100L, (downloaded * 100L) / totalBytes);
                            if (pct != lastPercent && (now - lastNotifyAt >= PROGRESS_THROTTLE_MS || pct == 100)) {
                                lastPercent = pct;
                                lastNotifyAt = now;
                                String status = String.format(Locale.US,
                                        "正在下載核心 v%s (%d%% · %s / %s)",
                                        remoteCore, pct, formatMb(downloaded), formatMb(totalBytes));
                                postProgress(listener, status, pct, false);
                            }
                        } else if (now - lastNotifyAt >= PROGRESS_THROTTLE_MS) {
                            lastNotifyAt = now;
                            String status = String.format(Locale.US,
                                    "正在下載核心 v%s (%s)",
                                    remoteCore, formatMb(downloaded));
                            postProgress(listener, status, 0, true);
                        }
                    }
                }
                out.flush();
            }
            return toHex(md.digest());
        } finally {
            conn.disconnect();
        }
    }

    private static long parseContentLength(HttpURLConnection conn) {
        String header = conn.getHeaderField("Content-Length");
        if (header != null && !header.isEmpty()) {
            try {
                return Long.parseLong(header.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return conn.getContentLength();
    }

    private static String formatMb(long bytes) {
        return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
    }

    private static HttpURLConnection openWithRedirects(
            String urlStr, String accept, int connectTimeoutMs, int readTimeoutMs) throws IOException {
        String current = urlStr;
        for (int i = 0; i < MAX_REDIRECTS; i++) {
            HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(connectTimeoutMs);
            conn.setReadTimeout(readTimeoutMs);
            conn.setRequestProperty("User-Agent", USER_AGENT);
            if (accept != null) {
                conn.setRequestProperty("Accept", accept);
            }
            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_MOVED_PERM
                    || code == HttpURLConnection.HTTP_MOVED_TEMP
                    || code == HttpURLConnection.HTTP_SEE_OTHER
                    || code == 307 || code == 308) {
                String location = conn.getHeaderField("Location");
                conn.disconnect();
                if (location == null || location.isEmpty()) {
                    throw new IOException("Redirect without Location header");
                }
                current = new URL(new URL(current), location).toString();
                continue;
            }
            return conn;
        }
        throw new IOException("Too many redirects");
    }

    private static void extractZipSafely(
            File zipFile, File destDir, ProgressListener listener) throws IOException {
        String destCanonical = destDir.getCanonicalPath() + File.separator;
        byte[] buf = new byte[BUFFER_SIZE];
        long totalZipSize = Math.max(1L, zipFile.length());
        long extractedBytes = 0L;
        long lastNotifyAt = 0L;

        try (ZipInputStream zis = new ZipInputStream(
                new BufferedInputStream(new FileInputStream(zipFile), BUFFER_SIZE))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                File outFile = new File(destDir, entry.getName());
                String outCanonical = outFile.getCanonicalPath();
                if (!outCanonical.startsWith(destCanonical)) {
                    throw new IOException("Blocked zip path traversal: " + entry.getName());
                }
                if (entry.isDirectory()) {
                    if (!outFile.exists() && !outFile.mkdirs()) {
                        throw new IOException("Cannot create dir: " + outFile);
                    }
                } else {
                    File parent = outFile.getParentFile();
                    if (parent != null && !parent.exists() && !parent.mkdirs()) {
                        throw new IOException("Cannot create parent dir: " + parent);
                    }
                    try (BufferedOutputStream bos = new BufferedOutputStream(
                            new FileOutputStream(outFile), BUFFER_SIZE)) {
                        int n;
                        while ((n = zis.read(buf)) != -1) {
                            bos.write(buf, 0, n);
                            extractedBytes += n;
                            if (listener != null) {
                                long now = SystemClock.uptimeMillis();
                                if (now - lastNotifyAt >= PROGRESS_THROTTLE_MS) {
                                    lastNotifyAt = now;
                                    // Uncompressed bundle is ~2.3x compressed zip size; clamp safely.
                                    long estTotal = totalZipSize * 23L / 10L;
                                    int pct = (int) Math.min(99L, (extractedBytes * 100L) / Math.max(1L, estTotal));
                                    postProgress(listener,
                                            "正在解壓縮核心與介面資源… (" + pct + "%)",
                                            pct, false);
                                }
                            }
                        }
                    }
                }
                zis.closeEntry();
            }
        }
    }

    private static boolean isValidElf64Aarch64(File file) {
        byte[] hdr = new byte[20];
        try (FileInputStream in = new FileInputStream(file)) {
            if (in.read(hdr) < 20) {
                return false;
            }
        } catch (IOException e) {
            return false;
        }
        // Magic \x7fELF, EI_CLASS=2 (64-bit), EI_DATA=1 (little-endian), e_machine=183 (EM_AARCH64)
        int machine = (hdr[18] & 0xff) | ((hdr[19] & 0xff) << 8);
        return hdr[0] == 0x7f && hdr[1] == 'E' && hdr[2] == 'L' && hdr[3] == 'F'
                && hdr[4] == 2 && hdr[5] == 1 && machine == 183;
    }

    private static boolean verifyFileSha256(File file, String expectedSha) {
        if (expectedSha == null || expectedSha.isEmpty()) {
            return true;
        }
        try (InputStream in = new BufferedInputStream(new FileInputStream(file), BUFFER_SIZE)) {
            return expectedSha.equalsIgnoreCase(Sha256.of(in));
        } catch (Exception e) {
            return false;
        }
    }

    private static String toHex(byte[] bytes) {
        char[] hex = "0123456789abcdef".toCharArray();
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xff;
            out[i * 2] = hex[v >>> 4];
            out[i * 2 + 1] = hex[v & 0x0f];
        }
        return new String(out);
    }

    private static void cleanupOldFiles(File dir, String keepName) {
        File[] files = dir.listFiles();
        if (files == null) {
            return;
        }
        for (File f : files) {
            if (!f.getName().equals(keepName)) {
                f.delete();
            }
        }
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) {
            return;
        }
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursive(child);
                }
            }
        }
        f.delete();
    }

    private static void postStarted(final ProgressListener listener, final String remoteVersion) {
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                listener.onUpdateStarted(remoteVersion);
            }
        });
    }

    private static void postProgress(
            final ProgressListener listener, final String statusText,
            final int percent, final boolean indeterminate) {
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                listener.onProgress(statusText, percent, indeterminate);
            }
        });
    }

    private static void postFinished(
            final ProgressListener listener, final boolean updated, final String errorMessage) {
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                listener.onUpdateFinished(updated, errorMessage);
            }
        });
    }

    private static void showToast(final Context appCtx, final String msg) {
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                Toast.makeText(appCtx, msg, Toast.LENGTH_LONG).show();
            }
        });
    }

    /** Compares dotted semantic version strings (e.g. "2.43.1" vs "2.41.2"). */
    public static int compareVersions(String a, String b) {
        if (a == null) a = "0";
        if (b == null) b = "0";
        String[] pa = a.split("\\.");
        String[] pb = b.split("\\.");
        int max = Math.max(pa.length, pb.length);
        for (int i = 0; i < max; i++) {
            int va = i < pa.length ? parseIntSafe(pa[i]) : 0;
            int vb = i < pb.length ? parseIntSafe(pb[i]) : 0;
            if (va != vb) {
                return Integer.compare(va, vb);
            }
        }
        return 0;
    }

    private static int parseIntSafe(String s) {
        int val = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') {
                break;
            }
            val = val * 10 + (c - '0');
        }
        return val;
    }

    private static final class ReleaseAssets {
        final String manifestUrl;
        final String zipUrl;

        ReleaseAssets(String manifestUrl, String zipUrl) {
            this.manifestUrl = manifestUrl;
            this.zipUrl = zipUrl;
        }
    }
}
