package com.nisanth.simbridge;

import android.content.Context;
import android.content.SharedPreferences;

import com.nisanth.simbridge.core.HmacAuth;
import com.nisanth.simbridge.core.PinnedHttps;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import javax.net.ssl.HttpsURLConnection;

final class GatewayRpc {
    private static final String PAIR = "/api/pair";
    private static final String ACTIVATE = "/api/pair/activate";
    private static final int RESPONSE_LIMIT = 2 * 1024 * 1024;
    private static final Object OPERATIONS = new Object();

    private GatewayRpc() {}

    static String call(Context context, String method, String path, String bodyJson) {
        return call(context, BridgeStore.getPeer(context), method, path, bodyJson);
    }

    static String call(Context context, BridgeStore.Peer peer, String method, String path, String bodyJson) {
        if (!peer.isPaired()) return error("Scan the gateway pairing QR");
        if (!sameIdentity(context, peer)) return error("Gateway pairing changed. Try again.");
        SharedPreferences prefs = BridgeStore.prefs(context);
        String retryKey = null;
        String operation = null;
        try {
            if ("POST".equals(method)) {
                JSONObject command = new JSONObject(bodyJson == null ? "{}" : bodyJson);
                if ("/api/sms/send".equals(path) || "/api/upi/pay".equals(path)) {
                    retryKey = "pending:" + HmacAuth.sha256Hex((peer.secret + "\n" + path + "\n" + command)
                            .getBytes(StandardCharsets.UTF_8));
                    operation = reserve(prefs, retryKey);
                } else {
                    operation = UUID.randomUUID().toString();
                }
                command.put("operationId", operation);
                bodyJson = command.toString();
            }

            BluetoothLink bluetooth = ClientService.activeBluetooth;
            String result = bluetooth != null && bluetooth.isClientSession(peer.secret)
                    ? bluetooth.call(peer.secret, method, path, bodyJson)
                    : request(peer, method, path, bodyJson).body.toString();
            if (retryKey != null) complete(prefs, retryKey, operation, new JSONObject(result));
            if ("GET".equals(method) && !sameIdentity(context, peer)) return error("Gateway pairing changed. Try again.");
            return result;
        } catch (Exception failure) {
            if (retryKey != null) {
                return "{\"ok\":false,\"uncertain\":true,\"error\":\"Check gateway status before retrying\"}";
            }
            return error("Gateway connection failed");
        }
    }

    private static boolean sameIdentity(Context context, BridgeStore.Peer expected) {
        BridgeStore.Peer current = BridgeStore.getPeer(context);
        return expected.secret.equals(current.secret) && expected.pin.equals(current.pin);
    }

    static synchronized String enroll(Context context, String ip, String pin, String token) {
        if (!DiscoveryHelper.isIpv4(ip) || pin == null || !pin.matches("[A-Za-z0-9_-]{43}")
                || token == null || !token.matches("[A-Za-z0-9_-]{22}")) return error("Scan a valid gateway QR");
        try {
            // Resolve an earlier activation before staging another peer. A lost reply may already have rotated its key.
            BridgeStore.Peer pending = BridgeStore.getPendingPeer(context);
            if (pending.isPaired()) {
                if (pending.pin.equals(pin) && !pending.ip.equals(ip)) {
                    pending = new BridgeStore.Peer(ip, pin, pending.secret);
                    BridgeStore.stagePeer(context, pending);
                }
                if (!recoverEnrollment(context)) return error("Previous activation is pending. Retry or discard it in Setup.");
                if (pending.pin.equals(pin) && pending.secret.equals(BridgeStore.getPeer(context).secret)) {
                    return "{\"ok\":true}";
                }
            }
            BridgeStore.Peer candidate = new BridgeStore.Peer(ip, pin, "");
            Reply response = request(candidate, "POST", PAIR, new JSONObject().put("token", token).toString());
            String secret = response.body.optString("secret");
            if (response.code != 200 || !response.body.optBoolean("prepared") || !secret.matches("[0-9a-f]{64}")) {
                return error("Could not prepare pairing. Check the link or generate a new QR.");
            }
            BridgeStore.stagePeer(context, new BridgeStore.Peer(ip, pin, secret));
            if (!recoverEnrollment(context)) return error("Pairing is pending. SimBridge will retry activation.");
            BridgeStore.Peer installed = BridgeStore.getPeer(context);
            return secret.equals(installed.secret) ? "{\"ok\":true}" : error("Enrollment expired. Scan a new QR.");
        } catch (Exception failure) {
            return error("Could not enroll. Check the gateway connection and try the QR again.");
        }
    }

