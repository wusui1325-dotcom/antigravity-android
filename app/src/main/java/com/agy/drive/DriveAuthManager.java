package com.agy.drive;

import android.content.Context;
import android.util.Log;

import com.agy.oauth.CustomTabLauncher;
import com.agy.util.SensitiveDataRedactor;

import org.json.JSONObject;

import java.net.URLEncoder;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Google sign-in for Drive using OAuth 2.0 for installed apps: PKCE + a
 * loopback redirect, no client secret and no Play Services dependency. The
 * flow runs fully on a background executor; the web layer polls account state
 * through DriveBridge while the browser is in front.
 */
public final class DriveAuthManager {

    private static final String TAG = "DriveAuth";
    private static final String AUTH_ENDPOINT = "https://accounts.google.com/o/oauth2/v2/auth";
    private static final String TOKEN_ENDPOINT = "https://oauth2.googleapis.com/token";
    private static final String REVOKE_ENDPOINT = "https://oauth2.googleapis.com/revoke";
    private static final long SIGN_IN_TIMEOUT_MS = 5 * 60 * 1000;

    public interface Callback {
        void onDone(boolean ok, String error);
    }

    private final Context appContext;
    private final DriveTokenStore store;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private volatile boolean signInInFlight;

    public DriveAuthManager(Context context, DriveTokenStore store) {
        this.appContext = context.getApplicationContext();
        this.store = store;
    }

    public boolean isSignInInFlight() {
        return signInInFlight;
    }

