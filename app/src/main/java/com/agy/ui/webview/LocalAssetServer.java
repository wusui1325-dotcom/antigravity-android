package com.agy.ui.webview;

import android.content.Context;
import android.net.Uri;
import android.util.Log;
import android.webkit.WebResourceResponse;

import com.agy.util.MimeTypes;
import com.agy.util.TrustedCoreOrigin;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Serves extracted web assets from filesDir/web for loopback requests,
 * bypassing the core for static files. Uses a bounded in-memory cache for hot
 * assets (CSS, i18n JSON, patch bundles, icons), pre-warms critical startup
 * assets in the background, and normalizes /generated/i18n/ requests to /i18n/.
 */
public final class LocalAssetServer {

    private static final String TAG = "WebViewHost";
    private static final int STREAM_BUFFER_BYTES = 128 * 1024;
    private static final long MAX_CACHE_FILE_BYTES = 4L * 1024L * 1024L;
    private static final long MAX_CACHE_TOTAL_BYTES = 24L * 1024L * 1024L;

    /** Critical first-paint assets pre-warmed while the core boots (~1.4 MB total). */
    private static final String[] PREWARM_ASSETS = {
            "jetbox.css",
            "compiled_tailwind.css",
            "i18n/zh-TW.json",
            "generated/boot/custom-elements-guard.js",
            "generated/boot/theme-bootstrap.js",
            "generated/patches/startup_ready.js",
            "generated/patches/web_optimizations.js",
            "generated/patches/touch_model_menu.js",
            "generated/patches/theme_sync.js",
            "generated/patches/zh_hant_i18n.js",
            "generated/patches/enter_newline.js",
            "generated/bridge.core.js",
            "prism_bundle.js"
    };

    private static final class CachedAsset {
        final byte[] data;
        final long lastModified;
        final String mime;
        final String encoding;

        CachedAsset(byte[] data, long lastModified, String mime, String encoding) {
            this.data = data;
            this.lastModified = lastModified;
            this.mime = mime;
            this.encoding = encoding;
        }
    }

    private final ConcurrentHashMap<String, CachedAsset> memoryCache = new ConcurrentHashMap<>();
    private final AtomicLong cachedBytes = new AtomicLong(0);
    private final AtomicBoolean prewarmStarted = new AtomicBoolean(false);
    private volatile String cachedCanonicalWeb;

