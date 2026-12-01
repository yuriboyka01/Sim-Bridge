package com.nisanth.simbridge;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import com.nisanth.simbridge.core.HmacAuth;
import org.json.JSONObject;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

final class CommandJournal extends SQLiteOpenHelper {
    CommandJournal(Context context) { super(context, "commands.db", null, 1); }
    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE command (id TEXT PRIMARY KEY, digest TEXT NOT NULL, result TEXT)");
    }
    @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        throw new IllegalStateException("Unsupported command journal version");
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
                if (!c.isNull(1)) return new JSONObject(c.getString(1));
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
