package com.agy.update;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.widget.Toast;

import com.agy.BuildConfig;
import com.agy.R;
import com.agy.util.AppFileProvider;
import com.agy.util.IoUtil;
import com.agy.util.Sha256;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Checks GitHub Releases on every app launch and automatically downloads,
 * verifies (SHA-256 when available), and launches the Android installer when a
 * newer Antigravity APK is available.
 *
 * Designed to run on a low-priority background thread after startup begins so
 * it never slows down cold boot or core readiness.
 */
public final class AppUpdater {

    private static final String TAG = "AppUpdater";
    private static final String RELEASES_API =
            "https://api.github.com/repos/wusui1325-dotcom/antigravity-android/releases?per_page=10";
    private static final String APK_ASSET_NAME = "antigravity.apk";
    private static final String CHECKSUM_ASSET_NAME = "SHA256SUMS.txt";
    private static final String UPDATE_DIR_NAME = "updates";
    private static final String NOTIF_CHANNEL_ID = "agy_updates";
    private static final int NOTIF_ID = 45199;
    private static final int CONNECT_TIMEOUT_MS = 8000;
    private static final int READ_TIMEOUT_MS = 20000;
    private static final int MAX_REDIRECTS = 5;

    private static final Pattern APP_VER_RE = Pattern.compile("(\\d+\\.\\d+\\.\\d+)");
    private static final Pattern CORE_VER_RE = Pattern.compile("(?i)agy[-_v]?(\\d+\\.\\d+\\.\\d+)");

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final AtomicBoolean CHECK_RUNNING = new AtomicBoolean(false);
    private static volatile boolean checkedThisProcess = false;
    private static volatile File pendingInstallApk = null;
    private static volatile String pendingInstallLabel = null;
    private static volatile WeakReference<Activity> hostActivityRef = null;

    private AppUpdater() {
    }

    /**
     * Triggers an automatic background update check on app launch.
     * Safe to call repeatedly; deduplicated per process unless {@code manual} is true.
     */
    public static void checkOnLaunch(Activity activity) {
        check(activity, false);
    }

    /** Triggers a user-initiated update check with feedback even when up to date. */
    public static void checkManually(Activity activity) {
        check(activity, true);
    }

