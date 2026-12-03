package com.agy.drive;

import android.util.Log;

import com.agy.ui.MainActivity;

import org.json.JSONObject;

import java.lang.ref.WeakReference;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * WebView-facing Drive workspace API. Network work stays on a single executor
 * so syncs cannot overlap; results are delivered to {@code window.__agyDriveOn}.
 * Tokens never cross this boundary.
 */
public final class DriveBridge {

    private static final String TAG = "DriveBridge";

    private final DrivePaths paths;
    private final DriveTokenStore store;
    private final DriveAuthManager auth;
    private final DriveSyncManager sync;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private volatile WeakReference<MainActivity> activityRef;

    public DriveBridge(android.content.Context context) {
        this.paths = new DrivePaths(context);
        this.paths.ensureDirs();
        this.store = new DriveTokenStore(paths);
        this.auth = new DriveAuthManager(context, store);
        this.sync = new DriveSyncManager(paths, new DriveClient(auth, store));
    }

    public void setActivity(MainActivity activity) {
        this.activityRef = activity != null ? new WeakReference<MainActivity>(activity) : null;
    }

    public String getState() {
        try {
            JSONObject o = new JSONObject();
            o.put("configured", DriveConfig.isConfigured());
            o.put("signedIn", store.isSignedIn());
            o.put("email", store.email());
            o.put("displayName", store.displayName());
            o.put("signInInFlight", auth.isSignInInFlight());
            JSONObject active = sync.readActive();
            o.put("active", active == null ? JSONObject.NULL : active);
            return o.toString();
        } catch (Exception e) {
            return "{\"configured\":false,\"signedIn\":false}";
        }
    }

    public void startSignIn(String requestId) {
        if (!validRequest(requestId)) {
            return;
        }
        if (!DriveConfig.isConfigured()) {
            emit(requestId, error("not_configured"));
            return;
        }
        auth.startSignIn(new DriveAuthManager.Callback() {
            @Override
            public void onDone(boolean ok, String error) {
                emit(requestId, ok ? okState() : error(error == null ? "sign_in_failed" : error));
            }
        });
    }

    public void signOut(final String requestId) {
        if (!validRequest(requestId)) {
            return;
        }
        auth.signOut(new DriveAuthManager.Callback() {
            @Override
            public void onDone(boolean ok, String error) {
                emit(requestId, okState());
            }
        });
    }

    public void listWorkspaces(String requestId) {
        run(requestId, new Job() {
            @Override
            public JSONObject call() throws Exception {
                requireSignedIn();
                return sync.listWorkspaces();
            }
        });
    }

    public void browse(String requestId, final String folderId) {
        run(requestId, new Job() {
            @Override
            public JSONObject call() throws Exception {
                requireSignedIn();
                DriveSyncManager.requireId(folderId == null || folderId.isEmpty() ? "root" : folderId);
                return sync.browse(folderId);
            }
        });
    }

    public void createWorkspace(String requestId, final String name) {
        run(requestId, new Job() {
            @Override
            public JSONObject call() throws Exception {
                requireSignedIn();
                return sync.createWorkspace(name);
            }
        });
    }

    public void openWorkspace(String requestId, final String folderId) {
        run(requestId, new Job() {
            @Override
            public JSONObject call() throws Exception {
                requireSignedIn();
                return sync.open(folderId);
            }
        });
    }

    public void syncWorkspace(String requestId, final String folderId) {
        run(requestId, new Job() {
            @Override
            public JSONObject call() throws Exception {
                requireSignedIn();
                String target = folderId;
                if (target == null || target.isEmpty()) {
                    JSONObject active = sync.readActive();
                    if (active == null) {
                        throw DriveException.of("no_active_workspace");
                    }
                    target = active.optString("folderId");
                }
                final String watched = target;
                return sync.sync(watched, new DriveSyncManager.Progress() {
                    @Override
                    public void onProgress(int done, int total, String label) {
                        try {
                            JSONObject event = new JSONObject();
                            event.put("done", done);
                            event.put("total", total);
                            event.put("label", label == null ? "" : label);
                            emit("progress", event);
                        } catch (Exception ignored) {
                        }
                    }
                });
            }
        });
    }

    public void clearActive() {
        executor.execute(new Runnable() {
            @Override
            public void run() {
                sync.clearActive();
            }
        });
    }

