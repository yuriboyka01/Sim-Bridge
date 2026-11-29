package com.nisanth.simbridge;

import android.app.Activity;
import android.app.NotificationManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.os.Bundle;
import android.widget.Toast;

/**
 * Transparent trampoline Activity for writing to the clipboard on Android 10+
 * from a background service context.
 *
 * Usage: start with FLAG_ACTIVITY_NEW_TASK and extras EXTRA_OTP + EXTRA_NOTIF_ID.
 */
public class ClipboardTrampolineActivity extends Activity {
    public static final String EXTRA_OTP      = "extra_otp";
    public static final String EXTRA_NOTIF_ID = "extra_notif_id";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // No setContentView — translucent theme, invisible to the user
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (!hasFocus) return;

        Intent intent  = getIntent();
        String otp     = intent == null ? null : intent.getStringExtra(EXTRA_OTP);
        int    notifId = intent == null ? -1   : intent.getIntExtra(EXTRA_NOTIF_ID, -1);

        if (otp != null && !otp.isEmpty()) {
            try {
                ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("SimBridge OTP", otp));
                    Toast.makeText(this, "Copied: " + otp, Toast.LENGTH_SHORT).show();
                }
            } catch (Exception ignored) {}
        }

        if (notifId != -1) {
            try {
                NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
                if (nm != null) nm.cancel(notifId);
            } catch (Exception ignored) {}
        }

        finish();
    }
}
