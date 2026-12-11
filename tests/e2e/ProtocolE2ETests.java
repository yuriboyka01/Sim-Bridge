package com.nisanth.simbridge.e2e;

import com.nisanth.simbridge.core.BluetoothSession;
import com.nisanth.simbridge.core.HmacAuth;
import com.nisanth.simbridge.core.HttpFraming;
import com.nisanth.simbridge.core.PinnedHttps;
import com.nisanth.simbridge.core.SmsSendResult;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;

/** Host boundary tests for the same framing, peer checks and callback reducer the Android app uses. */
public final class ProtocolE2ETests {
    private static final String STATE = "{\"event\":\"state\",\"data\":{\"message\":\"test ₹\"}}";
    private static final String REQUEST = "{\"method\":\"GET\",\"path\":\"/api/state\"}";

    public static void main(String[] args) throws Exception {
        testPinnedHttps();
        System.out.println("PASS: pinned HTTPS and production HTTP framing");
        testBluetooth(HmacAuth.generateSecretHex(), true);
        testBluetooth(HmacAuth.generateSecretHex(), false);
        System.out.println("PASS: bilateral Bluetooth authentication and framed request/reply");
        testSmsPartRecovery();
        System.out.println("PASS: multipart results with persisted, out-of-order and duplicate callbacks");
    }

    private static void testPinnedHttps() throws Exception {
        Path directory = Files.createTempDirectory("simbridge-tls-test-");
        Path keystore = directory.resolve("fixture.p12");
        String password = UUID.randomUUID().toString();
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            String toolName = System.getProperty("os.name").startsWith("Windows") ? "keytool.exe" : "keytool";
            String keytool = Path.of(System.getProperty("java.home"), "bin", toolName).toString();
            Process generate = new ProcessBuilder(keytool, "-genkeypair", "-alias", "fixture", "-dname", "CN=simbridge.test",
                    "-keyalg", "RSA", "-validity", "1", "-storetype", "PKCS12", "-keystore", keystore.toString(),
                    "-storepass", password, "-keypass", password).redirectErrorStream(true).start();
            check(generate.waitFor(20, TimeUnit.SECONDS) && generate.exitValue() == 0, "Could not generate TLS test identity");
            KeyStore store = KeyStore.getInstance("PKCS12");
            try (var input = Files.newInputStream(keystore)) { store.load(input, password.toCharArray()); }
            String pin = PinnedHttps.fingerprint((X509Certificate) store.getCertificate("fixture"));
            KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keys.init(store, password.toCharArray());
            SSLContext tls = SSLContext.getInstance("TLS");
            tls.init(keys.getKeyManagers(), null, null);
            try (ServerSocket listener = tls.getServerSocketFactory().createServerSocket(0, 2, loopback())) {
                listener.setSoTimeout(5000);
                Future<Integer> applicationRequests = worker.submit(() -> {
                    int delivered = 0;
                    for (int attempt = 0; attempt < 2; attempt++) {
                        try (Socket socket = listener.accept()) {
                            socket.setSoTimeout(4000);
                            HttpFraming request = HttpFraming.read(new DataInputStream(socket.getInputStream()));
                            check("GET".equals(request.method) && "/api/ping".equals(request.path), "Unexpected TLS request");
                            delivered++;
                            socket.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n"
                                    + "Connection: close\r\n\r\n{}").getBytes(StandardCharsets.US_ASCII));
                        } catch (SSLException | java.net.SocketException rejectedIdentity) {
                            // A mismatched pin must fail before the HTTP parser receives a request.
                            if (attempt == 0) throw rejectedIdentity;
                        }
                    }
                    return delivered;
                });
                URL url = new URL("https://127.0.0.1:" + listener.getLocalPort() + "/api/ping");
                check(requestStatus(url, pin) == 200, "Approved TLS peer did not respond");
                String otherPin = (pin.charAt(0) == 'A' ? 'B' : 'A') + pin.substring(1);
                try {
                    requestStatus(url, otherPin);
                    throw new AssertionError("Unenrolled TLS identity was accepted");
                } catch (SSLException expected) { /* expected */ }
                check(applicationRequests.get(6, TimeUnit.SECONDS) == 1, "Only the pinned identity should reach HTTP");
            }
        } finally {
            worker.shutdownNow();
            Files.deleteIfExists(keystore);
            Files.deleteIfExists(directory);
        }
    }

    private static int requestStatus(URL url, String pin) throws Exception {
        HttpsURLConnection connection = PinnedHttps.open(url, pin);
        connection.setConnectTimeout(3000);
        connection.setReadTimeout(3000);
        try { return connection.getResponseCode(); }
        finally { connection.disconnect(); }
    }

    private static void testBluetooth(String gatewayKey, boolean sameKey) throws Exception {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (ServerSocket listener = new ServerSocket(0, 1, loopback())) {
            listener.setSoTimeout(3000);
            Future<Boolean> accepted = worker.submit(() -> {
                try (Socket socket = listener.accept()) {
                    socket.setSoTimeout(3000);
                    BluetoothSession gateway = BluetoothSession.accept(new DataInputStream(socket.getInputStream()),
                            new DataOutputStream(socket.getOutputStream()), gatewayKey);
                    check(REQUEST.equals(gateway.read()), "Gateway did not receive the authorized request");
                    gateway.write(STATE);
                    return true;
                } catch (IOException closed) { return false; }
            });
            try (Socket socket = new Socket(loopback(), listener.getLocalPort())) {
                socket.setSoTimeout(3000);
                String clientKey = sameKey ? gatewayKey : HmacAuth.generateSecretHex();
                try {
                    BluetoothSession client = BluetoothSession.connect(new DataInputStream(socket.getInputStream()),
                            new DataOutputStream(socket.getOutputStream()), clientKey);
                    check(sameKey, "Client accepted a gateway outside its enrollment");
                    client.write(REQUEST);
                    check(STATE.equals(client.read()), "Client did not receive the gateway frame");
                } catch (IOException untrusted) {
                    check(!sameKey, "Approved Bluetooth peer failed: " + untrusted.getMessage());
                }
            }
            check(accepted.get(4, TimeUnit.SECONDS) == sameKey, "Only mutual authentication permits application data");
        } finally { worker.shutdownNow(); }
    }

    private static void testSmsPartRecovery() {
        SmsSendResult lastPart = SmsSendResult.record("sending", new byte[0], 3, 2, true);
        check("sending".equals(lastPart.status), "One part should remain pending");
        byte[] restored = lastPart.acceptedParts.clone();
        check(SmsSendResult.record("sending", restored, 3, 2, true) == null, "Duplicate modem result changed state");
        SmsSendResult first = SmsSendResult.record("unknown", restored, 3, 0, true);
        SmsSendResult finished = SmsSendResult.record(first.status, first.acceptedParts, 3, 1, true);
        check("sent".equals(finished.status), "All accepted parts must resolve an unknown result");
        SmsSendResult failed = SmsSendResult.record("sending", restored, 3, 0, false);
        check("failed".equals(failed.status), "One rejected part should fail the message");
        check(SmsSendResult.record(failed.status, restored, 3, 1, true) == null, "Late callback overwrote failure");
    }

    private static InetAddress loopback() throws IOException { return InetAddress.getByName("127.0.0.1"); }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
