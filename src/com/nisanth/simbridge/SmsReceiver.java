package com.nisanth.simbridge;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.telephony.SmsMessage;

public class SmsReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        // Guard: only fire on the Gateway phone
        if (!"gateway".equals(BridgeStore.getMode(context))) return;

        if (intent == null || !"android.provider.Telephony.SMS_RECEIVED".equals(intent.getAction())) {
            return;
        }
        Bundle bundle = intent.getExtras();
        if (bundle == null) return;
        Object[] pdus   = (Object[]) bundle.get("pdus");
        String   format = bundle.getString("format");
        if (pdus == null || pdus.length == 0) return;

        // Try to read subscription slot (Dual-SIM)
        int simSlot = -1;
        try {
            if (bundle.containsKey("slot")) simSlot = bundle.getInt("slot", -1);
        } catch (Exception ignored) {}

        String        from = null;
        StringBuilder body = new StringBuilder();
        long          ts   = System.currentTimeMillis();

        for (Object pdu : pdus) {
            if (!(pdu instanceof byte[])) continue;
            SmsMessage msg = SmsMessage.createFromPdu((byte[]) pdu, format);
            if (msg != null) {
                if (from == null) from = msg.getDisplayOriginatingAddress();
                if (msg.getMessageBody() != null) body.append(msg.getMessageBody());
                if (msg.getTimestampMillis() > 0) ts = msg.getTimestampMillis();
            }
        }
        if (body.length() > 0) {
            BridgeStore.addSms(from, body.toString(), ts, true, context, "in", "received", simSlot);
        }
    }
}
