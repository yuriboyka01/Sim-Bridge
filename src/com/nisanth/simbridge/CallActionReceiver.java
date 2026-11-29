package com.nisanth.simbridge;

import android.app.NotificationManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;
import com.nisanth.simbridge.core.HmacAuth;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

public class CallActionReceiver extends BroadcastReceiver {
    public static final String ACTION_ANSWER    = "com.nisanth.simbridge.ACTION_ANSWER";
    public static final String ACTION_REJECT    = "com.nisanth.simbridge.ACTION_REJECT";
    public static final String ACTION_CALL_BACK = "com.nisanth.simbridge.ACTION_CALL_BACK";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        final String action = intent.getAction();

        if (ACTION_CALL_BACK.equals(action)) {
            // Local call-back (dial from client phone)
            String number = intent.getStringExtra("number");
            if (number != null && !number.isEmpty()) {
                Intent callIntent = new Intent(Intent.ACTION_CALL,
                        android.net.Uri.parse("tel:" + android.net.Uri.encode(number)));
                callIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try { context.startActivity(callIntent); } catch (Exception ignored) {}
            }
            return;
        }

        final String path, label;
        if (ACTION_ANSWER.equals(action)) {
            path  = "/api/call/answer";
            label = "Answered on " + BridgeStore.getGatewayAlias(context);
        } else if (ACTION_REJECT.equals(action)) {
            path  = "/api/call/end";
            label = "Rejected on " + BridgeStore.getGatewayAlias(context);
        } else {
            return;
        }

        NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.cancel(201);

        final PendingResult pr = goAsync();
        new Thread(() -> {
            boolean ok = false;
            HttpURLConnection conn = null;
            try {
                String ip     = BridgeStore.getGatewayIp(context);
                String secret = BridgeStore.getPairingSecret(context);
                if (!ip.isEmpty() && !secret.isEmpty()) {
                    long     tsMs  = System.currentTimeMillis();
                    String   nonce = UUID.randomUUID().toString();
                    String   body  = "{}";
                    String   sig   = HmacAuth.sign(secret, "POST", path, tsMs, nonce,
                            body.getBytes(StandardCharsets.UTF_8));

                    URL url = new URL("http://" + ip + ":" + GatewayService.HTTP_PORT + path);
                    conn = (HttpURLConnection) url.openConnection();
                    conn.setRequestMethod("POST");
                    conn.setConnectTimeout(2500);
                    conn.setReadTimeout(2500);
                    conn.setDoOutput(true);
                    conn.setRequestProperty("Content-Type",    "application/json");
                    conn.setRequestProperty("X-Bridge-Ts",    String.valueOf(tsMs));
                    conn.setRequestProperty("X-Bridge-Nonce", nonce);
                    conn.setRequestProperty("X-Bridge-Sig",   sig);
                    try (OutputStream os = conn.getOutputStream()) {
                        os.write(body.getBytes(StandardCharsets.UTF_8));
                    }
                    ok = conn.getResponseCode() == 200;
                }
            } catch (Exception ignored) {
            } finally {
                if (conn != null) conn.disconnect();
            }
            final String msg = ok ? label : "Could not reach " + BridgeStore.getGatewayAlias(context);
            new Handler(Looper.getMainLooper()).post(() ->
                    Toast.makeText(context.getApplicationContext(), msg, Toast.LENGTH_SHORT).show());
            pr.finish();
        }).start();
    }
}
