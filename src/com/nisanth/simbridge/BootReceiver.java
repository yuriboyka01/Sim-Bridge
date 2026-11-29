package com.nisanth.simbridge;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !"android.intent.action.QUICKBOOT_POWERON".equals(action)) {
            return;
        }
        try {
            String mode = BridgeStore.getMode(context);
            if ("gateway".equals(mode) && BridgeStore.getAutoBootGateway(context)) {
                context.startForegroundService(new Intent(context, GatewayService.class));
            } else if ("client".equals(mode) && BridgeStore.getAutoBootClient(context)) {
                context.startForegroundService(new Intent(context, ClientService.class));
            }
        } catch (Exception e) {
            // On API 31+, ForegroundServiceStartNotAllowedException can be thrown
            // from BOOT_COMPLETED when device is not fully interactive — silently ignore.
            if (Build.VERSION.SDK_INT >= 31
                    && e.getClass().getName().contains("ForegroundServiceStartNotAllowedException")) {
                // Cannot start FGS from boot on some API 31+ devices — ignore safely
                return;
            }
            // Any other exception: ignore to avoid crashing the boot receiver
        }
    }
}
