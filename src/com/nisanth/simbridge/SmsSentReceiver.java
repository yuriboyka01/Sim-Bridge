package com.nisanth.simbridge;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Receives the modem send result for one part of an outgoing message. */
public class SmsSentReceiver extends BroadcastReceiver {
    private static final java.util.concurrent.ExecutorService RESULTS = java.util.concurrent.Executors.newSingleThreadExecutor();

    @Override public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        long id = intent.getLongExtra("smsId", -1);
        int part = intent.getIntExtra("part", -1);
        if (id < 1 || part < 0) return;
        boolean successful = getResultCode() == Activity.RESULT_OK;
        PendingResult result = goAsync();
        RESULTS.execute(() -> {
            try {
                BridgeStore.recordSmsResult(CommandJournal.get(context), id, part, successful, null);
            } catch (RuntimeException failure) {
                android.util.Log.e("SimBridgeSMS", "Could not persist modem result", failure);
            } finally { result.finish(); }
        });
    }
}
