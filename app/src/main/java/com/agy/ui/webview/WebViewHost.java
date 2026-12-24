package com.agy.ui.webview;

import android.content.Context;
import android.util.Log;
import android.webkit.WebView;

import com.agy.bridge.AndroidBridge;
import com.agy.core.CoreRuntimeState;
import com.agy.oauth.OAuthManager;
import com.agy.theme.ThemeManager;
import com.agy.util.CoreUrl;

/**
 * Builds and configures the single WebView that hosts *our* patched UI
 * (assets/web/index.html). The HTML is injected inline but based at the core's
 * https origin. The native object is exposed as `Android`.
 */
public final class WebViewHost {

    private static final String TAG = "WebViewHost";
    public static final String DESKTOP_UA = WebSettingsFactory.DESKTOP_UA;

    public interface Listener {
        void onPageFinished(String url);
    }

    private final Context context;
    private final ThemeManager theme;
    private final OAuthManager oauth;
    private final AndroidBridge bridge;
    private final LocalAssetServer assetServer;
    private final WebView webView;
    private Listener listener;

    public WebViewHost(Context context, ThemeManager theme, OAuthManager oauth,
                       AndroidBridge bridge, AgyWebChromeClient.FileChooserCallback fileChooserCallback) {
        this.context = context;
        this.theme = theme;
        this.oauth = oauth;
        this.bridge = bridge;
        this.assetServer = new LocalAssetServer();
        this.assetServer.warmUpAsync(context);
        this.webView = WebViewFactory.create(context, bridge, theme);
        this.webView.setWebChromeClient(new AgyWebChromeClient(
                new PopupWindowHandler(context, oauth), fileChooserCallback));
        this.webView.setWebViewClient(new AgyWebViewClient(
                context, theme, oauth, assetServer, bridge, new Listener() {
            @Override
            public void onPageFinished(String url) {
                if (WebViewHost.this.listener != null) {
                    WebViewHost.this.listener.onPageFinished(url);
                }
            }
        }));
        this.webView.setDownloadListener(new android.webkit.DownloadListener() {
            @Override
            public void onDownloadStart(String url, String userAgent, String contentDisposition,
                                        String mimetype, long contentLength) {
                if (com.agy.ui.MainActivity.activeActivity != null) {
                    com.agy.ui.download.FileDownloader.handleDownload(
                            com.agy.ui.MainActivity.activeActivity, webView, url,
                            userAgent, contentDisposition, mimetype, contentLength);
                }
            }
        });
    }

    public WebViewHost(Context context, ThemeManager theme, OAuthManager oauth,
                       AndroidBridge bridge) {
        this(context, theme, oauth, bridge, null);
    }

    public WebView getWebView() {
        return webView;
    }

    /** Releases WebView renderer and local static asset caches; safe to call repeatedly. */
    public void freeMemory() {
        assetServer.clearCache();
        WebViewLifecycle.freeMemory(webView);
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public static String startUrl(int port) {
        return CoreUrl.startUrl(port);
    }

    public static String startUrl(int port, String csrfToken) {
        return CoreUrl.startUrl(port, csrfToken);
    }

    public boolean isDesktopMode() {
        return DesktopModePrefs.isDesktopMode(context);
    }

    public void setDesktopMode(boolean enabled) {
        DesktopModePrefs.setDesktopMode(context, enabled);
        webView.post(new Runnable() {
            @Override
            public void run() {
                WebSettingsFactory.applyDesktopMode(webView, enabled);
                webView.reload();
            }
        });
    }

    /**
     * Loads our asset UI with the app config injected ahead of every app script.
     * If the loopback core's self-signed cert differs from the APK-bundled pin
     * (e.g. after a hot-update of Google's official core), performs a 1-shot
     * loopback main-frame TLS warmup first so Chromium registers the verified
     * loopback cert exception for all subsequent fetch/ConnectRPC subresources.
     */
    public void loadApp() {
        if (CoreRuntimeState.needsWebViewSslWarmup) {
            int port = bridge.getEnginePort();
            String warmUrl = "https://127.0.0.1:" + port + AgyWebViewClient.TLS_WARMUP_PATH;
            Log.i(TAG, "Starting loopback WebView TLS warmup: " + warmUrl);
            webView.loadUrl(warmUrl);
            return;
        }
        AppLoader.load(context, webView, theme, bridge);
    }
}
