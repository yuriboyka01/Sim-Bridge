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
    private final Semaphore streams = new Semaphore(2);
    private CommandJournal journal;
    private Thread startupThread;
    private Thread beaconThread;
    private final BluetoothLink bluetooth = new BluetoothLink();
    private ExecutorService threadPool;

    // Find alarm
    private Ringtone activeAlarm;
    private int      savedAlarmVolume = -1;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!running) {
            journal = new CommandJournal(getApplicationContext());
            running = true;
            BridgeStore.gatewayRunning = true;
            BridgeStore.initSmsId(this);
            String epoch = BridgeStore.refreshSessionEpoch();
            startForegroundNotification();
            startupThread = new Thread(() -> {
                loadRecentSms();
                synchronized (this) {
                    if (!running) return;
                    startHttpServer();
                    startUdpBeacon();
                    startBluetoothServer();
                }
                BridgeStore.addLog("Gateway ready � epoch " + epoch.substring(0, 8));
            }, "gateway-start");
            startupThread.start();
        }
        return START_STICKY;
    }

    @Override
    public synchronized void onDestroy() {
        running = false;
        BridgeStore.gatewayRunning = false;
        stopFindAlarm();
        if (startupThread != null) startupThread.interrupt();
        if (beaconThread != null) beaconThread.interrupt();
        bluetooth.stop();
        if (threadPool != null) threadPool.shutdownNow();
        for (Socket client : clients) closeSocket(client);
        try { if (serverSocket != null) serverSocket.close(); } catch (Exception ignored) {}
        BridgeStore.addLog("Gateway stopped");
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    // �� Foreground notification �����������������������������������������������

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
                .setContentText("HTTP+SSE live � " + getLocalIpAddress() + ":" + HTTP_PORT)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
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

    // �� HMAC + pairing ��������������������������������������������������������

    private synchronized HmacAuth getOrCreateHmac() {
        if (hmac == null) hmac = new HmacAuth();
        return hmac;
    }

    private synchronized RateLimiter getPairLimiter() {
        if (pairLimiter == null) pairLimiter = new RateLimiter(5, 60_000);
        return pairLimiter;
    }

    // �� SMS loading �����������������������������������������������������������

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

    // �� Servers ���������������������������������������������������������������

    private void startHttpServer() {
        threadPool = new ThreadPoolExecutor(8, 8, 0L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(16));
        new Thread(() -> {
            try (ServerSocket listener = GatewayTls.listen()) {
                serverSocket = listener;
                if (!running) return;
                serverSocket.setReuseAddress(true);
                serverSocket.bind(new java.net.InetSocketAddress(HTTP_PORT));
                while (running) {
                    try {
                        Socket client = serverSocket.accept();
                        clients.add(client);
                        try {
                            if (!running) throw new RejectedExecutionException();
                            threadPool.execute(() -> {
                                try { handleClient(client); }
                                finally { clients.remove(client); }
                            });
                        } catch (RejectedExecutionException full) {
                            clients.remove(client);
                            closeSocket(client);
                        }
                    } catch (Exception e) {
                        if (running) BridgeStore.addLog("HTTP accept err: " + e.getMessage());
                    }
                }
            } catch (Exception e) {
                if (running) BridgeStore.addLog("HTTP bind err: " + e.getMessage());
            }
        }, "gateway-http").start();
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
            HmacAuth localHmac = getOrCreateHmac();
            if (localHmac == null) return;
            bluetooth.acceptLoop(adapter, localHmac, () -> BridgeStore.getPairingSecret(this), this::routeRequest);
        }, "gateway-bt").start();
    }

    // �� HTTP request handling �������������������������������������������������

    private void handleClient(Socket sock) {
        try (Socket s = sock) {
            s.setSoTimeout(5000);
            DataInputStream input = new DataInputStream(new BufferedInputStream(s.getInputStream()));
            HttpFraming request;
            try {
                request = HttpFraming.read(input);
            } catch (IOException malformed) {
                sendJson(s.getOutputStream(), 400, "{\"ok\":false,\"error\":\"Invalid HTTP request\"}");
                return;
            }
            String method = request.method;
            String path = request.path;
            String bodyStr = new String(request.body, StandardCharsets.UTF_8);

            if ("OPTIONS".equalsIgnoreCase(method)) {
                sendJson(s.getOutputStream(), 200, "{\"ok\":true}");
                return;
            }

            // /api/ping - no auth
            if (path.equals("/api/ping")) {
                JSONObject res = new JSONObject();
                res.put("ok", true);
                res.put("device", android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL);
                res.put("ip", getLocalIpAddress());
                res.put("sessionEpoch", BridgeStore.getSessionEpoch());
                sendJson(s.getOutputStream(), 200, res.toString());
                return;
            }

            // /api/pair - PIN + RateLimiter only (no HMAC yet)
            if ("POST".equalsIgnoreCase(method) && path.equals("/api/pair")) {
                handlePair(s.getOutputStream(), bodyStr);
                return;
            }

            // All other /api/* - HMAC required
            String secret = BridgeStore.getPairingSecret(this);
            if (secret.isEmpty()) {
                sendJson(s.getOutputStream(), 401,
                        "{\"ok\":false,\"error\":\"Device not paired\"}");
                return;
            }
            HmacAuth auth = getOrCreateHmac();
            if (!auth.verify(secret, method, path, request.timestamp, request.nonce, request.signature, request.body)) {
                sendJson(s.getOutputStream(), 401,
                        "{\"ok\":false,\"error\":\"HMAC verification failed\"}");
                return;
            }

            if ("GET".equalsIgnoreCase(method) && path.equals("/api/events")) {
                if (!streams.tryAcquire()) {
                    sendJson(s.getOutputStream(), 503, "{\"ok\":false,\"error\":\"Stream limit reached\"}");
                    return;
                }
                try { handleSseStream(s, secret); }
                finally { streams.release(); }
                return;
            }

            JSONObject resp = routeRequest(method, path, bodyStr);
            sendJson(s.getOutputStream(), 200, resp.toString());
        } catch (Exception ignored) {}
    }

    private void handlePair(OutputStream os, String bodyStr) throws Exception {
        RateLimiter rl  = getPairLimiter();
        String clientKey = "pair"; // global pair key
        if (rl.isLockedOut(clientKey)) {
            sendJson(os, 429, "{\"ok\":false,\"error\":\"Too many attempts. Wait 60s.\"}");
            return;
        }
        JSONObject req = bodyStr.isEmpty() ? new JSONObject() : new JSONObject(bodyStr);
        String pin     = req.optString("token", "");

        if (!GatewayTls.consume(pin)) {
            rl.recordFailure(clientKey);
            sendJson(os, 401, "{\"ok\":false,\"error\":\"Pairing QR expired or already used\"}");
            return;
        }
        rl.reset(clientKey);
        // Generate new pairing secret
        String secret = HmacAuth.generateSecretHex();
        BridgeStore.setPairingSecret(this, secret);
        bluetooth.disconnectPeer();
        getOrCreateHmac();
        JSONObject resp = new JSONObject();
        resp.put("ok", true);
        resp.put("secret", secret);
        resp.put("sessionEpoch", BridgeStore.getSessionEpoch());
        BridgeStore.addLog("Paired successfully");
        sendJson(os, 200, resp.toString());
    }

    // �� SSE stream ������������������������������������������������������������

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
            while (running && !s.isClosed() && sessionSecret.equals(BridgeStore.getPairingSecret(this))) {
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

    // �� Route �����������������������������������������������������������������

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

            // �� Call dial ��������������������������������������������������
            if ("POST".equals(method) && path.equals("/api/call/dial")) {
                String num     = req.optString("number", "").trim();
                int    simSlot = req.optInt("simSlot", -1);
                if (num.isEmpty()) { out.put("ok", false); out.put("error", "Empty number"); return out; }
                wakeScreenBriefly();
                Intent callIntent = new Intent(Intent.ACTION_CALL, Uri.parse("tel:" + Uri.encode(num)));
                callIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                if (simSlot >= 0) {
                    PhoneAccountHandle handle = getPhoneAccountHandle(simSlot);
                    if (handle != null) callIntent.putExtra(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle);
                }
                startActivity(callIntent);
                BridgeStore.addLog("Dialing" + (simSlot >= 0 ? " [SIM" + (simSlot+1) + "]" : ""));
                out.put("ok", true); return out;
            }

            // �� Call answer ������������������������������������������������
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

            // �� Call end ���������������������������������������������������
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

            // �� Reject with SMS ��������������������������������������������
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

            // �� Call forward �����������������������������������������������
            if ("POST".equals(method) && path.equals("/api/call/forward")) {
                boolean enable = req.optBoolean("enable", true);
                String  target = req.optString("number", "").trim();
                String  ussd   = enable && !target.isEmpty() ? "*21*" + target + "#" : "#21#";
                wakeScreenBriefly();
                Intent fwd = new Intent(Intent.ACTION_CALL, Uri.parse("tel:" + Uri.encode(ussd)));
                fwd.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(fwd);
                BridgeStore.addLog("Call forwarding requested");
                out.put("ok", true); out.put("ussd", ussd); return out;
            }

            // �� Speaker ����������������������������������������������������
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

            // �� SMS send ���������������������������������������������������
            if ("POST".equals(method) && path.equals("/api/sms/send")) {
                String to      = req.optString("to", "").trim();
                String text    = req.optString("body", "").trim();
                int    simSlot = req.optInt("simSlot", -1);
                if (to.isEmpty() || text.isEmpty()) {
                    out.put("ok", false); out.put("error", "Recipient and message required"); return out;
                }
                long smsId = BridgeStore.addOutgoingSms(this, to, text, simSlot);
                try {
                    SmsManager sm = getSmsMgr(simSlot);
                    ArrayList<String> parts = sm.divideMessage(text);
                    ArrayList<PendingIntent> sent = new ArrayList<>(parts.size());
                    for (int part = 0; part < parts.size(); part++) {
                        Intent callback = new Intent(this, SmsSentReceiver.class)
                                .setData(Uri.parse("simbridge-sent://sms/" + smsId + "/" + part))
                                .putExtra("smsId", smsId).putExtra("part", part).putExtra("count", parts.size());
                        sent.add(PendingIntent.getBroadcast(this, 0, callback,
                                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_ONE_SHOT));
                    }
                    if (parts.size() > 1) sm.sendMultipartTextMessage(to, null, parts, sent, null);
                    else sm.sendTextMessage(to, null, text, sent.get(0), null);
                    BridgeStore.addLog("SMS submitted");
                    out.put("ok", true); out.put("smsId", smsId);
                } catch (Exception e) {
                    BridgeStore.updateSmsStatus(smsId, "failed");
                    out.put("ok", false); out.put("error", e.getMessage());
                }
                return out;
            }

            // �� UPI pay ����������������������������������������������������
            if ("POST".equals(method) && path.equals("/api/upi/pay")) {
                String uriStr = req.optString("uri", "").trim();
                String app    = req.optString("app", "any").trim().toLowerCase(Locale.ROOT);
                if (!uriStr.startsWith("upi://")) {
                    out.put("ok", false); out.put("error", "URI must start with upi://"); return out;
                }
                wakeScreenBriefly();
                Intent upiIntent = new Intent(Intent.ACTION_VIEW, Uri.parse(uriStr));
                upiIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                String pkg = resolveUpiPackage(app);
                if (pkg != null && isPackageInstalled(pkg)) upiIntent.setPackage(pkg);
                startActivity(upiIntent);
                BridgeStore.addLog("UPI relay (" + app + ")");
                out.put("ok", true); return out;
            }

            // �� Find alarm �������������������������������������������������
            if ("POST".equals(method) && path.equals("/api/device/find")) {
                boolean stop = req.optBoolean("stop", false);
                if (stop) { stopFindAlarm(); BridgeStore.addLog("Find alarm stopped"); }
                else      { triggerFindAlarm(); BridgeStore.addLog("Find alarm triggered"); }
                out.put("ok", true); return out;
            }

            // �� Telemetry ��������������������������������������������������
            if ("GET".equals(method) && path.equals("/api/telemetry")) {
                return readTelemetry();
            }

            out.put("ok", false); out.put("error", "Unknown endpoint: " + path);
        } catch (Exception e) {
            try { out.put("ok", false); out.put("error", e.getMessage()); } catch (Exception ignored) {}
            BridgeStore.addLog("Route error: " + e.getMessage());
        }
        return out;
    }

    // �� State builders ��������������������������������������������������������

    private JSONObject buildFullState() {
        JSONObject out = new JSONObject();
        try {
            out.put("ok",           true);
            out.put("device",       android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL);
            out.put("sessionEpoch", BridgeStore.getSessionEpoch());
            out.put("callState",    BridgeStore.getCallState());
            out.put("callerNumber", BridgeStore.getCallerNumber());
            out.put("callTs",       BridgeStore.getCallTs());
            out.put("sms",          BridgeStore.getSmsJson());
            out.put("callLogs",     readCallLogs());
            out.put("telemetry",    readTelemetry());
            out.put("sims",         getSimsJson());
            out.put("speakerOn",    BridgeStore.getSpeakerOn(this));
        } catch (Exception ignored) {}
        return out;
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

    // �� Helpers ���������������������������������������������������������������

    private PhoneAccountHandle getPhoneAccountHandle(int simSlot) {
        try {
            SubscriptionManager sm = (SubscriptionManager) getSystemService(TELEPHONY_SUBSCRIPTION_SERVICE);
            if (sm == null) return null;
            List<SubscriptionInfo> subs = sm.getActiveSubscriptionInfoList();
            if (subs == null) return null;
            for (SubscriptionInfo sub : subs) {
                if (sub.getSimSlotIndex() == simSlot) {
                    TelecomManager tm = (TelecomManager) getSystemService(TELECOM_SERVICE);
                    if (tm == null) return null;
                    for (PhoneAccountHandle h : tm.getCallCapablePhoneAccounts()) {
                        // Match subscription id in component name or via TelecomManager
                        if (h.getId().contains(String.valueOf(sub.getSubscriptionId()))) return h;
                    }
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    @SuppressWarnings("deprecation")
    private SmsManager getSmsMgr(int simSlot) {
        if (simSlot < 0) return SmsManager.getDefault();
        try {
            SubscriptionManager subMgr = (SubscriptionManager)
                    getSystemService(TELEPHONY_SUBSCRIPTION_SERVICE);
            if (subMgr != null) {
                List<SubscriptionInfo> subs = subMgr.getActiveSubscriptionInfoList();
                if (subs != null) {
                    for (SubscriptionInfo sub : subs) {
                        if (sub.getSimSlotIndex() == simSlot) {
                            if (Build.VERSION.SDK_INT >= 31)
                                return SmsManager.getSmsManagerForSubscriptionId(sub.getSubscriptionId());
                            else
                                return SmsManager.getSmsManagerForSubscriptionId(sub.getSubscriptionId());
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        return SmsManager.getDefault();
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
            case "cred":    return "com.cred.app";
            case "amazon":  return "com.amazon.mShop.android.shopping";
            case "whatsapp": return "com.whatsapp";
            default:        return null;
        }
    }

    private boolean isPackageInstalled(String pkg) {
        try { getPackageManager().getPackageInfo(pkg, 0); return true; }
        catch (Exception e) { return false; }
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
            String fallback = "";
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface ni = ifaces.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        String ip = addr.getHostAddress();
                        if (ip != null && (ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172."))) {
                            if (ni.getName().contains("ap") || ni.getName().contains("wlan")) return ip;
                            fallback = ip;
                        }
                    }
                }
            }
            return fallback;
        } catch (Exception e) { return ""; }
    }
}