    /**
     * Called from {@code MainActivity.onResume()}: if the user was redirected to
     * Android's "Install unknown apps" permission screen and just returned with
     * permission granted, automatically launches the pending APK install.
     */
    public static void onActivityResumed(Activity activity) {
        if (activity == null) {
            return;
        }
        hostActivityRef = new WeakReference<>(activity);
        File apk = pendingInstallApk;
        if (apk != null && apk.isFile()) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O
                    || activity.getPackageManager().canRequestPackageInstalls()) {
                pendingInstallApk = null;
                String label = pendingInstallLabel;
                pendingInstallLabel = null;
                launchApkInstaller(activity, apk, label);
            }
        }
    }

    private static void check(Activity activity, final boolean manual) {
        if (activity == null) {
            return;
        }
        hostActivityRef = new WeakReference<>(activity);
        if (!manual && checkedThisProcess) {
            return;
        }
        if (!CHECK_RUNNING.compareAndSet(false, true)) {
            if (manual) {
                showToast(activity.getApplicationContext(), "正在檢查更新，請稍候…", Toast.LENGTH_SHORT);
            }
            return;
        }
        final Context appContext = activity.getApplicationContext();
        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                } catch (Throwable ignored) {
                }
                try {
                    cleanupOldApks(appContext);
                    ReleaseInfo latest = fetchLatestRelease();
                    checkedThisProcess = true;
                    if (latest == null) {
                        if (manual) {
                            showToast(appContext, "目前已是最新版 Antigravity（v" + BuildConfig.APP_VERSION_NAME + "）",
                                    Toast.LENGTH_SHORT);
                        }
                        return;
                    }
                    if (!isNewerThanInstalled(latest)) {
                        Log.i(TAG, "up to date: local app=" + BuildConfig.APP_VERSION_NAME
                                + " core=" + BuildConfig.CORE_VERSION
                                + " remote=" + latest.tag);
                        if (manual) {
                            showToast(appContext, "目前已是最新版 Antigravity（v" + BuildConfig.APP_VERSION_NAME + "）",
                                    Toast.LENGTH_SHORT);
                        }
                        return;
                    }

                    Log.i(TAG, "update available: " + latest.tag + " (" + latest.apkUrl + ")");
                    File updateDir = new File(appContext.getCacheDir(), UPDATE_DIR_NAME);
                    if (!updateDir.isDirectory() && !updateDir.mkdirs() && !updateDir.isDirectory()) {
                        Log.w(TAG, "cannot create update cache dir: " + updateDir);
                        return;
                    }
                    String safeTag = latest.tag.replaceAll("[^A-Za-z0-9._-]", "_");
                    File apkFile = new File(updateDir, "antigravity-" + safeTag + ".apk");

                    String expectedSha = latest.checksumUrl != null
                            ? fetchExpectedApkSha256(latest.checksumUrl) : null;

                    boolean alreadyReady = apkFile.isFile() && apkFile.length() > 1024 * 1024
                            && (expectedSha == null || verifySha256(apkFile, expectedSha));

                    if (!alreadyReady) {
                        showToast(appContext, "發現新版 Antigravity（" + latest.displayLabel()
                                + "），正在背景自動下載更新…", Toast.LENGTH_LONG);
                        File partFile = new File(updateDir, "antigravity-" + safeTag + ".apk.part");
                        downloadToFile(latest.apkUrl, partFile);
                        if (expectedSha != null && !verifySha256(partFile, expectedSha)) {
                            IoUtil.deleteQuietly(partFile);
                            Log.e(TAG, "downloaded APK failed SHA-256 verification; aborting");
                            showToast(appContext, "更新檔校驗失敗，已略過本次更新", Toast.LENGTH_LONG);
                            return;
                        }
                        if (apkFile.exists()) {
                            IoUtil.deleteQuietly(apkFile);
                        }
                        if (!partFile.renameTo(apkFile)) {
                            IoUtil.deleteQuietly(partFile);
                            Log.e(TAG, "cannot move downloaded APK into place");
                            return;
                        }
                    }

                    deliverUpdate(appContext, apkFile, latest.displayLabel());
                } catch (Exception e) {
                    Log.w(TAG, "update check/download failed: " + e.getMessage());
                    if (manual) {
                        showToast(appContext, "檢查更新失敗，請稍後再試", Toast.LENGTH_SHORT);
                    }
                } finally {
                    CHECK_RUNNING.set(false);
                }
            }
        }, "AgyAutoUpdater");
        worker.setDaemon(true);
        worker.start();
    }

    private static void deliverUpdate(final Context appContext, final File apkFile, final String label) {
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                Activity act = hostActivityRef != null ? hostActivityRef.get() : null;
                if (act != null && !act.isFinishing() && !act.isDestroyed()) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                            && !act.getPackageManager().canRequestPackageInstalls()) {
                        pendingInstallApk = apkFile;
                        pendingInstallLabel = label;
                        showInstallPermissionDialog(act, label);
                        return;
                    }
                    launchApkInstaller(act, apkFile, label);
                } else {
                    postUpdateReadyNotification(appContext, apkFile, label);
                }
            }
        });
    }

    private static void showInstallPermissionDialog(final Activity activity, final String label) {
        try {
            new AlertDialog.Builder(activity)
                    .setTitle("Antigravity 自動更新就緒")
                    .setMessage("已自動下載最新版 Antigravity（" + label
                            + "）。請開啟「允許安裝未知應用程式」權限以完成更新。")
                    .setPositiveButton("前往授權並安裝", new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialog, int which) {
                            try {
                                Intent intent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                        Uri.parse("package:" + activity.getPackageName()));
                                activity.startActivity(intent);
                            } catch (Exception e) {
                                Log.w(TAG, "cannot open unknown sources settings: " + e.getMessage());
                            }
                        }
                    })
                    .setNegativeButton("稍後再說", new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialog, int which) {
                            pendingInstallApk = null;
                            pendingInstallLabel = null;
                        }
                    })
                    .show();
        } catch (Exception e) {
            Log.w(TAG, "failed to show permission dialog: " + e.getMessage());
        }
    }

    private static void launchApkInstaller(Context context, File apkFile, String label) {
        try {
            Uri uri = AppFileProvider.getUriForFile(context, apkFile);
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(uri, "application/vnd.android.package-archive");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
            if (label != null && !label.isEmpty()) {
                showToast(context, "更新已下載完成（" + label + "），正在開啟安裝程式", Toast.LENGTH_SHORT);
            }
        } catch (Exception e) {
            Log.e(TAG, "failed to launch APK installer: " + e.getMessage(), e);
            postUpdateReadyNotification(context, apkFile, label);
        }
    }

    private static void postUpdateReadyNotification(Context context, File apkFile, String label) {
        try {
            NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationChannel ch = new NotificationChannel(
                        NOTIF_CHANNEL_ID, "應用程式自動更新", NotificationManager.IMPORTANCE_DEFAULT);
                nm.createNotificationChannel(ch);
            }
            Uri uri = AppFileProvider.getUriForFile(context, apkFile);
            Intent installIntent = new Intent(Intent.ACTION_VIEW);
            installIntent.setDataAndType(uri, "application/vnd.android.package-archive");
            installIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);

            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                flags |= PendingIntent.FLAG_IMMUTABLE;
            }
            PendingIntent pi = PendingIntent.getActivity(context, NOTIF_ID, installIntent, flags);
            Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? new Notification.Builder(context, NOTIF_CHANNEL_ID)
                    : new Notification.Builder(context);
            builder.setSmallIcon(R.drawable.ic_notification)
                    .setContentTitle("Antigravity 更新已就緒")
                    .setContentText("新版 " + (label != null ? label : "") + " 已下載完成，點擊立即安裝")
                    .setContentIntent(pi)
                    .setAutoCancel(true);
            nm.notify(NOTIF_ID, builder.build());
        } catch (Exception e) {
            Log.w(TAG, "cannot post update notification: " + e.getMessage());
        }
    }

    private static ReleaseInfo fetchLatestRelease() throws Exception {
        String body = httpGetString(RELEASES_API, "application/vnd.github+json");
        if (body == null || body.isEmpty()) {
            return null;
        }
        JSONArray releases = new JSONArray(body);
        ReleaseInfo best = null;
        for (int i = 0; i < releases.length(); i++) {
            JSONObject rel = releases.optJSONObject(i);
            if (rel == null || rel.optBoolean("draft", false)) {
                continue;
            }
            String tag = rel.optString("tag_name", "").trim();
            String name = rel.optString("name", "").trim();
            JSONArray assets = rel.optJSONArray("assets");
            if (assets == null) {
                continue;
            }
            String apkUrl = null;
            String checksumUrl = null;
            for (int j = 0; j < assets.length(); j++) {
                JSONObject a = assets.optJSONObject(j);
                if (a == null) {
                    continue;
                }
                String assetName = a.optString("name", "");
                String dlUrl = a.optString("browser_download_url", "");
                if (dlUrl.isEmpty()) {
                    continue;
                }
                if (APK_ASSET_NAME.equalsIgnoreCase(assetName) || assetName.toLowerCase(Locale.US).endsWith(".apk")) {
                    if (apkUrl == null || APK_ASSET_NAME.equalsIgnoreCase(assetName)) {
                        apkUrl = dlUrl;
                    }
                } else if (CHECKSUM_ASSET_NAME.equalsIgnoreCase(assetName)) {
                    checksumUrl = dlUrl;
                }
            }
            if (apkUrl == null) {
                continue;
            }
            ReleaseInfo candidate = ReleaseInfo.parse(tag, name, apkUrl, checksumUrl);
            if (candidate != null && (best == null || candidate.compareVersions(best) > 0)) {
                best = candidate;
            }
        }
        return best;
    }

    private static boolean isNewerThanInstalled(ReleaseInfo remote) {
        int appCmp = compareSemVer(remote.appVersion, BuildConfig.APP_VERSION_NAME);
        if (appCmp > 0) {
            return true;
        }
        if (appCmp < 0) {
            return false;
        }
        if (remote.coreVersion != null && !remote.coreVersion.isEmpty()) {
            return compareSemVer(remote.coreVersion, BuildConfig.CORE_VERSION) > 0;
        }
        return false;
    }

    private static String fetchExpectedApkSha256(String url) {
        try {
            String text = httpGetString(url, "text/plain");
            if (text == null) {
                return null;
            }
            String[] lines = text.split("\\r?\\n");
            for (String line : lines) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                if (trimmed.contains(APK_ASSET_NAME) || lines.length == 1) {
                    String[] parts = trimmed.split("\\s+");
                    if (parts.length >= 1 && parts[0].matches("[0-9a-fA-F]{64}")) {
                        return parts[0].toLowerCase(Locale.US);
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "checksum fetch skipped: " + e.getMessage());
        }
        return null;
    }

    private static boolean verifySha256(File file, String expectedHex) {
        try (InputStream in = new BufferedInputStream(new FileInputStream(file), 64 * 1024)) {
            String actual = Sha256.of(in);
            return expectedHex.equalsIgnoreCase(actual);
        } catch (Exception e) {
            return false;
        }
    }

    private static void downloadToFile(String urlString, File dest) throws IOException {
        HttpURLConnection conn = openWithRedirects(urlString, "*/*");
        try {
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new IOException("HTTP " + code + " downloading APK");
            }
            try (InputStream in = new BufferedInputStream(conn.getInputStream(), 64 * 1024);
                 OutputStream out = new FileOutputStream(dest)) {
                IoUtil.pipe(in, out);
            }
        } finally {
            conn.disconnect();
        }
    }

    private static String httpGetString(String urlString, String accept) throws IOException {
        HttpURLConnection conn = openWithRedirects(urlString, accept);
        try {
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new IOException("HTTP " + code);
            }
            try (InputStream in = conn.getInputStream()) {
                return IoUtil.readAll(in, "UTF-8");
            }
        } finally {
            conn.disconnect();
        }
    }

    private static HttpURLConnection openWithRedirects(String urlString, String accept) throws IOException {
        String current = urlString;
        for (int i = 0; i < MAX_REDIRECTS; i++) {
            HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestProperty("Accept", accept);
            conn.setRequestProperty("User-Agent", "Antigravity-Android/" + BuildConfig.APP_VERSION_NAME);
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
        throw new IOException("Too many redirects");
    }

    private static void cleanupOldApks(Context context) {
        try {
            File dir = new File(context.getCacheDir(), UPDATE_DIR_NAME);
            File[] files = dir.listFiles();
            if (files == null) {
                return;
            }
            long now = System.currentTimeMillis();
            for (File f : files) {
                if (f.getName().endsWith(".part") || (now - f.lastModified() > 3L * 24 * 60 * 60 * 1000)) {
                    IoUtil.deleteQuietly(f);
                }
            }
        } catch (Exception ignored) {
        }
    }

    private static void showToast(final Context context, final String message, final int duration) {
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                try {
                    Toast.makeText(context, message, duration).show();
                } catch (Exception ignored) {
                }
            }
        });
    }

    static int compareSemVer(String a, String b) {
        int[] pa = parseSemVer(a);
        int[] pb = parseSemVer(b);
        for (int i = 0; i < 3; i++) {
            if (pa[i] != pb[i]) {
                return Integer.compare(pa[i], pb[i]);
            }
        }
        return 0;
    }

    private static int[] parseSemVer(String v) {
        int[] out = new int[]{0, 0, 0};
        if (v == null) {
            return out;
        }
        Matcher m = APP_VER_RE.matcher(v);
        if (!m.find()) {
            return out;
        }
        String[] parts = m.group(1).split("\\.");
        for (int i = 0; i < Math.min(3, parts.length); i++) {
            try {
                out[i] = Integer.parseInt(parts[i]);
            } catch (NumberFormatException ignored) {
            }
        }
        return out;
    }

    private static final class ReleaseInfo {
        final String tag;
        final String appVersion;
        final String coreVersion;
        final String apkUrl;
        final String checksumUrl;

        ReleaseInfo(String tag, String appVersion, String coreVersion, String apkUrl, String checksumUrl) {
            this.tag = tag;
            this.appVersion = appVersion;
            this.coreVersion = coreVersion;
            this.apkUrl = apkUrl;
            this.checksumUrl = checksumUrl;
        }

        static ReleaseInfo parse(String tag, String name, String apkUrl, String checksumUrl) {
            String source = (tag != null && !tag.isEmpty()) ? tag : name;
            if (source == null || source.isEmpty()) {
                return null;
            }
            Matcher appM = APP_VER_RE.matcher(source);
            String appVer = appM.find() ? appM.group(1) : null;
            if (appVer == null && name != null) {
                Matcher nameM = APP_VER_RE.matcher(name);
                if (nameM.find()) {
                    appVer = nameM.group(1);
                }
            }
            if (appVer == null) {
                return null;
            }
            String coreVer = null;
            Matcher coreM = CORE_VER_RE.matcher(source);
            if (coreM.find()) {
                coreVer = coreM.group(1);
            }
            return new ReleaseInfo(tag, appVer, coreVer, apkUrl, checksumUrl);
        }

        int compareVersions(ReleaseInfo other) {
            int cmp = compareSemVer(this.appVersion, other.appVersion);
            if (cmp != 0) {
                return cmp;
            }
            return compareSemVer(this.coreVersion, other.coreVersion);
        }

        String displayLabel() {
            if (coreVersion != null && !coreVersion.isEmpty()) {
                return "v" + appVersion + " / 核心 " + coreVersion;
            }
            return "v" + appVersion;
        }
    }
}
