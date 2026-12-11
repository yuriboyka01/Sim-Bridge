package com.nisanth.simbridge;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.content.Intent;
import android.content.ComponentName;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.database.Cursor;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.provider.CallLog;
import android.telecom.PhoneAccountHandle;
import android.telecom.TelecomManager;
import android.telephony.SmsManager;
import android.telephony.SubscriptionInfo;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyManager;
import com.nisanth.simbridge.core.HmacAuth;
import com.nisanth.simbridge.core.RateLimiter;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import com.nisanth.simbridge.core.HttpFraming;

import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.*;
import java.util.Set;

public class GatewayService extends Service {
    public static final int HTTP_PORT = 8765;
    public static final int UDP_PORT  = 8766;
    private static final String CHANNEL_ID = "simbridge_gateway";
    private static final int    NOTIF_ID   = 101;

    // Auth
    private HmacAuth    hmac;
    private RateLimiter pairLimiter;

    // Server infra
    private volatile boolean running = false;
    private volatile ServerSocket serverSocket;
    private final Set<Socket> clients = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<Socket, String> eventStreams = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<InetAddress, Integer> unauthenticated = new ConcurrentHashMap<>();
    private final java.util.concurrent.ScheduledThreadPoolExecutor deadlines = new java.util.concurrent.ScheduledThreadPoolExecutor(1);
    private CommandJournal journal;
    private Thread startupThread;
    private Thread beaconThread;
    private final BluetoothLink bluetooth = new BluetoothLink();
    private ExecutorService authenticationPool;
    private ExecutorService commandPool;
    private ExecutorService streamPool;

