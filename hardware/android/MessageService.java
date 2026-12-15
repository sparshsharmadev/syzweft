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
    private static final String CALL_CHANNEL = "syzweft_incoming_calls";
    private static final int CONNECTION_ID = 1001;
    private static final int MESSAGE_ID = 1002;
    private static final int CALL_ID = 1003;
    private static final int CALL_NOTICE = 4;
    private static volatile boolean chatVisible;
    private static volatile WeakReference<ChatActivity> foreground = new WeakReference<>(null);
    private static final String DECLINE = "dev.syzweft.decline";
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile String ringing = "";

    private volatile boolean running;
    private Thread worker;
    private final AtomicBoolean routeChanged = new AtomicBoolean();
    private final ConnectivityManager.NetworkCallback routes = new ConnectivityManager.NetworkCallback() {
        @Override public void onAvailable(Network network) {
            routeChanged.set(true);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(
            CONNECTION_CHANNEL, "Background connection", NotificationManager.IMPORTANCE_LOW));
        manager.createNotificationChannel(new NotificationChannel(
            MESSAGE_CHANNEL, "Messages and file offers", NotificationManager.IMPORTANCE_DEFAULT));
        NotificationChannel calls = new NotificationChannel(
            CALL_CHANNEL, "Incoming calls", NotificationManager.IMPORTANCE_HIGH);
        calls.setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
            new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build());
        calls.enableVibration(true);
        manager.createNotificationChannel(calls);
        Notification ongoing = notification(CONNECTION_CHANNEL, "Receiving in the background")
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
        if (intent != null && DECLINE.equals(intent.getAction())) {
            String expected = intent.getStringExtra("call");
            if (ringing.equals(expected)) {
                getSystemService(NotificationManager.class).cancel(CALL_ID);
                new Thread(() -> {
                    JSONObject invite = incomingCall();
                    if (invite == null || !expected.equals(invite.optString("call"))) return;
                    try {
                        if (invite.optBoolean("locked")) {
                            NativeTransfer.chatMailboxPoll(expected, false);
                            return;
                        }
                        JSONObject leave = new JSONObject().put("action","call_send")
                            .put("to",invite.getString("from")).put("call",expected)
                            .put("group",invite.opt("group")).put("revision",invite.getLong("revision"))
                            .put("signal",new JSONObject().put("kind","leave"));
                        NativeTransfer.chatAction(leave.toString());
                    } catch (Exception ignored) { /* Expired or disconnected. */ }
                },"Decline call").start();
            }
        }
        return START_STICKY;
    }

    @Override public void onTaskRemoved(Intent intent) {
        chatVisible = false;
        foreground.clear();
        ChatActivity.lockAfterExit(getApplicationContext());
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
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.cancel(MESSAGE_ID);
        manager.cancel(CALL_ID);
        super.onDestroy();
    }

    static void setChatVisible(ChatActivity context, boolean visible) {
        foreground = new WeakReference<>(visible ? context : null);
        chatVisible = visible;
        if (visible) {
            NotificationManager manager = context.getSystemService(NotificationManager.class);
            manager.cancel(MESSAGE_ID);
        }
    }

    private void receiveNotices() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        try {
            boolean wasLocked = false;
            if (DeliveryKey.configured(this)) DeliveryKey.start(this, false);
            while (running && !Thread.currentThread().isInterrupted()) {
                if (routeChanged.getAndSet(false)) {
                    NativeTransfer.chatMailboxPoll("", true);
                    try {
                        NativeTransfer.chatAction("{\"action\":\"network_changed\"}");
                    } catch (RuntimeException locked) { /* Unlocking opens a fresh connection. */ }
                }
                int notice = NativeTransfer.chatWaitNotice();
                if (!running) break;
                // Peeking never drains SDP, offers or hang-ups needed by the call screen.
                JSONObject invite = incomingCall();
                String next = invite == null ? "" : invite.optString("call");
                boolean locked = invite != null && invite.optBoolean("locked");
                if (!next.equals(ringing) || locked != wasLocked) {
                    wasLocked = locked;
                    ringing = next;
                    manager.cancel(CALL_ID);
                    if (!next.isEmpty()) main.post(() -> announce(invite,next));
                }
                if (notice == 0) {
                    Thread.sleep(300);
                } else if (notice != CALL_NOTICE && running && (!chatVisible || notice == 5) && canNotify()) {
                    String body = notice == 5 ? "New message · Unlock to read" : notice == 3 ? "New group conversation"
                        : notice == 2 ? "New file offer" : "New message";
                    Notification incoming = notification(MESSAGE_CHANNEL, body)
                        .setCategory(Notification.CATEGORY_MESSAGE).setAutoCancel(true).build();
                    manager.notify(MESSAGE_ID, incoming);
                    if ((chatVisible && notice != 5) || !running) manager.cancel(MESSAGE_ID);
                }
            }
        } catch (InterruptedException stop) {
            Thread.currentThread().interrupt();
        }
    }

    private void announce(JSONObject invite,String id) {
        if (!running || !id.equals(ringing)) return;
        JSONObject signal = invite.optJSONObject("signal");
        boolean video = signal != null && signal.optBoolean("video");
        boolean locked = invite.optBoolean("locked");
        Intent view = locked ? new Intent(this, ChatActivity.class)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP)
            : callIntent(id,video,false);
        ChatActivity active = foreground.get();
        if (!locked && active != null && active.hasWindowFocus() && !active.isFinishing() && !active.isDestroyed()) {
            active.startActivity(view);
            return;
        }
        if (!canNotify()) return;
        int flags = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent open = PendingIntent.getActivity(this,1,view,flags);
        PendingIntent answer = locked ? open : PendingIntent.getActivity(this,2,callIntent(id,video,true),flags);
        Intent reject = new Intent(this,MessageService.class).setAction(DECLINE)
            .setIdentifier(id).putExtra("call",id);
        PendingIntent decline = PendingIntent.getService(this,3,reject,flags);

        Notification incoming = notification(CALL_CHANNEL,video ? "Incoming video call" : "Incoming voice call")
            .setSmallIcon(android.R.drawable.stat_sys_phone_call)
            .setCategory(Notification.CATEGORY_CALL)
            .setPriority(Notification.PRIORITY_MAX)
            .setContentTitle(invite.optString("label","Syzweft"))
            .addAction(new Notification.Action.Builder(null,locked ? "Silence" : "Decline",decline).build())
            .addAction(new Notification.Action.Builder(null,locked ? "Unlock to answer" : "Accept",answer).build())
            .setContentIntent(open).setTimeoutAfter(45000).setAutoCancel(true).build();
        incoming.flags |= Notification.FLAG_INSISTENT;
        try { getSystemService(NotificationManager.class).notify(CALL_ID,incoming); }
        catch (SecurityException | IllegalArgumentException rejected) {
            android.util.Log.w("Syzweft","Incoming call notification unavailable",rejected);
        }
    }

    private Intent callIntent(String id,boolean video,boolean accept) {
        return new Intent(this,MediaActivity.class).setIdentifier(id)
            .putExtra("call",id).putExtra("video",video).putExtra("accept",accept);
    }

    static void silence(Context context) {
        context.getSystemService(NotificationManager.class).cancel(CALL_ID);
    }

    private JSONObject incomingCall() {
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

    private Notification.Builder notification(String channel, String body) {
        Intent openChat = new Intent(this, ChatActivity.class)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent open = PendingIntent.getActivity(this, 0, openChat,
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, channel)
            .setSmallIcon(android.R.drawable.ic_dialog_email)
            .setContentTitle("Syzweft")
            .setContentText(body)
            .setContentIntent(open)
            .setVisibility(Notification.VISIBILITY_PRIVATE);
    }
}
