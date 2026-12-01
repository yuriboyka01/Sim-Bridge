package com.nisanth.simbridge;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.os.Build;
import com.nisanth.simbridge.core.HmacAuth;
import org.json.JSONObject;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Bluetooth RFCOMM SPP transport for SimBridge.
 *
 * Frame format: 4-byte big-endian length (int) + UTF-8 JSON body.
 *
 * Request JSON (client→gateway):
 *   { "reqId":"…", "method":"POST", "path":"/api/call/dial",
 *     "tsMs":…, "nonce":"…", "sig":"…", "body":"{…}" }
 *
 * Response JSON (gateway→client):
 *   { "reqId":"…", "ok":true, "data":{…} }
 *
 * Event JSON (gateway→client, pushed proactively):
 *   { "event":"sms", "data":{…} }
 */
public class BluetoothLink {

    public static final UUID SPP_UUID =
            UUID.fromString("8e7c3a20-4b5d-4d6e-9f11-3a2b1c0d9e8f");
    private static final String SERVICE_NAME = "SimBridgeSPP";

    // ── Interfaces ───────────────────────────────────────────────────────────

    public interface BridgeRequestRouter {
        /** Route an already-HMAC-verified request; return response JSON. */
        JSONObject route(String method, String path, String bodyJson);
    }

    public interface EventCallback {
        void onEvent(String eventType, String payloadJson);
        void onDisconnected();
    }

    // ── Gateway-side: accept loop ────────────────────────────────────────────

    private final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<String>> pending =
            new java.util.concurrent.ConcurrentHashMap<>();
    private volatile DataOutputStream clientOutput;
    private volatile boolean stopped;

    String call(String secret, String method, String path, String body) throws Exception {
        String id = UUID.randomUUID().toString();
        java.util.concurrent.CompletableFuture<String> reply = new java.util.concurrent.CompletableFuture<>();
        pending.put(id, reply);
        try {
            DataOutputStream output = clientOutput;
            if (output == null) throw new IOException("Bluetooth disconnected");
            synchronized (output) { sendRequest(output, secret, method, path, body, id); }
            return reply.get(4, TimeUnit.SECONDS);
        } finally { pending.remove(id); }
    }
    private volatile BluetoothServerSocket listener;
    private volatile BluetoothSocket peer;

    public void stop() {
        stopped = true;
        BluetoothServerSocket server = listener;
        if (server != null) try { server.close(); } catch (IOException ignored) {}
        disconnectPeer();
    }

    void disconnectPeer() { close(peer); }

    private static void close(BluetoothSocket socket) {
        if (socket != null) try { socket.close(); } catch (IOException ignored) {}
    }

