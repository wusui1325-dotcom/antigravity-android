package com.agy.core;

import android.content.Context;
import android.util.Log;

import com.agy.util.CoreUrl;
import com.agy.util.ProcessUtils;

import java.io.InputStream;
import java.net.ConnectException;
import java.net.URL;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * One-shot HTTPS probe of the embedded loopback core origin (127.0.0.1:<port>).
 *
 * First attempts standard Android network_security_config validation (bundled
 * {@code @raw/agy_core_cert}). If the official Google Antigravity core rotates
 * its self-signed loopback certificate in a hot-updated release (e.g. 2.43.1+)
 * or the OS rejects the bundled self-signed cert, falls back strictly for
 * 127.0.0.1 to capture the live server certificate digest and flag WebView for
 * a one-shot loopback TLS warmup instead of hanging for 60 seconds.
 */
public final class CoreReadyProbe {

    private static final String TAG = "CoreReadyProbe";
    public static final long READY_TIMEOUT_MS = 60000;
    /** Poll gap while the core process has not yet bound its loopback socket. */
    private static final long CONNECT_RETRY_SLEEP_MS = 40;
    /** Poll gap on transient TLS/HTTP startup errors. */
    private static final long TLS_RETRY_SLEEP_MS = 80;
    private static volatile byte[] expectedCertDigest;
    private static volatile SSLSocketFactory loopbackSslFactory;

    private static final HostnameVerifier LOOPBACK_HOST_VERIFIER = new HostnameVerifier() {
        @Override
        public boolean verify(String hostname, SSLSession session) {
            return "127.0.0.1".equals(hostname) || "localhost".equals(hostname);
        }
    };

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
        // Probe HTTPS directly without a separate raw-TCP connect/close precheck
        // (raw TCP probes cause Go's HTTPS server to spam "TLS handshake error: EOF").
        HttpsURLConnection connection = null;
        try {
            URL url = new URL(CoreUrl.startUrl(port));
            connection = (HttpsURLConnection) url.openConnection();
            connection.setConnectTimeout(300);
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
            byte[] actual = sha256(chain[0].getEncoded());
            byte[] expected = expectedCertDigest(context);
            CoreRuntimeState.liveCertDigest = actual;
            boolean pinnedMatch = expected != null && MessageDigest.isEqual(expected, actual);
            CoreRuntimeState.needsWebViewSslWarmup = !pinnedMatch;
            if (!pinnedMatch) {
                Log.i(TAG, "Loopback core ready (trusted by OS, cert rotated from bundled pin)");
            }
            return true;
        } catch (SSLException sslError) {
            // The loopback HTTPS port IS listening, but its self-signed cert is not
            // trusted by network_security_config (e.g. rotated cert in a hot-updated
            // official Google AGY core or stricter OS trust policy). Probe strictly
            // on 127.0.0.1 to capture its live cert digest and enable WebView warmup.
            return probeLoopbackRotatedCert(port);
        } catch (ConnectException notListeningYet) {
            ProcessUtils.sleep(CONNECT_RETRY_SLEEP_MS);
            return false;
        } catch (Exception notReady) {
            ProcessUtils.sleep(TLS_RETRY_SLEEP_MS);
            return false;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private static boolean probeLoopbackRotatedCert(int port) {
        HttpsURLConnection connection = null;
        try {
            SSLSocketFactory factory = getLoopbackSslFactory();
            if (factory == null) {
                ProcessUtils.sleep(TLS_RETRY_SLEEP_MS);
                return false;
            }
            URL url = new URL(CoreUrl.startUrl(port));
            if (!"127.0.0.1".equals(url.getHost())) {
                return false;
            }
            connection = (HttpsURLConnection) url.openConnection();
            connection.setSSLSocketFactory(factory);
            connection.setHostnameVerifier(LOOPBACK_HOST_VERIFIER);
            connection.setConnectTimeout(300);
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
            CoreRuntimeState.liveCertDigest = sha256(chain[0].getEncoded());
            CoreRuntimeState.needsWebViewSslWarmup = true;
            Log.w(TAG, "Core loopback TLS cert differs from bundled pin; enabled loopback WebView TLS warmup");
            return true;
        } catch (Exception e) {
            ProcessUtils.sleep(TLS_RETRY_SLEEP_MS);
            return false;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private static SSLSocketFactory getLoopbackSslFactory() {
        SSLSocketFactory cached = loopbackSslFactory;
        if (cached != null) {
            return cached;
        }
        synchronized (CoreReadyProbe.class) {
            if (loopbackSslFactory != null) {
                return loopbackSslFactory;
            }
            try {
                TrustManager[] trustLoopback = new TrustManager[]{
                        new X509TrustManager() {
                            @Override
                            public void checkClientTrusted(X509Certificate[] chain, String authType) {
                            }

                            @Override
                            public void checkServerTrusted(X509Certificate[] chain, String authType) {
                            }

                            @Override
                            public X509Certificate[] getAcceptedIssuers() {
                                return new X509Certificate[0];
                            }
                        }
                };
                SSLContext sc = SSLContext.getInstance("TLS");
                sc.init(null, trustLoopback, new SecureRandom());
                loopbackSslFactory = sc.getSocketFactory();
                return loopbackSslFactory;
            } catch (Exception e) {
                Log.e(TAG, "Cannot create loopback SSLSocketFactory", e);
                return null;
            }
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
