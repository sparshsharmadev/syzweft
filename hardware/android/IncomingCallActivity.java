package dev.syzweft.signingtest;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.lang.ref.WeakReference;
import org.json.JSONObject;

/** An isolated lock-screen task. No chat history, camera or microphone while ringing. */
public final class IncomingCallActivity extends Activity {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static WeakReference<IncomingCallActivity> current = new WeakReference<>(null);
    private static final String ANSWER = "answer", DECLINE = "decline";
    // Replaying a sealed invitation when answering can wake the live
    // listener a second time. Never ring again for that same invitation.
    private static String handled;
    private static long handledUntil;
    private static String activeId = "";
    private static long activeUntil;
    private android.media.Ringtone tone;
    private String id;
    private boolean busy;
    private TextView status;
    private final Runnable timeout = () -> {
        if (!busy) { stopTone(); dismiss(this, id); finish(); }
    };

    static boolean allowed(Context c) {
        return android.os.Build.VERSION.SDK_INT < 34 ||
            c.getSystemService(NotificationManager.class).canUseFullScreenIntent();
    }

    private static PendingIntent intent(Context c, String id, boolean video, String action,
                                        String name, long expires, boolean locked) {
        Intent i = new Intent(c, IncomingCallActivity.class).setAction(action).setIdentifier(id)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra("call",id).putExtra("video",video).putExtra("locked",locked)
            .putExtra("name",name).putExtra("expires",expires);
        return PendingIntent.getActivity(c, 7, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private static synchronized void markHandled(String id) {
        handled = id;
        handledUntil = android.os.SystemClock.elapsedRealtime() + 45000;
    }

    static synchronized void alert(Context c, JSONObject invite) {
        String id = invite.optString("call");
        if (id.isEmpty() || (id.equals(handled) && android.os.SystemClock.elapsedRealtime() < handledUntil)) return;
        NotificationManager manager = c.getSystemService(NotificationManager.class);
        boolean foreground = c instanceof ChatActivity;
        if (!foreground && !manager.areNotificationsEnabled()) return;
        MessageService.channels(manager);
        boolean video = invite.optJSONObject("signal") != null && invite.optJSONObject("signal").optBoolean("video");
        boolean locked = invite.optBoolean("locked");
        String name = MessageService.previews(c) ? invite.optString("label","Syzweft") : "Syzweft";
        String body = video ? "Incoming video call" : "Incoming voice call";
        long now = System.currentTimeMillis();
        long expires = Math.min(now + 45000, invite.optLong("expires", now + 45000));
        if (expires <= now) return;
        if (id.equals(activeId) && activeUntil > now) return;
        activeId = id;
        activeUntil = expires;
        PendingIntent open = intent(c,id,video,"ring",name,expires,locked);
        PendingIntent answer = intent(c,id,video,ANSWER,name,expires,locked);
        PendingIntent decline = intent(c,id,video,DECLINE,name,expires,locked);
        Notification.Builder b = new Notification.Builder(c, MessageService.CALL_CHANNEL)
            .setSmallIcon(R.drawable.syzweft_mark).setLargeIcon(MessageService.logo(c))
            .setColor(0xffadcbff).setCategory(Notification.CATEGORY_CALL)
            .setVisibility(Notification.VISIBILITY_PUBLIC).setContentTitle(name).setContentText(body)
            .setPriority(Notification.PRIORITY_MAX).setContentIntent(open)
            .setOnlyAlertOnce(true).setOngoing(true).setTimeoutAfter(expires-now)
            .addAction(new Notification.Action.Builder(null,"Decline",decline).build())
            .addAction(new Notification.Action.Builder(null,
                locked && !DeviceSession.available(c) ? "Unlock to answer" : "Accept",answer).build());
        if (foreground) {
            try {
                c.startActivity(new Intent(c, IncomingCallActivity.class).setAction("ring").setIdentifier(id)
                    .putExtra("call",id).putExtra("video",video).putExtra("locked",locked)
                    .putExtra("name",name).putExtra("expires",expires).putExtra("localTone",true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP));
                // Keep the system controls available if the user leaves this screen.
                b.setGroup("active-ring").setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY);
            } catch (RuntimeException paused) { foreground = false; }
        }
        if (!manager.areNotificationsEnabled()) return;
        if (!foreground && allowed(c)) b.setFullScreenIntent(open,true);
        b.getExtras().putString("syzweft.call",id);
        Notification n = b.build();
        if (!foreground) n.flags |= Notification.FLAG_INSISTENT;
        try { manager.notify(MessageService.CALL_ID,n); }
        catch (SecurityException denied) {
            manager.notify(MessageService.CALL_ID,b.setFullScreenIntent(null,false).build());
        }
    }

    static synchronized void dismiss(Context c, String ended) {
        if (ended == null || ended.isEmpty()) return;
        if (ended.equals(activeId)) {
            activeId = "";
            MessageService.silence(c);
        } else if (activeId.isEmpty()) {
            // The process can be restarted between push delivery and hang-up.
            for (android.service.notification.StatusBarNotification n :
                    c.getSystemService(NotificationManager.class).getActiveNotifications()) {
                if (n.getId() == MessageService.CALL_ID &&
                    ended.equals(n.getNotification().extras.getString("syzweft.call"))) MessageService.silence(c);
            }
        }
        MAIN.post(() -> {
            IncomingCallActivity a = current.get();
            if (a != null && ended.equals(a.id) && !a.busy) { a.stopTone(); a.finish(); }
        });
    }

    private void startTone() {
        if (tone != null || busy || isFinishing()) return;
        NotificationManager nm = getSystemService(NotificationManager.class);
        android.app.NotificationChannel channel = nm.getNotificationChannel(MessageService.CALL_CHANNEL);
        android.media.AudioManager audio = getSystemService(android.media.AudioManager.class);
        if (channel == null || channel.getSound() == null || channel.getImportance() < NotificationManager.IMPORTANCE_DEFAULT
                || nm.getCurrentInterruptionFilter() != NotificationManager.INTERRUPTION_FILTER_ALL
                || audio.getRingerMode() != android.media.AudioManager.RINGER_MODE_NORMAL) return;
        try {
            tone = android.media.RingtoneManager.getRingtone(this, channel.getSound());
            if (tone == null) return;
            tone.setAudioAttributes(new android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build());
            tone.setLooping(true);
            tone.play();
        } catch (RuntimeException unavailable) { stopTone(); }
    }

    private void stopTone() {
        if (tone != null) { tone.stop(); tone = null; }
    }

    @Override public boolean onKeyDown(int key, android.view.KeyEvent event) {
        if (key == android.view.KeyEvent.KEYCODE_VOLUME_UP || key == android.view.KeyEvent.KEYCODE_VOLUME_DOWN) {
            stopTone();
        }
        return super.onKeyDown(key, event);
    }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        setShowWhenLocked(true);
        setTurnScreenOn(true);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON | WindowManager.LayoutParams.FLAG_SECURE);
        current = new WeakReference<>(this);
        display(getIntent());
    }
    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        if (!busy) {
            if (id != null && !id.equals(i.getStringExtra("call"))) stopTone();
            setIntent(i);
            display(i);
        }
    }
    private void display(Intent i) {
        id = i.getStringExtra("call");
        long left = i.getLongExtra("expires",0) - System.currentTimeMillis();
        if (id == null || left <= 0 || (id.equals(handled) && android.os.SystemClock.elapsedRealtime() < handledUntil)) {
            finish(); return;
        }
        MAIN.removeCallbacks(timeout);
        MAIN.postDelayed(timeout,left);
        boolean video = i.getBooleanExtra("video",false);
        LinearLayout page = new LinearLayout(this);
        page.setGravity(Gravity.CENTER);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setBackgroundColor(0xff000000);
        page.setPadding(dp(16),dp(36),dp(16),dp(32));
        ImageView mark = new ImageView(this);
        mark.setImageResource(R.drawable.syzweft_notification);
        mark.setContentDescription("Syzweft");
        page.addView(mark,dp(64),dp(64));
        page.addView(label("Syzweft",15,0xffcad8ef));
        page.addView(new View(this),new LinearLayout.LayoutParams(1,0,1));
        TextView name = label(i.getStringExtra("name"),30,0xffffffff);
        name.setMaxLines(2);
        page.addView(name);
        status = label(video ? "Incoming video call" : "Incoming voice call",16,0xffbbc2d1);
        status.setPadding(0,dp(10),0,0);
        page.addView(status);
        page.addView(new View(this),new LinearLayout.LayoutParams(1,0,2));
        LinearLayout buttons = new LinearLayout(this);
        buttons.setGravity(Gravity.CENTER);
        button(buttons,"Decline",R.drawable.chat_phone,0xffe54454,false);
        button(buttons,i.getBooleanExtra("locked",false) && !DeviceSession.available(this)
            ? "Unlock" : "Accept",video ? R.drawable.chat_video : R.drawable.chat_phone,0xff168654,true);
        page.addView(buttons,-1,-2);
        setContentView(page);
        if (ANSWER.equals(i.getAction()) || DECLINE.equals(i.getAction())) {
            respond(ANSWER.equals(i.getAction()));
        } else if (i.getBooleanExtra("localTone", false)) {
            startTone();
        } else {
            // Some devices stop the insistent system sound as soon as the
            // full-screen activity opens. Hand playback to the visible screen.
            NotificationManager nm = getSystemService(NotificationManager.class);
            for (android.service.notification.StatusBarNotification entry : nm.getActiveNotifications()) {
                Notification n = entry.getNotification();
                if (entry.getId() != MessageService.CALL_ID || !id.equals(n.extras.getString("syzweft.call"))) continue;
                if (nm.getCurrentInterruptionFilter() != NotificationManager.INTERRUPTION_FILTER_ALL) break;
                n.flags &= ~Notification.FLAG_INSISTENT;
                n.flags |= Notification.FLAG_ONLY_ALERT_ONCE;
                n.fullScreenIntent = null;
                try { nm.notify(MessageService.CALL_ID, n); } catch (RuntimeException unavailable) { break; }
                startTone();
                break;
            }
        }
    }
    private int dp(int n) { return Math.round(n*getResources().getDisplayMetrics().density); }
    private TextView label(String title,int size,int color) {
        TextView text = new TextView(this);
        text.setText(title);
        text.setTextSize(size);
        text.setTextColor(color);
        text.setGravity(Gravity.CENTER);
        return text;
    }
    private void button(LinearLayout row,String text,int icon,int color,boolean accept) {
        LinearLayout button = new LinearLayout(this);
        button.setGravity(Gravity.CENTER);
        button.setOrientation(LinearLayout.VERTICAL);
        ImageView image = new ImageView(this);
        image.setImageResource(icon);
        image.setColorFilter(0xffffffff);
        if (!accept) image.setRotation(135);
        image.setPadding(dp(20),dp(20),dp(20),dp(20));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(color);
        bg.setShape(GradientDrawable.OVAL);
        image.setBackground(bg);
        button.addView(image,dp(72),dp(72));
        TextView caption = label(text,15,0xffffffff);
        caption.setPadding(0,dp(12),0,dp(12));
        button.addView(caption);
        button.setOnClickListener(v -> respond(accept));
        row.addView(button,new LinearLayout.LayoutParams(0,-2,1));
    }

    private void respond(boolean accept) {
        if (busy) return;
        busy = true;
        MAIN.removeCallbacks(timeout);
        stopTone();
        markHandled(id);
        dismiss(this, id);
        status.setText(accept ? "Connecting…" : "Declining…");
        new Thread(() -> {
            boolean launch = false, unlock = false;
            try {
                NativeTransfer.initialize(getApplicationContext());
                synchronized (DeliveryKey.class) {
                    if (!DeliveryKey.start(this,false)) throw new IllegalStateException();
                    JSONObject invite = MessageService.incomingCall();
                    if (invite == null || !id.equals(invite.optString("call"))) return;
                    if (invite.optBoolean("locked")) {
                        if (!DeviceSession.resume(this,true)) {
                            if (!accept) NativeTransfer.chatMailboxPoll(id,false);
                            unlock = accept;
                            return;
                        }
                        if (!DeliveryKey.start(this,false)) return;
                        invite = MessageService.incomingCall();
                        if (invite == null || !id.equals(invite.optString("call")) || invite.optBoolean("locked")) return;
                    }
                    if (!accept) {
                        JSONObject leave = new JSONObject().put("action","call_send")
                            .put("to",invite.getString("from")).put("call",id)
                            .put("group",invite.opt("group")).put("revision",invite.getLong("revision"))
                            .put("signal",new JSONObject().put("kind","leave"));
                        NativeTransfer.chatAction(leave.toString());
                    } else launch = true;
                }
            } catch (Exception expired) {
                android.util.Log.w("Syzweft","Call no longer available");
            } finally {
                if (!launch) DeviceSession.endCall(this);
                final boolean join = launch, authenticate = unlock;
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed()) {
                        if (join) startActivity(new Intent(this,MediaActivity.class)
                            .putExtra("name", getIntent().getStringExtra("name"))
                            .putExtra("call",id).putExtra("accept",true).putExtra("resumeCall",true)
                            .putExtra("video",getIntent().getBooleanExtra("video",false)));
                        else if (authenticate) startActivity(new Intent(this,ChatActivity.class)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP));
                        finish();
                    } else if (join) new Thread(() -> DeviceSession.endCall(this)).start();
                });
            }
        },"Syzweft call action").start();
    }

    @Override protected void onDestroy() {
        MAIN.removeCallbacks(timeout);
        stopTone();
        if (current.get() == this) current.clear();
        super.onDestroy();
    }
}
