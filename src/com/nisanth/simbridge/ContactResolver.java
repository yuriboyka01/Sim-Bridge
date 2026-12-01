package com.nisanth.simbridge;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.ContactsContract;
import android.util.LruCache;

/**
 * Thread-safe contact name resolver backed by ContactsContract.PhoneLookup.
 * Results are cached by the exact provider lookup argument.
 */
public class ContactResolver {

    private static final LruCache<String, String> cache = new LruCache<>(256);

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
        String key = rawNumber;
        // Check cache
        String cached = cache.get(key);
        if (cached != null) return cached.isEmpty() ? null : cached;
        // Query
        String name = queryContact(ctx.getContentResolver(), rawNumber);
        cache.put(key, name == null ? "" : name);
        return name;
    }

    /** Invalidate the entire cache (call on ContentObserver change). */
    public static void invalidate() { cache.evictAll(); }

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
