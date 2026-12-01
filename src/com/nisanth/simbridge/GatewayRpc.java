package com.nisanth.simbridge;

import org.json.JSONObject;
import java.io.*;
import java.util.UUID;
import com.nisanth.simbridge.core.HmacAuth;

final class GatewayRpc {
    private static synchronized String reserve(android.content.SharedPreferences prefs, String key) {
        String existing = prefs.getString(key, null);
        if (existing != null) return existing;
        String id = UUID.randomUUID().toString();
        if (!prefs.edit().putString(key, id).commit()) throw new IllegalStateException("Cannot save operation ID");
        return id;
    }

    private static synchronized String complete(android.content.SharedPreferences prefs, String key,
                                              String id, String reply) throws Exception {
        if (key != null && id.equals(new JSONObject(reply).optString("operationId"))
                && id.equals(prefs.getString(key, null)) && !new JSONObject(reply).optBoolean("uncertain"))
            prefs.edit().remove(key).commit();
        return reply;
    }

        static String call(android.content.Context ctx, String method, String path, String bodyJson,
                                       String ip, String secret) {
            java.net.HttpURLConnection conn = null;
            String key = null, id = null;
            android.content.SharedPreferences prefs = BridgeStore.prefs(ctx);
            try {
                if ("POST".equals(method) && !"/api/pair".equals(path)) {
                    JSONObject command = new JSONObject(bodyJson == null ? "{}" : bodyJson);
                    key = "pending:" + HmacAuth.sha256Hex((secret + "\n" + path + "\n" + command)
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    id = reserve(prefs, key);
                    command.put("operationId", id);
                    bodyJson = command.toString();
                }
                BluetoothLink active = ClientService.activeBluetooth;
                if (active != null && !"/api/pair".equals(path))
                    return complete(prefs, key, id, active.call(secret, method, path, bodyJson));
                boolean needsAuth = !path.startsWith("/api/ping") && !path.startsWith("/api/pair");
                long   tsMs  = System.currentTimeMillis();
                String nonce = UUID.randomUUID().toString();
                String body  = "POST".equalsIgnoreCase(method) ? (bodyJson == null ? "{}" : bodyJson) : "";
                String sig   = "";
                if (needsAuth && !secret.isEmpty()) {
                    sig = HmacAuth.sign(secret, method, path, tsMs, nonce,
                            body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }
                java.net.URL url = new java.net.URL("https://" + ip + ":" + GatewayService.HTTP_PORT + path);
                conn = (java.net.HttpURLConnection) GatewayTls.open(ctx, url);
                conn.setInstanceFollowRedirects(false);
                conn.setRequestMethod(method);
                conn.setConnectTimeout(2500);
                conn.setReadTimeout(4000);
                conn.setRequestProperty("X-Bridge-Ts",    String.valueOf(tsMs));
                conn.setRequestProperty("X-Bridge-Nonce", nonce);
                if (!sig.isEmpty()) conn.setRequestProperty("X-Bridge-Sig", sig);
                if ("POST".equalsIgnoreCase(method)) {
                    conn.setDoOutput(true);
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                    byte[] out = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    try (java.io.OutputStream os = conn.getOutputStream()) { os.write(out); }
                }
                int code = conn.getResponseCode();
                InputStream error = code >= 400 ? conn.getErrorStream() : null;
                try (InputStream input = error != null ? error : conn.getInputStream()) {
                    ByteArrayOutputStream response = new ByteArrayOutputStream();
                    byte[] chunk = new byte[8192];
                    int read;
                    while ((read = input.read(chunk)) != -1) {
                        if (response.size() + read > 2 * 1024 * 1024)
                            throw new java.io.IOException("Gateway response exceeds 2 MiB");
                        response.write(chunk, 0, read);
                    }
                    return complete(prefs, key, id, response.toString("UTF-8"));
                }
            } catch (Exception e) {
                return "{\"ok\":false,\"error\":"
                        + JSONObject.quote(e.getMessage() == null ? "Connection failed" : e.getMessage()) + "}";
            } finally {
                if (conn != null) conn.disconnect();
            }
        }

}
