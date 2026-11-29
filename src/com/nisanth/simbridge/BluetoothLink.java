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

    /**
     * Blocks forever accepting RFCOMM connections.
     * Call on a dedicated daemon thread. Each connection is served on its own thread.
     */
    public static void acceptLoop(BluetoothAdapter adapter, HmacAuth hmac,
                                  String secretHex, BridgeRequestRouter router) {
        if (adapter == null) return;
        while (!Thread.currentThread().isInterrupted()) {
            BluetoothServerSocket serverSock = null;
            try {
                serverSock = adapter.listenUsingRfcommWithServiceRecord(SERVICE_NAME, SPP_UUID);
                BridgeStore.addLog("BT RFCOMM: listening for client");
                BluetoothSocket sock = serverSock.accept();   // blocks
                serverSock.close();                            // only one connection at a time
                BluetoothSocket finalSock = sock;
                new Thread(() -> serveGateway(finalSock, hmac, secretHex, router),
                        "bt-gateway").start();
            } catch (IOException e) {
                BridgeStore.addLog("BT accept error: " + e.getMessage());
                try { Thread.sleep(3000); } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt(); break;
                }
                if (serverSock != null) {
                    try { serverSock.close(); } catch (IOException ignored) {}
                }
            }
        }
    }

    private static void serveGateway(BluetoothSocket sock, HmacAuth hmac,
                                     String secretHex, BridgeRequestRouter router) {
        BridgeStore.addLog("BT client connected: " + sock.getRemoteDevice().getAddress());

        // Register BridgeStore event listener so we can push events to client
        final Object writeLock = new Object();
        final boolean[] alive = {true};

        DataOutputStream dos;
        try {
            dos = new DataOutputStream(sock.getOutputStream());
        } catch (IOException e) {
            BridgeStore.addLog("BT output stream error: " + e.getMessage());
            return;
        }

        BridgeStore.EventListener evListener = (type, payloadJson) -> {
            synchronized (writeLock) {
                if (!alive[0]) return;
                try {
                    JSONObject frame = new JSONObject();
                    frame.put("event", type);
                    frame.put("data", new JSONObject(payloadJson));
                    writeFrame(dos, frame.toString());
                } catch (Exception ignored) {}
            }
        };
        BridgeStore.addListener(evListener);

        try (DataInputStream dis = new DataInputStream(sock.getInputStream())) {
            // Push initial full state
            synchronized (writeLock) {
                try {
                    JSONObject state = new JSONObject();
                    state.put("event", "state");
                    state.put("data", new JSONObject());   // gateway will fill from router
                    // ask router for /api/state
                    JSONObject stateData = router.route("GET", "/api/state", "{}");
                    state.put("data", stateData);
                    writeFrame(dos, state.toString());
                } catch (Exception ignored) {}
            }

            // Read request loop
            while (alive[0]) {
                byte[] raw = readFrame(dis);
                if (raw == null) break;
                try {
                    JSONObject req = new JSONObject(new String(raw, StandardCharsets.UTF_8));
                    String reqId  = req.optString("reqId", "");
                    String method = req.optString("method", "GET");
                    String path   = req.optString("path", "/");
                    long   tsMs   = req.optLong("tsMs", 0);
                    String nonce  = req.optString("nonce", "");
                    String sig    = req.optString("sig", "");
                    String body   = req.optString("body", "{}");

                    // Verify HMAC (skip for /api/ping and /api/pair)
                    boolean authOk = path.startsWith("/api/ping") || path.startsWith("/api/pair");
                    if (!authOk) {
                        authOk = hmac.verify(secretHex, method, path,
                                String.valueOf(tsMs), nonce, sig,
                                body.getBytes(StandardCharsets.UTF_8));
                    }

                    JSONObject resp = new JSONObject();
                    resp.put("reqId", reqId);
                    if (!authOk) {
                        resp.put("ok", false);
                        resp.put("error", "HMAC auth failed");
                    } else {
                        JSONObject routeResult = router.route(method, path, body);
                        resp.put("ok", routeResult.optBoolean("ok", true));
                        resp.put("data", routeResult);
                    }
                    synchronized (writeLock) {
                        writeFrame(dos, resp.toString());
                    }
                } catch (Exception e) {
                    BridgeStore.addLog("BT frame parse error: " + e.getMessage());
                }
            }
        } catch (IOException e) {
            BridgeStore.addLog("BT client disconnected: " + e.getMessage());
        } finally {
            alive[0] = false;
            BridgeStore.removeListener(evListener);
            try { sock.close(); } catch (IOException ignored) {}
        }
    }

    // ── Client-side: connect ─────────────────────────────────────────────────

    /**
     * Connects to Gateway, signs + sends RPC frames, streams events back.
     * Blocks until disconnected; call on a background thread.
     */
    public static void connectAndRead(BluetoothDevice device, HmacAuth hmac,
                                      String secretHex, EventCallback cb) {
        BluetoothSocket sock = null;
        try {
            sock = device.createRfcommSocketToServiceRecord(SPP_UUID);
            sock.connect();
            BridgeStore.addLog("BT connected to gateway: " + device.getAddress());

            DataInputStream  dis = new DataInputStream(sock.getInputStream());
            DataOutputStream dos = new DataOutputStream(sock.getOutputStream());

            // Read loop
            while (!Thread.currentThread().isInterrupted()) {
                byte[] raw = readFrame(dis);
                if (raw == null) break;
                try {
                    JSONObject frame = new JSONObject(new String(raw, StandardCharsets.UTF_8));
                    if (frame.has("event")) {
                        cb.onEvent(frame.getString("event"), frame.optString("data", "{}"));
                    }
                    // responses to our requests are delivered via the same cb with reqId matching
                    // (handled by callers who also look for "reqId" key)
                } catch (Exception ignored) {}
            }
        } catch (IOException e) {
            BridgeStore.addLog("BT connect failed: " + e.getMessage());
        } finally {
            if (sock != null) try { sock.close(); } catch (IOException ignored) {}
            cb.onDisconnected();
        }
    }

    /** Build and send a signed RPC request frame; returns reqId for correlation. */
    public static String sendRequest(DataOutputStream dos, String secretHex,
                                     String method, String path, String bodyJson)
            throws Exception {
        long   tsMs  = System.currentTimeMillis();
        String nonce = UUID.randomUUID().toString();
        String body  = bodyJson == null ? "{}" : bodyJson;
        String sig   = HmacAuth.sign(secretHex, method, path, tsMs, nonce,
                body.getBytes(StandardCharsets.UTF_8));
        String reqId = UUID.randomUUID().toString();

        JSONObject frame = new JSONObject();
        frame.put("reqId",  reqId);
        frame.put("method", method);
        frame.put("path",   path);
        frame.put("tsMs",   tsMs);
        frame.put("nonce",  nonce);
        frame.put("sig",    sig);
        frame.put("body",   bodyJson == null ? "{}" : bodyJson);
        writeFrame(dos, frame.toString());
        return reqId;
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
