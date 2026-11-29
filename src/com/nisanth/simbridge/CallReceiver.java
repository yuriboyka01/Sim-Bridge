package com.nisanth.simbridge;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.telephony.TelephonyManager;

public class CallReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        // Guard: only fire on the Gateway phone
        if (!"gateway".equals(BridgeStore.getMode(context))) return;

        if (intent == null || !TelephonyManager.ACTION_PHONE_STATE_CHANGED.equals(intent.getAction())) {
            return;
        }
        String state  = intent.getStringExtra(TelephonyManager.EXTRA_STATE);
        @SuppressWarnings("deprecation")
        String number = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER);

        if (TelephonyManager.EXTRA_STATE_RINGING.equals(state)) {
            // Store number now; Android may pass null on OFFHOOK for privacy reasons
            BridgeStore.setCallState("RINGING", number != null ? number : "Incoming Call");
        } else if (TelephonyManager.EXTRA_STATE_OFFHOOK.equals(state)) {
            // Preserve caller number if Android passes null here
            String preserved = (number != null && !number.isEmpty())
                    ? number : BridgeStore.getCallerNumber();
            BridgeStore.setCallState("OFFHOOK", preserved);
        } else if (TelephonyManager.EXTRA_STATE_IDLE.equals(state)) {
            BridgeStore.setCallState("IDLE", "");
        }
    }
}
