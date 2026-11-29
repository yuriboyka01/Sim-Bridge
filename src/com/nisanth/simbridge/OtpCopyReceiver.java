package com.nisanth.simbridge;

import android.app.NotificationManager;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.widget.Toast;

public class OtpCopyReceiver extends BroadcastReceiver {
    public static final String EXTRA_OTP      = "extra_otp";
    public static final String EXTRA_NOTIF_ID = "extra_notif_id";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String otp    = intent.getStringExtra(EXTRA_OTP);
        int    notifId = intent.getIntExtra(EXTRA_NOTIF_ID, -1);

        if (otp != null && !otp.isEmpty()) {
            if (android.os.Build.VERSION.SDK_INT >= 29
                    && !BridgeStore.mainActivityForeground) {
                // Android 10+: cannot write clipboard from background — use trampoline
                Intent trampoline = new Intent(context, ClipboardTrampolineActivity.class);
                trampoline.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                trampoline.putExtra(ClipboardTrampolineActivity.EXTRA_OTP, otp);
                trampoline.putExtra(ClipboardTrampolineActivity.EXTRA_NOTIF_ID, notifId);
                try { context.startActivity(trampoline); return; } catch (Exception ignored) {}
            }
            // Foreground or API < 29: write directly
            try {
                ClipboardManager cm = (ClipboardManager)
                        context.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("SimBridge OTP", otp));
                Toast.makeText(context, "Copied OTP: " + otp, Toast.LENGTH_SHORT).show();
            } catch (Exception ignored) {}
        }
        if (notifId != -1 && android.os.Build.VERSION.SDK_INT < 29) {
            // On API 29+, the trampoline activity cancels the notification
            try {
                NotificationManager nm = (NotificationManager)
                        context.getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) nm.cancel(notifId);
            } catch (Exception ignored) {}
        }
    }
}
