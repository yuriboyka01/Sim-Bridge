package com.nisanth.simbridge.e2e;

import com.nisanth.simbridge.core.ContactNormalizer;
import com.nisanth.simbridge.core.HmacAuth;
import com.nisanth.simbridge.core.OtpExtractor;
import com.nisanth.simbridge.core.RateLimiter;
import com.nisanth.simbridge.core.UpiUriHelper;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure JDK 17 opaque-box E2E test harness for SimBridge v3.1.0.
 * Compiles and executes the real com.nisanth.simbridge.core.* classes
 * over real loopback TCP HTTP/1.1 + SSE sockets and UTF-8 NDJSON streams.
 * Zero android.jar dependency.
 */
public class ProtocolE2ETests {

    private static String tierFilter = "all";
    private static final List<String> failures = new ArrayList<>();
    private static int passed = 0;

    @FunctionalInterface
    interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static void checkEquals(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
    }

    private static boolean shouldRunTier(int t) {
        return "all".equals(tierFilter) || String.valueOf(t).equals(tierFilter);
    }

    private static void runTest(int tier, String id, String desc, ThrowingRunnable fn) {
        if (!shouldRunTier(tier)) return;
        try {
            fn.run();
            passed++;
            System.out.println("[PASS] [T" + tier + "] " + id + ": " + desc);
        } catch (Throwable t) {
            String msg = "[FAIL] [T" + tier + "] " + id + ": " + desc + " -> " + t.getClass().getSimpleName() + ": " + t.getMessage();
            failures.add(msg);
            System.err.println(msg);
        }
    }

