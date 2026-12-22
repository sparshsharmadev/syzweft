package dev.syzweft.signingtest;

import android.app.*;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.IBinder;

/** Only present during a call. Tapping the notification resumes the existing WebRTC view. */
public final class ActiveCallService extends Service {
    private static final String CHANNEL = "syzweft_active_call";
    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || !MediaActivity.present) {
            stopSelf();
            return START_NOT_STICKY;
        }
        boolean camera = intent.getBooleanExtra("camera",false);
        NotificationManager manager = getSystemService(NotificationManager.class);
        NotificationChannel channel = new NotificationChannel(CHANNEL,"Active call",NotificationManager.IMPORTANCE_LOW);
        channel.setSound(null,null);
        manager.createNotificationChannel(channel);
        Intent view = new Intent(this,MediaActivity.class)
            .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent restore = PendingIntent.getActivity(this,11,view,PendingIntent.FLAG_IMMUTABLE);
        String title = intent.getStringExtra("name");
        Notification notification = new Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.syzweft_mark).setLargeIcon(MessageService.logo(this))
            .setCategory(Notification.CATEGORY_CALL).setOngoing(true).setOnlyAlertOnce(true)
            .setContentTitle(MessageService.previews(this) && title != null && !title.isEmpty() ? title : "Syzweft")
            .setContentText("Tap to return to call").setContentIntent(restore)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE).build();
        int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
        if (camera) type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA;
        try { startForeground(1004, notification, type); }
        catch (SecurityException restricted) { stopSelf(); }
        return START_NOT_STICKY;
    }
}
