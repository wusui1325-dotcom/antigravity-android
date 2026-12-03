package com.agy.drive;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * Minimal RFC 8252 loopback redirect receiver. Binds 127.0.0.1 on an ephemeral
 * port, waits for the single OAuth redirect GET, answers with a localized
 * "return to the app" page, and hands the query parameters back. Loopback
 * redirects need no pre-registered URI for installed-app OAuth clients.
 */
final class LoopbackAuthServer implements AutoCloseable {

    private final ServerSocket server;

    LoopbackAuthServer() throws Exception {
        server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
    }

    int port() {
        return server.getLocalPort();
    }

    String redirectUri() {
        return "http://127.0.0.1:" + server.getLocalPort();
    }

    /**
     * Blocks until the browser delivers the redirect or the timeout elapses.
     * Returns the parsed query parameters of the first request, or null on
     * timeout/error.
     */
    Map<String, String> awaitRequest(long timeoutMs) {
        Socket socket = null;
        try {
            server.setSoTimeout((int) Math.min(timeoutMs, Integer.MAX_VALUE));
            socket = server.accept();
            socket.setSoTimeout(5000);
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1));
            String requestLine = reader.readLine();
            if (requestLine == null) {
                return null;
            }
            // Drain headers so the browser gets a clean response.
            while (true) {
                String line = reader.readLine();
                if (line == null || line.isEmpty()) {
                    break;
                }
            }
            Map<String, String> params = parseQuery(requestLine);
            writePage(socket, params.containsKey("error"));
            return params;
        } catch (Exception e) {
            return null;
        } finally {
            if (socket != null) {
                try {
                    socket.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static Map<String, String> parseQuery(String requestLine) {
        Map<String, String> out = new HashMap<>();
        // "GET /?code=...&state=... HTTP/1.1"
        String[] parts = requestLine.split(" ");
        if (parts.length < 2) {
            return out;
        }
        int q = parts[1].indexOf('?');
        if (q < 0) {
            return out;
        }
        for (String pair : parts[1].substring(q + 1).split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            try {
                out.put(URLDecoder.decode(pair.substring(0, eq), "UTF-8"),
                        URLDecoder.decode(pair.substring(eq + 1), "UTF-8"));
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    private static void writePage(Socket socket, boolean failed) throws Exception {
        String title = failed ? "登入未完成" : "登入完成";
        String body = failed
                ? "Google 授權失敗或已取消，請返回 Antigravity 重試。"
                : "Google 授權完成，請返回 Antigravity 繼續。";
        String html = "<!DOCTYPE html><html lang=\"zh-Hant\"><head><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<title>" + title + "</title>"
                + "<style>body{font-family:sans-serif;display:flex;min-height:90vh;align-items:center;"
                + "justify-content:center;background:#101010;color:#eee;margin:0}"
                + ".card{text-align:center;padding:24px}</style></head>"
                + "<body><div class=\"card\"><h2>" + title + "</h2><p>" + body + "</p></div></body></html>";
        byte[] payload = html.getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\n"
                + "Content-Length: " + payload.length + "\r\nConnection: close\r\n\r\n";
        OutputStream out = socket.getOutputStream();
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        out.write(payload);
        out.flush();
    }

    @Override
    public void close() {
        try {
            server.close();
        } catch (Exception ignored) {
        }
    }
}