    static synchronized boolean recoverEnrollment(Context context) {
        BridgeStore.Peer pending = BridgeStore.getPendingPeer(context);
        if (!pending.isPaired()) return true;
        try {
            Reply reply = request(pending, "POST", ACTIVATE, "");
            if (reply.code == 200 && reply.body.optBoolean("ok")) {
                BridgeStore.finishPairing(context, pending);
                ClientService.refreshTransport();
                BridgeStore.emitEvent("pairing_status", new JSONObject());
                return true;
            }
            if (reply.code == 401) {
                BridgeStore.discardPendingPeer(context);
                BridgeStore.emitEvent("pairing_status", new JSONObject());
                return true;
            }
        } catch (Exception disconnected) {
            // Keep the staged tuple so a retry can acknowledge an already activated key.
        }
        return false;
    }

    static synchronized void discardEnrollment(Context context) {
        BridgeStore.discardPendingPeer(context);
        BridgeStore.emitEvent("pairing_status", new JSONObject());
    }

    static boolean probe(String ip, String pin) {
        try {
            return request(new BridgeStore.Peer(ip, pin, ""), "GET", "/api/ping", null).body.optBoolean("ok");
        } catch (Exception failure) { return false; }
    }

    private static Reply request(BridgeStore.Peer peer, String method, String path, String bodyJson) throws Exception {
        if (!DiscoveryHelper.isIpv4(peer.ip)) throw new IOException("Invalid gateway address");
        URL url = new URL("https://" + peer.ip + ":" + GatewayService.HTTP_PORT + path);
        HttpsURLConnection conn = PinnedHttps.open(url, peer.pin);
        try {
            conn.setRequestMethod(method);
            conn.setConnectTimeout(2200);
            conn.setReadTimeout(3500);
            boolean post = "POST".equals(method);
            byte[] body = post ? (bodyJson == null ? "{}" : bodyJson).getBytes(StandardCharsets.UTF_8) : new byte[0];
            if (ACTIVATE.equals(path)) {
                conn.setRequestProperty("X-Bridge-Sig", GatewayTls.activationProof(peer.secret));
            } else if (!peer.secret.isEmpty()) {
                long timestamp = System.currentTimeMillis();
                String nonce = UUID.randomUUID().toString();
                conn.setRequestProperty("X-Bridge-Ts", Long.toString(timestamp));
                conn.setRequestProperty("X-Bridge-Nonce", nonce);
                conn.setRequestProperty("X-Bridge-Sig", HmacAuth.sign(peer.secret, method, path, timestamp, nonce, body));
            }
            if (post) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setFixedLengthStreamingMode(body.length);
                try (OutputStream output = conn.getOutputStream()) { output.write(body); }
            }
            int code = conn.getResponseCode();
            try (InputStream input = code >= 400 ? conn.getErrorStream() : conn.getInputStream()) {
                if (input == null) throw new IOException("Gateway response has no body");
                ByteArrayOutputStream response = new ByteArrayOutputStream();
                byte[] chunk = new byte[8192];
                int read;
                while ((read = input.read(chunk)) != -1) {
                    if (response.size() + read > RESPONSE_LIMIT) throw new IOException("Gateway response exceeds limit");
                    response.write(chunk, 0, read);
                }
                return new Reply(code, new JSONObject(response.toString("UTF-8")));
            }
        } finally { conn.disconnect(); }
    }

    private static String reserve(SharedPreferences prefs, String key) {
        synchronized (OPERATIONS) {
            String existing = prefs.getString(key, null);
            if (existing != null) return existing;
            String value = UUID.randomUUID().toString();
            if (!prefs.edit().putString(key, value).commit()) throw new IllegalStateException("Cannot save operation ID");
            return value;
        }
    }

    private static void complete(SharedPreferences prefs, String key, String id, JSONObject reply) {
        synchronized (OPERATIONS) {
            if (id.equals(reply.optString("operationId")) && id.equals(prefs.getString(key, null)) && !reply.optBoolean("uncertain")) {
                prefs.edit().remove(key).commit();
            }
        }
    }

    private static String error(String message) {
        return "{\"ok\":false,\"error\":" + JSONObject.quote(message) + "}";
    }

    private static final class Reply {
        final int code;
        final JSONObject body;
        Reply(int code, JSONObject body) { this.code = code; this.body = body; }
    }
}
