package com.nisanth.simbridge;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import java.net.URL;
import java.net.ServerSocket;
import java.security.*;
import java.security.cert.*;
import java.util.Base64;
import javax.net.ssl.*;

final class GatewayTls {
    private static final String ALIAS = "simbridge-gateway-v1";
    private static String token;
    private static long expiry;
    private static String fingerprint;
    private static final SecureRandom random = new SecureRandom();

    private static String encode(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static synchronized ServerSocket listen() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (!store.containsAlias(ALIAS)) {
            KeyPairGenerator gen = KeyPairGenerator.getInstance("EC", "AndroidKeyStore");
            gen.initialize(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN | KeyProperties.PURPOSE_VERIFY)
                    .setDigests(KeyProperties.DIGEST_SHA256).build());
            gen.generateKeyPair();
            store.load(null);
        }
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, null);
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(keys.getKeyManagers(), null, null);
        fingerprint = digest((X509Certificate)store.getCertificate(ALIAS));
        token = null;
        return tls.getServerSocketFactory().createServerSocket();
    }

    private static String digest(X509Certificate cert) throws GeneralSecurityException {
        return encode(MessageDigest.getInstance("SHA-256").digest(cert.getPublicKey().getEncoded()));
    }

    static synchronized String enrollment(String ip) {
        if (!BridgeStore.gatewayRunning || fingerprint == null || !ip.matches("[0-9.]{7,15}")) return "";
        byte[] bytes = new byte[16];
        random.nextBytes(bytes);
        token = encode(bytes);
        expiry = android.os.SystemClock.elapsedRealtime() + 120000;
        return "simbridge://pair?ip=" + ip + "&k=" + fingerprint + "&t=" + token;
    }

    static synchronized boolean consume(String supplied) {
        if (token == null || !token.equals(supplied) || android.os.SystemClock.elapsedRealtime() >= expiry) return false;
        token = null;
        return true;
    }

    static HttpsURLConnection open(Context ctx, URL url) throws Exception {
        String pin = BridgeStore.prefs(ctx).getString("gatewayTlsPin", "");
        if (pin.isEmpty()) throw new SSLPeerUnverifiedException("Scan the gateway pairing QR");
        X509TrustManager trust = new X509TrustManager() {
            public void checkClientTrusted(X509Certificate[] chain, String auth) throws CertificateException {
                throw new CertificateException("Client certificate unsupported");
            }
            public void checkServerTrusted(X509Certificate[] chain, String auth) throws CertificateException {
                try {
                    if (chain == null || chain.length == 0 || !pin.equals(digest(chain[0])))
                        throw new CertificateException("Gateway identity mismatch");
                } catch (GeneralSecurityException e) { throw new CertificateException(e); }
            }
            public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        };
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(null, new TrustManager[]{trust}, null);
        HttpsURLConnection conn = (HttpsURLConnection)url.openConnection();
        conn.setSSLSocketFactory(tls.getSocketFactory());
        // DHCP addresses change. The scanned public key identifies the peer.
        conn.setHostnameVerifier((host, session) -> {
            try { return pin.equals(digest((X509Certificate)session.getPeerCertificates()[0])); }
            catch (Exception invalid) { return false; }
        });
        conn.setInstanceFollowRedirects(false);
        return conn;
    }
}
