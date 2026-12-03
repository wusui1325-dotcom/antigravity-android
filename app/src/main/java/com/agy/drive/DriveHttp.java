package com.agy.drive;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Small HTTPS helper for Google endpoints. Plain HttpURLConnection keeps the
 * app free of Play Services / OkHttp dependencies (the build classpath is
 * android.jar only).
 */
final class DriveHttp {

    static final class Response {
        final int code;
        final String body;

        Response(int code, String body) {
            this.code = code;
            this.body = body;
        }

        JSONObject json() throws Exception {
            return new JSONObject(body == null || body.isEmpty() ? "{}" : body);
        }
    }

    /** Checked failure carrying the HTTP status so callers can react to 401/404. */
    static final class HttpError extends Exception {
        final int code;

        HttpError(int code, String message) {
            super(message);
            this.code = code;
        }
    }

    private DriveHttp() {
    }

    static Response get(String url, String bearer) throws Exception {
        HttpURLConnection conn = open(url, "GET", bearer);
        return finish(conn);
    }

    static Response postForm(String url, Map<String, String> form) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : form.entrySet()) {
            if (sb.length() > 0) {
                sb.append('&');
            }
            sb.append(URLEncoder.encode(e.getKey(), "UTF-8")).append('=')
                    .append(URLEncoder.encode(e.getValue() == null ? "" : e.getValue(), "UTF-8"));
        }
        byte[] payload = sb.toString().getBytes(StandardCharsets.UTF_8);
        HttpURLConnection conn = open(url, "POST", null);
        conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
        conn.setRequestProperty("Content-Length", String.valueOf(payload.length));
        conn.setDoOutput(true);
        try (OutputStream out = conn.getOutputStream()) {
            out.write(payload);
        }
        return finish(conn);
    }

    static Response sendJson(String method, String url, String bearer, JSONObject body) throws Exception {
        byte[] payload = body == null ? new byte[0]
                : body.toString().getBytes(StandardCharsets.UTF_8);
        HttpURLConnection conn = open(url, method, bearer);
        if (payload.length > 0) {
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("Content-Length", String.valueOf(payload.length));
            conn.setDoOutput(true);
            try (OutputStream out = conn.getOutputStream()) {
                out.write(payload);
            }
        }
        return finish(conn);
    }

    static Response sendBytes(String method, String url, String bearer,
                              String contentType, byte[] payload) throws Exception {
        HttpURLConnection conn = open(url, method, bearer);
        conn.setRequestProperty("Content-Type", contentType);
        conn.setRequestProperty("Content-Length", String.valueOf(payload.length));
        conn.setDoOutput(true);
        try (OutputStream out = conn.getOutputStream()) {
            out.write(payload);
        }
        return finish(conn);
    }

    /** Streams a successful response body into {@code sink}; throws HttpError otherwise. */
    static void download(String url, String bearer, java.io.File dest) throws Exception {
        HttpURLConnection conn = open(url, "GET", bearer);
        int code = conn.getResponseCode();
        if (code < 200 || code >= 300) {
            throw new HttpError(code, readBody(conn));
        }
        java.io.File tmp = new java.io.File(dest.getParentFile(), dest.getName() + ".agy-drive-tmp");
        try (InputStream in = conn.getInputStream();
             OutputStream out = new java.io.FileOutputStream(tmp)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            out.flush();
        } catch (Exception e) {
            com.agy.util.IoUtil.deleteQuietly(tmp);
            throw e;
        }
        if (!tmp.renameTo(dest)) {
            com.agy.util.IoUtil.deleteQuietly(tmp);
            throw new HttpError(-1, "rename failed for " + dest.getName());
        }
    }

    private static HttpURLConnection open(String url, String method, String bearer) throws Exception {
        // Android's HttpURLConnection rejects PATCH. Drive accepts the override.
        String httpMethod = method;
        String override = null;
        if ("PATCH".equalsIgnoreCase(method)) {
            httpMethod = "POST";
            override = "PATCH";
        }
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod(httpMethod);
        conn.setConnectTimeout(20000);
        conn.setReadTimeout(60000);
        conn.setRequestProperty("Accept", "application/json");
        if (bearer != null && !bearer.isEmpty()) {
            conn.setRequestProperty("Authorization", "Bearer " + bearer);
        }
        if (override != null) {
            conn.setRequestProperty("X-HTTP-Method-Override", override);
        }
        return conn;
    }

    private static Response finish(HttpURLConnection conn) throws Exception {
        try {
            return new Response(conn.getResponseCode(), readBody(conn));
        } finally {
            conn.disconnect();
        }
    }

    private static String readBody(HttpURLConnection conn) {
        InputStream stream;
        try {
            stream = conn.getResponseCode() >= 400 ? conn.getErrorStream() : conn.getInputStream();
        } catch (Exception e) {
            return "";
        }
        if (stream == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line);
            }
        } catch (Exception ignored) {
        }
        return sb.toString();
    }
}
