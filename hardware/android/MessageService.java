package dev.syzweft.signingtest;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;

import android.os.Handler;
import android.os.Looper;
import java.lang.ref.WeakReference;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.RingtoneManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.os.Build;
import android.os.IBinder;

import org.json.JSONException;
import org.json.JSONObject;
import java.util.concurrent.atomic.AtomicBoolean;

public final class MessageService extends Service {
    private static final String CONNECTION_CHANNEL = "syzweft_connection";
    private static final String MESSAGE_CHANNEL = "syzweft_messages";
    static final String CALL_CHANNEL = "syzweft_incoming_calls";
    private static final int CONNECTION_ID = 1001;
    static final int MESSAGE_ID = 1002;
    static final int CALL_ID = 1003;
    private String liveChannel;
    private static volatile WeakReference<ChatActivity> foreground = new WeakReference<>(null);

    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile String ringing = "";
    private long missingSince;

    private volatile boolean running;
    private boolean receiverReady;
    private Thread worker;
    private final AtomicBoolean routeChanged = new AtomicBoolean();
    private final ConnectivityManager.NetworkCallback routes = new ConnectivityManager.NetworkCallback() {
        @Override public void onAvailable(Network network) {
            routeChanged.set(true);
        }
    };

    static String channels(NotificationManager manager) {
        String liveChannel = "syzweft_live_messages";
        manager.createNotificationChannel(new NotificationChannel(
            CONNECTION_CHANNEL, "Background connection", NotificationManager.IMPORTANCE_LOW));
        NotificationChannel previous = manager.getNotificationChannel(MESSAGE_CHANNEL);
        // Keep explicit sound, mute and priority choices from older installations.
        if (previous != null && (previous.hasUserSetImportance() || previous.hasUserSetSound()
                || previous.getImportance() != NotificationManager.IMPORTANCE_DEFAULT)) {
            liveChannel = MESSAGE_CHANNEL;
        } else {
            NotificationChannel messages = new NotificationChannel(
                liveChannel, "Incoming messages and files", NotificationManager.IMPORTANCE_HIGH);
            messages.enableVibration(true);
            manager.createNotificationChannel(messages);
        }
        NotificationChannel calls = new NotificationChannel(
            CALL_CHANNEL, "Incoming calls", NotificationManager.IMPORTANCE_HIGH);
        calls.setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
            new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build());
        calls.enableVibration(true);
        manager.createNotificationChannel(calls);
        return liveChannel;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager manager = getSystemService(NotificationManager.class);
        liveChannel = channels(manager);
        Notification ongoing = notification(this, CONNECTION_CHANNEL, "Receiving in the background")
            .setOngoing(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .build();
        int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
            ? ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING : 0;
        startForeground(CONNECTION_ID, ongoing, type);

        getSystemService(ConnectivityManager.class).registerDefaultNetworkCallback(routes);
        NativeTransfer.initialize(getApplicationContext());
        running = true;
        worker = new Thread(this::receiveNotices, "Syzweft notifications");
        worker.start();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override public void onTaskRemoved(Intent intent) {
        if (intent != null && intent.getComponent() != null &&
                (IncomingCallActivity.class.getName().equals(intent.getComponent().getClassName())
                 || MediaActivity.class.getName().equals(intent.getComponent().getClassName()))) return;
        foreground.clear();
        ChatActivity.backgroundAfterExit(getApplicationContext());
        if (PushDelivery.enabled(this)) stopSelf();
        else routeChanged.set(true);
        super.onTaskRemoved(intent);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        running = false;
        if (worker != null) worker.interrupt();
        getSystemService(ConnectivityManager.class).unregisterNetworkCallback(routes);
        super.onDestroy();
    }

    static void setChatVisible(ChatActivity context, boolean visible) {
        foreground = new WeakReference<>(visible ? context : null);
        if (visible) {
            NotificationManager manager = context.getSystemService(NotificationManager.class);
            manager.cancel(MESSAGE_ID);
            String target = context.visibleChat();
            if (!target.isEmpty()) manager.cancel(target, MESSAGE_ID);
        }
    }

    private void receiveNotices() {
        boolean wasLocked = false;
        long retryAt = 0;
        while (running && !Thread.currentThread().isInterrupted()) {
            try {
                boolean changed = routeChanged.getAndSet(false);
                if (!receiverReady && (changed || android.os.SystemClock.elapsedRealtime() >= retryAt)) {
                    retryAt = android.os.SystemClock.elapsedRealtime() + 30000;
                    receiverReady = DeliveryKey.configured(this) && DeliveryKey.start(this, false);
                }
                if (changed) {
                    NativeTransfer.chatMailboxPoll("", true);
                    try {
                        NativeTransfer.chatAction("{\"action\":\"network_changed\"}");
                    } catch (RuntimeException locked) { /* Unlocking opens a fresh connection. */ }
                }
                String raw = NativeTransfer.chatWaitNotice();
                if (!running) break;
                // Peeking never drains SDP, offers or hang-ups needed by the call screen.
                JSONObject invite = incomingCall();
                String next = invite == null ? "" : invite.optString("call");
                boolean locked = invite != null && invite.optBoolean("locked");
                if (!next.isEmpty()) {
                    missingSince = 0;
                    if (!next.equals(ringing) || locked != wasLocked) {
                        wasLocked = locked;
                        ringing = next;
                        main.post(() -> announce(invite,next));
                    }
                } else if (!ringing.isEmpty()) {
                    // A chat session can briefly disappear during mailbox handoff.
                    long now = android.os.SystemClock.elapsedRealtime();
                    if (missingSince == 0) missingSince = now;
                    else if (now - missingSince >= 1200) {
                        String ended = ringing;
                        ringing = "";
                        missingSince = 0;
                        IncomingCallActivity.dismiss(this, ended);
                    }
                }
                if (raw == null) {
                    Thread.sleep(300);
                } else {
                    JSONObject event = new JSONObject(raw);
                    String kind = event.getString("kind");
                    String target = event.optString("target");
                    if (!"call".equals(kind)) main.post(() -> showMessage(kind, target, event));
                }
            } catch (InterruptedException stop) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException | JSONException unavailable) {
                android.util.Log.w("Syzweft", "Retrying notification listener");
                android.os.SystemClock.sleep(1000);
            }
        }
    }

