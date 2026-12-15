package dev.syzweft.signingtest;

import android.app.Activity;
import android.graphics.*;
import android.media.MediaRecorder;
import android.os.*;
import android.util.Base64;
import android.view.*;
import android.widget.*;
import java.io.File;
import java.nio.file.Files;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import org.json.JSONObject;

final class InlineVoiceRecorder {
    private final Activity host;
    private final Runnable restore;
    private final LinearLayout composer;
    private final Executor worker;
    private final Consumer<String> feedback;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private MediaRecorder recorder;
    private File scratch;
    private LinearLayout controls;
    private TextView time;
    private Wave wave;
    private long started;
    private String target;

    InlineVoiceRecorder(Activity host, LinearLayout composer, Executor worker, Consumer<String> feedback, Runnable restore) {
        this.restore = restore;
        this.host = host;
        this.composer = composer;
        this.worker = worker;
        this.feedback = feedback;
    }

    static String duration(int ms) {
        int sec = ms/1000;
        return sec/60 + ":" + (sec%60 < 10 ? "0" : "") + sec%60;
    }

    void begin(String peer) {
        if (recorder != null || peer.isEmpty()) return;
        target = peer;
        try {
            scratch = MediaCache.temporary(host,".m4a");
            recorder = new MediaRecorder(host);
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC);
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            recorder.setAudioSamplingRate(44100);
            recorder.setAudioEncodingBitRate(48000);
            recorder.setOutputFile(scratch);
            recorder.setOnErrorListener((source, what, extra) -> {
                if (recorder == source) { cancel(); feedback.accept("Microphone stopped. Try again."); }
            });
            recorder.prepare();
            recorder.start();
            started = SystemClock.elapsedRealtime();
            for (int i=0;i<composer.getChildCount();i++) composer.getChildAt(i).setVisibility(View.GONE);
            controls = new LinearLayout(host);
            controls.setGravity(Gravity.CENTER_VERTICAL);
            int padH = ChatChrome.dp(host, 6), padV = ChatChrome.dp(host, 5);
            controls.setPadding(padH, padV, padH, padV);
            controls.setBackground(ChatChrome.weightedPill(host, host.getColor(R.color.chat_field),
                host.getColor(R.color.chat_divider), 24, false));
            composer.addView(controls,new LinearLayout.LayoutParams(-1,-2));
            Button cancel = new Button(host);
            cancel.setText("Cancel");
            cancel.setAllCaps(false);
            cancel.setStateListAnimator(null);
            cancel.setTextSize(13);
            cancel.setTypeface(Typeface.DEFAULT_BOLD);
            cancel.setTextColor(host.getColor(R.color.chat_ink));
            cancel.setMinWidth(0);
            cancel.setMinimumWidth(0);
            cancel.setMinHeight(ChatChrome.dp(host, 36));
            cancel.setMinimumHeight(ChatChrome.dp(host, 36));
            cancel.setPadding(ChatChrome.dp(host, 14), 0, ChatChrome.dp(host, 14), 0);
            cancel.setBackground(ChatChrome.weightedPill(host, host.getColor(R.color.chat_surface),
                host.getColor(R.color.chat_divider), 99, false));
            ChatChrome.springPress(cancel);
            cancel.setOnClickListener(v -> cancel());
            controls.addView(cancel);
            time = new TextView(host);
            time.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            time.setTextColor(host.getColor(R.color.chat_error));
            time.setPadding(ChatChrome.dp(host, 10), 0, ChatChrome.dp(host, 8), 0);
            controls.addView(time);
            wave = new Wave();
            controls.addView(wave,new LinearLayout.LayoutParams(0, ChatChrome.dp(host, 34), 1));
            Button send = new Button(host);
            send.setAllCaps(false);
            send.setStateListAnimator(null);
            send.setText("Send");
            send.setTextSize(13);
            send.setTypeface(Typeface.DEFAULT_BOLD);
            send.setTextColor(host.getColor(R.color.chat_on_primary));
            send.setMinWidth(0);
            send.setMinimumWidth(0);
            send.setMinHeight(ChatChrome.dp(host, 36));
            send.setMinimumHeight(ChatChrome.dp(host, 36));
            send.setPadding(ChatChrome.dp(host, 16), 0, ChatChrome.dp(host, 16), 0);
            send.setBackground(ChatChrome.weightedPill(host, host.getColor(R.color.chat_primary), Color.TRANSPARENT, 99, true));
            ChatChrome.springPress(send);
            send.setOnClickListener(v -> finish(true));
            controls.addView(send);
            ChatChrome.springPop(controls);
            tick.run();
        } catch (Exception e) {
            cancel();
            feedback.accept("Couldn’t record. Check microphone access and close other recording apps.");
        }
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (recorder == null) return;
            int elapsed = (int)(SystemClock.elapsedRealtime()-started);
            time.setText("● " + duration(Math.min(120000,elapsed)));
            try {
                if (elapsed >= 120000) {
                    recorder.pause();
                    return;
                }
                wave.push(recorder.getMaxAmplitude());
                handler.postDelayed(this,90);
            } catch (RuntimeException failed) { cancel(); feedback.accept("Recording interrupted."); }
        }
    };

    void cancel() { finish(false); }

    private void finish(boolean send) {
        handler.removeCallbacks(tick);
        final File file = scratch;
        final String chat = target;
        final int elapsed = (int)Math.min(120000,SystemClock.elapsedRealtime()-started);
        scratch = null;
        if (controls != null) {
            composer.removeView(controls);
            controls = null;
            for (int i=0;i<composer.getChildCount();i++) composer.getChildAt(i).setVisibility(View.VISIBLE);
            restore.run();
        }
        if (recorder != null) {
            try { recorder.stop(); }
            catch (RuntimeException error) {
                if (send) feedback.accept("Hold the recording a little longer.");
                send = false;
            } finally { recorder.release(); recorder = null; }
        }
        if (file == null) return;
        if (!send) { file.delete(); return; }
        worker.execute(() -> {
            try {
                if (file.length() == 0 || file.length() > 1250000) throw new Exception("Try a shorter note.");
                String bytes = Base64.encodeToString(Files.readAllBytes(file.toPath()),Base64.NO_WRAP);
                JSONObject note = new JSONObject().put("format","mp4").put("duration_ms",Math.max(1,elapsed));
                NativeTransfer.chatAction(new JSONObject().put("action","voice_send").put("target",chat)
                    .put("note",note).put("data",bytes).toString());
            } catch (Exception e) {
                handler.post(() -> feedback.accept("Note wasn’t sent. " + e.getMessage()));
            } finally { file.delete(); }
        });
    }

    private final class Wave extends View {
        final float[] levels = new float[22];
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        Wave() { super(host); paint.setColor(host.getColor(R.color.chat_sub)); paint.setStrokeCap(Paint.Cap.ROUND); }
        void push(int amplitude) {
            System.arraycopy(levels,1,levels,0,levels.length-1);
            levels[levels.length-1] = (float)Math.sqrt(amplitude/32768f);
            invalidate();
        }
        @Override protected void onDraw(Canvas c) {
            float step = getWidth()/(float)levels.length, y = getHeight()/2f;
            paint.setStrokeWidth(step*.55f);
            for (int i=0;i<levels.length;i++) {
                float h = (0.08f + levels[i]*.72f)*y;
                c.drawLine(i*step,y-h,i*step,y+h,paint);
            }
        }
    }
}
