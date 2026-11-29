package com.nisanth.simbridge;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.ContactsContract;
import com.nisanth.simbridge.core.ContactNormalizer;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe contact name resolver backed by ContactsContract.PhoneLookup.
 * Results are cached by normalized number.
 */
public class ContactResolver {

    private static final ConcurrentHashMap<String, String> cache = new ConcurrentHashMap<>();

    /**
     * Returns the display name for the given phone number, or null if not found
     * or if READ_CONTACTS permission is not granted.
     */
    public static String resolve(Context ctx, String rawNumber) {
        if (rawNumber == null || rawNumber.isEmpty()) return null;
        if (android.content.pm.PackageManager.PERMISSION_GRANTED
                != ctx.checkSelfPermission(android.Manifest.permission.READ_CONTACTS)) {
            return null;
        }
        String key = ContactNormalizer.normalize(rawNumber);
        // Check cache
        if (cache.containsKey(key)) {
            String v = cache.get(key);
            return (v != null && v.isEmpty()) ? null : v;
        }
        // Query
        String name = queryContact(ctx.getContentResolver(), rawNumber);
        cache.put(key, name == null ? "" : name);
        return name;
    }

    /** Invalidate the entire cache (call on ContentObserver change). */
    public static void invalidate() { cache.clear(); }

    private static String queryContact(ContentResolver cr, String number) {
        Uri uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                Uri.encode(number));
        try (Cursor c = cr.query(uri,
                new String[]{ContactsContract.PhoneLookup.DISPLAY_NAME},
                null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String name = c.getString(0);
                if (name != null && !name.isEmpty()) return name;
            }
        } catch (Exception ignored) {}
        return null;
    }
}