    private void showMessage(String kind, String target, JSONObject event) {
        if (!running || !canNotify()) return;
        ChatActivity active = foreground.get();
        if (!target.isEmpty() && active != null && target.equals(active.visibleChat())) return;
        String body = "locked".equals(kind) ? "New message · Unlock to read"
            : "group".equals(kind) ? "New group conversation"
            : "file".equals(kind) ? "New file offer" : "New message";
        String text = event.optString("body");
        notifyMessage(this, liveChannel, text.isEmpty() ? body : text, target, false, event.optString("title"), event.optJSONArray("lines"));
    }

    static android.graphics.Bitmap logo(Context c) {
        return android.graphics.BitmapFactory.decodeResource(c.getResources(), R.drawable.syzweft_notification);
    }
    static synchronized void clearPreviews(Context c) {
        NotificationManager manager = c.getSystemService(NotificationManager.class);
        hints.clear();
        for (android.service.notification.StatusBarNotification n : manager.getActiveNotifications()) {
            if (n.getId() == MESSAGE_ID) manager.cancel(n.getTag(), MESSAGE_ID);
        }
    }
    static boolean previews(Context c) {
        return DeviceSession.available(c) && c.getSharedPreferences("alerts",MODE_PRIVATE).getBoolean("preview",true);
    }
    private static final java.util.Map<String, Long> hints = new java.util.HashMap<>();
    static void notifyMessage(Context c, String channel, String body, String target, boolean hint) {
        notifyMessage(c,channel,body,target,hint,"");
    }

    static void notifyMessage(Context c, String channel, String body, String target, boolean hint, String title) {
        notifyMessage(c, channel, body, target, hint, title, null);
    }

