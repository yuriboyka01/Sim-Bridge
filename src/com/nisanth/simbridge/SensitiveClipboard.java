package com.nisanth.simbridge;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.PersistableBundle;

final class SensitiveClipboard {
    private SensitiveClipboard() {}

    static boolean copy(Context context, String value) {
        if (value == null || value.isEmpty()) return false;
        ClipboardManager clipboard = context.getSystemService(ClipboardManager.class);
        if (clipboard == null) return false;
        ClipData clip = ClipData.newPlainText("SimBridge", value);
        PersistableBundle extras = new PersistableBundle();
        // Platform key is a string on Android releases before the public constant.
        extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
        clip.getDescription().setExtras(extras);
        clipboard.setPrimaryClip(clip);
        return true;
    }
}
