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
    private static long stateRevision;

    public static volatile boolean gatewayRunning = false;
    public static volatile boolean gatewayReady;
    public static volatile String gatewayError = "";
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
        stateRevision = 0;
        return sessionEpoch;
    }
    public static String getSessionEpoch() { return sessionEpoch; }

    static void setGatewayReady(boolean ready, String error) {
        gatewayReady = ready;
        gatewayError = error;
        emitEvent("gateway_status", new JSONObject());
    }

    private static void publishStateChange(String type, JSONObject payload) throws org.json.JSONException {
        payload.put("sessionEpoch", sessionEpoch).put("revision", ++stateRevision);
        emitEvent(type, payload);
    }

    static synchronized JSONObject snapshot(Context context) throws org.json.JSONException {
        return new JSONObject().put("ok", true).put("sessionEpoch", sessionEpoch).put("revision", stateRevision)
                .put("sms", getSmsJson()).put("callState", callState).put("callerNumber", callerNumber)
                .put("callTs", callTs).put("speakerOn", getSpeakerOn(context));
    }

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
            if (item.direction.equals(direction) && item.from.equals(safeFrom) && item.body.equals(safeBody)
                    && Math.abs(item.ts - ts) < 5000) {
                return;
            }
        }
        String otp      = OtpExtractor.extractOtp(safeBody);
        String cat      = OtpExtractor.classifyCategory(safeBody);
        String badge    = OtpExtractor.extractTxnBadge(safeBody);
        SmsItem created = new SmsItem(nextSmsId++, safeFrom, safeBody, otp, ts,
                                      direction, status, simSlot, cat, badge);
        cacheSms(created);
        addLog("SMS indexed");
        if (ctx != null) persistSmsId(ctx);
        if (broadcast) {
            try { publishStateChange("sms", created.toJson()); }
            catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
        }
    }

    static synchronized void restoreOutgoing(CommandJournal journal) {
        for (SmsItem message : journal.recentOutgoing()) cacheSms(message);
    }

    private static void cacheSms(SmsItem message) {
        smsList.removeIf(item -> item.id == message.id);
        smsList.add(message);
        smsList.sort(java.util.Comparator.comparingLong((SmsItem item) -> item.ts).thenComparingLong(item -> item.id).reversed());
        while (smsList.size() > MAX_SMS) smsList.remove(smsList.size() - 1);
    }

    static synchronized void recordSmsResult(CommandJournal journal, long id, int part, boolean success, String submissionError) {
        SmsItem changed = journal.recordSmsResult(id, part, success, submissionError);
        if (changed == null) return;
        cacheSms(changed);
        if (!gatewayRunning) return;
        try { publishStateChange("sms_status", changed.toJson()); }
        catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
    }

    static synchronized long addOutgoingSms(Context ctx, CommandJournal journal, String operationId,
                                            String to, String body, int simSlot, int parts) {
        initSmsId(ctx);
        long id = nextSmsId++;
        if (!prefs(ctx).edit().putLong("last_sms_id", id).commit()) throw new IllegalStateException("Cannot reserve SMS ID");
        SmsItem item = new SmsItem(id, to, body, "", System.currentTimeMillis(), "out", "sending", simSlot, "general", "");
        journal.addOutgoing(item, operationId, parts);
        cacheSms(item);
        try { publishStateChange("sms", item.toJson()); }
        catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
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
            publishStateChange("call", ev);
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
    public static synchronized void setMode(Context ctx, String mode) {
        migratePairing(prefs(ctx));
        prefs(ctx).edit().putString("mode", mode).apply();
    }

    static final class Peer {
        final String ip, pin, secret;
        Peer(String ip, String pin, String secret) { this.ip = ip; this.pin = pin; this.secret = secret; }
        boolean isPaired() { return !pin.isEmpty() && !secret.isEmpty(); }
    }

    private static void migratePairing(SharedPreferences preferences) {
        if (!preferences.contains("tlsPairingSecret")) return;
        boolean gatewayMode = "gateway".equals(preferences.getString("mode", "client"));
        boolean previouslyClient = !preferences.getString("gatewayTlsPin", "").isEmpty();
        String key = gatewayMode ? "gatewayPairingSecret" : "clientPairingSecret";
        SharedPreferences.Editor editor = preferences.edit().remove("tlsPairingSecret");
        if (gatewayMode != previouslyClient && !preferences.contains(key)) {
            editor.putString(key, preferences.getString("tlsPairingSecret", ""));
        }
        if (!editor.commit()) throw new IllegalStateException("Cannot migrate pairing credentials");
    }

    static synchronized Peer getPeer(Context context) {
        SharedPreferences preferences = prefs(context);
        migratePairing(preferences);
        return new Peer(preferences.getString("gateway_ip", ""), preferences.getString("gatewayTlsPin", ""),
                preferences.getString("clientPairingSecret", ""));
    }

    static synchronized String getGatewayPairingSecret(Context context) {
        SharedPreferences preferences = prefs(context);
        migratePairing(preferences);
        return preferences.getString("gatewayPairingSecret", "");
    }

    static synchronized Peer getPendingPeer(Context context) {
        SharedPreferences preferences = prefs(context);
        return new Peer(preferences.getString("pendingGatewayIp", ""), preferences.getString("pendingGatewayPin", ""),
                preferences.getString("pendingGatewaySecret", ""));
    }

    static synchronized void stagePeer(Context context, Peer peer) {
        SharedPreferences preferences = prefs(context);
        Peer previous = getPendingPeer(context);
        if (!savePendingPeer(preferences.edit(), peer).commit()) {
            savePendingPeer(preferences.edit(), previous).commit();
            throw new IllegalStateException("Cannot save pending pairing");
        }
    }

    static synchronized void finishPairing(Context context, Peer peer) {
        Peer previous = getPeer(context);
        SharedPreferences preferences = prefs(context);
        if (!savePeer(clearPendingPeer(preferences.edit()), peer).commit()) {
            savePendingPeer(savePeer(preferences.edit(), previous), peer).commit();
            throw new IllegalStateException("Cannot save gateway pairing");
        }
    }

    static synchronized void discardPendingPeer(Context context) {
        Peer previous = getPendingPeer(context);
        SharedPreferences preferences = prefs(context);
        if (!clearPendingPeer(preferences.edit()).commit()) {
            savePendingPeer(preferences.edit(), previous).commit();
            throw new IllegalStateException("Cannot remove pending pairing");
        }
    }

    private static SharedPreferences.Editor savePeer(SharedPreferences.Editor editor, Peer peer) {
        return editor.putString("gateway_ip", peer.ip).putString("gatewayTlsPin", peer.pin).putString("clientPairingSecret", peer.secret);
    }

    private static SharedPreferences.Editor savePendingPeer(SharedPreferences.Editor editor, Peer peer) {
        return peer.isPaired() ? editor.putString("pendingGatewayIp", peer.ip).putString("pendingGatewayPin", peer.pin)
                .putString("pendingGatewaySecret", peer.secret) : clearPendingPeer(editor);
    }

    private static SharedPreferences.Editor clearPendingPeer(SharedPreferences.Editor editor) {
        return editor.remove("pendingGatewayIp").remove("pendingGatewayPin").remove("pendingGatewaySecret");
    }

    public static String  getGatewayIp(Context ctx)            { return prefs(ctx).getString("gateway_ip", ""); }
    public static synchronized void setGatewayIp(Context ctx, String ip) {
        prefs(ctx).edit().putString("gateway_ip", ip == null ? "" : ip.trim()).apply();
    }

    static synchronized boolean updateVerifiedAddress(Context context, Peer original, String address) {
        Peer current = getPeer(context);
        if (!current.pin.equals(original.pin) || !current.secret.equals(original.secret) || !current.ip.equals(original.ip)) return false;
        setGatewayIp(context, address);
        return true;
    }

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

    public static boolean getAutoCopyOtp(Context ctx)          { return prefs(ctx).getBoolean("auto_copy_otp_opt_in", false); }
    public static void    setAutoCopyOtp(Context ctx, boolean v){ prefs(ctx).edit().putBoolean("auto_copy_otp_opt_in", v).apply(); }

    public static boolean getAutoBootGateway(Context ctx)      { return prefs(ctx).getBoolean("auto_boot_gateway", true); }
    public static void    setAutoBootGateway(Context ctx, boolean v){ prefs(ctx).edit().putBoolean("auto_boot_gateway", v).apply(); }

    public static boolean getAutoBootClient(Context ctx)       { return prefs(ctx).getBoolean("auto_boot_client", false); }
    public static void    setAutoBootClient(Context ctx, boolean v){ prefs(ctx).edit().putBoolean("auto_boot_client", v).apply(); }

    public static boolean getSpeakerOn(Context ctx)            { return prefs(ctx).getBoolean("speakerOn", false); }
    public static synchronized void setSpeakerOn(Context ctx, boolean v) {
        prefs(ctx).edit().putBoolean("speakerOn", v).apply();
        try { publishStateChange("speaker", new JSONObject().put("speakerOn", v)); }
        catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
    }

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
