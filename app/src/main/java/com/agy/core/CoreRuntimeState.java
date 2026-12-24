package com.agy.core;

import com.agy.runtime.RuntimeConfig;

import java.util.concurrent.CopyOnWriteArrayList;

/** Cross-component state shared by the service, the bridge and the UI. */
public final class CoreRuntimeState {

    public interface StateListener {
        void onCoreStateChanged();
    }

    private static final CopyOnWriteArrayList<StateListener> LISTENERS = new CopyOnWriteArrayList<>();

    private CoreRuntimeState() {
    }

    /** Published once the core answers on its loopback port. */
    public static volatile String serverUrl = null;
    public static volatile int httpsPort = RuntimeConfig.DEFAULT_HTTPS_PORT;
    public static volatile String csrfToken = null;

    /**
     * SHA-256 digest of the live X.509 certificate presented by our loopback
     * language_server process (captured by {@link CoreReadyProbe}).
     */
    public static volatile byte[] liveCertDigest = null;
    /**
     * True when the live loopback cert differs from the APK-bundled pin (e.g.
     * after hot-updating official Google AGY core) so WebView warms up its
     * loopback SSL exception for 127.0.0.1:<port> before loading the app UI.
     */
    public static volatile boolean needsWebViewSslWarmup = false;

    /** Fail-closed startup error, surfaced to the UI instead of a hung splash. */
    public static volatile String lastError = null;
    /** True while an unexpected exit is being auto-restarted (transient, not fatal). */
    public static volatile boolean restarting = false;
    /** Bumped on every successful ready; the UI reloads the app when it changes. */
    public static volatile int readyGeneration = 0;

    public static void addListener(StateListener listener) {
        if (listener != null) {
            LISTENERS.addIfAbsent(listener);
        }
    }

    public static void removeListener(StateListener listener) {
        if (listener != null) {
            LISTENERS.remove(listener);
        }
    }

    public static void notifyStateChanged() {
        for (StateListener listener : LISTENERS) {
            try {
                listener.onCoreStateChanged();
            } catch (Throwable ignored) {
            }
        }
    }
}
