package com.agy.drive;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * Google Drive v3 client for one personal account. Covers the workspace
 * operations this edition needs: list, create folders, upload, download, and
 * trash. Google-native docs are not converted; callers skip those mime types.
 */
public final class DriveClient {

    static final String FOLDER_MIME = "application/vnd.google-apps.folder";
    private static final String API = "https://www.googleapis.com/drive/v3";
    private static final String UPLOAD = "https://www.googleapis.com/upload/drive/v3";
    private static final String FILE_FIELDS = "id,name,mimeType,modifiedTime,size,md5Checksum";

    private final DriveAuthManager auth;
    private final DriveTokenStore store;

    public DriveClient(DriveAuthManager auth, DriveTokenStore store) {
        this.auth = auth;
        this.store = store;
    }

    /** App-managed root under My Drive, created on first use. */
    public String ensureAppRoot() throws Exception {
        String name = DriveConfig.rootFolderName();
        JSONObject found = findChildFolder("root", name);
        if (found != null) {
            return found.getString("id");
        }
        return createFolder("root", name).getString("id");
    }

    public JSONObject findChildFolder(String parentId, String name) throws Exception {
        String q = "name = '" + escapeQuery(name) + "' and '" + escapeQuery(parentId)
                + "' in parents and mimeType = '" + FOLDER_MIME + "' and trashed = false";
        JSONArray files = query(q, 10);
        return files.length() == 0 ? null : files.getJSONObject(0);
    }

    public JSONObject getFile(String fileId) throws Exception {
        String url = API + "/files/" + enc(fileId) + "?fields=" + enc(FILE_FIELDS + ",trashed");
        return getJson(url);
    }

    public JSONArray listChildren(String parentId) throws Exception {
        String q = "'" + escapeQuery(parentId) + "' in parents and trashed = false";
        return query(q, 5000);
    }

    public JSONObject createFolder(String parentId, String name) throws Exception {
        JSONObject meta = new JSONObject();
        meta.put("name", name);
        meta.put("mimeType", FOLDER_MIME);
        meta.put("parents", new JSONArray().put(parentId));
        String url = API + "/files?fields=" + enc(FILE_FIELDS);
        return request("POST", url, meta, null, null);
    }

    public JSONObject createFile(String parentId, String name, byte[] data) throws Exception {
        String boundary = "agydrive" + Long.toHexString(System.nanoTime());
        JSONObject meta = new JSONObject();
        meta.put("name", name);
        meta.put("parents", new JSONArray().put(parentId));
        byte[] head = ("--" + boundary + "\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n"
                + meta.toString() + "\r\n--" + boundary
                + "\r\nContent-Type: application/octet-stream\r\n\r\n")
                .getBytes(StandardCharsets.UTF_8);
        byte[] tail = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);
        byte[] body = concat(head, data, tail);
        String url = UPLOAD + "/files?uploadType=multipart&fields=" + enc(FILE_FIELDS);
        return request("POST", url, null, body, "multipart/related; boundary=" + boundary);
    }

    public JSONObject updateContent(String fileId, byte[] data) throws Exception {
        String url = UPLOAD + "/files/" + enc(fileId) + "?uploadType=media&fields=" + enc(FILE_FIELDS);
        return request("PATCH", url, null, data, "application/octet-stream");
    }

    public void download(String fileId, File dest) throws Exception {
        File parent = dest.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw DriveException.of("local_io");
        }
        final String url = API + "/files/" + enc(fileId) + "?alt=media";
        withAuth(new Authed<Void>() {
            @Override
            public Void run(String token) throws Exception {
                DriveHttp.download(url, token, dest);
                return null;
            }
        });
    }

    /** Moves a file to Drive trash so the user can restore it. */
    public void trash(String fileId) throws Exception {
        JSONObject meta = new JSONObject();
        meta.put("trashed", true);
        String url = API + "/files/" + enc(fileId) + "?fields=id";
        request("PATCH", url, meta, null, null);
    }

    private JSONArray query(String q, int cap) throws Exception {
        JSONArray all = new JSONArray();
        String page = null;
        for (int i = 0; i < 30 && all.length() < cap; i++) {
            String url = API + "/files?pageSize=200&spaces=drive&fields="
                    + enc("nextPageToken,files(" + FILE_FIELDS + ")") + "&q=" + enc(q);
            if (page != null) {
                url += "&pageToken=" + enc(page);
            }
            JSONObject json = getJson(url);
            JSONArray files = json.optJSONArray("files");
            if (files != null) {
                for (int n = 0; n < files.length() && all.length() < cap; n++) {
                    all.put(files.getJSONObject(n));
                }
            }
            page = json.optString("nextPageToken", "");
            if (page.isEmpty()) {
                break;
            }
        }
        return all;
    }

    private JSONObject getJson(String url) throws Exception {
        return request("GET", url, null, null, null);
    }

    private JSONObject request(final String method, final String url, final JSONObject json,
                               final byte[] raw, final String contentType) throws Exception {
        return withAuth(new Authed<JSONObject>() {
            @Override
            public JSONObject run(String token) throws Exception {
                DriveHttp.Response resp = raw != null
                        ? DriveHttp.sendBytes(method, url, token, contentType, raw)
                        : (json != null || "POST".equals(method) || "PATCH".equals(method)
                        ? DriveHttp.sendJson(method, url, token, json)
                        : DriveHttp.get(url, token));
                if (resp.code == 401) {
                    throw new DriveHttp.HttpError(401, "unauthorized");
                }
                if (resp.code < 200 || resp.code >= 300) {
                    throw new DriveHttp.HttpError(resp.code, "http_" + resp.code);
                }
                return resp.json();
            }
        });
    }

    private interface Authed<T> {
        T run(String token) throws Exception;
    }

    private <T> T withAuth(Authed<T> call) throws Exception {
        try {
            return call.run(auth.requireAccessToken());
        } catch (DriveHttp.HttpError first) {
            if (first.code != 401) {
                throw map(first);
            }
            store.clearAccessCache();
            try {
                return call.run(auth.requireAccessToken());
            } catch (DriveHttp.HttpError second) {
                throw map(second);
            }
        }
    }

    private static DriveException map(DriveHttp.HttpError error) {
        if (error.code == 401) {
            return DriveException.of("auth_expired");
        }
        if (error.code == 403) {
            return DriveException.of("forbidden");
        }
        if (error.code == 404) {
            return DriveException.of("not_found");
        }
        if (error.code == -1) {
            return DriveException.of("network");
        }
        return DriveException.of("http_" + error.code);
    }

    static String escapeQuery(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\\", "\\\\").replace("'", "\\'");
    }

    static String enc(String value) {
        try {
            return URLEncoder.encode(value, "UTF-8");
        } catch (Exception e) {
            return value;
        }
    }

    private static byte[] concat(byte[] a, byte[] b, byte[] c) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream(a.length + b.length + c.length);
        out.write(a);
        out.write(b);
        out.write(c);
        return out.toByteArray();
    }
}
