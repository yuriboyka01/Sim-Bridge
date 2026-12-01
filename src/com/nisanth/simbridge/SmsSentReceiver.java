package com.nisanth.simbridge;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Receives the modem send result for one part of an outgoing message. */
public class SmsSentReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        BridgeStore.recordSentPart(intent.getLongExtra("smsId", -1), intent.getIntExtra("part", -1),
                intent.getIntExtra("count", 0), getResultCode() == Activity.RESULT_OK);
    }
}
