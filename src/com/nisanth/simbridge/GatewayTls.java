package com.nisanth.simbridge;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Log;
import java.net.Socket;
import java.net.ServerSocket;
import java.security.*;
import java.security.cert.*;
import java.util.Base64;
import javax.net.ssl.*;
import com.nisanth.simbridge.core.HmacAuth;
import com.nisanth.simbridge.core.PinnedHttps;

final class GatewayTls {
    private static final String TAG = "SimBridgeTLS";
    private static final String ALIAS = "simbridge-gateway-v2";
    private static final String LEGACY_ALIAS = "simbridge-gateway-v1";
    private static String token;
    private static long expiry;
    private static String fingerprint;
    private static volatile String lastError = "";
    private static final SecureRandom random = new SecureRandom();

    private static String encode(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static void generateKeyPairWithFallback(KeyStore store) throws Exception {
        try {
            KeyPairGenerator gen = KeyPairGenerator.getInstance("EC", "AndroidKeyStore");
            gen.initialize(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN | KeyProperties.PURPOSE_VERIFY)
                    .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256,
                            KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                    .build());
            gen.generateKeyPair();
            return;
        } catch (Exception ecFullFailed) {
            Log.w(TAG, "EC full digests failed: " + ecFullFailed.getMessage());
            try { store.deleteEntry(ALIAS); } catch (Exception ignored) {}
        }
        try {
            KeyPairGenerator gen = KeyPairGenerator.getInstance("EC", "AndroidKeyStore");
            gen.initialize(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN | KeyProperties.PURPOSE_VERIFY)
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .build());
            gen.generateKeyPair();
            return;
        } catch (Exception ecBasicFailed) {
            Log.w(TAG, "EC SHA256 failed: " + ecBasicFailed.getMessage());
            try { store.deleteEntry(ALIAS); } catch (Exception ignored) {}
        }
        KeyPairGenerator gen = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore");
        gen.initialize(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN | KeyProperties.PURPOSE_VERIFY)
                .setKeySize(2048)
                .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1)
                .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256,
                        KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                .build());
        gen.generateKeyPair();
    }

    static synchronized ServerSocket listen() throws Exception {
        try {
            KeyStore store = KeyStore.getInstance("AndroidKeyStore");
            store.load(null);
            if (store.containsAlias(LEGACY_ALIAS)) {
                try { store.deleteEntry(LEGACY_ALIAS); } catch (Exception ignored) {}
            }
            if (!store.containsAlias(ALIAS)) {
                generateKeyPairWithFallback(store);
                store.load(null);
            }
            PrivateKey loadedKey = (PrivateKey) store.getKey(ALIAS, null);
            java.security.cert.Certificate[] rawChain = store.getCertificateChain(ALIAS);
            if ((rawChain == null || rawChain.length == 0) && store.getCertificate(ALIAS) != null) {
                rawChain = new java.security.cert.Certificate[]{ store.getCertificate(ALIAS) };
            }
            if (loadedKey == null || rawChain == null || rawChain.length == 0
                    || !(rawChain[0] instanceof X509Certificate)) {
                Log.w(TAG, "Regenerating incomplete alias " + ALIAS);
                try { store.deleteEntry(ALIAS); } catch (Exception ignored) {}
                generateKeyPairWithFallback(store);
                store.load(null);
                loadedKey = (PrivateKey) store.getKey(ALIAS, null);
                rawChain = store.getCertificateChain(ALIAS);
                if ((rawChain == null || rawChain.length == 0) && store.getCertificate(ALIAS) != null) {
                    rawChain = new java.security.cert.Certificate[]{ store.getCertificate(ALIAS) };
                }
            }
            if (loadedKey == null || rawChain == null || rawChain.length == 0
                    || !(rawChain[0] instanceof X509Certificate)) {
                throw new KeyStoreException("Gateway key or certificate missing (key=" + (loadedKey != null) + ")");
            }
            final PrivateKey privateKey = loadedKey;
            final X509Certificate[] certChain = new X509Certificate[rawChain.length];
            for (int i = 0; i < rawChain.length; i++) {
                certChain[i] = (X509Certificate) rawChain[i];
            }

            X509ExtendedKeyManager km = new X509ExtendedKeyManager() {
                @Override public String[] getClientAliases(String keyType, Principal[] issuers) { return null; }
                @Override public String chooseClientAlias(String[] keyType, Principal[] issuers, Socket socket) { return null; }
                @Override public String[] getServerAliases(String keyType, Principal[] issuers) { return new String[]{ALIAS}; }
                @Override public String chooseServerAlias(String keyType, Principal[] issuers, Socket socket) { return ALIAS; }
                @Override public String chooseEngineServerAlias(String keyType, Principal[] issuers, SSLEngine engine) { return ALIAS; }
                @Override public X509Certificate[] getCertificateChain(String alias) { return ALIAS.equals(alias) ? certChain : null; }
                @Override public PrivateKey getPrivateKey(String alias) { return ALIAS.equals(alias) ? privateKey : null; }
            };

            SSLContext tls = SSLContext.getInstance("TLS");
            tls.init(new KeyManager[]{km}, null, null);
            fingerprint = PinnedHttps.fingerprint(certChain[0]);
            token = null;
            lastError = "";
            Log.i(TAG, "TLS server ready, fp=" + fingerprint.substring(0, 8));
            return tls.getServerSocketFactory().createServerSocket();
        } catch (Exception e) {
            lastError = e.getClass().getSimpleName() + ": " + e.getMessage();
            Log.e(TAG, "TLS listen failed: " + lastError, e);
            throw e;
        }
    }

    static synchronized String enrollment(String ip) {
        if (!BridgeStore.gatewayReady) return "ERR:" + (BridgeStore.gatewayError.isEmpty()
                ? "Gateway service is starting, retry in a moment" : BridgeStore.gatewayError);
        if (fingerprint == null) {
            return lastError.isEmpty()
                    ? "ERR:Gateway TLS still initializing, retry in a moment"
                    : "ERR:TLS failed (" + lastError + ")";
        }
        if (!DiscoveryHelper.isIpv4(ip)) {
            return "ERR:No Wi-Fi/Hotspot IP found (turn on Wi-Fi or Hotspot)";
        }
        byte[] bytes = new byte[16];
        random.nextBytes(bytes);
        token = encode(bytes);
        expiry = android.os.SystemClock.elapsedRealtime() + 120000;
        return "simbridge://join?ip=" + ip + "&k=" + fingerprint + "&t=" + token;
    }

    static synchronized String prepareEnrollment(Context context, String supplied) {
        if (supplied == null || !supplied.matches("[A-Za-z0-9_-]{22}")) return "";
        SharedPreferences preferences = BridgeStore.prefs(context);
        String digest = HmacAuth.sha256Hex(supplied.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String pending = pendingSecret(preferences);
        if (!pending.isEmpty() && digest.equals(preferences.getString("enrollmentTokenDigest", ""))) return pending;
        if (token == null || !token.equals(supplied) || android.os.SystemClock.elapsedRealtime() >= expiry) return "";
        String secret = HmacAuth.generateSecretHex();
        if (!preferences.edit().putString("enrollmentTokenDigest", digest).putString("enrollmentSecret", secret)
                .putLong("enrollmentExpiresAt", System.currentTimeMillis() + 120_000L).commit()) {
            throw new IllegalStateException("Cannot save prepared enrollment");
        }
        token = null;
        return secret;
    }

    static synchronized int activateEnrollment(Context context, String proof, byte[] body) {
        if (body.length != 0 || !proof.matches("[0-9a-f]{64}")) return -1;
        SharedPreferences preferences = BridgeStore.prefs(context);
        String installed = BridgeStore.getGatewayPairingSecret(context);
        String pending = pendingSecret(preferences);
        if (!pending.isEmpty() && matchesEnrollmentProof(pending, proof)) {
            String tokenDigest = preferences.getString("enrollmentTokenDigest", "");
            long expiryTime = preferences.getLong("enrollmentExpiresAt", 0);
            boolean saved = preferences.edit().putString("gatewayPairingSecret", pending)
                    .remove("enrollmentTokenDigest").remove("enrollmentSecret").remove("enrollmentExpiresAt").commit();
            if (saved) return 1;
            preferences.edit().putString("gatewayPairingSecret", installed).putString("enrollmentSecret", pending)
                    .putString("enrollmentTokenDigest", tokenDigest).putLong("enrollmentExpiresAt", expiryTime).commit();
            return -2;
        }
        // An acknowledged key may be retried after a lost response or a client clock change.
        return !installed.isEmpty() && matchesEnrollmentProof(installed, proof) ? 0 : -1;
    }

    static String activationProof(String secret) {
        return HmacAuth.sign(secret, "ACTIVATE", "/api/pair/activate", 0, "enrollment-v2", new byte[0]);
    }

    private static boolean matchesEnrollmentProof(String secret, String proof) {
        return MessageDigest.isEqual(activationProof(secret).getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                proof.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    }

    private static String pendingSecret(SharedPreferences preferences) {
        return preferences.getLong("enrollmentExpiresAt", 0) > System.currentTimeMillis()
                ? preferences.getString("enrollmentSecret", "") : "";
    }

}
