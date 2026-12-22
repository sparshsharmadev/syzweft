package dev.syzweft.signingtest;

import android.app.NotificationManager;
import android.app.job.*;
import android.content.ComponentName;
import android.content.Context;
import android.os.PersistableBundle;
import java.io.File;
import java.util.Arrays;
import org.json.JSONObject;

/** Upgrade an already visible alert without opening the main app or polling. */
public final class PreviewJob extends JobService {
    static void schedule(Context c, String source, String target) {
        if (!source.matches("[0-9a-f]{64}")) return;
        PersistableBundle extras = new PersistableBundle();
        extras.putString("source",source);
        extras.putString("target",target);
        JobInfo job = new JobInfo.Builder(5000 + Math.floorMod(source.hashCode(),32),
            new ComponentName(c, PreviewJob.class)).setExtras(extras)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setExpedited(true).build();
        try { c.getSystemService(JobScheduler.class).schedule(job); }
        catch (RuntimeException unavailable) { /* Keep the sender-only alert. */ }
    }
    private final java.util.Set<JobParameters> running = java.util.concurrent.ConcurrentHashMap.newKeySet();
    @Override public boolean onStartJob(JobParameters job) {
        running.add(job);
        new Thread(() -> {
            byte[] key = null;
            try {
                String target = job.getExtras().getString("target","");
                String token = PushDelivery.settings(this).getString("token","");
                if (!MessageService.previews(this) || token.isEmpty()) return;
                NativeTransfer.initialize(getApplicationContext());
                key = DeviceSession.unwrap(this);
                String raw = NativeTransfer.chatPushPreview(new File(getFilesDir(),"transfer-state").getPath(),
                    key, token, job.getExtras().getString("source"));
                if (raw == null || raw.equals("null")) return;
                JSONObject preview = new JSONObject(raw);
                NotificationManager manager = getSystemService(NotificationManager.class);
                if (!running.contains(job) || !MessageService.previews(this)) return;
                for (android.service.notification.StatusBarNotification n : manager.getActiveNotifications()) {
                    if (n.getId() != MessageService.MESSAGE_ID || !target.equals(n.getTag()==null ? "" : n.getTag())) continue;
                    MessageService.notifyMessage(this, MessageService.channels(manager),
                        preview.getString("body"),target,false,preview.getString("title"),preview.optJSONArray("lines"));
                    break;
                }
            } catch (Exception unavailable) { /* Live receiver or expired alert. */ }
            finally {
                if (key != null) Arrays.fill(key,(byte)0);
                if (running.remove(job)) jobFinished(job,false);
            }
        },"Syzweft preview").start();
        return true;
    }
    @Override public boolean onStopJob(JobParameters job) { running.remove(job); return false; }
}