    public void acceptLoop(BluetoothAdapter adapter, HmacAuth hmac,
                           Supplier<String> currentSecret, BridgeRequestRouter router) {
        ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
        try {
            while (!stopped) {
                try (BluetoothServerSocket server = adapter.listenUsingRfcommWithServiceRecord(SERVICE_NAME, SPP_UUID)) {
                    listener = server;
                    if (stopped) break;
                    try (BluetoothSocket socket = server.accept()) {
                        peer = socket;
                        if (stopped) break;
                        serveGateway(socket, hmac, currentSecret, router, timer);
                    } finally { peer = null; }
                } catch (IOException e) {
                    if (stopped) break;
                    try { Thread.sleep(1000); }
                    catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); break; }
                } finally { listener = null; }
            }
        } finally { timer.shutdownNow(); }
    }

    private void serveGateway(BluetoothSocket socket, HmacAuth hmac, Supplier<String> currentSecret,
                              BridgeRequestRouter router, ScheduledExecutorService timer) throws IOException {
        DataInputStream in = new DataInputStream(socket.getInputStream());
        DataOutputStream out = new DataOutputStream(socket.getOutputStream());
        ArrayBlockingQueue<String> frames = new ArrayBlockingQueue<>(64);
        String secret = currentSecret.get();
        if (secret.isEmpty()) return;
        BridgeStore.EventListener events = (type, json) -> {
            try {
                JSONObject frame = new JSONObject().put("event", type).put("data", new JSONObject(json));
                if (!frames.offer(frame.toString())) close(socket);
            } catch (Exception invalid) { close(socket); }
        };
        Thread writer = new Thread(() -> {
            try {
                while (!Thread.currentThread().isInterrupted()) {
                    String frame = frames.take();
                    if (!secret.equals(currentSecret.get())) break;
                    writeFrame(out, frame);
                }
            } catch (Exception ended) {
            } finally { close(socket); }
        }, "bt-events");
        ScheduledFuture<?> deadline = timer.schedule(() -> close(socket), 5, TimeUnit.SECONDS);
        boolean subscribed = false;
        try {
            while (!stopped) {
                byte[] raw = readFrame(in);
                if (raw == null || !secret.equals(currentSecret.get())) return;
                JSONObject req = new JSONObject(new String(raw, StandardCharsets.UTF_8));
                String method = req.getString("method"), path = req.getString("path");
                String body = req.optString("body", "{}");
                if (!hmac.verify(secret, method, path, req.optString("tsMs"), req.optString("nonce"),
                        req.optString("sig"), body.getBytes(StandardCharsets.UTF_8))) return;
                if (!subscribed) {
                    if (!"GET".equals(method) || !"/api/state".equals(path)) return;
                    deadline.cancel(false);
                    BridgeStore.addListener(events);
                    subscribed = true;
                    JSONObject state = router.route(method, path, body);
                    if (!secret.equals(currentSecret.get())) return;
                    writeFrame(out, new JSONObject().put("event", "state").put("data", state).toString());
                    writer.start();
                } else {
                    JSONObject result = router.route(method, path, body);
                    JSONObject response = new JSONObject().put("reqId", req.optString("reqId"))
                            .put("ok", result.optBoolean("ok", true)).put("data", result);
                    if (!frames.offer(response.toString())) return;
                }
            }
        } catch (org.json.JSONException invalid) {
            return;
        } finally {
            deadline.cancel(false);
            BridgeStore.removeListener(events);
            writer.interrupt();
            close(socket);
        }
    }

    // ── Client-side: connect ─────────────────────────────────────────────────

    /**
     * Connects to Gateway, signs + sends RPC frames, streams events back.
     * Blocks until disconnected; call on a background thread.
     */
    public void connectAndRead(BluetoothDevice device,
                                      String secretHex, EventCallback cb) {
        BluetoothSocket sock = null;
        try {
            sock = device.createRfcommSocketToServiceRecord(SPP_UUID);
            peer = sock;
            if (stopped) return;
            sock.connect();
            BridgeStore.addLog("BT connected to gateway: " + device.getAddress());

            DataInputStream  dis = new DataInputStream(sock.getInputStream());
            DataOutputStream dos = new DataOutputStream(sock.getOutputStream());

            sendRequest(dos, secretHex, "GET", "/api/state", "{}", UUID.randomUUID().toString());
            clientOutput = dos;

            // Read loop
            while (!Thread.currentThread().isInterrupted()) {
                byte[] raw = readFrame(dis);
                if (raw == null) break;
                try {
                    JSONObject frame = new JSONObject(new String(raw, StandardCharsets.UTF_8));
                    if (frame.has("event")) {
                        cb.onEvent(frame.getString("event"), frame.optString("data", "{}"));
                    }
                    if (frame.has("reqId")) {
                        java.util.concurrent.CompletableFuture<String> waiting = pending.get(frame.optString("reqId"));
                        if (waiting != null) waiting.complete(frame.optString("data", frame.toString()));
                    }
                } catch (Exception ignored) {}
            }
        } catch (Exception e) {
            BridgeStore.addLog("BT connect failed: " + e.getMessage());
        } finally {
            if (sock != null) try { sock.close(); } catch (IOException ignored) {}
            peer = null;
            clientOutput = null;
            pending.values().forEach(f -> f.completeExceptionally(new IOException("Bluetooth disconnected")));
            cb.onDisconnected();
        }
    }

    /** Build and send a signed RPC request frame; returns reqId for correlation. */
    private static void sendRequest(DataOutputStream dos, String secretHex,
                                     String method, String path, String bodyJson, String reqId)
            throws Exception {
        long   tsMs  = System.currentTimeMillis();
        String nonce = UUID.randomUUID().toString();
        String body  = bodyJson == null ? "{}" : bodyJson;
        String sig   = HmacAuth.sign(secretHex, method, path, tsMs, nonce,
                body.getBytes(StandardCharsets.UTF_8));

        JSONObject frame = new JSONObject();
        frame.put("reqId",  reqId);
        frame.put("method", method);
        frame.put("path",   path);
        frame.put("tsMs",   tsMs);
        frame.put("nonce",  nonce);
        frame.put("sig",    sig);
        frame.put("body",   bodyJson == null ? "{}" : bodyJson);
        writeFrame(dos, frame.toString());

    }

    // ── Utility: list paired devices ─────────────────────────────────────────

    public static List<JSONObject> listPairedDevices(BluetoothAdapter adapter) {
        List<JSONObject> result = new ArrayList<>();
        if (adapter == null) return result;
        try {
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded == null) return result;
            for (BluetoothDevice d : bonded) {
                JSONObject o = new JSONObject();
                o.put("name",    d.getName()    == null ? "" : d.getName());
                o.put("address", d.getAddress() == null ? "" : d.getAddress());
                result.add(o);
            }
        } catch (Exception ignored) {}
        return result;
    }

    // ── Frame I/O ────────────────────────────────────────────────────────────

    private static void writeFrame(DataOutputStream dos, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        dos.writeInt(bytes.length);
        dos.write(bytes);
        dos.flush();
    }

    /** Returns null on EOF. */
    private static byte[] readFrame(DataInputStream dis) throws IOException {
        int len;
        try {
            len = dis.readInt();
        } catch (IOException e) {
            return null; // EOF / disconnected
        }
        if (len <= 0 || len > 2 * 1024 * 1024) return null; // sanity
        byte[] buf = new byte[len];
        dis.readFully(buf);
        return buf;
    }
}
