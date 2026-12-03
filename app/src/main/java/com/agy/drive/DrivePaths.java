package com.agy.drive;

import android.content.Context;

import java.io.File;

/**
 * App-private layout for the Drive edition. Everything lives under
 * filesDir/drive so the mirror is readable by the core (same uid), needs no
 * storage permissions, and is removed with the app data.
 *
 *   drive/tokens/account.json     OAuth refresh token + account profile (0600)
 *   drive/workspaces/<id>__<name> local mirror of one Drive workspace folder
 *   drive/state/<folderId>.json   per-workspace sync metadata
 *   drive/state/active.json       last opened workspace pointer
 */
public final class DrivePaths {

    private final File root;

    public DrivePaths(Context context) {
        this.root = new File(context.getApplicationContext().getFilesDir(), "drive");
    }

    public File root() {
        return root;
    }

    public File tokenDir() {
        return new File(root, "tokens");
    }

    public File accountFile() {
        return new File(tokenDir(), "account.json");
    }

    public File workspacesDir() {
        return new File(root, "workspaces");
    }

    public File stateDir() {
        return new File(root, "state");
    }

    public File stateFile(String folderId) {
        return new File(stateDir(), sanitize(folderId) + ".json");
    }

    public File activeFile() {
        return new File(stateDir(), "active.json");
    }

    /** Mirror directory for one Drive folder; the name suffix is cosmetic. */
    public File mirrorDir(String folderId, String displayName) {
        return new File(workspacesDir(), sanitize(folderId) + "__" + sanitize(displayName));
    }

    public void ensureDirs() {
        tokenDir().mkdirs();
        workspacesDir().mkdirs();
        stateDir().mkdirs();
    }

    /** Keep sync bookkeeping filenames safe regardless of Drive-side input. */
    static String sanitize(String value) {
        if (value == null || value.isEmpty()) {
            return "unnamed";
        }
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.'
                    || Character.isLetter(c);
            out.append(ok ? c : '_');
        }
        String s = out.toString();
        // Guard against dot-only names that are special on every filesystem.
        if (s.replace(".", "").isEmpty()) {
            return "unnamed";
        }
        return s.length() > 80 ? s.substring(0, 80) : s;
    }
}
