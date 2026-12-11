package com.nisanth.simbridge;

import android.app.NotificationManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

public class CallActionReceiver extends BroadcastReceiver {
    public static final String ACTION_ANSWER    = "com.nisanth.simbridge.ACTION_ANSWER";
    public static final String ACTION_REJECT    = "com.nisanth.simbridge.ACTION_REJECT";
    public static final String ACTION_CALL_BACK = "com.nisanth.simbridge.ACTION_CALL_BACK";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        final String action = intent.getAction();

        if (ACTION_CALL_BACK.equals(action)) {
            String number = intent.getStringExtra("number");
            if (number == null || number.isEmpty()) return;
            NotificationManager nmCb = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nmCb != null) nmCb.cancel(202);
            final PendingResult prCb = goAsync();
            new Thread(() -> {
                boolean ok = false;
                try {
                    String payload = new org.json.JSONObject()
                            .put("number", number)
                            .put("simSlot", BridgeStore.getDefaultSimSlot(context))
                            .toString();
                    String response = GatewayRpc.call(context, "POST", "/api/call/dial", payload);
                    ok = new org.json.JSONObject(response).optBoolean("ok");
                } catch (Exception ignored) {}
                final String msg = ok ? ("Dialing " + number + " on " + BridgeStore.getGatewayAlias(context))
                        : ("Could not reach " + BridgeStore.getGatewayAlias(context));
                new Handler(Looper.getMainLooper()).post(() ->
                        Toast.makeText(context.getApplicationContext(), msg, Toast.LENGTH_SHORT).show());
                prCb.finish();
            }).start();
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
            try {
                String response = GatewayRpc.call(context, "POST", path, "{}");
                ok = new org.json.JSONObject(response).optBoolean("ok");
            } catch (Exception ignored) {}
            final String msg = ok ? label : "Could not reach " + BridgeStore.getGatewayAlias(context);
            new Handler(Looper.getMainLooper()).post(() ->
                    Toast.makeText(context.getApplicationContext(), msg, Toast.LENGTH_SHORT).show());
            pr.finish();
        }).start();
    }
}
