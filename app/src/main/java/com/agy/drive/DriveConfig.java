package com.agy.drive;

import com.agy.BuildConfig;

/**
 * Build-time Google Drive settings, generated into BuildConfig by
 * modules/builder/01_gen_config.py from config/app.env (+ optional git-ignored
 * config/local.env). The OAuth client is an installed-app ("Desktop") client:
 * it authenticates with PKCE and carries no client secret, so the client ID is
 * not a secret, but it is still kept out of git and injected at build time.
 */
public final class DriveConfig {

    private DriveConfig() {
    }

    /** OAuth 2.0 client ID, or empty when the Drive edition is not configured. */
    public static String clientId() {
        return BuildConfig.DRIVE_CLIENT_ID == null ? "" : BuildConfig.DRIVE_CLIENT_ID.trim();
    }

    /** True once a client ID has been baked in at build time. */
    public static boolean isConfigured() {
        return !clientId().isEmpty();
    }

    /** Space-separated OAuth scope list requested at sign-in. */
    public static String scopes() {
        String s = BuildConfig.DRIVE_SCOPES;
        return (s == null || s.trim().isEmpty())
                ? "https://www.googleapis.com/auth/drive" : s.trim();
    }

    /** Drive folder that acts as the root of all app-managed workspaces. */
    public static String rootFolderName() {
        String s = BuildConfig.DRIVE_ROOT_FOLDER;
        return (s == null || s.trim().isEmpty()) ? "Antigravity" : s.trim();
    }
}
