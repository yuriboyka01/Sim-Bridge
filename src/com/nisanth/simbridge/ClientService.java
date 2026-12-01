package com.nisanth.simbridge;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.RouteInfo;
import android.os.Build;
import android.os.IBinder;
import com.nisanth.simbridge.core.HmacAuth;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.DataOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

public class ClientService extends Service {
    private static final String CH_SYNC   = "simbridge_client";
    private static final String CH_ALERTS = "simbridge_alerts";
    private static final int    NOTIF_ID  = 102;

    private volatile boolean running        = false;
    private String gatewayEpoch = "";
    private volatile long    lastSeenSmsId  = -1;
    private volatile String  lastCallState  = "IDLE";
    private volatile boolean wasRinging     = false;
    private volatile boolean wasAnswered    = false;

    // Transport state
    static volatile BluetoothLink activeBluetooth;
    private final BluetoothLink bluetooth = new BluetoothLink();
    private volatile HttpURLConnection activeConnection;
    private Thread transportThread;
    private volatile String linkState = "OFFLINE"; // "WIFI_SSE" | "BT_RFCOMM" | "RECONNECTING" | "OFFLINE"

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!running) {
            running = true;
            BridgeStore.clientRunning = true;
            setupChannels();
            startForegroundNotif("Connecting...");
            startTransportLoop();
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        if (activeBluetooth == bluetooth) activeBluetooth = null;
        bluetooth.stop();
        if (transportThread != null) transportThread.interrupt();
        HttpURLConnection active = activeConnection;
        if (active != null) active.disconnect();
        BridgeStore.clientRunning  = false;
        BridgeStore.sseConnected   = false;
        setLinkState("OFFLINE");
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    // �� Notification ����������������������������������������������������������

    private void setupChannels() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        nm.createNotificationChannel(
                new NotificationChannel(CH_SYNC, "SimBridge Live Link", NotificationManager.IMPORTANCE_LOW));
        NotificationChannel alertCh = new NotificationChannel(
                CH_ALERTS, "SimBridge Calls & OTPs", NotificationManager.IMPORTANCE_HIGH);
        alertCh.enableVibration(true);
        nm.createNotificationChannel(alertCh);
    }

    private void startForegroundNotif(String sub) {
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent pi  = PendingIntent.getActivity(this, 0, openIntent, PendingIntent.FLAG_IMMUTABLE);
        Notification notif = new Notification.Builder(this, CH_SYNC)
                .setContentTitle("SimBridge Live")
                .setContentText(sub)
                .setSmallIcon(android.R.drawable.stat_sys_phone_call)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 30) {
            startForeground(NOTIF_ID, notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                    | ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        } else if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIF_ID, notif);
        }
    }

    private void updateForegroundText(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent pi  = PendingIntent.getActivity(this, 0, openIntent, PendingIntent.FLAG_IMMUTABLE);
        Notification notif = new Notification.Builder(this, CH_SYNC)
                .setContentTitle("SimBridge Live")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_phone_call)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
        nm.notify(NOTIF_ID, notif);
    }

    private void setLinkState(String state) {
        linkState = state;
        try {
            JSONObject ev = new JSONObject();
            ev.put("state", state);
            BridgeStore.emitEvent("link", ev);
        } catch (Exception ignored) {}
        updateForegroundText(stateLine(state));
    }

    private String stateLine(String state) {
        switch (state) {
            case "WIFI_SSE":    return "Real-time link active � Wi-Fi SSE";
            case "BT_RFCOMM":  return "Real-time link active � Bluetooth";
            case "RECONNECTING": return "Reconnecting...";
            default:           return "Searching for Gateway...";
        }
    }

    // �� Transport loop ��������������������������������������������������������

    private void startTransportLoop() {
        transportThread = new Thread(() -> {
            while (running) {
                String transPref = BridgeStore.getTransportPref(this);

                // Try Wi-Fi SSE unless preference is bluetooth-only
                boolean wifiOk = false;
                if (!"bluetooth".equals(transPref)) {
                    wifiOk = trySseTransport();
                }

                // Fall back / prefer BT when Wi-Fi failed or pref is bluetooth
                if (!wifiOk && running) {
                    if (!"wifi".equals(transPref)) {
                        tryBluetoothTransport();
                    }
                }

                if (!running) break;
                setLinkState("RECONNECTING");
                try { Thread.sleep(2000); } catch (InterruptedException ignored) {}
            }
        }, "client-transport");
        transportThread.start();
    }

    // �� Wi-Fi SSE �������������������������������������������������������������

    /** @return true if connected at least once */
    private boolean trySseTransport() {
        String ip     = BridgeStore.getGatewayIp(this);
        String secret = BridgeStore.getPairingSecret(this);
        if (ip.isEmpty() || secret.isEmpty()) {
            // Auto-discover
            String discovered = DiscoveryHelper.receiveBeacon(GatewayService.UDP_PORT, 2200);
            if (discovered == null) discovered = getGatewayIpFromNetwork();
            if (discovered != null && !discovered.isEmpty()) {
                BridgeStore.setGatewayIp(this, discovered);
                ip = discovered;
            }
            if (ip.isEmpty()) return false;
            if (secret.isEmpty()) return false; // Not paired yet
        }

        HttpURLConnection conn = null;
        boolean connectedOnce = false;
        try {
            // Build HMAC-signed SSE request
            long   tsMs  = System.currentTimeMillis();
            String nonce = UUID.randomUUID().toString();
            String sig   = HmacAuth.sign(secret, "GET", "/api/events", tsMs, nonce, new byte[0]);

            URL url = new URL("https://" + ip + ":" + GatewayService.HTTP_PORT + "/api/events");
            conn = (HttpURLConnection) GatewayTls.open(this, url);
            activeConnection = conn;
            if (!running) return false;
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(25000);
            conn.setRequestProperty("Accept", "text/event-stream");
            conn.setRequestProperty("X-Bridge-Ts",    String.valueOf(tsMs));
            conn.setRequestProperty("X-Bridge-Nonce", nonce);
            conn.setRequestProperty("X-Bridge-Sig",   sig);

            if (conn.getResponseCode() == 200 && running) {
                connectedOnce = true;
                BridgeStore.sseConnected = true;
                setLinkState("WIFI_SSE");
                BufferedReader br = new BufferedReader(
                        new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
                String eventType = "message";
                String line;
                while (running && (line = br.readLine()) != null) {
                    if (line.startsWith("event:")) {
                        eventType = line.substring(6).trim();
                    } else if (line.startsWith("data:")) {
                        String data = line.substring(5).trim();
                        handleSseEvent(eventType, data);
                    }
                }
            }
        } catch (Exception ignored) {
        } finally {
            BridgeStore.sseConnected = false;
            if (conn != null) conn.disconnect();
            activeConnection = null;
        }
        return connectedOnce;
    }

    // �� Bluetooth transport ���������������������������������������������������

    private void tryBluetoothTransport() {
        if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED) return;
        BluetoothManager bm = (BluetoothManager) getSystemService(BLUETOOTH_SERVICE);
        if (bm == null) return;
        BluetoothAdapter adapter = bm.getAdapter();
        if (adapter == null || !adapter.isEnabled()) return;

        String mac    = BridgeStore.getBluetoothMac(this);
        String secret = BridgeStore.getPairingSecret(this);
        if (mac.isEmpty() || secret.isEmpty()) return;

        BluetoothDevice device;
        try { device = adapter.getRemoteDevice(mac); }
        catch (Exception e) { return; }

        bluetooth.connectAndRead(device, secret, new BluetoothLink.EventCallback() {
            @Override public void onEvent(String eventType, String payloadJson) {
                if (!running) return;
                if ("state".equals(eventType)) { activeBluetooth = bluetooth; setLinkState("BT_RFCOMM"); }
                handleSseEvent(eventType, payloadJson);
            }
            @Override public void onDisconnected() {
                if (activeBluetooth == bluetooth) activeBluetooth = null;
                BridgeStore.addLog("BT transport disconnected");
            }
        });
    }

    // �� Event handler ���������������������������������������������������������

    private void handleSseEvent(String type, String data) {
        try {
            JSONObject obj = new JSONObject(data);
            switch (type) {
                case "state":
                    BridgeStore.emitEvent("state", obj);
                    // Session epoch sync: if epoch changed, reset lastSeenSmsId
                    String newEpoch = obj.optString("sessionEpoch", "");
                    if (!newEpoch.isEmpty() && !newEpoch.equals(gatewayEpoch)) {
                        gatewayEpoch = newEpoch;
                        lastSeenSmsId = -1;
                        // Seed from state SMS array
                        JSONArray smsArr = obj.optJSONArray("sms");
                        if (smsArr != null && smsArr.length() > 0) {
                            JSONObject newest = smsArr.optJSONObject(0);
                            if (newest != null) lastSeenSmsId = newest.optLong("id", -1);
                        }
                    } else if (lastSeenSmsId == -1) {
                        JSONArray smsArr = obj.optJSONArray("sms");
                        if (smsArr != null && smsArr.length() > 0) {
                            JSONObject newest = smsArr.optJSONObject(0);
                            if (newest != null) lastSeenSmsId = newest.optLong("id", -1);
                        }
                    }
                    handleCallUpdate(obj.optString("callState", "IDLE"),
                                     obj.optString("callerNumber", ""));
                    break;
                case "call":
                    BridgeStore.emitEvent("call", obj);
                    handleCallUpdate(obj.optString("callState", "IDLE"),
                                     obj.optString("callerNumber", ""));
                    break;
                case "sms":
                    BridgeStore.emitEvent("sms", obj);
                    handleNewSms(obj);
                    break;
                case "sms_status":
                    BridgeStore.emitEvent("sms_status", obj);
                    break;
                case "telemetry":
                    // Forward to any BridgeStore listeners (e.g. MainActivity)
                    BridgeStore.emitEvent("telemetry", obj);
                    break;
                default:
                    break;
            }
        } catch (Exception ignored) {}
    }

    // �� Call handling ���������������������������������������������������������

    private void handleCallUpdate(String callState, String caller) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;

        // Resolve contact name
        String resolved = ContactResolver.resolve(this, caller);
        String displayCaller = (resolved != null && !resolved.isEmpty()) ? resolved
                : (caller == null || caller.isEmpty()) ? "Unknown Number" : caller;

        if ("RINGING".equals(callState) && !"RINGING".equals(lastCallState)) {
            wasRinging  = true;
            wasAnswered = false;

            Intent openIntent = new Intent(this, MainActivity.class);
            PendingIntent pi = PendingIntent.getActivity(this, 10, openIntent, PendingIntent.FLAG_IMMUTABLE);

            Intent ansIntent = new Intent(this, CallActionReceiver.class);
            ansIntent.setAction(CallActionReceiver.ACTION_ANSWER);
            PendingIntent ansPi = PendingIntent.getBroadcast(this, 21, ansIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

            Intent rejIntent = new Intent(this, CallActionReceiver.class);
            rejIntent.setAction(CallActionReceiver.ACTION_REJECT);
            PendingIntent rejPi = PendingIntent.getBroadcast(this, 22, rejIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

            Notification n = new Notification.Builder(this, CH_ALERTS)
                    .setContentTitle("Incoming Jio Call \u2022 " + displayCaller)
                    .setContentText("Answer or reject from your " + BridgeStore.getClientAlias(this))
                    .setSmallIcon(android.R.drawable.sym_call_incoming)
                    .setContentIntent(pi)
                    .addAction(new Notification.Action.Builder(null, "Answer", ansPi).build())
                    .addAction(new Notification.Action.Builder(null, "Reject", rejPi).build())
                    .setOngoing(true)
                    .setAutoCancel(true)
                    .build();
            nm.notify(201, n);

        } else if ("OFFHOOK".equals(callState)) {
            wasAnswered = true;
            nm.cancel(201);

        } else if ("IDLE".equals(callState) && !"IDLE".equals(lastCallState)) {
            nm.cancel(201);
            // Missed call: was ringing but never answered
            if (wasRinging && !wasAnswered) {
                postMissedCallNotif(nm, displayCaller, caller);
            }
            wasRinging  = false;
            wasAnswered = false;
        }

        lastCallState = callState;
    }

    private void postMissedCallNotif(NotificationManager nm, String displayCaller, String rawNumber) {
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent pi  = PendingIntent.getActivity(this, 30, openIntent, PendingIntent.FLAG_IMMUTABLE);

        // "Call Back" action
        Intent cbIntent = new Intent(this, CallActionReceiver.class);
        cbIntent.setAction(CallActionReceiver.ACTION_CALL_BACK);
        cbIntent.putExtra("number", rawNumber == null ? "" : rawNumber);
        PendingIntent cbPi = PendingIntent.getBroadcast(this, 31, cbIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        nm.notify(202, new Notification.Builder(this, CH_ALERTS)
                .setContentTitle("Missed Jio Call \u2022 " + displayCaller)
                .setContentText("Tap to open SimBridge")
                .setSmallIcon(android.R.drawable.stat_notify_missed_call)
                .setContentIntent(pi)
                .addAction(new Notification.Action.Builder(null, "Call Back", cbPi).build())
                .setAutoCancel(true)
                .build());
    }

    // �� SMS handling ����������������������������������������������������������

    private void handleNewSms(JSONObject sms) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        long id = sms.optLong("id", -1);
        if (id <= lastSeenSmsId) return;
        lastSeenSmsId = id;

        String from  = sms.optString("from", "SMS");
        String body  = sms.optString("body", "");
        String otp   = sms.optString("otp", "");
        int notifId  = (int)(300 + (id % 50));

        // Resolve contact name
        String resolved = ContactResolver.resolve(this, from);
        String dispFrom = (resolved != null && !resolved.isEmpty()) ? resolved : from;

        String title = otp.isEmpty() ? ("SMS \u2022 " + dispFrom) : ("OTP " + otp + " \u2022 " + dispFrom);

        // Auto-copy OTP
        if (!otp.isEmpty() && BridgeStore.getAutoCopyOtp(this)) {
            if (BridgeStore.mainActivityForeground) {
                // Direct clipboard write (app is foreground)
                try {
                    android.content.ClipboardManager cm =
                            (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    if (cm != null) cm.setPrimaryClip(
                            android.content.ClipData.newPlainText("SimBridge OTP", otp));
                } catch (Exception ignored) {}
            } else {
                // Android 10+: use trampoline activity
                Intent trampoline = new Intent(this, ClipboardTrampolineActivity.class);
                trampoline.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                trampoline.putExtra(ClipboardTrampolineActivity.EXTRA_OTP, otp);
                trampoline.putExtra(ClipboardTrampolineActivity.EXTRA_NOTIF_ID, notifId);
                try { startActivity(trampoline); } catch (Exception ignored) {}
            }
        }

        // Build notification
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent pi  = PendingIntent.getActivity(this, notifId, openIntent, PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder nb = new Notification.Builder(this, CH_ALERTS)
                .setVisibility(Notification.VISIBILITY_SECRET)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(new Notification.BigTextStyle().bigText(body))
                .setSmallIcon(android.R.drawable.sym_action_chat)
                .setContentIntent(pi)
                .setAutoCancel(true);

        if (!otp.isEmpty()) {
            Intent copyIntent = new Intent(this, OtpCopyReceiver.class);
            copyIntent.putExtra(OtpCopyReceiver.EXTRA_OTP, otp);
            copyIntent.putExtra(OtpCopyReceiver.EXTRA_NOTIF_ID, notifId);
            PendingIntent copyPi = PendingIntent.getBroadcast(this, notifId + 500, copyIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            nb.addAction(new Notification.Action.Builder(null, "Copy " + otp, copyPi).build());
        }

        nm.notify(notifId, nb.build());
    }

    // �� Network helpers �������������������������������������������������������

    private String getGatewayIpFromNetwork() {
        // Try ConnectivityManager (non-deprecated)
        String ip = DiscoveryHelper.getGatewayIpFromNetwork(this);
        if (ip != null) return ip;
        return null;
    }
}