    /**
     * Starts the browser sign-in. The callback fires on the executor thread
     * once the loopback server receives the redirect and tokens are exchanged.
     */
    public void startSignIn(final Callback callback) {
        if (!DriveConfig.isConfigured()) {
            callback.onDone(false, "drive_not_configured");
            return;
        }
        if (signInInFlight) {
            callback.onDone(false, "sign_in_already_running");
            return;
        }
        signInInFlight = true;
        executor.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    doSignIn(callback);
                } finally {
                    signInInFlight = false;
                }
            }
        });
    }

    private void doSignIn(Callback callback) {
        final LoopbackAuthServer server;
        try {
            server = new LoopbackAuthServer();
        } catch (Exception e) {
            callback.onDone(false, "loopback_unavailable");
            return;
        }
        try {
            Pkce pkce = Pkce.create();
            String state = Pkce.randomToken(16);
            String url = AUTH_ENDPOINT
                    + "?client_id=" + enc(DriveConfig.clientId())
                    + "&redirect_uri=" + enc(server.redirectUri())
                    + "&response_type=code"
                    + "&scope=" + enc(DriveConfig.scopes())
                    + "&access_type=offline"
                    + "&prompt=consent"
                    + "&state=" + enc(state)
                    + "&code_challenge=" + enc(pkce.challenge)
                    + "&code_challenge_method=S256";
            boolean opened = new CustomTabLauncher().openInBrowser(appContext, url);
            if (!opened) {
                callback.onDone(false, "no_browser");
                return;
            }
            Map<String, String> params = server.awaitRequest(SIGN_IN_TIMEOUT_MS);
            if (params == null) {
                callback.onDone(false, "sign_in_timeout");
                return;
            }
            if (params.containsKey("error")) {
                callback.onDone(false, "oauth_error:" + params.get("error"));
                return;
            }
            String code = params.get("code");
            if (code == null || code.isEmpty() || !state.equals(params.get("state"))) {
                callback.onDone(false, "bad_redirect");
                return;
            }
            exchangeCode(code, server.redirectUri(), pkce.verifier, callback);
        } finally {
            server.close();
        }
    }

    private void exchangeCode(String code, String redirectUri, String verifier, Callback callback) {
        try {
            Map<String, String> form = new HashMap<>();
            form.put("client_id", DriveConfig.clientId());
            form.put("code", code);
            form.put("code_verifier", verifier);
            form.put("redirect_uri", redirectUri);
            form.put("grant_type", "authorization_code");
            DriveHttp.Response resp = DriveHttp.postForm(TOKEN_ENDPOINT, form);
            JSONObject json = resp.json();
            if (resp.code != 200) {
                Log.w(TAG, "code exchange failed: HTTP " + resp.code);
                callback.onDone(false, "token_exchange_failed");
                return;
            }
            String refresh = json.optString("refresh_token", "");
            String access = json.optString("access_token", "");
            if (refresh.isEmpty()) {
                // Google only returns a refresh token on the first consent (or
                // with prompt=consent). A missing one means we cannot maintain
                // a durable grant, so treat it as a real failure.
                callback.onDone(false, "no_refresh_token");
                return;
            }
            store.saveAccessToken(access, json.optLong("expires_in", 3600));
            store.saveGrant(refresh, "", "");
            fetchAndStoreProfile(access);
            callback.onDone(true, null);
        } catch (Exception e) {
            Log.w(TAG, "code exchange error: " + e.getClass().getSimpleName());
            callback.onDone(false, "token_exchange_error");
        }
    }

    /** Reads the Drive about endpoint for a display name + email (drive scope suffices). */
    private void fetchAndStoreProfile(String accessToken) {
        try {
            DriveHttp.Response resp = DriveHttp.get(
                    "https://www.googleapis.com/drive/v3/about?fields=user", accessToken);
            if (resp.code == 200) {
                JSONObject user = resp.json().optJSONObject("user");
                if (user != null) {
                    store.saveGrant(null,
                            user.optString("emailAddress", ""),
                            user.optString("displayName", ""));
                }
            }
        } catch (Exception ignored) {
        }
    }

    /**
     * Returns a usable access token, refreshing it first when the cached one
     * expired. Synchronized so concurrent syncs share one refresh round-trip.
     * Throws when the grant is gone or the refresh fails.
     */
    public synchronized String requireAccessToken() throws Exception {
        String cached = store.cachedAccessToken();
        if (!cached.isEmpty()) {
            return cached;
        }
        String refresh = store.refreshToken();
        if (refresh.isEmpty()) {
            throw new DriveHttp.HttpError(401, "not signed in");
        }
        Map<String, String> form = new HashMap<>();
        form.put("client_id", DriveConfig.clientId());
        form.put("refresh_token", refresh);
        form.put("grant_type", "refresh_token");
        DriveHttp.Response resp = DriveHttp.postForm(TOKEN_ENDPOINT, form);
        JSONObject json = resp.json();
        if (resp.code != 200) {
            String error = json.optString("error", "");
            if ("invalid_grant".equals(error)) {
                // Grant revoked or expired: drop the stale local copy.
                store.clear();
            }
            throw new DriveHttp.HttpError(resp.code, "refresh failed: " + error);
        }
        String access = json.optString("access_token", "");
        if (access.isEmpty()) {
            throw new DriveHttp.HttpError(-1, "empty access token");
        }
        store.saveAccessToken(access, json.optLong("expires_in", 3600));
        return access;
    }

    private static String enc(String value) {
        try {
            return URLEncoder.encode(value, "UTF-8");
        } catch (Exception e) {
            return value;
        }
    }

    /** Revokes the grant at Google and wipes local tokens. Best effort. */
    public void signOut(final Callback callback) {
        executor.execute(new Runnable() {
            @Override
            public void run() {
                String refresh = store.refreshToken();
                if (!refresh.isEmpty()) {
                    try {
                        Map<String, String> form = new HashMap<>();
                        form.put("token", refresh);
                        DriveHttp.postForm(REVOKE_ENDPOINT, form);
                    } catch (Exception e) {
                        Log.w(TAG, "revoke failed: "
                                + SensitiveDataRedactor.redactLine(String.valueOf(e.getMessage())));
                    }
                }
                store.clear();
                if (callback != null) {
                    callback.onDone(true, null);
                }
            }
        });
    }
}
