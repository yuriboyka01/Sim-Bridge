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
import java.io.DataOutputStream;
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
    private long gatewayRevision = -1;
    private volatile long    lastSeenSmsId  = -1;
    private volatile String  lastCallState  = "IDLE";
    private String ringingNumber = "";
    private volatile boolean wasRinging     = false;
    private volatile boolean wasAnswered    = false;

    // Transport state
    static volatile BluetoothLink activeBluetooth;
    private static volatile ClientService activeService;
    private final BluetoothLink bluetooth = new BluetoothLink();
    private volatile HttpURLConnection activeConnection;
    private Thread transportThread;
    private java.util.concurrent.ScheduledExecutorService enrollmentRecovery;
    private volatile String linkState = "OFFLINE"; // "WIFI_SSE" | "BT_RFCOMM" | "RECONNECTING" | "OFFLINE"

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!running) {
            running = true;
            BridgeStore.clientRunning = true;
            setupChannels();
            startForegroundNotif("Connecting...");
            activeService = this;
            enrollmentRecovery = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
            enrollmentRecovery.scheduleWithFixedDelay(() -> GatewayRpc.recoverEnrollment(this), 0, 10,
                    java.util.concurrent.TimeUnit.SECONDS);
            startTransportLoop();
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        if (activeService == this) activeService = null;
        if (enrollmentRecovery != null) enrollmentRecovery.shutdownNow();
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
    public void onTimeout(int startId, int fgsType) {
        stopSelf();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    static void refreshTransport() {
        ClientService service = activeService;
        if (service == null) return;
        if (activeBluetooth == service.bluetooth) activeBluetooth = null;
        service.bluetooth.disconnectPeer();
        HttpURLConnection connection = service.activeConnection;
        if (connection != null) connection.disconnect();
    }

    // ── Notification ──────────────────────────────────────────────────────────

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
            int fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC;
            if (Build.VERSION.SDK_INT < 31 || checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT)
                    == PackageManager.PERMISSION_GRANTED) {
                fgsType |= ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE;
            }
            startForeground(NOTIF_ID, notif, fgsType);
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
            case "WIFI_SSE":    return "Real-time link active \u2022 Wi-Fi SSE";
            case "BT_RFCOMM":  return "Real-time link active \u2022 Bluetooth";
            case "RECONNECTING": return "Reconnecting...";
            default:           return "Searching for Gateway...";
        }
    }

    // ── Transport loop ────────────────────────────────────────────────────────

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

    // ── Wi-Fi SSE ─────────────────────────────────────────────────────────────

    /** @return true if connected at least once */
    private boolean trySseTransport() {
        BridgeStore.Peer peer = BridgeStore.getPeer(this);
        if (!peer.isPaired()) return false;

        HttpURLConnection conn = null;
        boolean connectedOnce = false;
        try {
            // Build HMAC-signed SSE request
            long   tsMs  = System.currentTimeMillis();
            String nonce = UUID.randomUUID().toString();
            if (!DiscoveryHelper.isIpv4(peer.ip)) throw new java.io.IOException("No verified gateway address");
            String sig   = HmacAuth.sign(peer.secret, "GET", "/api/events", tsMs, nonce, new byte[0]);

            URL url = new URL("https://" + peer.ip + ":" + GatewayService.HTTP_PORT + "/api/events");
            conn = com.nisanth.simbridge.core.PinnedHttps.open(url, peer.pin);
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
                try (java.io.InputStream input = new java.io.BufferedInputStream(conn.getInputStream())) {
                    String eventType = "message";
                    String line;
                    while (running && (line = readEventLine(input)) != null) {
                        if (!peer.secret.equals(BridgeStore.getPeer(this).secret)) break;
                        if (line.startsWith("event:")) {
                            eventType = line.substring(6).trim();
                        } else if (line.startsWith("data:")) {
                            handleSseEvent(eventType, line.substring(5).trim());
                        }
                    }
                }
            }
        } catch (Exception e) {
            if (running) BridgeStore.addLog("SSE err: " + e.getMessage());
        } finally {
            BridgeStore.sseConnected = false;
            if (conn != null) conn.disconnect();
            activeConnection = null;
        }
        if (!connectedOnce && running) {
            String discovered = DiscoveryHelper.verifiedAddress(this, peer);
            if (running && discovered != null && !discovered.equals(peer.ip)) {
                BridgeStore.updateVerifiedAddress(this, peer, discovered);
            }
        }
        return connectedOnce;
    }

    private static String readEventLine(java.io.InputStream input) throws java.io.IOException {
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        for (int c = input.read(); c >= 0; c = input.read()) {
            if (c == '\n') return bytes.toString("UTF-8");
            if (bytes.size() >= 2 * 1024 * 1024) throw new java.io.IOException("Gateway event exceeds limit");
            bytes.write(c);
        }
        return null;
    }

    // ── Bluetooth transport ───────────────────────────────────────────────────

    private void tryBluetoothTransport() {
        if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED) return;
        BluetoothManager bm = (BluetoothManager) getSystemService(BLUETOOTH_SERVICE);
        if (bm == null) return;
        BluetoothAdapter adapter = bm.getAdapter();
        if (adapter == null || !adapter.isEnabled()) return;

        String mac    = BridgeStore.getBluetoothMac(this);
        BridgeStore.Peer enrolled = BridgeStore.getPeer(this);
        if (mac.isEmpty() || !enrolled.isPaired()) return;

        BluetoothDevice device;
        try { device = adapter.getRemoteDevice(mac); }
        catch (Exception e) { return; }

        bluetooth.connectAndRead(device, enrolled.secret, new BluetoothLink.EventCallback() {
            @Override public void onEvent(String eventType, String payloadJson) {
                if (!running || !enrolled.secret.equals(BridgeStore.getPeer(ClientService.this).secret)) return;
                if ("state".equals(eventType)) { activeBluetooth = bluetooth; setLinkState("BT_RFCOMM"); }
                handleSseEvent(eventType, payloadJson);
            }
            @Override public void onDisconnected() {
                if (activeBluetooth == bluetooth) activeBluetooth = null;
                BridgeStore.addLog("BT transport disconnected");
            }
        });
    }

    // ── Event handler ─────────────────────────────────────────────────────────

    private void handleSseEvent(String type, String data) {
        try {
            JSONObject obj = new JSONObject(data);
            String epoch = obj.optString("sessionEpoch");
            long revision = obj.optLong("revision", -1);
            if (!"state".equals(type) && revision >= 0) {
                if (!gatewayEpoch.equals(epoch) || revision <= gatewayRevision) return;
                gatewayRevision = revision;
            }
            switch (type) {
                case "state":
                    if (gatewayEpoch.equals(epoch) && revision >= 0 && revision < gatewayRevision) return;
                    BridgeStore.emitEvent("state", obj);
                    if (!epoch.equals(gatewayEpoch)) {
                        gatewayEpoch = epoch;
                        lastSeenSmsId = -1;
                    }
                    gatewayRevision = revision;
                    JSONArray snapshot = obj.optJSONArray("sms");
                    if (snapshot != null) for (int i = 0; i < snapshot.length(); i++) {
                        JSONObject item = snapshot.optJSONObject(i);
                        if (item != null) lastSeenSmsId = Math.max(lastSeenSmsId, item.optLong("id", -1));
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
                case "speaker":
                    BridgeStore.emitEvent("speaker", obj);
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

    // ── Call handling ─────────────────────────────────────────────────────────

    private void handleCallUpdate(String callState, String caller) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;

        // Resolve contact name
        String resolved = ContactResolver.resolve(this, caller);
        String displayCaller = (resolved != null && !resolved.isEmpty()) ? resolved
                : (caller == null || caller.isEmpty()) ? "Unknown Number" : caller;

        if ("RINGING".equals(callState)) {
            if (!"RINGING".equals(lastCallState)) ringingNumber = "";
            String normalized = com.nisanth.simbridge.core.ContactNormalizer.normalize(caller);
            if (!normalized.isEmpty()) ringingNumber = normalized;
        }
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
                    .setContentTitle("Incoming call \u2022 " + displayCaller)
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
                String missedName = ContactResolver.resolve(this, ringingNumber);
                postMissedCallNotif(nm, missedName != null ? missedName
                        : ringingNumber.isEmpty() ? "Unknown number" : ringingNumber, ringingNumber);
            }
            ringingNumber = "";
            wasRinging  = false;
            wasAnswered = false;
        }

        lastCallState = callState;
    }

    private void postMissedCallNotif(NotificationManager nm, String displayCaller, String rawNumber) {
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent pi  = PendingIntent.getActivity(this, 30, openIntent, PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder notification = new Notification.Builder(this, CH_ALERTS)
                .setContentTitle("Missed call \u2022 " + displayCaller)
                .setContentText("Tap to open SimBridge")
                .setSmallIcon(android.R.drawable.stat_notify_missed_call)
                .setContentIntent(pi)
                .setAutoCancel(true);
        if (!rawNumber.isEmpty()) {
            Intent cbIntent = new Intent(this, CallActionReceiver.class)
                    .setAction(CallActionReceiver.ACTION_CALL_BACK)
                    .putExtra("number", rawNumber);
            PendingIntent cbPi = PendingIntent.getBroadcast(this, 31, cbIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            notification.addAction(new Notification.Action.Builder(null, "Call Back", cbPi).build());
        }
        nm.notify(202, notification.build());
    }

    // ── SMS handling ──────────────────────────────────────────────────────────

    private void handleNewSms(JSONObject sms) {
        if ("out".equals(sms.optString("direction"))) return;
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

        String title = otp.isEmpty() ? ("SMS \u2022 " + dispFrom) : ("OTP received \u2022 " + dispFrom);

        // Auto-copy OTP
        if (!otp.isEmpty() && BridgeStore.getAutoCopyOtp(this)) {
            if (BridgeStore.mainActivityForeground) {
                // Direct clipboard write (app is foreground)
                try {
                    SensitiveClipboard.copy(this, otp);
                } catch (Exception ignored) {}
            } else if (android.provider.Settings.canDrawOverlays(this)) {
                // Android 10+: background activity launch requires overlay permission
                Intent trampoline = new Intent(this, ClipboardTrampolineActivity.class);
                trampoline.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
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
            // Direct Activity PendingIntent avoids Android 12+ notification trampoline block
            Intent copyIntent = new Intent(this, ClipboardTrampolineActivity.class);
            copyIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
            copyIntent.putExtra(ClipboardTrampolineActivity.EXTRA_OTP, otp);
            copyIntent.putExtra(ClipboardTrampolineActivity.EXTRA_NOTIF_ID, notifId);
            PendingIntent copyPi = PendingIntent.getActivity(this, notifId + 500, copyIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            nb.addAction(new Notification.Action.Builder(null, "Copy OTP", copyPi).build());
        }

        nm.notify(notifId, nb.build());
    }

    // ── Network helpers ───────────────────────────────────────────────────────

}
