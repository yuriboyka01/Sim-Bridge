package com.nisanth.simbridge;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import com.nisanth.simbridge.core.BluetoothSession;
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
 * BluetoothSession authenticates both peers and protects ordered JSON frames.
 *
 * Request JSON (client→gateway):
 *   { "reqId":"…", "method":"POST", "path":"/api/call/dial",
 *     "body":"{…}" }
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
    private volatile BluetoothSession clientSession;
    private volatile String clientSecret = "";
    private volatile boolean stopped;

    boolean isClientSession(String secret) { return clientSession != null && clientSecret.equals(secret); }

    String call(String secret, String method, String path, String body) throws Exception {
        String id = UUID.randomUUID().toString();
        java.util.concurrent.CompletableFuture<String> reply = new java.util.concurrent.CompletableFuture<>();
        pending.put(id, reply);
        try {
            BluetoothSession session = clientSession;
            if (session == null || !clientSecret.equals(secret)) throw new IOException("Bluetooth disconnected");
            sendRequest(session, method, path, body, id);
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

    public void acceptLoop(BluetoothAdapter adapter, Supplier<String> currentSecret, BridgeRequestRouter router) {
        ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
        try {
            while (!stopped) {
                try (BluetoothServerSocket server = adapter.listenUsingRfcommWithServiceRecord(SERVICE_NAME, SPP_UUID)) {
                    listener = server;
                    if (stopped) break;
                    try (BluetoothSocket socket = server.accept()) {
                        peer = socket;
                        if (stopped) break;
                        serveGateway(socket, currentSecret, router, timer);
                    } finally { peer = null; }
                } catch (IOException e) {
                    if (stopped) break;
                    try { Thread.sleep(1000); }
                    catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); break; }
                } finally { listener = null; }
            }
        } finally { timer.shutdownNow(); }
    }

    private void serveGateway(BluetoothSocket socket, Supplier<String> currentSecret,
                              BridgeRequestRouter router, ScheduledExecutorService timer) throws IOException {
        DataInputStream in = new DataInputStream(socket.getInputStream());
        DataOutputStream out = new DataOutputStream(socket.getOutputStream());
        ArrayBlockingQueue<String> frames = new ArrayBlockingQueue<>(64);
        String secret = currentSecret.get();
        if (secret.isEmpty()) return;
        ScheduledFuture<?> deadline = timer.schedule(() -> close(socket), 5, TimeUnit.SECONDS);
        final BluetoothSession session;
        try {
            session = BluetoothSession.accept(in, out, secret);
        } catch (IOException failure) {
            deadline.cancel(false);
            throw failure;
        }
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
                    session.write(frame);
                }
            } catch (Exception ended) {
            } finally { close(socket); }
        }, "bt-events");
        boolean subscribed = false;
        try {
            while (!stopped) {
                JSONObject req = new JSONObject(session.read());
                if (!secret.equals(currentSecret.get())) return;
                String method = req.getString("method"), path = req.getString("path");
                String body = req.optString("body", "{}");
                if ((!"GET".equals(method) && !"POST".equals(method)) || body.getBytes(StandardCharsets.UTF_8).length > 65536) return;
                if (!subscribed) {
                    if (!"GET".equals(method) || !"/api/state".equals(path)) return;
                    deadline.cancel(false);
                    BridgeStore.addListener(events);
                    subscribed = true;
                    JSONObject state = router.route(method, path, body);
                    if (!secret.equals(currentSecret.get())) return;
                    session.write(new JSONObject().put("event", "state").put("data", state).toString());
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
        ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
        try {
            sock = device.createRfcommSocketToServiceRecord(SPP_UUID);
            peer = sock;
            if (stopped) return;
            BluetoothSocket connecting = sock;
            ScheduledFuture<?> deadline = timer.schedule(() -> close(connecting), 12, TimeUnit.SECONDS);
            sock.connect();
            BridgeStore.addLog("BT connected to gateway: " + device.getAddress());

            DataInputStream  dis = new DataInputStream(sock.getInputStream());
            DataOutputStream dos = new DataOutputStream(sock.getOutputStream());

            BluetoothSession session = BluetoothSession.connect(dis, dos, secretHex);
            sendRequest(session, "GET", "/api/state", "{}", UUID.randomUUID().toString());
            JSONObject initial = new JSONObject(session.read());
            if (!"state".equals(initial.optString("event")) || initial.optJSONObject("data") == null || !deadline.cancel(false)) {
                throw new IOException("Bluetooth did not provide initial gateway state");
            }
            clientSecret = secretHex;
            clientSession = session;
            cb.onEvent("state", initial.getJSONObject("data").toString());

            // Read loop
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    JSONObject frame = new JSONObject(session.read());
                    if (frame.has("event")) {
                        cb.onEvent(frame.getString("event"), frame.optString("data", "{}"));
                    }
                    if (frame.has("reqId")) {
                        java.util.concurrent.CompletableFuture<String> waiting = pending.get(frame.optString("reqId"));
                        if (waiting != null) waiting.complete(frame.optString("data", frame.toString()));
                    }
                } catch (org.json.JSONException invalid) { throw new IOException("Invalid Bluetooth message", invalid); }
            }
        } catch (Exception e) {
            BridgeStore.addLog("BT connect failed: " + e.getMessage());
        } finally {
            timer.shutdownNow();
            if (sock != null) try { sock.close(); } catch (IOException ignored) {}
            peer = null;
            clientSession = null;
            clientSecret = "";
            pending.values().forEach(f -> f.completeExceptionally(new IOException("Bluetooth disconnected")));
            cb.onDisconnected();
        }
    }

    /** Build and send a signed RPC request frame; returns reqId for correlation. */
    private static void sendRequest(BluetoothSession session, String method, String path, String bodyJson, String reqId)
            throws Exception {
        JSONObject frame = new JSONObject();
        frame.put("reqId",  reqId);
        frame.put("method", method);
        frame.put("path",   path);
        frame.put("body",   bodyJson == null ? "{}" : bodyJson);
        session.write(frame.toString());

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

}
