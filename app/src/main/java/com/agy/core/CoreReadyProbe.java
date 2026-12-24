package com.agy.core;

import android.content.Context;
import android.util.Log;

import com.agy.util.CoreUrl;
import com.agy.util.ProcessUtils;

import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.security.MessageDigest;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import javax.net.ssl.HttpsURLConnection;

/** One-shot HTTPS and certificate-pin probe of the embedded core origin. */
public final class CoreReadyProbe {

    private static final String TAG = "CoreReadyProbe";
    public static final long READY_TIMEOUT_MS = 60000;
    /** Fast loopback TCP poll gap while the core process is still binding its port. */
    private static final long TCP_RETRY_SLEEP_MS = 15;
    /** Re-probe gap once TCP is up and TLS/HTTP is initializing. */
    private static final long TLS_RETRY_SLEEP_MS = 25;
    private static volatile byte[] expectedCertDigest;

    private CoreReadyProbe() {
    }

    /** Pre-computes the bundled core cert SHA-256 so the first ready probe pays zero I/O. */
    public static void warmUpCertDigest(Context context) {
        if (context == null || expectedCertDigest != null) {
            return;
        }
        try {
            expectedCertDigest(context);
        } catch (Exception ignored) {
        }
    }

    public static boolean probeOnce(Context context, int port) {
        if (context == null) {
            return false;
        }
        // Fast non-TLS loopback check avoids spinning up full SSL handshakes while
        // the Go core binary is still loading before binding its listening socket.
        if (!isTcpPortOpen(port)) {
            ProcessUtils.sleep(TCP_RETRY_SLEEP_MS);
            return false;
        }
        HttpsURLConnection connection = null;
        try {
            URL url = new URL(CoreUrl.startUrl(port));
            connection = (HttpsURLConnection) url.openConnection();
            connection.setConnectTimeout(400);
            connection.setReadTimeout(400);
            connection.setUseCaches(false);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod("GET");
            connection.connect();

            int responseCode = connection.getResponseCode();
            if (responseCode < 100 || responseCode > 599) {
                ProcessUtils.sleep(TLS_RETRY_SLEEP_MS);
                return false;
            }
            Certificate[] chain = connection.getServerCertificates();
            if (chain.length == 0 || !(chain[0] instanceof X509Certificate)) {
                ProcessUtils.sleep(TLS_RETRY_SLEEP_MS);
                return false;
            }
            byte[] expected = expectedCertDigest(context);
            byte[] actual = sha256(chain[0].getEncoded());
            boolean matched = expected != null && MessageDigest.isEqual(expected, actual);
            if (!matched) {
                ProcessUtils.sleep(TLS_RETRY_SLEEP_MS);
            }
            return matched;
        } catch (Exception notReadyOrUntrusted) {
            ProcessUtils.sleep(TLS_RETRY_SLEEP_MS);
            return false;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private static boolean isTcpPortOpen(int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 80);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static byte[] expectedCertDigest(Context context) throws Exception {
        byte[] cached = expectedCertDigest;
        if (cached != null) {
            return cached;
        }
        synchronized (CoreReadyProbe.class) {
            cached = expectedCertDigest;
            if (cached != null) {
                return cached;
            }
            int resourceId = context.getResources().getIdentifier(
                    "agy_core_cert", "raw", context.getPackageName());
            if (resourceId == 0) {
                Log.e(TAG, "bundled core certificate resource is missing");
                return null;
            }
            try (InputStream input = context.getResources().openRawResource(resourceId)) {
                Certificate certificate = CertificateFactory.getInstance("X.509")
                        .generateCertificate(input);
                if (!(certificate instanceof X509Certificate)) {
                    return null;
                }
                cached = sha256(certificate.getEncoded());
                expectedCertDigest = cached;
                return cached;
            }
        }
    }

    private static byte[] sha256(byte[] input) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(input);
    }
}
