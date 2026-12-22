package dev.syzweft.signingtest;

import android.app.NotificationManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;

import com.google.firebase.messaging.FirebaseMessaging;
import com.google.firebase.messaging.FirebaseMessagingService;
import com.google.firebase.messaging.RemoteMessage;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONObject;

public final class PushService extends FirebaseMessagingService {
    private static final AtomicBoolean registering = new AtomicBoolean();
    private static volatile String latest;

    static void connect(Context app) {
        FirebaseMessaging.getInstance().getToken().addOnSuccessListener(token -> register(app, token));
    }

    @Override public void onNewToken(String token) {
        PushDelivery.settings(this).edit().remove("registered").remove("token").apply();
        register(getApplicationContext(), token);
    }

    private static void register(Context context, String token) {
        latest = token;
        if (!DeliveryKey.configured(context) || !registering.compareAndSet(false, true)) return;
        new Thread(() -> {
            try {
                // First sign-in may still be publishing the encrypted mailbox.
                for (int wait : new int[]{0, 2500, 7500, 20000}) {
                    if (wait > 0) android.os.SystemClock.sleep(wait);
                    if (!token.equals(latest)) return;
                    try {
                        NativeTransfer.chatRegisterPush(token);
                        if (!token.equals(latest)) return;
                        PushDelivery.settings(context).edit().putString("token", token)
                            .putLong("registered", System.currentTimeMillis()).apply();
                        return;
                    } catch (RuntimeException unavailable) {
                        // A cached registration can belong to a previous sign-in.
                    }
                }
            } finally {
                registering.set(false);
                String pending = latest;
                if (!token.equals(pending)) register(context, pending);
            }
        }, "Syzweft push registration").start();
    }

    @Override public void onMessageReceived(RemoteMessage message) {
        Map<String,String> data = message.getData();
        SharedPreferences prefs = PushDelivery.settings(this);
        String token = prefs.getString("token", "");
        if (token.isEmpty() || !DeliveryKey.configured(this)) return;
        NativeTransfer.initialize(getApplicationContext());
        synchronized (DeliveryKey.class) {
            if (!DeliveryKey.start(this, false)) return;
            try {
                byte[] wire = new byte[0];
                if (data.containsKey("packet")) {
                    byte[] body = data.get("packet").getBytes(StandardCharsets.UTF_8);
                    byte[] sig = Base64.decode(data.getOrDefault("sig",""), Base64.DEFAULT);
                    if (sig.length != 64 || body.length > 3680) return;
                    wire = java.util.Arrays.copyOf(body, body.length + sig.length);
                    System.arraycopy(sig, 0, wire, body.length, sig.length);
                }
                JSONObject result = new JSONObject(NativeTransfer.chatPushEvent(token,
                    data.getOrDefault("inbox", ""), data.getOrDefault("source", ""), wire));
                String event = result.optString("event");
                if ("live".equals(event) || "silent".equals(event)) return;
                NotificationManager manager = getSystemService(NotificationManager.class);
                JSONObject ring = result.optJSONObject("ring");
                if ("end".equals(event)) {
                    String packet = data.getOrDefault("packet", "");
                    // The native receiver authenticated this exact payload.
                    String ended = new JSONObject(packet.substring(packet.indexOf(0)+1)).getJSONObject("kind").getString("End");
                    IncomingCallActivity.dismiss(this, ended);
                } else if ("message".equals(event)) {
                    if (!manager.areNotificationsEnabled()) return;
                    org.json.JSONArray sender = result.optJSONArray("sender");
                    String target = sender == null ? "" : sender.optString(0);
                    String name = sender == null ? "" : sender.optString(1);
                    MessageService.notifyMessage(this, MessageService.channels(manager), "New message", target, true, name);
                    if (result.optBoolean("cold") && MessageService.previews(this)) {
                        PreviewJob.schedule(this, data.getOrDefault("source",""), target);
                    }
                } else if (ring != null && !MediaActivity.present) {
                    IncomingCallActivity.alert(this, ring);
                }
            } catch (Exception invalid) {
                android.util.Log.w("Syzweft","Ignored unavailable push delivery");
            } finally {
                if (PushDelivery.enabled(this)) NativeTransfer.chatReceiverIdle();
            }
        }
    }
}
