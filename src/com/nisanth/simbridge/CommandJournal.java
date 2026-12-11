package com.nisanth.simbridge;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import com.nisanth.simbridge.core.HmacAuth;
import com.nisanth.simbridge.core.SmsSendResult;
import org.json.JSONObject;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

final class CommandJournal extends SQLiteOpenHelper {
    private static CommandJournal instance;
    private static final String OUTGOING = "outgoing_sms";
    private static final long DAY_MS = 86_400_000L;

    static synchronized CommandJournal get(Context context) {
        if (instance == null) instance = new CommandJournal(context.getApplicationContext());
        return instance;
    }

    CommandJournal(Context context) { super(context, "commands.db", null, 2); }
    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE command (id TEXT PRIMARY KEY, digest TEXT NOT NULL, result TEXT)");
        createOutgoing(db);
    }
    @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion != 1 || newVersion != 2) throw new IllegalStateException("Unsupported command journal version");
        createOutgoing(db);
    }

    private static void createOutgoing(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE outgoing_sms (id INTEGER PRIMARY KEY, operation_id TEXT NOT NULL UNIQUE, "
                + "recipient TEXT NOT NULL, body TEXT NOT NULL, created INTEGER NOT NULL, sim_slot INTEGER NOT NULL, "
                + "parts INTEGER NOT NULL, accepted BLOB NOT NULL, status TEXT NOT NULL, updated INTEGER NOT NULL)");
    }

    void addOutgoing(BridgeStore.SmsItem item, String operationId, int parts) {
        ContentValues row = new ContentValues();
        row.put("id", item.id);
        row.put("operation_id", operationId);
        row.put("recipient", item.from);
        row.put("body", item.body);
        row.put("created", item.ts);
        row.put("sim_slot", item.simSlot);
        row.put("parts", parts);
        row.put("accepted", new byte[0]);
        row.put("status", "sending");
        row.put("updated", item.ts);
        getWritableDatabase().insertOrThrow(OUTGOING, null, row);
    }

    List<BridgeStore.SmsItem> recentOutgoing() {
        SQLiteDatabase db = getWritableDatabase();
        long now = System.currentTimeMillis();
        ContentValues expired = new ContentValues();
        expired.put("status", "unknown");
        db.update(OUTGOING, expired, "status = 'sending' AND created < ?", new String[]{Long.toString(now - DAY_MS)});
        db.delete(OUTGOING, "status <> 'sending' AND updated < ?", new String[]{Long.toString(now - 7 * DAY_MS)});
        db.execSQL("DELETE FROM outgoing_sms WHERE status <> 'sending' AND id IN "
                + "(SELECT id FROM outgoing_sms WHERE status <> 'sending' ORDER BY id DESC LIMIT -1 OFFSET 200)");
        List<BridgeStore.SmsItem> messages = new ArrayList<>();
        try (Cursor rows = db.query(OUTGOING, null, null, null, null, null, "id DESC", "100")) {
            while (rows.moveToNext()) messages.add(readSms(rows, rows.getString(rows.getColumnIndexOrThrow("status"))));
        }
        return messages;
    }

    BridgeStore.SmsItem recordSmsResult(long id, int part, boolean successful, String submissionError) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try (Cursor row = db.query(OUTGOING, null, "id=?", new String[]{Long.toString(id)}, null, null, null)) {
            if (!row.moveToFirst()) return null;
            String previousStatus = row.getString(row.getColumnIndexOrThrow("status"));
            if ("sent".equals(previousStatus) || "failed".equals(previousStatus)) return null;

            ContentValues update = new ContentValues();
            String status = submissionError;
            if (status == null) {
                SmsSendResult result = SmsSendResult.record(previousStatus,
                        row.getBlob(row.getColumnIndexOrThrow("accepted")), row.getInt(row.getColumnIndexOrThrow("parts")), part, successful);
                if (result == null) return null;
                update.put("accepted", result.acceptedParts);
                status = result.status;
            }
            update.put("status", status);
            update.put("updated", System.currentTimeMillis());
            db.update(OUTGOING, update, "id=?", new String[]{Long.toString(id)});
            BridgeStore.SmsItem changed = status.equals(previousStatus) ? null : readSms(row, status);
            db.setTransactionSuccessful();
            return changed;
        } finally { db.endTransaction(); }
    }

    private static BridgeStore.SmsItem readSms(Cursor row, String status) {
        return new BridgeStore.SmsItem(row.getLong(row.getColumnIndexOrThrow("id")),
                row.getString(row.getColumnIndexOrThrow("recipient")), row.getString(row.getColumnIndexOrThrow("body")), "",
                row.getLong(row.getColumnIndexOrThrow("created")), "out", status,
                row.getInt(row.getColumnIndexOrThrow("sim_slot")), "general", "");
    }

    JSONObject dispatch(String path, String body, java.util.function.Supplier<JSONObject> action) throws Exception {
        String id = new JSONObject(body).getString("operationId");
        if (!UUID.fromString(id).toString().equals(id)) throw new IllegalArgumentException("Invalid operation ID");
        String digest = HmacAuth.sha256Hex((path + "\n" + body).getBytes(StandardCharsets.UTF_8));
        SQLiteDatabase db = getWritableDatabase();
        ContentValues row = new ContentValues();
        row.put("id", id);
        row.put("digest", digest);
        // Autocommit the reservation before handing anything to Android.
        if (db.insertWithOnConflict("command", null, row, SQLiteDatabase.CONFLICT_IGNORE) == -1) {
            try (Cursor c = db.query("command", new String[]{"digest","result"}, "id=?", new String[]{id}, null,null,null)) {
                if (!c.moveToFirst() || !digest.equals(c.getString(0))) throw new IllegalArgumentException("Operation ID conflict");
                JSONObject recorded = c.isNull(1) ? null : new JSONObject(c.getString(1));
                if ("/api/sms/send".equals(path)) {
                    try (Cursor sms = db.query(OUTGOING, new String[]{"id", "status"}, "operation_id=?",
                            new String[]{id}, null, null, null)) {
                        if (sms.moveToFirst()) {
                            String status = sms.getString(1);
                            if ("sent".equals(status)) return new JSONObject().put("ok", true)
                                    .put("operationId", id).put("smsId", sms.getLong(0));
                            if ("failed".equals(status)) return new JSONObject().put("ok", false)
                                    .put("operationId", id).put("smsId", sms.getLong(0)).put("error", "Gateway could not send the SMS");
                        }
                    }
                }
                if (recorded != null && !recorded.optBoolean("uncertain")) return recorded;
                return new JSONObject().put("ok", false).put("uncertain", true).put("operationId", id)
                        .put("error", "Outcome pending or unknown. Check the gateway before repeating.");
            }
        }
        JSONObject result = action.get().put("operationId", id);
        ContentValues finished = new ContentValues();
        finished.put("result", result.toString());
        db.update("command", finished, "id=?", new String[]{id});
        return result;
    }
}
