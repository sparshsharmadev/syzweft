package dev.syzweft.signingtest;

import android.content.Context;
import android.content.SharedPreferences;

// The standalone, direct-only APK has no Play services dependency.
final class PushDelivery {
    private static final String SERVICE = "dev.syzweft.signingtest.PushService";
    static SharedPreferences settings(Context context) {
        return context.getSharedPreferences("syzweft.delivery", Context.MODE_PRIVATE);
    }
    static boolean enabled(Context context) {
        long age = System.currentTimeMillis() - settings(context).getLong("registered", 0);
        if (age < 0 || age >= 60L * 86400000) return false;
        try {
            Class.forName(SERVICE, false, context.getClassLoader());
            return true;
        } catch (ClassNotFoundException ignored) { return false; }
    }
    static void connect(Context context) {
        try {
            Class.forName(SERVICE).getDeclaredMethod("connect", Context.class)
                .invoke(null, context.getApplicationContext());
        } catch (ReflectiveOperationException ignored) { /* Direct build. */ }
    }
}