    static synchronized void notifyMessage(Context c, String channel, String body, String target, boolean hint,
                                            String title, org.json.JSONArray lines) {
        long now = android.os.SystemClock.elapsedRealtime();
        hints.entrySet().removeIf(e -> now - e.getValue() > 20000);
        boolean replace = !hint && hints.remove(target) != null;
        if (hint) hints.put(target, now);
        boolean visible = previews(c);
        if (!visible) { body = "New message"; title = "Syzweft"; lines = null; }
        // A wakeup can arrive after a live delivery. Never erase its decrypted lines.
        if (hint && visible && !target.isEmpty()) {
            for (android.service.notification.StatusBarNotification n :
                    c.getSystemService(NotificationManager.class).getActiveNotifications()) {
                if (n.getId() == MESSAGE_ID && target.equals(n.getTag())
                        && n.getNotification().extras.getBoolean("syzweft.preview")) return;
            }
        }
        if (title.isEmpty()) title = "Syzweft";
        Notification.Builder builder = notification(c, channel, body)
            .setContentTitle(title).setLargeIcon(logo(c))
            .setCategory(Notification.CATEGORY_MESSAGE).setAutoCancel(true)
            .setOnlyAlertOnce(replace)
            .setVisibility(visible ? Notification.VISIBILITY_PUBLIC : Notification.VISIBILITY_PRIVATE);
        if (visible && lines != null && lines.length() > 0) {
            builder.getExtras().putBoolean("syzweft.preview", true);
        }
        if (lines != null && lines.length() > 1) {
            int count = Math.min(6, lines.length());
            Notification.InboxStyle inbox = new Notification.InboxStyle();
            for (int i = lines.length() - count; i < lines.length(); ++i) inbox.addLine(lines.optString(i));
            builder.setNumber(count).setSubText(count + " messages").setStyle(inbox);
        } else {
            builder.setStyle(new Notification.BigTextStyle().bigText(body));
        }
        if (!target.isEmpty()) {
            Intent view = new Intent(c, ChatActivity.class).setIdentifier(target)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra("open_chat", target);
            builder.setContentIntent(PendingIntent.getActivity(c, 4, view,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
        }
        try {
            c.getSystemService(NotificationManager.class).notify(
                target.isEmpty() ? null : target, MESSAGE_ID, builder.build());
        } catch (SecurityException | IllegalArgumentException rejected) {
            android.util.Log.w("Syzweft", "Message notification unavailable");
        }
    }

    private void announce(JSONObject invite,String id) {
        if (!running || !id.equals(ringing) || MediaActivity.present) return;
        ChatActivity active = foreground.get();
        boolean inApp = active != null && active.hasWindowFocus() && !active.isFinishing()
            && !active.isDestroyed() && getSystemService(android.os.PowerManager.class).isInteractive()
            && !getSystemService(android.app.KeyguardManager.class).isKeyguardLocked();
        // The media screen consumes the invitation and silences alerts. Only
        // enter it after acceptance, even when the chat is already visible.
        IncomingCallActivity.alert(inApp ? active : this, invite);
    }

    static void silence(Context context) {
        context.getSystemService(NotificationManager.class).cancel(CALL_ID);
    }

    static JSONObject incomingCall() {
        try {
            String locked = NativeTransfer.chatMailboxPoll("", false);
            if (!"null".equals(locked)) return new JSONObject(locked);
            String response = NativeTransfer.chatAction("{\"action\":\"incoming_call\"}");
            return "null".equals(response) ? null : new JSONObject(response);
        } catch (RuntimeException | JSONException unavailable) {
            return null;
        }
    }

    private boolean canNotify() {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU
            || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
    }

    private static Notification.Builder notification(Context c, String channel, String body) {
        Intent openChat = new Intent(c, ChatActivity.class)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent open = PendingIntent.getActivity(c, 0, openChat,
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(c, channel)
            .setSmallIcon(R.drawable.syzweft_mark).setColor(0xffadcbff)
            .setContentTitle("Syzweft")
            .setContentText(body)
            .setContentIntent(open)
            .setVisibility(Notification.VISIBILITY_PRIVATE);
    }
}