    /** Pre-loads hot startup assets into RAM on a low-priority background thread. */
    public void warmUpAsync(Context context) {
        if (context == null || !prewarmStarted.compareAndSet(false, true)) {
            return;
        }
        final Context appCtx = context.getApplicationContext();
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                } catch (Throwable ignored) {
                }
                File webDir = new File(appCtx.getFilesDir(), "web");
                if (!webDir.isDirectory()) {
                    return;
                }
                for (String relPath : PREWARM_ASSETS) {
                    try {
                        File target = new File(webDir, relPath);
                        if (!target.isFile() || !target.canRead()) {
                            continue;
                        }
                        long fileLen = target.length();
                        if (fileLen <= 0 || fileLen > MAX_CACHE_FILE_BYTES) {
                            continue;
                        }
                        if (cachedBytes.get() + fileLen > MAX_CACHE_TOTAL_BYTES) {
                            break;
                        }
                        long lastMod = target.lastModified();
                        CachedAsset existing = memoryCache.get(relPath);
                        if (existing != null && existing.lastModified == lastMod && existing.data.length == fileLen) {
                            continue;
                        }
                        String mime = MimeTypes.getMimeType(target.getName());
                        String encoding = MimeTypes.isTextMime(mime) ? "UTF-8" : null;
                        byte[] bytes = readAllBytes(target, (int) fileLen);
                        CachedAsset prev = memoryCache.put(relPath, new CachedAsset(bytes, lastMod, mime, encoding));
                        long delta = bytes.length - (prev != null ? prev.data.length : 0L);
                        cachedBytes.addAndGet(delta);
                    } catch (Exception ignored) {
                    }
                }
            }
        }, "AssetPrewarmer");
        t.setDaemon(true);
        t.start();
    }

    /** Clears the in-memory static asset cache under system memory pressure. */
    public void clearCache() {
        memoryCache.clear();
        cachedBytes.set(0);
    }

    public WebResourceResponse intercept(Context context, Uri uri, String method, int enginePort) {
        if (uri == null || !"GET".equalsIgnoreCase(method)) {
            return null;
        }
        if (!TrustedCoreOrigin.matches(uri, enginePort)) {
            return null;
        }
        String path = uri.getPath();
        if (path == null || path.isEmpty() || "/".equals(path)) {
            return null;
        }
        // Do not intercept RPC or streaming API endpoints
        if (path.startsWith("/exa.") || path.startsWith("/jetski.") || path.contains("Service")
                || path.contains("connect-websocket")) {
            return null;
        }
        // Official main.js is loaded from ./generated/main.js and requests
        // ./generated/i18n/<locale>.json; serve from ./i18n/<locale>.json.
        if (path.startsWith("/generated/i18n/")) {
            path = "/i18n/" + path.substring("/generated/i18n/".length());
        }
        String relPath = path.startsWith("/") ? path.substring(1) : path;
        if (relPath.contains("..") || relPath.contains("\\")) {
            return null;
        }
        File webDir = new File(context.getFilesDir(), "web");
        File target = new File(webDir, relPath);
        try {
            String canonicalWeb = cachedCanonicalWeb;
            if (canonicalWeb == null) {
                canonicalWeb = webDir.getCanonicalPath();
                cachedCanonicalWeb = canonicalWeb;
            }
            String canonicalTarget = target.getCanonicalPath();
            if (!canonicalTarget.startsWith(canonicalWeb + File.separator)
                    && !canonicalTarget.equals(canonicalWeb)) {
                return null;
            }
        } catch (Exception e) {
            return null;
        }
        if (target.isFile() && target.canRead()) {
            try {
                long fileLen = target.length();
                long lastMod = target.lastModified();
                CachedAsset cached = memoryCache.get(relPath);
                if (cached != null && cached.lastModified == lastMod && cached.data.length == fileLen) {
                    return buildResponse(cached.mime, cached.encoding, cached.data.length,
                            new ByteArrayInputStream(cached.data));
                }

                String mime = MimeTypes.getMimeType(target.getName());
                String encoding = MimeTypes.isTextMime(mime) ? "UTF-8" : null;

                if (fileLen > 0 && fileLen <= MAX_CACHE_FILE_BYTES
                        && cachedBytes.get() + fileLen <= MAX_CACHE_TOTAL_BYTES) {
                    byte[] bytes = readAllBytes(target, (int) fileLen);
                    CachedAsset prev = memoryCache.put(relPath, new CachedAsset(bytes, lastMod, mime, encoding));
                    long delta = bytes.length - (prev != null ? prev.data.length : 0L);
                    cachedBytes.addAndGet(delta);
                    return buildResponse(mime, encoding, bytes.length, new ByteArrayInputStream(bytes));
                }

                InputStream bis = new BufferedInputStream(new FileInputStream(target), STREAM_BUFFER_BYTES);
                return buildResponse(mime, encoding, fileLen, bis);
            } catch (Exception e) {
                Log.w(TAG, "intercept failed for " + path, e);
            }
        }
        return null;
    }

    private static WebResourceResponse buildResponse(String mime, String encoding, long length, InputStream stream) {
        Map<String, String> headers = new HashMap<>();
        headers.put("Access-Control-Allow-Origin", "*");
        headers.put("Cache-Control", "public, max-age=31536000, immutable");
        headers.put("Content-Length", String.valueOf(length));
        return new WebResourceResponse(mime, encoding, 200, "OK", headers, stream);
    }

    private static byte[] readAllBytes(File file, int expectedLen) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(1024, expectedLen));
        byte[] buf = new byte[32 * 1024];
        try (InputStream in = new FileInputStream(file)) {
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
        }
        return out.toByteArray();
    }
}
