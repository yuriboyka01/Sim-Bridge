package com.nisanth.simbridge;

import android.content.Context;
import android.content.SharedPreferences;
import com.nisanth.simbridge.core.OtpExtractor;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

public class BridgeStore {
    private static final String PREFS = "simbridge_prefs";
    public static final int MAX_SMS = 100;
    public static final int MAX_LOGS = 80;

    // ── Event bus ────────────────────────────────────────────────────────────
    public interface EventListener {
        void onEvent(String eventType, String payloadJson);
    }

    private static final CopyOnWriteArrayList<EventListener> listeners = new CopyOnWriteArrayList<>();

    public static void addListener(EventListener l)    { listeners.addIfAbsent(l); }
    public static void removeListener(EventListener l) { listeners.remove(l); }

    public static void emitEvent(String type, JSONObject payload) {
        String json = payload.toString();
        for (EventListener l : listeners) {
            try { l.onEvent(type, json); } catch (Exception ignored) {}
        }
    }

    // ── SmsItem ──────────────────────────────────────────────────────────────
    public static class SmsItem {
        private java.util.BitSet sentParts;
        public final long   id;
        public final String from;
        public final String body;
        public final String otp;
        public final long   ts;
        public final String direction;  // "in" | "out"
        public final String status;     // "received" | "sending" | "sent" | "failed"
        public final int    simSlot;    // -1 (unknown), 0, 1
        public final String category;  // "otp" | "txn" | "general"
        public final String txnBadge;  // e.g. "₹500 ← HDFC"