    // Tiny JSON field extractors for flat/nested NDJSON & HTTP payloads without org.json (which is Stub! in android.jar)
    private static String jsonStringField(String json, String key) {
        if (json == null) return null;
        Pattern p = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"");
        Matcher m = p.matcher(json);
        if (!m.find()) return null;
        return m.group(1).replace("\\\"", "\"").replace("\\\\", "\\").replace("\\n", "\n");
    }

    private static Long jsonLongField(String json, String key) {
        if (json == null) return null;
        Pattern p = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(-?\\d+)");
        Matcher m = p.matcher(json);
        if (!m.find()) return null;
        return Long.parseLong(m.group(1));
    }

    private static String jsonEscape(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r");
    }

    // ==================== REAL LOOPBACK HTTP/1.1 + SSE GATEWAY SERVER ====================
    static final class LoopbackGatewayHttpServer implements Closeable {
        final HmacAuth hmacAuth = new HmacAuth();
        final RateLimiter rateLimiter;
        final String pin;
        String secretHex;
        final ServerSocket serverSocket;
        final ExecutorService pool = Executors.newFixedThreadPool(8);
        final List<OutputStream> sseClients = new CopyOnWriteArrayList<>();
        final List<String> upiLog = new CopyOnWriteArrayList<>();
        final List<String> smsLog = new CopyOnWriteArrayList<>();
        volatile boolean running = true;
        final Thread acceptThread;

        LoopbackGatewayHttpServer(String pin, String initialSecret, int maxAttempts, long lockoutMs) throws IOException {
            this.pin = pin;
            this.secretHex = initialSecret;
            this.rateLimiter = new RateLimiter(maxAttempts, lockoutMs);
            this.serverSocket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            this.serverSocket.setReuseAddress(true);
            this.acceptThread = new Thread(this::acceptLoop, "gw-http-accept");
            this.acceptThread.setDaemon(true);
            this.acceptThread.start();
        }

        int getPort() {
            return serverSocket.getLocalPort();
        }

        private void acceptLoop() {
            while (running) {
                try {
                    Socket sock = serverSocket.accept();
                    pool.submit(() -> handleSocket(sock));
                } catch (IOException e) {
                    if (running) break;
                }
            }
        }

        private void handleSocket(Socket sock) {
            boolean keepOpenForSse = false;
            try {
                sock.setSoTimeout(5000);
                InputStream in = new BufferedInputStream(sock.getInputStream());
                String requestLine = readLineCrLf(in);
                if (requestLine == null || requestLine.isEmpty()) return;
                String[] parts = requestLine.split(" ");
                if (parts.length < 2) return;
                String method = parts[0].toUpperCase(Locale.ROOT);
                String rawPath = parts[1];
                int qIdx = rawPath.indexOf('?');
                String pathOnly = qIdx >= 0 ? rawPath.substring(0, qIdx) : rawPath;

                Map<String, String> headers = new HashMap<>();
                String line;
                while ((line = readLineCrLf(in)) != null && !line.isEmpty()) {
                    int colon = line.indexOf(':');
                    if (colon > 0) {
                        headers.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT), line.substring(colon + 1).trim());
                    }
                }

                int contentLength = 0;
                if (headers.containsKey("content-length")) {
                    contentLength = Integer.parseInt(headers.get("content-length"));
                }
                byte[] body = new byte[contentLength];
                int read = 0;
                while (read < contentLength) {
                    int n = in.read(body, read, contentLength - read);
                    if (n < 0) break;
                    read += n;
                }
                String bodyStr = new String(body, StandardCharsets.UTF_8);
                OutputStream out = sock.getOutputStream();

                if ("GET".equals(method) && "/api/ping".equals(pathOnly)) {
                    writeJson(out, 200, "OK", null, "{\"ok\":true,\"version\":\"3.1.0\",\"alias\":\"Gateway\"}");
                    return;
                }

                if ("POST".equals(method) && "/api/pair".equals(pathOnly)) {
                    String clientKey = sock.getInetAddress().getHostAddress();
                    if (rateLimiter.isLockedOut(clientKey)) {
                        long retry = Math.max(1L, rateLimiter.retryAfterSeconds(clientKey));
                        writeJson(out, 429, "Too Many Requests", Map.of("Retry-After", String.valueOf(retry)),
                                "{\"ok\":false,\"error\":\"Locked out\",\"retryAfterSec\":" + retry + "}");
                        return;
                    }
                    String reqPin = jsonStringField(bodyStr, "pin");
                    if (pin.equals(reqPin)) {
                        rateLimiter.reset(clientKey);
                        if (secretHex == null || secretHex.isEmpty()) {
                            secretHex = HmacAuth.generateSecretHex();
                        }
                        writeJson(out, 200, "OK", null, "{\"ok\":true,\"pairingSecret\":\"" + secretHex + "\"}");
                    } else {
                        rateLimiter.recordFailure(clientKey);
                        if (rateLimiter.isLockedOut(clientKey)) {
                            long retry = Math.max(1L, rateLimiter.retryAfterSeconds(clientKey));
                            writeJson(out, 429, "Too Many Requests", Map.of("Retry-After", String.valueOf(retry)),
                                    "{\"ok\":false,\"error\":\"Too many attempts\",\"retryAfterSec\":" + retry + "}");
                        } else {
                            writeJson(out, 401, "Unauthorized", null, "{\"ok\":false,\"error\":\"Invalid PIN\"}");
                        }
                    }
                    return;
                }

                // Protected /api/* endpoints require HMAC-SHA256
                String tsHeader = headers.get("x-bridge-ts");
                String nonceHeader = headers.get("x-bridge-nonce");
                String sigHeader = headers.get("x-bridge-sig");
                if (secretHex == null || secretHex.isEmpty() ||
                        !hmacAuth.verify(secretHex, method, pathOnly, tsHeader, nonceHeader, sigHeader, body)) {
                    writeJson(out, 401, "Unauthorized", null, "{\"ok\":false,\"error\":\"Unauthorized\"}");
                    return;
                }

                if ("GET".equals(method) && "/api/events".equals(pathOnly)) {
                    keepOpenForSse = true;
                    sock.setSoTimeout(0);
                    String hdr = "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: text/event-stream; charset=utf-8\r\n" +
                            "Cache-Control: no-cache\r\n" +
                            "Connection: keep-alive\r\n\r\n";
                    out.write(hdr.getBytes(StandardCharsets.UTF_8));
                    String stateEv = "event: state\ndata: {\"ok\":true,\"sessionEpoch\":\"epoch-e2e-1\"}\n\n";
                    out.write(stateEv.getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    sseClients.add(out);
                    return;
                }

                if ("GET".equals(method) && "/api/state".equals(pathOnly)) {
                    writeJson(out, 200, "OK", null, "{\"ok\":true,\"sessionEpoch\":\"epoch-e2e-1\",\"smsCount\":" + smsLog.size() + "}");
                } else if ("POST".equals(method) && "/api/sms/send".equals(pathOnly)) {
                    String to = jsonStringField(bodyStr, "to");
                    String msg = jsonStringField(bodyStr, "body");
                    if (to == null || to.trim().isEmpty() || msg == null || msg.trim().isEmpty()) {
                        writeJson(out, 400, "Bad Request", null, "{\"ok\":false,\"error\":\"Missing to or body\"}");
                    } else {
                        String norm = ContactNormalizer.normalize(to);
                        smsLog.add(norm + ":" + msg);
                        writeJson(out, 200, "OK", null, "{\"ok\":true,\"normalizedTo\":\"" + jsonEscape(norm) + "\"}");
                    }
                } else if ("POST".equals(method) && "/api/upi/pay".equals(pathOnly)) {
                    String uri = jsonStringField(bodyStr, "uri");
                    if (!UpiUriHelper.isUpiUri(uri)) {
                        writeJson(out, 400, "Bad Request", null, "{\"ok\":false,\"error\":\"Invalid UPI URI\"}");
                    } else {
                        upiLog.add(uri);
                        writeJson(out, 200, "OK", null, "{\"ok\":true,\"uri\":\"" + jsonEscape(uri) + "\"}");
                    }
                } else if ("POST".equals(method) && "/api/call/forward".equals(pathOnly)) {
                    String code = jsonStringField(bodyStr, "code");
                    String num = jsonStringField(bodyStr, "number");
                    boolean valid = "#21#".equals(code) || (num != null && num.replaceAll("\\D", "").length() >= 7);
                    if (!valid) {
                        writeJson(out, 400, "Bad Request", null, "{\"ok\":false,\"error\":\"Invalid forwarding number\"}");
                    } else {
                        writeJson(out, 200, "OK", null, "{\"ok\":true}");
                    }
                } else if ("POST".equals(method) && "/api/call/dial".equals(pathOnly)) {
                    writeJson(out, 200, "OK", null, "{\"ok\":true}");
                } else {
                    writeJson(out, 404, "Not Found", null, "{\"ok\":false,\"error\":\"Not Found\"}");
                }
            } catch (Exception ignored) {
            } finally {
                if (!keepOpenForSse) {
                    try { sock.close(); } catch (IOException ignored) {}
                }
            }
        }

        void pushSseEvent(String eventType, String dataJson) {
            byte[] bytes = ("event: " + eventType + "\ndata: " + dataJson + "\n\n").getBytes(StandardCharsets.UTF_8);
            for (OutputStream os : sseClients) {
                try {
                    synchronized (os) {
                        os.write(bytes);
                        os.flush();
                    }
                } catch (IOException e) {
                    sseClients.remove(os);
                }
            }
        }

        private static String readLineCrLf(InputStream in) throws IOException {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            int b;
            while ((b = in.read()) != -1) {
                if (b == '\n') break;
                if (b != '\r') baos.write(b);
            }
            if (b == -1 && baos.size() == 0) return null;
            return baos.toString(StandardCharsets.UTF_8);
        }

        private static void writeJson(OutputStream out, int status, String reason, Map<String, String> extraHeaders, String body) throws IOException {
            byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);
            StringBuilder sb = new StringBuilder();
            sb.append("HTTP/1.1 ").append(status).append(" ").append(reason).append("\r\n");
            sb.append("Content-Type: application/json; charset=utf-8\r\n");
            sb.append("Content-Length: ").append(bodyBytes.length).append("\r\n");
            sb.append("Connection: close\r\n");
            if (extraHeaders != null) {
                for (Map.Entry<String, String> e : extraHeaders.entrySet()) {
                    sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
                }
            }
            sb.append("\r\n");
            out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            out.write(bodyBytes);
            out.flush();
        }

        @Override
        public void close() throws IOException {
            running = false;
            for (OutputStream os : sseClients) {
                try { os.close(); } catch (IOException ignored) {}
            }
            sseClients.clear();
            serverSocket.close();
            pool.shutdownNow();
        }
    }

    // ==================== REAL LOOPBACK BT RFCOMM NDJSON STREAM HARNESS ====================
    static final class LoopbackBtNdjsonLink implements Closeable {
        final HmacAuth hmacAuth = new HmacAuth();
        final String secretHex;
        final ServerSocket serverSocket;
        final Socket clientSock;
        volatile Socket serverSock;
        final OutputStream serverOut;
        final OutputStream clientOut;
        final Map<String, CompletableFuture<String>> pending = new ConcurrentHashMap<>();
        final BlockingQueue<String> receivedEvents = new LinkedBlockingQueue<>();
        final AtomicInteger executedActions = new AtomicInteger(0);
        volatile boolean dropNextResponse = false;
        volatile boolean running = true;

        LoopbackBtNdjsonLink(String secretHex) throws Exception {
            this.secretHex = secretHex;
            this.serverSocket = new ServerSocket(0, 10, InetAddress.getLoopbackAddress());
            this.serverSocket.setReuseAddress(true);

            CompletableFuture<Socket> accepted = new CompletableFuture<>();
            Thread acceptT = new Thread(() -> {
                try {
                    accepted.complete(serverSocket.accept());
                } catch (IOException e) {
                    accepted.completeExceptionally(e);
                }
            }, "bt-accept");
            acceptT.setDaemon(true);
            acceptT.start();

            this.clientSock = new Socket(InetAddress.getLoopbackAddress(), serverSocket.getLocalPort());
            this.serverSock = accepted.get(3, TimeUnit.SECONDS);
            this.serverOut = serverSock.getOutputStream();
            this.clientOut = clientSock.getOutputStream();

            Thread serverReader = new Thread(this::serverLoop, "bt-srv-read");
            serverReader.setDaemon(true);
            serverReader.start();

            Thread clientReader = new Thread(this::clientLoop, "bt-cli-read");
            clientReader.setDaemon(true);
            clientReader.start();
        }

        private void serverLoop() {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(serverSock.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while (running && (line = br.readLine()) != null) {
                    if (line.trim().isEmpty()) continue;
                    String type = jsonStringField(line, "type");
                    String id = jsonStringField(line, "id");
                    if (!line.trim().startsWith("{") || !line.trim().endsWith("}") || !"req".equals(type) || id == null) {
                        writeServerLine("{\"type\":\"res\",\"id\":\"" + jsonEscape(id == null ? "" : id) + "\",\"status\":400,\"body\":{\"ok\":false,\"error\":\"Malformed NDJSON frame\"}}");
                        continue;
                    }
                    String method = jsonStringField(line, "method");
                    String path = jsonStringField(line, "path");
                    Long ts = jsonLongField(line, "ts");
                    String nonce = jsonStringField(line, "nonce");
                    String sig = jsonStringField(line, "sig");
                    String bodyStr = jsonStringField(line, "body");
                    byte[] bodyBytes = (bodyStr == null ? "" : bodyStr).getBytes(StandardCharsets.UTF_8);

                    if (ts == null || !hmacAuth.verify(secretHex, method, path, String.valueOf(ts), nonce, sig, bodyBytes)) {
                        writeServerLine("{\"type\":\"res\",\"id\":\"" + jsonEscape(id) + "\",\"status\":401,\"body\":{\"ok\":false,\"error\":\"Unauthorized\"}}");
                        continue;
                    }
                    if (dropNextResponse) {
                        dropNextResponse = false;
                        continue;
                    }
                    executedActions.incrementAndGet();
                    writeServerLine("{\"type\":\"res\",\"id\":\"" + jsonEscape(id) + "\",\"status\":200,\"body\":{\"ok\":true,\"path\":\"" + jsonEscape(path) + "\"}}");
                }
            } catch (Exception ignored) {
            }
        }

        private void clientLoop() {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(clientSock.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while (running && (line = br.readLine()) != null) {
                    String type = jsonStringField(line, "type");
                    if ("res".equals(type)) {
                        String id = jsonStringField(line, "id");
                        CompletableFuture<String> fut = id != null ? pending.remove(id) : null;
                        if (fut != null) fut.complete(line);
                    } else if ("event".equals(type)) {
                        receivedEvents.offer(line);
                    }
                }
            } catch (Exception ignored) {
            }
        }

        private void writeServerLine(String line) throws IOException {
            synchronized (serverOut) {
                serverOut.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                serverOut.flush();
            }
        }

        void pushEvent(String eventName, String dataJson) throws IOException {
            writeServerLine("{\"type\":\"event\",\"event\":\"" + jsonEscape(eventName) + "\",\"data\":" + dataJson + "}");
        }

        String sendSignedRequest(String id, String method, String path, String bodyStr, long timeoutMs) throws Exception {
            long ts = System.currentTimeMillis();
            String nonce = UUID.randomUUID().toString().replace("-", "");
            byte[] bodyBytes = (bodyStr == null ? "" : bodyStr).getBytes(StandardCharsets.UTF_8);
            String sig = HmacAuth.sign(secretHex, method, path, ts, nonce, bodyBytes);
            String frame = "{\"type\":\"req\",\"id\":\"" + jsonEscape(id) + "\",\"method\":\"" + jsonEscape(method) +
                    "\",\"path\":\"" + jsonEscape(path) + "\",\"ts\":" + ts + ",\"nonce\":\"" + jsonEscape(nonce) +
                    "\",\"sig\":\"" + jsonEscape(sig) + "\",\"body\":\"" + jsonEscape(bodyStr == null ? "" : bodyStr) + "\"}\n";
            return sendRawFrameAndAwait(id, frame, timeoutMs);
        }

        String sendRawFrameAndAwait(String id, String rawLineWithNewline, long timeoutMs) throws Exception {
            CompletableFuture<String> fut = new CompletableFuture<>();
            if (id != null) pending.put(id, fut);
            synchronized (clientOut) {
                clientOut.write(rawLineWithNewline.getBytes(StandardCharsets.UTF_8));
                clientOut.flush();
            }
            if (id == null) return null;
            try {
                return fut.get(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (TimeoutException te) {
                pending.remove(id);
                throw te;
            }
        }

        @Override
        public void close() throws IOException {
            running = false;
            clientSock.close();
            if (serverSock != null) serverSock.close();
            serverSocket.close();
        }
    }

    // ==================== HTTP CLIENT HELPERS ====================
    static final class HttpResp {
        final int status;
        final String statusLine;
        final Map<String, List<String>> headers;
        final String body;
        HttpResp(int status, String statusLine, Map<String, List<String>> headers, String body) {
            this.status = status;
            this.statusLine = statusLine;
            this.headers = headers;
            this.body = body;
        }
    }

    private static HttpResp httpRequest(int port, String method, String pathAndQuery, Map<String, String> headers, String body) throws IOException {
        URL url = new URL("http://127.0.0.1:" + port + pathAndQuery);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(3000);
        conn.setReadTimeout(3000);
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                conn.setRequestProperty(e.getKey(), e.getValue());
            }
        }
        if (body != null && ("POST".equals(method) || "PUT".equals(method))) {
            conn.setDoOutput(true);
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(bytes);
            }
        }
        int code = conn.getResponseCode();
        InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
        String respBody = is == null ? "" : new String(is.readAllBytes(), StandardCharsets.UTF_8);
        String statusLine = conn.getHeaderField(0);
        Map<String, List<String>> hdrs = conn.getHeaderFields();
        conn.disconnect();
        return new HttpResp(code, statusLine, hdrs, respBody);
    }

    private static Map<String, String> signHeaders(String secretHex, String method, String pathOnly, String body) {
        long ts = System.currentTimeMillis();
        String nonce = UUID.randomUUID().toString().replace("-", "");
        byte[] bytes = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        String sig = HmacAuth.sign(secretHex, method, pathOnly, ts, nonce, bytes);
        Map<String, String> m = new HashMap<>();
        m.put("X-Bridge-Ts", String.valueOf(ts));
        m.put("X-Bridge-Nonce", nonce);
        m.put("X-Bridge-Sig", sig);
        return m;
    }

    // ==================== MAIN TEST SUITE ====================
    public static void main(String[] args) {
        for (String a : args) {
            if (a.startsWith("--tier=")) tierFilter = a.substring("--tier=".length()).toLowerCase(Locale.ROOT);
        }

        // ---------- TIER 1: FUNCTIONAL ----------
        runTest(1, "T1-F1.4-01", "HmacAuth sign & verify round-trip", () -> {
            String sec = HmacAuth.generateSecretHex();
            checkEquals(64, sec.length(), "Secret must be 64 hex chars");
            check(sec.matches("[0-9a-f]{64}"), "Secret must be lowercase hex");
            long ts = System.currentTimeMillis();
            String nonce = "nonce-t1-01";
            byte[] body = "{\"to\":\"9876543210\",\"body\":\"Hi\"}".getBytes(StandardCharsets.UTF_8);
            String sig = HmacAuth.sign(sec, "POST", "/api/sms/send", ts, nonce, body);
            HmacAuth auth = new HmacAuth();
            check(auth.verify(sec, "POST", "/api/sms/send", String.valueOf(ts), nonce, sig, body), "Valid HMAC signature must verify");
        });

        runTest(1, "T1-F1.4-02", "RateLimiter tracks 4 failures without lockout and resets cleanly", () -> {
            RateLimiter rl = new RateLimiter(5, 60_000L);
            String key = "192.168.1.50";
            for (int i = 1; i <= 4; i++) {
                rl.recordFailure(key);
                check(!rl.isLockedOut(key), "Should not lock out on attempt " + i);
            }
            rl.reset(key);
            check(!rl.isLockedOut(key), "Should not be locked out after reset");
            rl.recordFailure(key);
            check(!rl.isLockedOut(key), "After reset, 1st failure should not lock out");
        });

        runTest(1, "T1-F1.4-03", "OtpExtractor extracts 202* OTP and classifies otp/txn/general", () -> {
            String msg = "Your HDFC OTP is 202581 for txn";
            checkEquals("202581", OtpExtractor.extractOtp(msg), "202* 6-digit OTP must be extracted");
            checkEquals("otp", OtpExtractor.classifyMessage(msg), "Classification must be otp");
            String txn = "Rs. 1,250.00 debited from A/c XX4812 via UPI";
            checkEquals("txn", OtpExtractor.classifyMessage(txn), "Transaction alert classification");
            check(OtpExtractor.extractTxnBadge(txn).toLowerCase(Locale.ROOT).contains("debit"), "Txn badge must include Debited");
        });

        runTest(1, "T1-F1.4-04", "UpiUriHelper sets/replaces am= cleanly without duplication", () -> {
            String u1 = UpiUriHelper.setAmount("upi://pay?pa=shop@upi&pn=Shop&cu=INR", "125.50");
            checkEquals("125.50", UpiUriHelper.getParam(u1, "am"), "am param must equal 125.50");
            checkEquals(1, u1.split("[?&]am=", -1).length - 1, "am= must appear exactly once");
        });

        runTest(1, "T1-F1.4-05", "ContactNormalizer normalizes Indian +91 / 0-prefixed / spaced numbers", () -> {
            checkEquals("9876543210", ContactNormalizer.normalize("+91 98765-43210"), "+91 spaced format");
            checkEquals("9876543210", ContactNormalizer.normalize("09876543210"), "0-prefixed format");
            checkEquals("9876543210", ContactNormalizer.normalize("9876543210"), "10-digit format");
        });

        runTest(1, "T1-F3.1-01", "POST /api/pair issues 256-bit secret on valid PIN over loopback TCP", () -> {
            try (LoopbackGatewayHttpServer srv = new LoopbackGatewayHttpServer("2902", "", 5, 60_000L)) {
                HttpResp r = httpRequest(srv.getPort(), "POST", "/api/pair", null, "{\"pin\":\"2902\"}");
                checkEquals(200, r.status, "Valid PIN pair must return 200");
                String sec = jsonStringField(r.body, "pairingSecret");
                check(sec != null && sec.matches("[0-9a-f]{64}"), "Pair must return 64-char hex pairingSecret");
            }
        });

        runTest(1, "T1-F3.1-02", "Protected /api/state succeeds with valid HMAC headers", () -> {
            String sec = HmacAuth.generateSecretHex();
            try (LoopbackGatewayHttpServer srv = new LoopbackGatewayHttpServer("2902", sec, 5, 60_000L)) {
                Map<String, String> hdrs = signHeaders(sec, "GET", "/api/state", null);
                HttpResp r = httpRequest(srv.getPort(), "GET", "/api/state", hdrs, null);
                checkEquals(200, r.status, "Signed /api/state must return 200");
                check(r.body.contains("epoch-e2e-1"), "State payload must include sessionEpoch");
            }
        });

        runTest(1, "T1-F3.1-03", "GET /api/events SSE delivers initial state & live pushed sms event", () -> {
            String sec = HmacAuth.generateSecretHex();
            try (LoopbackGatewayHttpServer srv = new LoopbackGatewayHttpServer("2902", sec, 5, 60_000L)) {
                URL url = new URL("http://127.0.0.1:" + srv.getPort() + "/api/events");
                HttpURLConnection conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(3000);
                conn.setReadTimeout(3000);
                for (Map.Entry<String, String> e : signHeaders(sec, "GET", "/api/events", null).entrySet()) {
                    conn.setRequestProperty(e.getKey(), e.getValue());
                }
                checkEquals(200, conn.getResponseCode(), "SSE /api/events must return 200");
                try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    String l1 = br.readLine();
                    String l2 = br.readLine();
                    br.readLine(); // blank line
                    checkEquals("event: state", l1, "First SSE event must be state");
                    check(l2 != null && l2.startsWith("data: "), "Second SSE line must be data");

                    srv.pushSseEvent("sms", "{\"id\":1,\"otp\":\"202581\",\"category\":\"otp\"}");
                    String e1 = br.readLine();
                    String e2 = br.readLine();
                    checkEquals("event: sms", e1, "Live pushed SSE event must be sms");
                    check(e2 != null && e2.contains("202581"), "Live pushed SSE data must contain OTP 202581");
                } finally {
                    conn.disconnect();
                }
            }
        });

        runTest(1, "T1-F3.1-05", "Accurate HTTP status phrases & zero Access-Control-Allow-Origin: * header", () -> {
            String sec = HmacAuth.generateSecretHex();
            try (LoopbackGatewayHttpServer srv = new LoopbackGatewayHttpServer("2902", sec, 5, 60_000L)) {
                HttpResp ok = httpRequest(srv.getPort(), "GET", "/api/ping", null, null);
                check(ok.statusLine != null && ok.statusLine.contains("200 OK"), "Status line must be 200 OK");
                check(!ok.headers.containsKey("Access-Control-Allow-Origin"), "Wildcard CORS header must be absent");

                HttpResp unauth = httpRequest(srv.getPort(), "GET", "/api/state", null, null);
                check(unauth.statusLine != null && unauth.statusLine.contains("401 Unauthorized"), "Status line must be 401 Unauthorized");
                check(!unauth.headers.containsKey("Access-Control-Allow-Origin"), "Wildcard CORS header must be absent on 401");
            }
        });

        runTest(1, "T1-F3.2-02", "BT RFCOMM NDJSON req -> res round-trip with real HmacAuth verification", () -> {
            String sec = HmacAuth.generateSecretHex();
            try (LoopbackBtNdjsonLink link = new LoopbackBtNdjsonLink(sec)) {
                String res = link.sendSignedRequest("r1", "POST", "/api/sms/send", "{\"to\":\"9876543210\",\"body\":\"Hi\"}", 3000);
                check(res.contains("\"id\":\"r1\"") && res.contains("\"status\":200"), "Correlated NDJSON 200 res expected");
            }
        });

        runTest(1, "T1-F3.2-03", "BT RFCOMM multiplexed event frames alongside req/res frames", () -> {
            String sec = HmacAuth.generateSecretHex();
            try (LoopbackBtNdjsonLink link = new LoopbackBtNdjsonLink(sec)) {
                link.pushEvent("sms", "{\"id\":5,\"otp\":\"776655\"}");
                String res = link.sendSignedRequest("r2", "GET", "/api/state", "", 3000);
                check(res.contains("\"id\":\"r2\"") && res.contains("\"status\":200"), "Response id r2 correlated cleanly");
                String ev = link.receivedEvents.poll(2, TimeUnit.SECONDS);
                check(ev != null && ev.contains("776655"), "Multiplexed event frame delivered intact");
            }
        });

        // ---------- TIER 2: BOUNDARY, EDGE & NEGATIVE ----------
        runTest(2, "T2-F1.4-01", "HmacAuth exact +/-60_000 ms clock skew boundary via verifyAt", () -> {
            String sec = HmacAuth.generateSecretHex();
            HmacAuth auth = new HmacAuth();
            long now = 1_700_000_000_000L;
            byte[] body = "{}".getBytes(StandardCharsets.UTF_8);

            String sigPlus60 = HmacAuth.sign(sec, "GET", "/api/state", now + 60_000L, "n-p60", body);
            check(auth.verifyAt(sec, "GET", "/api/state", String.valueOf(now + 60_000L), "n-p60", sigPlus60, body, now), "+60_000ms skew must pass");

            String sigMinus60 = HmacAuth.sign(sec, "GET", "/api/state", now - 60_000L, "n-m60", body);
            check(auth.verifyAt(sec, "GET", "/api/state", String.valueOf(now - 60_000L), "n-m60", sigMinus60, body, now), "-60_000ms skew must pass");

            String sigPlus60001 = HmacAuth.sign(sec, "GET", "/api/state", now + 60_001L, "n-p601", body);
            check(!auth.verifyAt(sec, "GET", "/api/state", String.valueOf(now + 60_001L), "n-p601", sigPlus60001, body, now), "+60_001ms skew must fail");

            String sigMinus60001 = HmacAuth.sign(sec, "GET", "/api/state", now - 60_001L, "n-m601", body);
            check(!auth.verifyAt(sec, "GET", "/api/state", String.valueOf(now - 60_001L), "n-m601", sigMinus60001, body, now), "-60_001ms skew must fail");
        });

        runTest(2, "T2-F1.4-02", "HmacAuth nonce replay & method/path/body/signature tampering rejected", () -> {
            String sec = HmacAuth.generateSecretHex();
            HmacAuth auth = new HmacAuth();
            long ts = System.currentTimeMillis();
            byte[] body = "{\"amt\":10}".getBytes(StandardCharsets.UTF_8);
            String sig = HmacAuth.sign(sec, "POST", "/api/upi/pay", ts, "replay-n1", body);

            check(auth.verify(sec, "POST", "/api/upi/pay", String.valueOf(ts), "replay-n1", sig, body), "First use must succeed");
            check(!auth.verify(sec, "POST", "/api/upi/pay", String.valueOf(ts), "replay-n1", sig, body), "Replay same nonce must fail");

            String sig2 = HmacAuth.sign(sec, "POST", "/api/upi/pay", ts, "tamper-n2", body);
            check(!auth.verify(sec, "GET", "/api/upi/pay", String.valueOf(ts), "tamper-n2", sig2, body), "Method tamper must fail");
            check(!auth.verify(sec, "POST", "/api/upi/pay?x=1", String.valueOf(ts), "tamper-n3", sig2, body), "Path tamper must fail");
            check(!auth.verify(sec, "POST", "/api/upi/pay", String.valueOf(ts), "tamper-n4", sig2, "{\"amt\":99}".getBytes(StandardCharsets.UTF_8)), "Body tamper must fail");
            char flipped = sig2.charAt(0) == 'a' ? 'b' : 'a';
            check(!auth.verify(sec, "POST", "/api/upi/pay", String.valueOf(ts), "tamper-n5", flipped + sig2.substring(1), body), "1-char sig tamper must fail");
        });

        runTest(2, "T2-F1.4-03", "HmacAuth malformed inputs & null vs empty body equivalence", () -> {
            String sec = HmacAuth.generateSecretHex();
            HmacAuth auth = new HmacAuth();
            long ts = System.currentTimeMillis();
            check(!auth.verify(null, "GET", "/api/state", String.valueOf(ts), "n1", "00", null), "Null secret must fail");
            check(!auth.verify("", "GET", "/api/state", String.valueOf(ts), "n2", "00", null), "Empty secret must fail");
            check(!auth.verify("zzzz", "GET", "/api/state", String.valueOf(ts), "n3", "00", null), "Non-hex secret must fail");
            check(!auth.verify(sec, "GET", "/api/state", "not-a-number", "n4", "00", null), "Non-numeric ts must fail");
            check(!auth.verify(sec, "GET", "/api/state", String.valueOf(ts), "", "00", null), "Empty nonce must fail");

            String sigNullBody = HmacAuth.sign(sec, "GET", "/api/state", ts, "n-empty", null);
            check(auth.verify(sec, "GET", "/api/state", String.valueOf(ts), "n-empty", sigNullBody, new byte[0]), "null body and byte[0] must hash identically");
        });

        runTest(2, "T2-F1.4-04", "RateLimiter 5th failure lockout, key isolation & lockout expiry", () -> {
            RateLimiter rl = new RateLimiter(5, 150L);
            for (int i = 0; i < 4; i++) rl.recordFailure("ip1");
            check(!rl.isLockedOut("ip1"), "4 failures must not lock out");
            rl.recordFailure("ip1");
            check(rl.isLockedOut("ip1"), "5th failure must lock out");
            check(rl.retryAfterSeconds("ip1") >= 1, "retryAfterSeconds must be >= 1");
            check(!rl.isLockedOut("ip2"), "Other key ip2 must remain unlocked");
            Thread.sleep(200);
            check(!rl.isLockedOut("ip1"), "Lockout must expire after lockoutMs");
        });

        runTest(2, "T2-F1.4-05", "OtpExtractor, UpiUriHelper & ContactNormalizer edge/boundary matrix", () -> {
            // OtpExtractor
            checkEquals("", OtpExtractor.extractOtp("Valid till 2025. Use code at counter"), "Standalone year 2025 must not extract as OTP");
            checkEquals("2025", OtpExtractor.extractOtp("OTP is 2025"), "Adjacent 'OTP is 2025' allowed");
            checkEquals("202581", OtpExtractor.extractOtp("OTP is 202581"), "6-digit 202* OTP allowed");
            String maskedTxn = "A/c XXXX1234 debited Rs. 1,250.00";
            checkEquals("", OtpExtractor.extractOtp(maskedTxn), "Masked account & currency must not extract as OTP");
            checkEquals("txn", OtpExtractor.classifyMessage(maskedTxn), "Masked debit must classify as txn");
            checkEquals("", OtpExtractor.extractOtp(null), "Null OTP input returns empty");
            checkEquals("general", OtpExtractor.classifyMessage(""), "Empty body classifies as general");

            // UpiUriHelper
            String replaced0 = UpiUriHelper.setAmount("upi://pay?pa=a@b&pn=Shop&am=0&cu=INR", "45");
            checkEquals("45", UpiUriHelper.getParam(replaced0, "am"), "am=0 replaced with 45");
            checkEquals(1, replaced0.split("[?&]am=", -1).length - 1, "No duplicate am= when replacing am=0");
            String replacedEmpty = UpiUriHelper.setAmount("upi://pay?pa=a@b&am=&cu=INR", "99.50");
            checkEquals("99.50", UpiUriHelper.getParam(replacedEmpty, "am"), "Empty am= replaced cleanly");
            check(UpiUriHelper.isUpiUri("UPI://PAY?PA=a@b"), "Case-insensitive UPI:// check");
            check(!UpiUriHelper.isUpiUri("https://example.com"), "Non-UPI scheme rejected");

            // ContactNormalizer
            checkEquals("", ContactNormalizer.normalize(null), "Null normalizes to empty");
            checkEquals("", ContactNormalizer.normalize(""), "Empty normalizes to empty");
            checkEquals("7911123456", ContactNormalizer.normalize("+44 7911 123456"), "Intl number uses last 10 digits");
            checkEquals("198", ContactNormalizer.normalize("198"), "Short code preserved");
            String ussd = ContactNormalizer.normalize("*21*9876543210#");
            check(ussd != null, "USSD string handled without exception");
        });

        runTest(2, "T2-F3.1-01", "5 bad PINs on /api/pair trigger 429 + Retry-After blocking even valid 6th PIN", () -> {
            try (LoopbackGatewayHttpServer srv = new LoopbackGatewayHttpServer("2902", "", 5, 60_000L)) {
                for (int i = 0; i < 5; i++) {
                    HttpResp bad = httpRequest(srv.getPort(), "POST", "/api/pair", null, "{\"pin\":\"0000\"}");
                    check(bad.status == 401 || bad.status == 429, "Bad PIN attempt " + (i + 1) + " must be 401/429");
                }
                HttpResp blockedValid = httpRequest(srv.getPort(), "POST", "/api/pair", null, "{\"pin\":\"2902\"}");
                checkEquals(429, blockedValid.status, "6th attempt even with valid PIN must be 429");
                check(blockedValid.headers.containsKey("Retry-After"), "429 must include Retry-After header");
            }
        });

        runTest(2, "T2-F3.1-02", "Missing HMAC headers on protected /api/state returns 401 Unauthorized", () -> {
            String sec = HmacAuth.generateSecretHex();
            try (LoopbackGatewayHttpServer srv = new LoopbackGatewayHttpServer("2902", sec, 5, 60_000L)) {
                HttpResp r = httpRequest(srv.getPort(), "GET", "/api/state", null, null);
                checkEquals(401, r.status, "Unauthenticated /api/state must return 401");
            }
        });

        runTest(2, "T2-F3.1-03", "Expired timestamp & replayed nonce rejected with 401 on /api/call/dial", () -> {
            String sec = HmacAuth.generateSecretHex();
            try (LoopbackGatewayHttpServer srv = new LoopbackGatewayHttpServer("2902", sec, 5, 60_000L)) {
                String body = "{\"number\":\"9876543210\"}";
                long oldTs = System.currentTimeMillis() - 120_000L;
                String oldSig = HmacAuth.sign(sec, "POST", "/api/call/dial", oldTs, "exp-n1", body.getBytes(StandardCharsets.UTF_8));
                Map<String, String> expHdrs = Map.of("X-Bridge-Ts", String.valueOf(oldTs), "X-Bridge-Nonce", "exp-n1", "X-Bridge-Sig", oldSig);
                checkEquals(401, httpRequest(srv.getPort(), "POST", "/api/call/dial", expHdrs, body).status, "Expired ts must return 401");

                Map<String, String> okHdrs = signHeaders(sec, "POST", "/api/call/dial", body);
                checkEquals(200, httpRequest(srv.getPort(), "POST", "/api/call/dial", okHdrs, body).status, "Fresh signed dial must return 200");
                checkEquals(401, httpRequest(srv.getPort(), "POST", "/api/call/dial", okHdrs, body).status, "Replayed nonce must return 401");
            }
        });

        runTest(2, "T2-F3.1-04", "Query-string path handling (/api/state?foo=bar) matches pathOnly signature", () -> {
            String sec = HmacAuth.generateSecretHex();
            try (LoopbackGatewayHttpServer srv = new LoopbackGatewayHttpServer("2902", sec, 5, 60_000L)) {
                Map<String, String> hdrs = signHeaders(sec, "GET", "/api/state", null);
                HttpResp r = httpRequest(srv.getPort(), "GET", "/api/state?foo=bar", hdrs, null);
                checkEquals(200, r.status, "Query-string request must match pathOnly cleanly");
            }
        });

        runTest(2, "T2-F3.1-05", "GET /api/ping works unauthenticated without leaking PIN or secret", () -> {
            String sec = HmacAuth.generateSecretHex();
            try (LoopbackGatewayHttpServer srv = new LoopbackGatewayHttpServer("2902", sec, 5, 60_000L)) {
                HttpResp r = httpRequest(srv.getPort(), "GET", "/api/ping", null, null);
                checkEquals(200, r.status, "/api/ping must return 200");
                check(!r.body.contains(sec) && !r.body.contains("2902"), "/api/ping must not leak secret or PIN");
            }
        });

        runTest(2, "T2-F3.2-01", "Invalid HMAC on BT RFCOMM NDJSON req returns 401 res without executing action", () -> {
            String sec = HmacAuth.generateSecretHex();
            try (LoopbackBtNdjsonLink link = new LoopbackBtNdjsonLink(sec)) {
                long ts = System.currentTimeMillis();
                String badFrame = "{\"type\":\"req\",\"id\":\"bad-1\",\"method\":\"POST\",\"path\":\"/api/call/dial\",\"ts\":" + ts +
                        ",\"nonce\":\"nb1\",\"sig\":\"deadbeef\",\"body\":\"{}\"}\n";
                String res = link.sendRawFrameAndAwait("bad-1", badFrame, 3000);
                check(res.contains("\"status\":401"), "Bad HMAC NDJSON req must return 401");
                checkEquals(0, link.executedActions.get(), "Unauthorized BT frame must not execute action");
            }
        });

        runTest(2, "T2-F3.2-02", "Malformed/truncated NDJSON line returns 400 error without killing BT stream", () -> {
            String sec = HmacAuth.generateSecretHex();
            try (LoopbackBtNdjsonLink link = new LoopbackBtNdjsonLink(sec)) {
                link.sendRawFrameAndAwait(null, "{truncated_json_line\n", 1000);
                String ok = link.sendSignedRequest("after-bad", "GET", "/api/state", "", 3000);
                check(ok.contains("\"status\":200"), "Stream must survive malformed JSON line");
            }
        });

        runTest(2, "T2-F3.2-03", "Unresponded BT RFCOMM req times out cleanly without hanging", () -> {
            String sec = HmacAuth.generateSecretHex();
            try (LoopbackBtNdjsonLink link = new LoopbackBtNdjsonLink(sec)) {
                link.dropNextResponse = true;
                boolean timedOut = false;
                try {
                    link.sendSignedRequest("timeout-1", "GET", "/api/state", "", 150);
                } catch (TimeoutException te) {
                    timedOut = true;
                }
                check(timedOut, "Unresponded request must raise TimeoutException cleanly");
            }
        });

        runTest(2, "T2-F3.3-02", "/api/sms/send rejects empty to/body with 400", () -> {
            String sec = HmacAuth.generateSecretHex();
            try (LoopbackGatewayHttpServer srv = new LoopbackGatewayHttpServer("2902", sec, 5, 60_000L)) {
                String badBody = "{\"to\":\"\",\"body\":\"hi\"}";
                HttpResp r = httpRequest(srv.getPort(), "POST", "/api/sms/send", signHeaders(sec, "POST", "/api/sms/send", badBody), badBody);
                checkEquals(400, r.status, "Empty SMS recipient must return 400");
            }
        });

        runTest(2, "T2-F3.3-03", "/api/upi/pay validates UpiUriHelper.isUpiUri (rejects javascript:/http:)", () -> {
            String sec = HmacAuth.generateSecretHex();
            try (LoopbackGatewayHttpServer srv = new LoopbackGatewayHttpServer("2902", sec, 5, 60_000L)) {
                String badBody = "{\"uri\":\"javascript:alert(1)\"}";
                HttpResp r = httpRequest(srv.getPort(), "POST", "/api/upi/pay", signHeaders(sec, "POST", "/api/upi/pay", badBody), badBody);
                checkEquals(400, r.status, "Non-UPI scheme must return 400");
            }
        });

        runTest(2, "T2-F3.3-04", "/api/call/forward validates number for enable and accepts #21# disable", () -> {
            String sec = HmacAuth.generateSecretHex();
            try (LoopbackGatewayHttpServer srv = new LoopbackGatewayHttpServer("2902", sec, 5, 60_000L)) {
                String badBody = "{\"code\":\"*21*\",\"number\":\"12\"}";
                checkEquals(400, httpRequest(srv.getPort(), "POST", "/api/call/forward", signHeaders(sec, "POST", "/api/call/forward", badBody), badBody).status, "Short/empty forward number rejected");
                String okEn = "{\"code\":\"*21*9876543210#\",\"number\":\"9876543210\"}";
                checkEquals(200, httpRequest(srv.getPort(), "POST", "/api/call/forward", signHeaders(sec, "POST", "/api/call/forward", okEn), okEn).status, "Valid forward enable accepted");
                String okDis = "{\"code\":\"#21#\",\"number\":\"\"}";
                checkEquals(200, httpRequest(srv.getPort(), "POST", "/api/call/forward", signHeaders(sec, "POST", "/api/call/forward", okDis), okDis).status, "#21# disable accepted");
            }
        });

        // ---------- TIER 3: CROSS-FEATURE INTEGRATION ----------
        runTest(3, "T3-INT-02", "End-to-End Pair -> Lockout/Reset -> Signed SSE -> OtpExtractor -> ContactNormalizer -> UpiUriHelper", () -> {
            try (LoopbackGatewayHttpServer srv = new LoopbackGatewayHttpServer("2902", "", 5, 150L)) {
                // 1. Unauth ping
                checkEquals(200, httpRequest(srv.getPort(), "GET", "/api/ping", null, null).status, "Ping 200");
                // 2. Brute force 5x -> 429 -> wait expiry -> valid pair
                for (int i = 0; i < 5; i++) httpRequest(srv.getPort(), "POST", "/api/pair", null, "{\"pin\":\"9999\"}");
                checkEquals(429, httpRequest(srv.getPort(), "POST", "/api/pair", null, "{\"pin\":\"2902\"}").status, "6th blocked 429");
                Thread.sleep(200);
                HttpResp paired = httpRequest(srv.getPort(), "POST", "/api/pair", null, "{\"pin\":\"2902\"}");
                checkEquals(200, paired.status, "Valid pair after lockout expiry");
                String secret = jsonStringField(paired.body, "pairingSecret");
                check(secret != null && secret.length() == 64, "Issued 64-hex secret");

                // 3. Open signed SSE stream
                URL sseUrl = new URL("http://127.0.0.1:" + srv.getPort() + "/api/events");
                HttpURLConnection sse = (HttpURLConnection) sseUrl.openConnection();
                for (Map.Entry<String, String> e : signHeaders(secret, "GET", "/api/events", null).entrySet()) {
                    sse.setRequestProperty(e.getKey(), e.getValue());
                }
                checkEquals(200, sse.getResponseCode(), "Signed SSE connected");
                try (BufferedReader br = new BufferedReader(new InputStreamReader(sse.getInputStream(), StandardCharsets.UTF_8))) {
                    br.readLine(); br.readLine(); br.readLine(); // initial state event

                    // 4. Real OtpExtractor + ContactNormalizer -> SSE push
                    String smsBody = "HDFC: Rs. 1,250.00 debited; OTP is 202581";
                    String otp = OtpExtractor.extractOtp(smsBody);
                    String cat = OtpExtractor.classifyMessage(smsBody);
                    String norm = ContactNormalizer.normalize("+91 98765-43210");
                    srv.pushSseEvent("sms", "{\"from\":\"" + norm + "\",\"otp\":\"" + otp + "\",\"category\":\"" + cat + "\"}");
                    String evLine = br.readLine();
                    String dataLine = br.readLine();
                    checkEquals("event: sms", evLine, "SSE event sms");
                    check(dataLine.contains("202581") && dataLine.contains("9876543210"), "SSE carried real extracted OTP & normalized contact");
                } finally {
                    sse.disconnect();
                }

                // 5. Real UpiUriHelper rewrite -> signed POST /api/upi/pay
                String rewritten = UpiUriHelper.setAmount("UPI://PAY?pa=m@upi&am=0&cu=INR", "250");
                checkEquals(1, rewritten.split("[?&]am=", -1).length - 1, "Single am= parameter");
                String payJson = "{\"uri\":\"" + jsonEscape(rewritten) + "\"}";
                HttpResp payResp = httpRequest(srv.getPort(), "POST", "/api/upi/pay", signHeaders(secret, "POST", "/api/upi/pay", payJson), payJson);
                checkEquals(200, payResp.status, "Signed UPI pay accepted");
                checkEquals(1, srv.upiLog.size(), "Gateway recorded relayed UPI URI");
            }
        });

        runTest(3, "T3-INT-03", "End-to-End BT RFCOMM NDJSON 20 concurrent req/res + interleaved events", () -> {
            String sec = HmacAuth.generateSecretHex();
            try (LoopbackBtNdjsonLink link = new LoopbackBtNdjsonLink(sec)) {
                link.pushEvent("call", "{\"state\":\"RINGING\",\"number\":\"+919876543210\"}");
                ExecutorService cliPool = Executors.newFixedThreadPool(4);
                List<CompletableFuture<Void>> futs = new ArrayList<>();
                for (int i = 0; i < 20; i++) {
                    final String reqId = "conc-" + i;
                    futs.add(CompletableFuture.runAsync(() -> {
                        try {
                            String res = link.sendSignedRequest(reqId, "POST", "/api/sms/send", "{\"idx\":" + reqId + "}", 3000);
                            check(res.contains("\"id\":\"" + reqId + "\"") && res.contains("\"status\":200"), "Correlated " + reqId);
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    }, cliPool));
                }
                for (CompletableFuture<Void> f : futs) f.get(5, TimeUnit.SECONDS);
                cliPool.shutdownNow();
                link.pushEvent("sms_status", "{\"id\":1,\"status\":\"delivered\"}");
                String e1 = link.receivedEvents.poll(2, TimeUnit.SECONDS);
                String e2 = link.receivedEvents.poll(2, TimeUnit.SECONDS);
                check(e1 != null && e2 != null, "Both interleaved BT events received");
            }
        });

        // ---------- TIER 4: PERFORMANCE & CONCURRENCY SLA ----------
        runTest(4, "T4-PERF-01", "8-thread loopback HMAC HTTP (400 reqs) + 1,000 sign/verify < 1000ms + 16-thread RateLimiter", () -> {
            String sec = HmacAuth.generateSecretHex();
            HmacAuth auth = new HmacAuth();
            byte[] payload = "{\"ping\":1}".getBytes(StandardCharsets.UTF_8);

            long t0 = System.nanoTime();
            for (int i = 0; i < 1000; i++) {
                long ts = System.currentTimeMillis();
                String nonce = "perf-" + i;
                String sig = HmacAuth.sign(sec, "POST", "/api/state", ts, nonce, payload);
                if (!auth.verify(sec, "POST", "/api/state", String.valueOf(ts), nonce, sig, payload)) {
                    throw new AssertionError("HmacAuth failed during 1000-cycle perf run at " + i);
                }
            }
            long hmacMs = (System.nanoTime() - t0) / 1_000_000L;
            check(hmacMs < 1000L, "1,000 HmacAuth sign+verify cycles took " + hmacMs + "ms (limit <1000ms)");

            try (LoopbackGatewayHttpServer srv = new LoopbackGatewayHttpServer("2902", sec, 5, 60_000L)) {
                ExecutorService clients = Executors.newFixedThreadPool(8);
                CountDownLatch latch = new CountDownLatch(8);
                List<Throwable> errs = Collections.synchronizedList(new ArrayList<>());
                for (int t = 0; t < 8; t++) {
                    clients.submit(() -> {
                        try {
                            for (int k = 0; k < 50; k++) {
                                HttpResp r = httpRequest(srv.getPort(), "GET", "/api/state", signHeaders(sec, "GET", "/api/state", null), null);
                                if (r.status != 200) throw new AssertionError("Expected 200, got " + r.status);
                            }
                        } catch (Throwable ex) {
                            errs.add(ex);
                        } finally {
                            latch.countDown();
                        }
                    });
                }
                check(latch.await(15, TimeUnit.SECONDS), "8-thread loopback HTTP timed out");
                clients.shutdownNow();
                check(errs.isEmpty(), "Concurrent loopback HTTP errors: " + errs);
            }

            RateLimiter rl = new RateLimiter(5, 60_000L);
            ExecutorService rlPool = Executors.newFixedThreadPool(16);
            CountDownLatch rlLatch = new CountDownLatch(16);
            for (int t = 0; t < 16; t++) {
                final String k = "thread-" + (t % 4);
                rlPool.submit(() -> {
                    try {
                        for (int j = 0; j < 20; j++) {
                            rl.recordFailure(k);
                            rl.isLockedOut(k);
                        }
                    } finally {
                        rlLatch.countDown();
                    }
                });
            }
            check(rlLatch.await(5, TimeUnit.SECONDS), "16-thread RateLimiter timed out");
            rlPool.shutdownNow();
            for (int i = 0; i < 4; i++) check(rl.isLockedOut("thread-" + i), "All 4 keys must be locked out after concurrent failures");
        });

        System.out.println("\nProtocolE2ETests summary: " + passed + " passed, " + failures.size() + " failed");
        if (!failures.isEmpty()) {
            System.exit(1);
        }
    }
}
