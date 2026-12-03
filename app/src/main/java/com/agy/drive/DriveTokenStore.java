package com.agy.drive;

import com.agy.util.AtomicFileWriter;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;

/**
 * Persists the Drive OAuth grant and account profile in one app-private JSON
 * file. The file holds a refresh token, so it is kept owner-readable only and
 * is never written to logs; callers must not print its contents.
 */
public final class DriveTokenStore {

    private final DrivePaths paths;

    public DriveTokenStore(DrivePaths paths) {
        this.paths = paths;
    }

    public synchronized boolean isSignedIn() {
        return !refreshToken().isEmpty();
    }

    public synchronized String refreshToken() {
        return load().optString("refresh_token", "");
    }

    public synchronized String email() {
        return load().optString("email", "");
    }

    public synchronized String displayName() {
        return load().optString("display_name", "");
    }

    /** Cached access token; may be expired, check expiresAt first. */
    public synchronized String cachedAccessToken() {
        JSONObject o = load();
        long exp = o.optLong("access_expires_at", 0);
        if (exp - 60000 <= System.currentTimeMillis()) {
            return "";
        }
        return o.optString("access_token", "");
    }

    public synchronized void saveGrant(String refreshToken, String email, String displayName) {
        JSONObject o = load();
        try {
            if (refreshToken != null && !refreshToken.isEmpty()) {
                o.put("refresh_token", refreshToken);
            }
            o.put("email", email == null ? "" : email);
            o.put("display_name", displayName == null ? "" : displayName);
            write(o);
        } catch (Exception ignored) {
        }
    }

    public synchronized void saveAccessToken(String accessToken, long expiresInSeconds) {
        JSONObject o = load();
        try {
            o.put("access_token", accessToken == null ? "" : accessToken);
            o.put("access_expires_at", System.currentTimeMillis() + Math.max(0, expiresInSeconds) * 1000L);
            write(o);
        } catch (Exception ignored) {
        }
    }

    /** Drops the cached access token while keeping the refresh grant. */
    public synchronized void clearAccessCache() {
        JSONObject o = load();
        o.remove("access_token");
        o.remove("access_expires_at");
        try {
            write(o);
        } catch (Exception ignored) {
        }
    }

    public synchronized void clear() {
        File f = paths.accountFile();
        if (f.isFile()) {
            f.delete();
        }
    }

    private JSONObject load() {
        File f = paths.accountFile();
        if (!f.isFile()) {
            return new JSONObject();
        }
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[(int) Math.min(f.length(), 64 * 1024)];
            int n = in.read(buf);
            if (n <= 0) {
                return new JSONObject();
            }
            return new JSONObject(new String(buf, 0, n, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private void write(JSONObject o) throws Exception {
        paths.ensureDirs();
        File f = paths.accountFile();
        AtomicFileWriter.writeText(f, o.toString());
        // Best effort: refresh tokens must not be world-readable.
        f.setReadable(false, false);
        f.setReadable(true, true);
    }
}