        public SmsItem(long id, String from, String body, String otp, long ts,
                       String direction, String status, int simSlot,
                       String category, String txnBadge) {
            this.id        = id;
            this.from      = from;
            this.body      = body;
            this.otp       = otp;
            this.ts        = ts;
            this.direction = direction;
            this.status    = status;
            this.simSlot   = simSlot;
            this.category  = category;
            this.txnBadge  = txnBadge;
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("id",        id);
                o.put("from",      from);
                o.put("body",      body);
                o.put("otp",       otp == null ? "" : otp);
                o.put("ts",        ts);
                o.put("direction", direction);
                o.put("status",    status);
                o.put("simSlot",   simSlot);
                o.put("category",  category);
                o.put("txnBadge",  txnBadge == null ? "" : txnBadge);
            } catch (Exception ignored) {}
            return o;
        }
    }

    // ── State fields ─────────────────────────────────────────────────────────
    private static final List<SmsItem> smsList     = new ArrayList<>();
    private static final List<String>  gatewayLogs = new ArrayList<>();
    private static long    nextSmsId    = 1;
    private static boolean smsIdLoaded  = false;
    private static volatile String callState   = "IDLE";
    private static volatile String callerNumber = "";
    private static volatile long   callTs       = 0;
    private static volatile String sessionEpoch = UUID.randomUUID().toString();

    public static volatile boolean gatewayRunning = false;
    public static volatile boolean clientRunning  = false;
    public static volatile boolean sseConnected   = false;
    public static volatile boolean mainActivityForeground = false;

    // ── Persistent SMS IDs ───────────────────────────────────────────────────
    /** Call once at service start before adding any SMS. */
    public static synchronized void initSmsId(Context ctx) {
        if (smsIdLoaded) return;
        nextSmsId = prefs(ctx).getLong("last_sms_id", 0) + 1;
        smsIdLoaded = true;
    }

    private static synchronized void persistSmsId(Context ctx) {
        if (ctx != null) prefs(ctx).edit().putLong("last_sms_id", nextSmsId - 1).apply();
    }

    // ── Session epoch ────────────────────────────────────────────────────────
    public static synchronized String refreshSessionEpoch() {
        sessionEpoch = UUID.randomUUID().toString();
        return sessionEpoch;
    }
    public static String getSessionEpoch() { return sessionEpoch; }

    // ── addSms (incoming) ────────────────────────────────────────────────────
    public static synchronized void addSms(String from, String body, long ts) {
        addSms(from, body, ts, true, null, "in", "received", -1);
    }

    public static synchronized void addSms(String from, String body, long ts, boolean broadcast) {
        addSms(from, body, ts, broadcast, null, "in", "received", -1);
    }

    public static synchronized void addSms(String from, String body, long ts, boolean broadcast,
                                           Context ctx, String direction, String status, int simSlot) {
        if (ctx != null) initSmsId(ctx);
        String safeFrom = from == null ? "Unknown" : from;
        String safeBody = body == null ? "" : body;
        // dedup
        for (SmsItem item : smsList) {
            if (item.from.equals(safeFrom) && item.body.equals(safeBody)
                    && Math.abs(item.ts - ts) < 5000) {
                return;
            }
        }
        String otp      = OtpExtractor.extractOtp(safeBody);
        String cat      = OtpExtractor.classifyCategory(safeBody);
        String badge    = OtpExtractor.extractTxnBadge(safeBody);
        SmsItem created = new SmsItem(nextSmsId++, safeFrom, safeBody, otp, ts,
                                      direction, status, simSlot, cat, badge);
        smsList.add(0, created);
        while (smsList.size() > MAX_SMS) smsList.remove(smsList.size() - 1);
        addLog("SMS indexed");
        if (ctx != null) persistSmsId(ctx);
        if (broadcast) emitEvent("sms", created.toJson());
    }

    static synchronized void recordSentPart(long id, int part, int count, boolean success) {
        if (count < 1 || part < 0 || part >= count) return;
        for (SmsItem item : smsList) {
            if (item.id != id || !"sending".equals(item.status)) continue;
            if (!success) {
                updateSmsStatus(id, "failed");
            } else {
                if (item.sentParts == null) item.sentParts = new java.util.BitSet(count);
                item.sentParts.set(part);
                if (item.sentParts.cardinality() == count) updateSmsStatus(id, "sent");
            }
            return;
        }
    }

    /** Update status of an outgoing SMS by id; emits sms_status event. */
    public static synchronized void updateSmsStatus(long id, String status) {
        for (int i = 0; i < smsList.size(); i++) {
            SmsItem s = smsList.get(i);
            if (s.id == id) {
                SmsItem updated = new SmsItem(s.id, s.from, s.body, s.otp, s.ts,
                                             s.direction, status, s.simSlot, s.category, s.txnBadge);
                smsList.set(i, updated);
                try {
                    JSONObject ev = updated.toJson();
                    emitEvent("sms_status", ev);
                } catch (Exception ignored) {}
                return;
            }
        }
    }

    /** Add an outgoing SMS placeholder (status="sending") and return its id. */
    public static synchronized long addOutgoingSms(Context ctx, String to, String body, int simSlot) {
        if (ctx != null) initSmsId(ctx);
        long id  = nextSmsId++;
        String otp = OtpExtractor.extractOtp(body);
        String cat = OtpExtractor.classifyCategory(body);
        SmsItem item = new SmsItem(id, to, body, otp, System.currentTimeMillis(),
                                   "out", "sending", simSlot, cat, "");
        smsList.add(0, item);
        while (smsList.size() > MAX_SMS) smsList.remove(smsList.size() - 1);
        if (ctx != null) persistSmsId(ctx);
        emitEvent("sms", item.toJson());
        return id;
    }

    public static synchronized JSONArray getSmsJson() {
        JSONArray arr = new JSONArray();
        for (SmsItem item : smsList) arr.put(item.toJson());
        return arr;
    }

    // ── Call state ───────────────────────────────────────────────────────────
    public static synchronized void setCallState(String state, String number) {
        callState = state == null ? "IDLE" : state;
        if (number != null && !number.isEmpty()) {
            callerNumber = number;
        } else if ("IDLE".equals(callState)) {
            callerNumber = "";
        }
        callTs = System.currentTimeMillis();
        addLog("Call -> " + callState);
        try {
            JSONObject ev = new JSONObject();
            ev.put("callState",    callState);
            ev.put("callerNumber", callerNumber);
            ev.put("callTs",       callTs);
            emitEvent("call", ev);
        } catch (Exception ignored) {}
    }

    public static String getCallState()   { return callState; }
    public static String getCallerNumber(){ return callerNumber; }
    public static long   getCallTs()      { return callTs; }

    // ── Logs ─────────────────────────────────────────────────────────────────
    public static synchronized void addLog(String msg) {
        String entry = String.format(java.util.Locale.US, "%tT  %s", System.currentTimeMillis(), msg);
        gatewayLogs.add(0, entry);
        while (gatewayLogs.size() > MAX_LOGS) gatewayLogs.remove(gatewayLogs.size() - 1);
        // also emit as log event
        try {
            JSONObject ev = new JSONObject();
            ev.put("msg", entry);
            emitEvent("log", ev);
        } catch (Exception ignored) {}
    }

    public static synchronized JSONArray getLogsJson() {
        JSONArray arr = new JSONArray();
        for (String s : gatewayLogs) arr.put(s);
        return arr;
    }

    // ── SharedPreferences helpers ────────────────────────────────────────────
    public static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static String  getMode(Context ctx)                 { return prefs(ctx).getString("mode", "client"); }
    public static void    setMode(Context ctx, String mode)    { prefs(ctx).edit().putString("mode", mode).apply(); }

    public static synchronized String getPin(Context ctx) {
        String pin = prefs(ctx).getString("pin", "");
        if (pin.isEmpty() || "2902".equals(pin)) {
            pin = String.format(java.util.Locale.US, "%06d", new java.security.SecureRandom().nextInt(1000000));
            prefs(ctx).edit().putString("pin", pin).apply();
        }
        return pin;
    }

    public static synchronized void setPin(Context ctx, String value) {
        String pin = value == null ? "" : value.trim();
        if (!pin.isEmpty() && !"2902".equals(pin)) prefs(ctx).edit().putString("pin", pin).apply();
    }

    public static String  getPairingSecret(Context ctx)        { return prefs(ctx).getString("tlsPairingSecret", ""); }
    public static void    setPairingSecret(Context ctx, String hex) { prefs(ctx).edit().putString("tlsPairingSecret", hex).apply(); }

    public static String  getGatewayIp(Context ctx)            { return prefs(ctx).getString("gateway_ip", "192.168.43.1"); }
    public static void    setGatewayIp(Context ctx, String ip) { prefs(ctx).edit().putString("gateway_ip", ip == null ? "" : ip.trim()).apply(); }

    public static String  getBluetoothMac(Context ctx)         { return prefs(ctx).getString("bluetoothMac", ""); }
    public static void    setBluetoothMac(Context ctx, String mac) { prefs(ctx).edit().putString("bluetoothMac", mac).apply(); }

    public static String  getTransportPref(Context ctx)        { return prefs(ctx).getString("transportPref", "auto"); }
    public static void    setTransportPref(Context ctx, String v) { prefs(ctx).edit().putString("transportPref", v).apply(); }

    public static String  getGatewayAlias(Context ctx)         { return prefs(ctx).getString("gatewayAlias", "M02"); }
    public static void    setGatewayAlias(Context ctx, String v) { prefs(ctx).edit().putString("gatewayAlias", v).apply(); }

    public static String  getClientAlias(Context ctx)          { return prefs(ctx).getString("clientAlias", "F29"); }
    public static void    setClientAlias(Context ctx, String v) { prefs(ctx).edit().putString("clientAlias", v).apply(); }

    public static int     getDefaultSimSlot(Context ctx)       { return prefs(ctx).getInt("defaultSimSlot", -1); }
    public static void    setDefaultSimSlot(Context ctx, int v){ prefs(ctx).edit().putInt("defaultSimSlot", v).apply(); }

    public static String  getPreferredUpiApp(Context ctx)      { return prefs(ctx).getString("upi_app", "gpay"); }
    public static void    setPreferredUpiApp(Context ctx, String app) { prefs(ctx).edit().putString("upi_app", app == null ? "any" : app).apply(); }

    public static boolean getAutoPushUpi(Context ctx)          { return prefs(ctx).getBoolean("auto_push_upi", true); }
    public static void    setAutoPushUpi(Context ctx, boolean v){ prefs(ctx).edit().putBoolean("auto_push_upi", v).apply(); }

    public static boolean getAutoCopyOtp(Context ctx)          { return prefs(ctx).getBoolean("auto_copy_otp", true); }
    public static void    setAutoCopyOtp(Context ctx, boolean v){ prefs(ctx).edit().putBoolean("auto_copy_otp", v).apply(); }

    public static boolean getAutoBootGateway(Context ctx)      { return prefs(ctx).getBoolean("auto_boot_gateway", true); }
    public static void    setAutoBootGateway(Context ctx, boolean v){ prefs(ctx).edit().putBoolean("auto_boot_gateway", v).apply(); }

    public static boolean getAutoBootClient(Context ctx)       { return prefs(ctx).getBoolean("auto_boot_client", false); }
    public static void    setAutoBootClient(Context ctx, boolean v){ prefs(ctx).edit().putBoolean("auto_boot_client", v).apply(); }

    public static boolean getSpeakerOn(Context ctx)            { return prefs(ctx).getBoolean("speakerOn", false); }
    public static void    setSpeakerOn(Context ctx, boolean v) { prefs(ctx).edit().putBoolean("speakerOn", v).apply(); }

    public static boolean getConfirmBeforeCall(Context ctx)    { return prefs(ctx).getBoolean("confirmBeforeCall", false); }
    public static void    setConfirmBeforeCall(Context ctx, boolean v){ prefs(ctx).edit().putBoolean("confirmBeforeCall", v).apply(); }

    public static String  getPinnedPayees(Context ctx)         { return prefs(ctx).getString("pinned_payees", "[]"); }
    public static void    setPinnedPayees(Context ctx, String json){
        prefs(ctx).edit().putString("pinned_payees", json == null || json.isEmpty() ? "[]" : json).apply();
    }

    public static String  getUpiHistory(Context ctx)           { return prefs(ctx).getString("upiHistoryJson", "[]"); }
    public static void    setUpiHistory(Context ctx, String json){
        prefs(ctx).edit().putString("upiHistoryJson", json == null || json.isEmpty() ? "[]" : json).apply();
    }
}
