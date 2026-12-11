package com.nisanth.simbridge.core;

import java.net.URL;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Base64;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

public final class PinnedHttps {
    private PinnedHttps() {}

    public static String fingerprint(X509Certificate certificate) throws GeneralSecurityException {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(certificate.getPublicKey().getEncoded());
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
    }

    public static HttpsURLConnection open(URL url, String pin) throws Exception {
        if (!"https".equals(url.getProtocol()) || pin == null || !pin.matches("[A-Za-z0-9_-]{43}")) {
            throw new SSLPeerUnverifiedException("Scan the gateway pairing QR");
        }
        X509TrustManager trust = new X509TrustManager() {
            public void checkClientTrusted(X509Certificate[] chain, String auth) throws CertificateException {
                throw new CertificateException("Client certificate unsupported");
            }
            public void checkServerTrusted(X509Certificate[] chain, String auth) throws CertificateException {
                try {
                    if (chain == null || chain.length == 0 || !pin.equals(fingerprint(chain[0]))) {
                        throw new CertificateException("Gateway identity mismatch");
                    }
                } catch (GeneralSecurityException e) { throw new CertificateException(e); }
            }
            public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        };
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(null, new TrustManager[]{trust}, null);
        HttpsURLConnection connection = (HttpsURLConnection) url.openConnection(java.net.Proxy.NO_PROXY);
        connection.setSSLSocketFactory(tls.getSocketFactory());
        // DHCP addresses can change independently of the enrolled public key.
        connection.setHostnameVerifier((host, session) -> {
            try { return pin.equals(fingerprint((X509Certificate) session.getPeerCertificates()[0])); }
            catch (Exception invalid) { return false; }
        });
        connection.setInstanceFollowRedirects(false);
        return connection;
    }
}