    private void requireSignedIn() throws DriveException {
        if (!store.isSignedIn()) {
            throw DriveException.of("not_signed_in");
        }
    }

    private interface Job {
        JSONObject call() throws Exception;
    }

    private void run(final String requestId, final Job job) {
        if (!validRequest(requestId)) {
            return;
        }
        executor.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    JSONObject result = job.call();
                    if (!result.has("ok")) {
                        result.put("ok", true);
                    }
                    emit(requestId, result);
                } catch (DriveException e) {
                    emit(requestId, error(e.code));
                } catch (Exception e) {
                    Log.w(TAG, "drive call failed: " + e.getClass().getSimpleName());
                    emit(requestId, error("drive_error"));
                }
            }
        });
    }

    private JSONObject okState() {
        try {
            return new JSONObject(getState()).put("ok", true);
        } catch (Exception e) {
            return error("drive_error");
        }
    }

    static JSONObject error(String code) {
        JSONObject o = new JSONObject();
        try {
            String normalized = code == null ? "drive_error" : code;
            if (normalized.startsWith("oauth_error:")) {
                normalized = "oauth_denied";
            }
            o.put("ok", false);
            o.put("error", normalized);
            o.put("message", message(normalized));
        } catch (Exception ignored) {
        }
        return o;
    }

    static String message(String code) {
        if ("not_configured".equals(code)) {
            return "尚未設定 Google 雲端硬碟。請在建置時提供桌面應用程式 OAuth 用戶端 ID，步驟見說明文件。";
        }
        if ("not_signed_in".equals(code)) {
            return "尚未連結 Google 雲端硬碟。";
        }
        if ("sign_in_already_running".equals(code)) {
            return "登入程序進行中，請在瀏覽器完成授權。";
        }
        if ("sign_in_timeout".equals(code)) {
            return "登入逾時，請再試一次。";
        }
        if ("no_browser".equals(code)) {
            return "找不到可用的瀏覽器，無法開啟 Google 登入。";
        }
        if ("oauth_denied".equals(code) || "bad_redirect".equals(code)) {
            return "Google 授權未完成或已取消。";
        }
        if ("token_exchange_failed".equals(code) || "token_exchange_error".equals(code)
                || "no_refresh_token".equals(code)) {
            return "無法換取 Google 授權，請確認用戶端 ID 與授權畫面設定。";
        }
        if ("auth_expired".equals(code)) {
            return "Google 授權已失效，請重新登入。";
        }
        if ("forbidden".equals(code)) {
            return "Google 拒絕存取。請確認已啟用雲端硬碟 API，且授權範圍正確。";
        }
        if ("not_found".equals(code)) {
            return "找不到這個雲端硬碟項目。";
        }
        if ("not_a_folder".equals(code)) {
            return "只能把資料夾開啟為工作區。";
        }
        if ("bad_name".equals(code)) {
            return "工作區名稱無效。請使用 1 到 80 個字元，且不要包含斜線。";
        }
        if ("no_active_workspace".equals(code)) {
            return "目前沒有開啟中的雲端硬碟工作區。";
        }
        if ("file_too_large".equals(code)) {
            return "檔案超過 8 MB，已略過。";
        }
        if ("network".equals(code) || "loopback_unavailable".equals(code)) {
            return "無法連線至 Google 雲端硬碟，請檢查網路後重試。";
        }
        if (code != null && code.startsWith("http_")) {
            return "雲端硬碟要求失敗（" + code.substring(5) + "）。";
        }
        return "雲端硬碟操作失敗，請稍後再試。";
    }

    private void emit(final String channel, final JSONObject payload) {
        final MainActivity activity = activityRef != null ? activityRef.get() : null;
        if (activity == null) {
            return;
        }
        final String script = "window.__agyDriveOn&&window.__agyDriveOn("
                + JSONObject.quote(channel) + "," + payload.toString() + ");";
        activity.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                activity.evaluateJs(script);
            }
        });
    }

    private static boolean validRequest(String requestId) {
        if (requestId == null || requestId.length() < 1 || requestId.length() > 40) {
            return false;
        }
        for (int i = 0; i < requestId.length(); i++) {
            char c = requestId.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '_' || c == '-';
            if (!ok) {
                return false;
            }
        }
        return true;
    }
}
