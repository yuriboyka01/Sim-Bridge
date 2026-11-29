package com.nisanth.simbridge.core;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Pure-Java HMAC-SHA256 request signing and replay-resistant verification helper.
 */
public final class HmacAuth {

    public static final long MAX_SKEW_MS = 60_000L;

    private static final int MAX_NONCE_CACHE = 2048;
    private static final int SECRET_BYTES = 32;
    private static final int SHA256_BYTES = 32;
    private static final char[] HEX_CHARS = "0123456789abcdef".toCharArray();
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final ConcurrentHashMap<String, Long> seenNonces = new ConcurrentHashMap<String, Long>();

    public static String generateSecretHex() {
        byte[] bytes = new byte[SECRET_BYTES];
        SECURE_RANDOM.nextBytes(bytes);
        return toHex(bytes);
    }

    public static String sha256Hex(byte[] body) {
        byte[] input = (body == null) ? new byte[0] : body;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return toHex(md.digest(input));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public static String canonicalString(String method, String path, long tsMs, String nonce, String bodySha256Hex) {
        String normMethod = (method == null) ? "GET" : method.toUpperCase(Locale.ROOT);
        String normPath = (path == null) ? "/" : path;
        String normNonce = (nonce == null) ? "" : nonce;
        String normBodyHash = (bodySha256Hex == null) ? "" : bodySha256Hex;
        return normMethod + "\n" + normPath + "\n" + tsMs + "\n" + normNonce + "\n" + normBodyHash;
    }

    public static String sign(String secretHex, String method, String path, long tsMs, String nonce, byte[] body) {
        byte[] keyBytes = decodeHexStrict(secretHex);
        if (keyBytes == null || keyBytes.length == 0) {
            throw new IllegalArgumentException("Invalid secretHex");
        }
        String canonical = canonicalString(method, path, tsMs, nonce, sha256Hex(body));
        byte[] macBytes = computeHmacSha256(keyBytes, canonical.getBytes(StandardCharsets.UTF_8));
        return toHex(macBytes);
    }

    public boolean verify(
            String secretHex,
            String method,
            String path,
            String tsHeader,
            String nonceHeader,
            String sigHeader,
            byte[] body) {
        return verifyAt(secretHex, method, path, tsHeader, nonceHeader, sigHeader, body, System.currentTimeMillis());
    }

    public boolean verifyAt(
            String secretHex,
            String method,
            String path,
            String tsHeader,
            String nonceHeader,
            String sigHeader,
            byte[] body,
            long nowMs) {
        byte[] keyBytes = decodeHexStrict(secretHex);
        if (keyBytes == null || keyBytes.length == 0) {
            return false;
        }
        if (tsHeader == null || nonceHeader == null || sigHeader == null) {
            return false;
        }
        String tsTrimmed = tsHeader.trim();
        if (tsTrimmed.isEmpty()) {
            return false;
        }
        final long tsMs;
        try {
            tsMs = Long.parseLong(tsTrimmed);
        } catch (NumberFormatException e) {
            return false;
        }

        long minAllowed = (nowMs < Long.MIN_VALUE + MAX_SKEW_MS) ? Long.MIN_VALUE : (nowMs - MAX_SKEW_MS);
        long maxAllowed = (nowMs > Long.MAX_VALUE - MAX_SKEW_MS) ? Long.MAX_VALUE : (nowMs + MAX_SKEW_MS);
        if (tsMs < minAllowed || tsMs > maxAllowed) {
            return false;
        }

        if (nonceHeader.indexOf('\n') >= 0 || nonceHeader.indexOf('\r') >= 0) {
            return false;
        }
        String nonce = nonceHeader.trim();
        if (nonce.isEmpty()) {
            return false;
        }

        byte[] providedSig = decodeHexStrict(sigHeader.trim());
        if (providedSig == null || providedSig.length != SHA256_BYTES) {
            return false;
        }

        String canonical = canonicalString(method, path, tsMs, nonce, sha256Hex(body));
        byte[] expectedSig = computeHmacSha256(keyBytes, canonical.getBytes(StandardCharsets.UTF_8));
        if (!MessageDigest.isEqual(expectedSig, providedSig)) {
            return false;
        }

        synchronized (seenNonces) {
            long cutoff = minAllowed;
            Iterator<Map.Entry<String, Long>> it = seenNonces.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, Long> entry = it.next();
                if (entry.getValue() < cutoff) {
                    it.remove();
                }
            }

            if (seenNonces.putIfAbsent(nonce, Long.valueOf(tsMs)) != null) {
                return false;
            }

            while (seenNonces.size() > MAX_NONCE_CACHE) {
                String oldestKey = null;
                long oldestTs = Long.MAX_VALUE;
                for (Map.Entry<String, Long> entry : seenNonces.entrySet()) {
                    long entryTs = entry.getValue();
                    if (entryTs < oldestTs) {
                        oldestTs = entryTs;
                        oldestKey = entry.getKey();
                    }
                }
                if (oldestKey == null) {
                    break;
                }
                seenNonces.remove(oldestKey);
            }
        }
        return true;
    }

    private static byte[] computeHmacSha256(byte[] keyBytes, byte[] message) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(keyBytes, "HmacSHA256"));
            return mac.doFinal(message);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        } catch (InvalidKeyException e) {
            throw new IllegalArgumentException("Invalid HMAC key", e);
        }
    }

    private static String toHex(byte[] bytes) {
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = HEX_CHARS[v >>> 4];
            out[i * 2 + 1] = HEX_CHARS[v & 0x0F];
        }
        return new String(out);
    }

    private static byte[] decodeHexStrict(String hex) {
        if (hex == null || hex.isEmpty() || (hex.length() & 1) != 0) {
            return null;
        }
        int len = hex.length();
        byte[] out = new byte[len / 2];
        for (int i = 0; i < len; i += 2) {
            int hi = Character.digit(hex.charAt(i), 16);
            int lo = Character.digit(hex.charAt(i + 1), 16);
            if (hi < 0 || lo < 0) {
                return null;
            }
            out[i / 2] = (byte) ((hi << 4) | lo);
        }
        return out;
    }
}
