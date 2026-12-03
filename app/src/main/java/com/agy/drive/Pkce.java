package com.agy.drive;

import java.security.MessageDigest;
import java.security.SecureRandom;

/** RFC 7636 PKCE verifier/challenge pair for the installed-app OAuth flow. */
final class Pkce {

    final String verifier;
    final String challenge;

    private Pkce(String verifier, String challenge) {
        this.verifier = verifier;
        this.challenge = challenge;
    }

    static Pkce create() {
        String verifier = randomToken(32);
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            return new Pkce(verifier, base64Url(sha.digest(verifier.getBytes("US-ASCII"))));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    static String randomToken(int numBytes) {
        byte[] random = new byte[numBytes];
        new SecureRandom().nextBytes(random);
        return base64Url(random);
    }

    static String base64Url(byte[] data) {
        return android.util.Base64.encodeToString(data,
                android.util.Base64.URL_SAFE | android.util.Base64.NO_WRAP | android.util.Base64.NO_PADDING);
    }
}
