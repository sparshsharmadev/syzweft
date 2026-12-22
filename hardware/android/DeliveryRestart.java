package dev.syzweft.signingtest;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Resume only after Android has unlocked credential-protected storage. */
public final class DeliveryRestart extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        if ((!Intent.ACTION_BOOT_COMPLETED.equals(action) && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action))
                || PushDelivery.enabled(context) || !DeliveryKey.configured(context)) return;
        try {
            context.startForegroundService(new Intent(context, MessageService.class));
        } catch (IllegalStateException | SecurityException restricted) {
            android.util.Log.w("Syzweft", "Background start restricted until next launch");
        }
    }
}