    // Find alarm
    private Ringtone activeAlarm;
    private int      savedAlarmVolume = -1;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!running) {
            journal = CommandJournal.get(this);
            running = true;
            BridgeStore.gatewayRunning = true;
            BridgeStore.setGatewayReady(false, "");
            BridgeStore.initSmsId(this);
            String epoch = BridgeStore.refreshSessionEpoch();
            startForegroundNotification();
            startupThread = new Thread(() -> {
                try { BridgeStore.restoreOutgoing(journal); }
                catch (RuntimeException failure) { BridgeStore.addLog("Outgoing SMS history unavailable"); }
                loadRecentSms();
                synchronized (this) {
                    if (!running) return;
                    startHttpServer();
                    startUdpBeacon();
                    startBluetoothServer();
                }
                BridgeStore.addLog("Gateway initialized \u2022 epoch " + epoch.substring(0, 8));
            }, "gateway-start");
            startupThread.start();
        }
        return START_STICKY;
    }

    @Override
    public synchronized void onDestroy() {
        running = false;
        BridgeStore.gatewayRunning = false;
        BridgeStore.setGatewayReady(false, "");
        stopFindAlarm();
        if (startupThread != null) startupThread.interrupt();
        if (beaconThread != null) beaconThread.interrupt();
        bluetooth.stop();
        for (Socket client : clients) closeSocket(client);
        try { if (serverSocket != null) serverSocket.close(); } catch (Exception ignored) {}
        if (authenticationPool != null) authenticationPool.shutdownNow();
        if (commandPool != null) commandPool.shutdownNow();
        if (streamPool != null) streamPool.shutdownNow();
        deadlines.shutdownNow();
        BridgeStore.addLog("Gateway stopped");
        super.onDestroy();
    }

    @Override
    public void onTimeout(int startId, int fgsType) {
        BridgeStore.addLog("Gateway FGS timeout reached; stopping cleanly");
        stopSelf();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    // ── Foreground notification ───────────────────────────────────────────────

    private void startForegroundNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "SimBridge Gateway", NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(ch);
        }
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, openIntent, PendingIntent.FLAG_IMMUTABLE);
        Notification notif = new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("SimBridge Gateway Active")
                .setContentText("Preparing gateway")
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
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

    // ── HMAC + pairing ────────────────────────────────────────────────────────

    private synchronized HmacAuth getOrCreateHmac() {
        if (hmac == null) hmac = new HmacAuth();
        return hmac;
    }

    private synchronized RateLimiter getPairLimiter() {
        if (pairLimiter == null) pairLimiter = new RateLimiter(5, 60_000, android.os.SystemClock::elapsedRealtime);
        return pairLimiter;
    }

    // ── SMS loading ───────────────────────────────────────────────────────────

    private void loadRecentSms() {
        if (checkSelfPermission(android.Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED)
            return;
        try {
            List<String[]> rows = new ArrayList<>();
            // inbox (type=1)
            try (Cursor c = getContentResolver().query(
                    Uri.parse("content://sms"),
                    new String[]{"_id", "address", "body", "date", "type"},
                    "type=1 OR type=2", null, "date DESC LIMIT 30")) {
                if (c != null) {
                    while (c.moveToNext()) {
                        rows.add(new String[]{
                            c.getString(0),    // _id
                            c.getString(1),    // address
                            c.getString(2),    // body
                            String.valueOf(c.getLong(3)),   // date
                            String.valueOf(c.getInt(4))     // type
                        });
                    }
                }
            }
            Collections.reverse(rows);
            for (String[] r : rows) {
                if (!running) return;
                String dir    = "2".equals(r[4]) ? "out" : "in";
                String status = "2".equals(r[4]) ? "sent" : "received";
                BridgeStore.addSms(r[1], r[2], Long.parseLong(r[3]), false,
                                   this, dir, status, -1);
            }
        } catch (Exception e) {
            BridgeStore.addLog("SMS load err: " + e.getMessage());
        }
    }

    // ── Servers ───────────────────────────────────────────────────────────────

    private void startHttpServer() {
        authenticationPool = new ThreadPoolExecutor(4, 4, 0L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(8));
        commandPool = new ThreadPoolExecutor(6, 6, 0L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(16));
        streamPool = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.SECONDS, new java.util.concurrent.SynchronousQueue<>());
        deadlines.setRemoveOnCancelPolicy(true);
        new Thread(() -> {
            try (ServerSocket listener = GatewayTls.listen()) {
                serverSocket = listener;
                if (!running) return;
                listener.setReuseAddress(true);
                listener.bind(new java.net.InetSocketAddress(InetAddress.getByName("0.0.0.0"), HTTP_PORT));
                synchronized (this) {
                    if (!running) return;
                    updateGatewayStatus(true, "");
                }
                while (running) {
                    admitConnection(listener.accept());
                }
            } catch (Exception e) {
                synchronized (this) {
                    if (running) {
                        updateGatewayStatus(false, "HTTPS listener unavailable");
                        BridgeStore.addLog("HTTPS listener failed: " + e.getClass().getSimpleName());
                    }
                }
            }
        }, "gateway-http").start();
    }

    private void updateGatewayStatus(boolean ready, String error) {
        BridgeStore.setGatewayReady(ready, error);
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager == null) return;
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        Notification notification = new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("SimBridge Gateway")
                .setContentText(ready ? "HTTPS live \u2022 " + getLocalIpAddress() + ":" + HTTP_PORT : error)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentIntent(open).setOngoing(true).build();
        manager.notify(NOTIF_ID, notification);
    }

    private void admitConnection(Socket socket) {
        InetAddress address = socket.getInetAddress();
        java.util.concurrent.atomic.AtomicBoolean admitted = new java.util.concurrent.atomic.AtomicBoolean();
        unauthenticated.compute(address, (ignored, count) -> {
            if (count != null && count >= 2) return count;
            admitted.set(true);
            return count == null ? 1 : count + 1;
        });
        if (!admitted.get()) { closeSocket(socket); return; }
        clients.add(socket);
        java.util.concurrent.ScheduledFuture<?> timeout = null;
        try {
            if (!running) throw new RejectedExecutionException();
            long expires = android.os.SystemClock.elapsedRealtime() + 5000L;
            timeout = deadlines.schedule(() -> closeSocket(socket), 5, TimeUnit.SECONDS);
            java.util.concurrent.ScheduledFuture<?> deadline = timeout;
            authenticationPool.execute(() -> {
                boolean handedOff = false;
                try {
                    if (!socket.isClosed()) handedOff = authenticateConnection(socket, deadline, expires);
                } finally {
                    releaseAdmission(address);
                    if (!handedOff) {
                        deadline.cancel(false);
                        finishConnection(socket);
                    }
                }
            });
        } catch (RejectedExecutionException full) {
            if (timeout != null) timeout.cancel(false);
            releaseAdmission(address);
            finishConnection(socket);
        }
    }

    private void releaseAdmission(InetAddress address) {
        unauthenticated.computeIfPresent(address, (ignored, count) -> count == 1 ? null : count - 1);
    }

    private void finishConnection(Socket socket) {
        closeSocket(socket);
        clients.remove(socket);
    }

    private void startUdpBeacon() {
        beaconThread = new Thread(() -> DiscoveryHelper.runBeaconSender(UDP_PORT, HTTP_PORT,
                android.os.Build.MODEL, GatewayService::getLocalIpAddress), "gateway-beacon");
        beaconThread.start();
    }

    private void startBluetoothServer() {
        if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED) return;
        BluetoothManager bm = (BluetoothManager) getSystemService(BLUETOOTH_SERVICE);
        if (bm == null) return;
        BluetoothAdapter adapter = bm.getAdapter();
        if (adapter == null || !adapter.isEnabled()) return;
        new Thread(() -> {
            bluetooth.acceptLoop(adapter, () -> BridgeStore.getGatewayPairingSecret(this), this::routeRequest);
        }, "gateway-bt").start();
    }

    // ── HTTP request handling ─────────────────────────────────────────────────

    private boolean authenticateConnection(Socket s, java.util.concurrent.ScheduledFuture<?> deadline, long expires) {
        try {
            s.setSoTimeout(5000);
            DataInputStream input = new DataInputStream(new BufferedInputStream(s.getInputStream()));
            HttpFraming request;
            try {
                request = HttpFraming.read(input);
            } catch (IOException malformed) {
                sendJson(s.getOutputStream(), 400, "{\"ok\":false,\"error\":\"Invalid HTTP request\"}");
                return false;
            }
            String method = request.method;
            String path = request.path;
            String bodyStr = new String(request.body, StandardCharsets.UTF_8);
            if (android.os.SystemClock.elapsedRealtime() >= expires) return false;

            if ("OPTIONS".equalsIgnoreCase(method)) {
                sendJson(s.getOutputStream(), 200, "{\"ok\":true}");
                return false;
            }

            // /api/ping — no auth
            if (path.equals("/api/ping")) {
                JSONObject res = new JSONObject();
                res.put("ok", true);
                res.put("device", android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL);
                res.put("ip", getLocalIpAddress());
                res.put("sessionEpoch", BridgeStore.getSessionEpoch());
                sendJson(s.getOutputStream(), 200, res.toString());
                return false;
            }

            // QR enrollment prepares a candidate. A separate signed request activates it.
            if ("POST".equalsIgnoreCase(method) && path.equals("/api/pair")) {
                handlePair(s.getOutputStream(), bodyStr, s.getInetAddress().getHostAddress());
                return false;
            }
            if ("POST".equals(method) && path.equals("/api/pair/activate")) {
                int activated = GatewayTls.activateEnrollment(this, request.signature, request.body);
                if (activated > 0) {
                    bluetooth.disconnectPeer();
                    String installed = BridgeStore.getGatewayPairingSecret(this);
                    eventStreams.forEach((socket, previous) -> { if (!installed.equals(previous)) closeSocket(socket); });
                }
                if (activated == -2) sendJson(s.getOutputStream(), 503, "{\"ok\":false,\"error\":\"Cannot save pairing yet\"}");
                else if (activated == -1) sendJson(s.getOutputStream(), 401, "{\"ok\":false,\"error\":\"Enrollment expired. Scan a new QR.\"}");
                else sendJson(s.getOutputStream(), 200, "{\"ok\":true}");
                return false;
            }

            // All other /api/* — HMAC required
            String secret = BridgeStore.getGatewayPairingSecret(this);
            if (secret.isEmpty()) {
                sendJson(s.getOutputStream(), 401,
                        "{\"ok\":false,\"error\":\"Device not paired\"}");
                return false;
            }
            HmacAuth auth = getOrCreateHmac();
            if (!auth.verify(secret, method, path, request.timestamp, request.nonce, request.signature, request.body)) {
                sendJson(s.getOutputStream(), 401,
                        "{\"ok\":false,\"error\":\"HMAC verification failed\"}");
                return false;
            }

            boolean stream = "GET".equals(method) && path.equals("/api/events");
            ExecutorService worker = stream ? streamPool : commandPool;
            try {
                worker.execute(() -> {
                    if (android.os.SystemClock.elapsedRealtime() >= expires || !deadline.cancel(false) || s.isClosed()) {
                        finishConnection(s);
                        return;
                    }
                    try {
                        if (!running || !secret.equals(BridgeStore.getGatewayPairingSecret(this))) {
                            sendJson(s.getOutputStream(), 401, "{\"ok\":false,\"error\":\"Pairing changed\"}");
                        } else if (stream) {
                            eventStreams.put(s, secret);
                            handleSseStream(s, secret);
                        } else {
                            JSONObject response = routeRequest(method, path, bodyStr);
                            sendJson(s.getOutputStream(), 200, response.toString());
                        }
                    } catch (Exception e) {
                        if (running) BridgeStore.addLog("HTTPS response failed: " + e.getClass().getSimpleName());
                    } finally { eventStreams.remove(s); finishConnection(s); }
                });
                return true;
            } catch (RejectedExecutionException busy) {
                sendJson(s.getOutputStream(), 503, "{\"ok\":false,\"error\":\"Gateway is busy\"}");
            }
        } catch (Exception e) {
            // Incomplete or disconnected pre-authentication traffic needs no per-peer log entry.
        }
        return false;
    }

    private void handlePair(OutputStream os, String bodyStr, String clientKey) throws Exception {
        RateLimiter rl  = getPairLimiter();
        if (rl.isLockedOut(clientKey)) {
            sendJson(os, 429, "{\"ok\":false,\"error\":\"Too many attempts. Wait 60s.\"}");
            return;
        }
        JSONObject req = bodyStr.isEmpty() ? new JSONObject() : new JSONObject(bodyStr);
        String secret = GatewayTls.prepareEnrollment(this, req.optString("token", ""));

        if (secret.isEmpty()) {
            rl.recordFailure(clientKey);
            sendJson(os, 401, "{\"ok\":false,\"error\":\"Pairing QR expired or already used\"}");
            return;
        }
        rl.reset(clientKey);
        JSONObject resp = new JSONObject();
        resp.put("ok", true);
        resp.put("prepared", true);
        resp.put("secret", secret);
        resp.put("sessionEpoch", BridgeStore.getSessionEpoch());
        sendJson(os, 200, resp.toString());
    }

    // ── SSE stream ────────────────────────────────────────────────────────────

    private void handleSseStream(Socket s, String sessionSecret) {
        final OutputStream os;
        try {
            s.setSoTimeout(0);
            os = s.getOutputStream();
            String hdr = "HTTP/1.1 200 OK\r\n"
                    + "Content-Type: text/event-stream; charset=utf-8\r\n"
                    + "Cache-Control: no-cache\r\n"
                    + "Connection: keep-alive\r\n\r\n";
            os.write(hdr.getBytes(StandardCharsets.UTF_8));
            os.flush();
        } catch (Exception e) { return; }

        ArrayBlockingQueue<String> events = new ArrayBlockingQueue<>(64);
        BridgeStore.EventListener listener = (type, json) -> {
            if (!events.offer(sseFrame(type, json))) closeSocket(s);
        };
        BridgeStore.addListener(listener);
        try {
            String frame = sseFrame("state", buildFullState().toString());
            long telemetryAt = android.os.SystemClock.elapsedRealtime() + 12000;
            while (running && !s.isClosed() && sessionSecret.equals(BridgeStore.getGatewayPairingSecret(this))) {
                if (frame != null) {
                    os.write(frame.getBytes(StandardCharsets.UTF_8));
                    os.flush();
                }
                long remaining = telemetryAt - android.os.SystemClock.elapsedRealtime();
                if (remaining <= 0) {
                    frame = sseFrame("telemetry", readTelemetry().toString());
                    telemetryAt = android.os.SystemClock.elapsedRealtime() + 12000;
                } else {
                    frame = events.poll(remaining, TimeUnit.MILLISECONDS);
                }
            }
        } catch (Exception ignored) {
        } finally {
            BridgeStore.removeListener(listener);
            BridgeStore.addLog("SSE client disconnected");
        }
    }

    // ── Route ─────────────────────────────────────────────────────────────────

    private JSONObject routeRequest(String method, String path, String bodyStr) {
        if (!"POST".equals(method)) return executeRoute(method, path, bodyStr);
        try {
            return journal.dispatch(path, bodyStr, () -> executeRoute(method, path, bodyStr));
        } catch (Exception failure) {
            JSONObject error = new JSONObject();
            try { error.put("ok", false).put("error", "Command journal: " + failure.getMessage()); }
            catch (Exception ignored) {}
            return error;
        }
    }

    private JSONObject executeRoute(String method, String path, String bodyStr) {
        JSONObject out = new JSONObject();
        try {
            if ("GET".equals(method) && path.equals("/api/state")) {
                return buildFullState();
            }

            JSONObject req = (bodyStr == null || bodyStr.isEmpty())
                    ? new JSONObject() : new JSONObject(bodyStr);

            // ── Call dial ──────────────────────────────────────────────────
            if ("POST".equals(method) && path.equals("/api/call/dial")) {
                String num     = req.optString("number", "").trim();
                int    simSlot = requestedSimSlot(req);
                if (num.isEmpty()) { out.put("ok", false); out.put("error", "Empty number"); return out; }
                TelecomManager telecom = getSystemService(TelecomManager.class);
                if (telecom == null) throw new IllegalStateException("Calling is unavailable");
                android.os.Bundle extras = new android.os.Bundle();
                if (simSlot != -1) {
                    PhoneAccountHandle account = getPhoneAccountHandle(telecom, requireSubscription(simSlot));
                    extras.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, account);
                }
                wakeScreenBriefly();
                telecom.placeCall(Uri.fromParts("tel", num, null), extras);
                BridgeStore.addLog("Dialing" + (simSlot >= 0 ? " [SIM" + (simSlot+1) + "]" : ""));
                out.put("ok", true); return out;
            }

            // ── Call answer ────────────────────────────────────────────────
            if ("POST".equals(method) && path.equals("/api/call/answer")) {
                TelecomManager tm = (TelecomManager) getSystemService(TELECOM_SERVICE);
                if (tm != null && checkSelfPermission(android.Manifest.permission.ANSWER_PHONE_CALLS)
                        == PackageManager.PERMISSION_GRANTED) {
                    tm.acceptRingingCall();
                    BridgeStore.addLog("Call answered remotely");
                    out.put("ok", true);
                } else { out.put("ok", false); out.put("error", "ANSWER_PHONE_CALLS permission missing"); }
                return out;
            }

            // ── Call end ───────────────────────────────────────────────────
            if ("POST".equals(method) && path.equals("/api/call/end")) {
                TelecomManager tm = (TelecomManager) getSystemService(TELECOM_SERVICE);
                if (tm != null && Build.VERSION.SDK_INT >= 28
                        && checkSelfPermission(android.Manifest.permission.ANSWER_PHONE_CALLS)
                        == PackageManager.PERMISSION_GRANTED) {
                    boolean ended = tm.endCall();
                    BridgeStore.addLog("Call ended remotely (" + ended + ")");
                    out.put("ok", ended);
                } else { out.put("ok", false); out.put("error", "Cannot end call"); }
                return out;
            }

            // ── Reject with SMS ────────────────────────────────────────────
            if ("POST".equals(method) && path.equals("/api/call/reject_sms")) {
                String smsBody = req.optString("body", "Can't talk right now, will call back.");
                String caller  = BridgeStore.getCallerNumber();
                // end call
                TelecomManager tm = (TelecomManager) getSystemService(TELECOM_SERVICE);
                if (tm != null && Build.VERSION.SDK_INT >= 28
                        && checkSelfPermission(android.Manifest.permission.ANSWER_PHONE_CALLS)
                        == PackageManager.PERMISSION_GRANTED) {
                    tm.endCall();
                }
                // send SMS
                if (!caller.isEmpty()) {
                    SmsManager sm = SmsManager.getDefault();
                    sm.sendTextMessage(caller, null, smsBody, null, null);
                    BridgeStore.addLog("Call rejected, reply submitted");
                }
                out.put("ok", true); return out;
            }

            // ── Call forward ───────────────────────────────────────────────
            if ("POST".equals(method) && path.equals("/api/call/forward")) {
                Object operation = req.opt("enable");
                if (!(operation instanceof Boolean)) throw new IllegalArgumentException("Choose enable or disable");
                boolean enable = (Boolean) operation;
                String ussd = com.nisanth.simbridge.core.TelephonyCommands.forwardingCode(enable, req.optString("number", ""));
                wakeScreenBriefly();
                Intent fwd = new Intent(Intent.ACTION_CALL, Uri.parse("tel:" + Uri.encode(ussd)));
                fwd.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(fwd);
                BridgeStore.addLog("Call forwarding requested");
                out.put("ok", true); out.put("status", "submitted"); return out;
            }

            // ── Speaker ────────────────────────────────────────────────────
            if ("POST".equals(method) && path.equals("/api/call/speaker")) {
                boolean on = req.optBoolean("on", false);
                AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
                if (am != null) {
                    if (Build.VERSION.SDK_INT >= 31) {
                        // setCommunicationDevice preferred on API 31+
                        // setSpeakerphoneOn still works as fallback
                        am.setSpeakerphoneOn(on);
                    } else {
                        am.setMode(AudioManager.MODE_IN_CALL);
                        am.setSpeakerphoneOn(on);
                    }
                    BridgeStore.setSpeakerOn(this, on);
                    out.put("ok", true);
                    out.put("speakerOn", on);
                }
                return out;
            }

            // ── SMS send ───────────────────────────────────────────────────
            if ("POST".equals(method) && path.equals("/api/sms/send")) {
                String to      = com.nisanth.simbridge.core.ContactNormalizer.normalize(req.optString("to", ""));
                String text    = req.optString("body", "").trim();
                int    simSlot = requestedSimSlot(req);
                if (to.isEmpty() || text.isEmpty()) {
                    out.put("ok", false); out.put("error", "Recipient and message required"); return out;
                }
                SubscriptionInfo subscription = simSlot == -1 ? requireDefaultSmsSubscription() : requireSubscription(simSlot);
                SmsManager sm = smsManagerFor(subscription.getSubscriptionId());
                ArrayList<String> parts = sm.divideMessage(text);
                if (parts.isEmpty() || parts.size() > com.nisanth.simbridge.core.SmsSendResult.MAX_PARTS) {
                    throw new IllegalArgumentException("Message exceeds 20 SMS parts");
                }
                long smsId = BridgeStore.addOutgoingSms(this, journal, req.getString("operationId"),
                        to, text, subscription.getSimSlotIndex(), parts.size());
                try {
                    ArrayList<PendingIntent> sent = new ArrayList<>(parts.size());
                    for (int part = 0; part < parts.size(); part++) {
                        Intent callback = new Intent(this, SmsSentReceiver.class)
                                .setData(Uri.parse("simbridge-sent://sms/" + smsId + "/" + part))
                                .putExtra("smsId", smsId).putExtra("part", part);
                        sent.add(PendingIntent.getBroadcast(this, 0, callback,
                                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_ONE_SHOT));
                    }
                    if (parts.size() > 1) sm.sendMultipartTextMessage(to, null, parts, sent, null);
                    else sm.sendTextMessage(to, null, text, sent.get(0), null);
                    BridgeStore.addLog("SMS submitted");
                    out.put("ok", true); out.put("smsId", smsId);
                } catch (Exception e) {
                    boolean rejected = e instanceof IllegalArgumentException || e instanceof SecurityException;
                    BridgeStore.recordSmsResult(journal, smsId, -1, false, rejected ? "failed" : "unknown");
                    out.put("ok", false).put("uncertain", !rejected).put("smsId", smsId)
                            .put("error", rejected ? "Android rejected the SMS" : "Check gateway SMS status before retrying");
                }
                return out;
            }

            // ── UPI pay ────────────────────────────────────────────────────
            if ("POST".equals(method) && path.equals("/api/upi/pay")) {
                String uriStr = com.nisanth.simbridge.core.UpiUriHelper.validatePayment(req.optString("uri", ""));
                String app    = req.optString("app", "any").trim().toLowerCase(Locale.ROOT);
                Intent upiIntent = new Intent(Intent.ACTION_VIEW, Uri.parse(uriStr));
                String pkg = resolveUpiPackage(app);
                if (pkg != null) {
                    upiIntent.setPackage(pkg);
                    if (upiIntent.resolveActivity(getPackageManager()) == null) {
                        throw new IllegalStateException("The selected payment app is unavailable on the gateway");
                    }
                } else if ("any".equals(app)) {
                    boolean handlerAvailable = getPackageManager().queryIntentActivities(upiIntent, PackageManager.MATCH_DEFAULT_ONLY)
                            .stream().anyMatch(handler -> !getPackageName().equals(handler.activityInfo.packageName));
                    if (!handlerAvailable) throw new IllegalStateException("No payment app is available on the gateway");
                    upiIntent = Intent.createChooser(upiIntent, "Choose a payment app")
                            .putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, new ComponentName[]{new ComponentName(this, MainActivity.class)});
                } else {
                    throw new IllegalArgumentException("Unknown payment app");
                }
                wakeScreenBriefly();
                upiIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(upiIntent);
                BridgeStore.addLog("UPI relay (" + app + ")");
                out.put("ok", true); return out;
            }

            // ── Find alarm ─────────────────────────────────────────────────
            if ("POST".equals(method) && path.equals("/api/device/find")) {
                boolean stop = req.optBoolean("stop", false);
                if (stop) { stopFindAlarm(); BridgeStore.addLog("Find alarm stopped"); }
                else      { triggerFindAlarm(); BridgeStore.addLog("Find alarm triggered"); }
                out.put("ok", true); return out;
            }

            // ── Telemetry ──────────────────────────────────────────────────
            if ("GET".equals(method) && path.equals("/api/telemetry")) {
                return readTelemetry();
            }

            out.put("ok", false); out.put("error", "Unknown endpoint: " + path);
        } catch (Exception e) {
            try { out.put("ok", false); out.put("error", e.getMessage()); } catch (Exception ignored) {}
            BridgeStore.addLog("Route failed: " + e.getClass().getSimpleName());
        }
        return out;
    }

    // ── State builders ────────────────────────────────────────────────────────

    private JSONObject buildFullState() {
        try {
            JSONObject out = BridgeStore.snapshot(this);
            out.put("device",       android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL);
            out.put("callLogs",     readCallLogs());
            out.put("telemetry",    readTelemetry());
            out.put("sims",         getSimsJson());
            return out;
        } catch (org.json.JSONException failure) { throw new IllegalStateException("Could not serialize gateway state", failure); }
    }

    private JSONObject readTelemetry() {
        JSONObject t = new JSONObject();
        try {
            BatteryManager bm = (BatteryManager) getSystemService(BATTERY_SERVICE);
            int  batt     = bm != null ? bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) : -1;
            boolean charging = bm != null && bm.isCharging();
            t.put("battery",  batt);
            t.put("charging", charging);
            TelephonyManager tm = (TelephonyManager) getSystemService(TELEPHONY_SERVICE);
            String op = "";
            int    level = -1;
            if (tm != null) {
                op = tm.getNetworkOperatorName();
                if (Build.VERSION.SDK_INT >= 28) {
                    android.telephony.SignalStrength ss = tm.getSignalStrength();
                    if (ss != null) level = ss.getLevel();
                }
            }
            t.put("ok",          true);
            t.put("operator",    op == null ? "" : op);
            t.put("signalLevel", level);
        } catch (Exception ignored) {}
        return t;
    }

    private JSONArray readCallLogs() {
        JSONArray arr = new JSONArray();
        if (checkSelfPermission(android.Manifest.permission.READ_CALL_LOG)
                != PackageManager.PERMISSION_GRANTED) return arr;
        try (Cursor c = getContentResolver().query(
                CallLog.Calls.CONTENT_URI.buildUpon().appendQueryParameter("limit", "50").build(),
                new String[]{CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME,
                             CallLog.Calls.TYPE, CallLog.Calls.DATE, CallLog.Calls.DURATION},
                null, null, CallLog.Calls.DATE + " DESC")) {
            if (c != null) {
                int count = 0;
                while (c.moveToNext() && count < 50) {
                    JSONObject o = new JSONObject();
                    int typeInt = c.getInt(2);
                    String typeStr = "IN";
                    if (typeInt == CallLog.Calls.OUTGOING_TYPE) typeStr = "OUT";
                    else if (typeInt == CallLog.Calls.MISSED_TYPE)   typeStr = "MISSED";
                    else if (typeInt == CallLog.Calls.REJECTED_TYPE) typeStr = "REJECTED";
                    o.put("number",   c.getString(0) == null ? "" : c.getString(0));
                    o.put("name",     c.getString(1) == null ? "" : c.getString(1));
                    o.put("type",     typeStr);
                    o.put("date",     c.getLong(3));
                    o.put("duration", c.getLong(4));
                    arr.put(o);
                    count++;
                }
            }
        } catch (Exception ignored) {}
        return arr;
    }

    private JSONArray getSimsJson() {
        JSONArray arr = new JSONArray();
        try {
            if (checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE)
                    != PackageManager.PERMISSION_GRANTED) return arr;
            SubscriptionManager sm = (SubscriptionManager) getSystemService(TELEPHONY_SUBSCRIPTION_SERVICE);
            if (sm == null) return arr;
            List<SubscriptionInfo> subs = sm.getActiveSubscriptionInfoList();
            if (subs == null) return arr;
            for (SubscriptionInfo sub : subs) {
                JSONObject o = new JSONObject();
                o.put("slotIndex",    sub.getSimSlotIndex());
                o.put("displayName",  sub.getDisplayName() == null ? "" : sub.getDisplayName().toString());
                o.put("carrierName",  sub.getCarrierName()  == null ? "" : sub.getCarrierName().toString());
                o.put("number",       sub.getNumber()       == null ? "" : sub.getNumber());
                o.put("subscriptionId", sub.getSubscriptionId());
                arr.put(o);
            }
        } catch (Exception ignored) {}
        return arr;
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private PhoneAccountHandle getPhoneAccountHandle(TelecomManager telecom, SubscriptionInfo selected) {
        TelephonyManager phone = getSystemService(TelephonyManager.class);
        if (Build.VERSION.SDK_INT < 30 || phone == null) {
            throw new IllegalStateException("Android cannot verify the selected calling SIM. Choose Default.");
        }
        PhoneAccountHandle match = null;
        for (PhoneAccountHandle account : telecom.getCallCapablePhoneAccounts()) {
            if (phone.getSubscriptionId(account) != selected.getSubscriptionId()) continue;
            if (match != null) throw new IllegalStateException("More than one calling account matches the selected SIM");
            match = account;
        }
        if (match == null) throw new IllegalStateException("The selected SIM cannot place calls");
        return match;
    }

    private static int requestedSimSlot(JSONObject request) {
        if (!request.has("simSlot")) return -1;
        Object slot = request.opt("simSlot");
        if (!(slot instanceof Integer) || (Integer) slot < -1) {
            throw new IllegalArgumentException("Invalid SIM selection");
        }
        return (Integer) slot;
    }

    private SubscriptionInfo requireSubscription(int slot) {
        SubscriptionManager manager = getSystemService(SubscriptionManager.class);
        SubscriptionInfo subscription = manager == null ? null : manager.getActiveSubscriptionInfoForSimSlotIndex(slot);
        if (subscription == null) throw new IllegalStateException("The selected SIM is no longer active");
        return subscription;
    }

    private SubscriptionInfo requireDefaultSmsSubscription() {
        SubscriptionManager manager = getSystemService(SubscriptionManager.class);
        int id = SmsManager.getDefaultSmsSubscriptionId();
        if (manager == null) throw new IllegalStateException("SMS is unavailable");
        SubscriptionInfo subscription = id < 0 ? null : manager.getActiveSubscriptionInfo(id);
        if (subscription == null) {
            List<SubscriptionInfo> active = manager.getActiveSubscriptionInfoList();
            if (active != null && active.size() == 1) subscription = active.get(0);
        }
        if (subscription == null) throw new IllegalStateException("Choose an active SMS SIM");
        return subscription;
    }

    @SuppressWarnings("deprecation")
    private SmsManager smsManagerFor(int subscriptionId) {
        if (Build.VERSION.SDK_INT >= 31) {
            SmsManager manager = getSystemService(SmsManager.class);
            if (manager == null) throw new IllegalStateException("SMS is unavailable");
            return manager.createForSubscriptionId(subscriptionId);
        }
        return SmsManager.getSmsManagerForSubscriptionId(subscriptionId);
    }

    private synchronized void triggerFindAlarm() {
        stopFindAlarm();
        wakeScreenBriefly();
        try {
            AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
            if (am != null) {
                savedAlarmVolume = am.getStreamVolume(AudioManager.STREAM_ALARM);
                am.setStreamVolume(AudioManager.STREAM_ALARM,
                        am.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0);
            }
            Uri uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM);
            if (uri == null) uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE);
            activeAlarm = RingtoneManager.getRingtone(getApplicationContext(), uri);
            if (activeAlarm != null) {
                activeAlarm.setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build());
                activeAlarm.play();
                // Auto-stop after 10s
                new Thread(() -> {
                    try { Thread.sleep(10_000); } catch (InterruptedException ignored) {}
                    stopFindAlarm();
                }).start();
            }
        } catch (Exception ignored) {}
    }

    private synchronized void stopFindAlarm() {
        try {
            if (activeAlarm != null && activeAlarm.isPlaying()) activeAlarm.stop();
        } catch (Exception ignored) {}
        activeAlarm = null;
        // Restore volume
        if (savedAlarmVolume >= 0) {
            try {
                AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
                if (am != null) am.setStreamVolume(AudioManager.STREAM_ALARM, savedAlarmVolume, 0);
            } catch (Exception ignored) {}
            savedAlarmVolume = -1;
        }
    }

    private String resolveUpiPackage(String app) {
        switch (app) {
            case "gpay":    return "com.google.android.apps.nbu.paisa.user";
            case "phonepe": return "com.phonepe.app";
            case "paytm":   return "net.one97.paytm";
            case "bhim":    return "in.org.npci.upiapp";
            case "cred":    return "com.dreamplug.androidapp";
            case "amazon":  return "com.amazon.mShop.android.shopping";
            case "whatsapp": return "com.whatsapp";
            default:        return null;
        }
    }

    private void wakeScreenBriefly() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null && !pm.isInteractive()) {
                @SuppressWarnings("deprecation")
                PowerManager.WakeLock wl = pm.newWakeLock(
                        PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP,
                        "SimBridge:Wake");
                wl.acquire(5000);
            }
        } catch (Exception ignored) {}
    }

    private static String sseFrame(String type, String json) {
        return "event: " + type + "\ndata: " + json.replace("\n", " ") + "\n\n";
    }

    private static void closeSocket(Socket socket) {
        try { socket.close(); } catch (IOException ignored) {}
    }

    private static void sendJson(OutputStream os, int status, String json) throws Exception {
        String reason = status == 200 ? "OK"
                      : status == 401 ? "Unauthorized"
                      : status == 429 ? "Too Many Requests"
                      : status == 400 ? "Bad Request" : "Error";
        byte[] bytes  = json.getBytes(StandardCharsets.UTF_8);
        String header = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Connection: close\r\n\r\n";
        os.write(header.getBytes(StandardCharsets.UTF_8));
        os.write(bytes);
        os.flush();
    }

    public static String getLocalIpAddress() {
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            String hotspotOrWifi = "";
            String private192 = "";
            String fallback = "";
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface ni = ifaces.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                String name = ni.getName() == null ? "" : ni.getName().toLowerCase(Locale.ROOT);
                if (name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("pdp")
                        || name.startsWith("tun") || name.startsWith("dummy")) {
                    continue;
                }
                boolean isLocalWifi = name.contains("swlan") || name.contains("ap")
                        || name.contains("wlan") || name.contains("tether") || name.contains("rndis");
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        String ip = addr.getHostAddress();
                        if (ip == null) continue;
                        if (isLocalWifi && ip.startsWith("192.168.")) return ip;
                        if (isLocalWifi && hotspotOrWifi.isEmpty()) hotspotOrWifi = ip;
                        if (ip.startsWith("192.168.") && private192.isEmpty()) private192 = ip;
                        if ((ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172."))
                                && fallback.isEmpty()) {
                            fallback = ip;
                        }
                    }
                }
            }
            if (!hotspotOrWifi.isEmpty()) return hotspotOrWifi;
            if (!private192.isEmpty()) return private192;
            return fallback;
        } catch (Exception e) { return ""; }
    }
}
