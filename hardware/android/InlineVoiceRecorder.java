package dev.syzweft.signingtest;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.File;
import java.nio.file.Files;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

/**
 * Pure-SDK inline voice recorder with real amplitude waveform bars, crimson recording indicator,
 * tabular duration counter, and dual tap-to-lock + hold-to-record lifecycle.
 */
final class InlineVoiceRecorder {
    private static final int MAX_DURATION_MS = 120_000;
    private static final int WARN_DURATION_MS = 110_000;
    private static final int MAX_BYTES = 1_250_000;
    private static final int SAMPLE_INTERVAL_MS = 60;

    private final Activity host;
    private final ViewGroup dockSlot;
    private final Executor worker;
    private final Consumer<String> feedback;
    private final Runnable onFinished;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private MediaRecorder recorder;
    private File scratch;
    private LinearLayout controls;
    private ImageView recordDot;
    private ObjectAnimator dotPulse;
    private TextView timeView;
    private TextView slideHint;
    private Wave wave;
    private long started;
    private String target;
    private boolean holdMode;

    InlineVoiceRecorder(Activity host, ViewGroup dockSlot, Executor worker,
            Consumer<String> feedback, Runnable onFinished) {
        this.host = host;
        this.dockSlot = dockSlot;
        this.worker = worker;
        this.feedback = feedback;
        this.onFinished = onFinished;
    }

    static String duration(int ms) {
        int sec = Math.max(0, ms) / 1000;
        return sec / 60 + ":" + (sec % 60 < 10 ? "0" : "") + sec % 60;
    }

    boolean isRecording() {
        return recorder != null;
    }

    void begin(String peer) {
        begin(peer, false);
    }

    void begin(String peer, boolean holdToRecord) {
        if (recorder != null || peer == null || peer.isEmpty()) return;
        target = peer;
        holdMode = holdToRecord;
        try {
            scratch = MediaCache.temporary(host, ".m4a");
            recorder = new MediaRecorder(host);
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC);
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            recorder.setAudioSamplingRate(44100);
            recorder.setAudioEncodingBitRate(48000);
            recorder.setOutputFile(scratch);
            recorder.setOnErrorListener((source, what, extra) -> {
                if (recorder == source) {
                    cancel();
                    feedback.accept("Microphone stopped. Try again.");
                }
            });
            recorder.prepare();
            recorder.start();
            started = SystemClock.elapsedRealtime();

            buildControls();
            SpringEngine.Haptics.gestureStart(dockSlot);
            tick.run();
        } catch (Exception e) {
            cancel();
            feedback.accept("Couldn’t record. Check microphone access and close other recording apps.");
        }
    }

    void setHoldMode(boolean hold) {
        holdMode = hold;
        if (slideHint != null) {
            slideHint.setVisibility(hold ? View.VISIBLE : View.GONE);
        }
    }

    void updateHoldDrag(float dragLeftPx) {
        if (slideHint == null || !holdMode) return;
        float frac = Math.max(0f, Math.min(1f, dragLeftPx / SyzweftDesign.dpF(host, 64)));
        slideHint.setAlpha(Math.max(0.25f, 1f - frac * 0.5f));
        slideHint.setText(frac >= 1f ? "Release to cancel" : "Slide left to cancel");
        slideHint.setTextColor(frac >= 1f ? SyzweftDesign.STATE_ERROR : SyzweftDesign.TEXT_SECONDARY);
    }

    void completeHold(boolean send) {
        if (recorder == null) return;
        finish(send);
    }

    private void buildControls() {
        for (int i = 0; i < dockSlot.getChildCount(); i++) {
            dockSlot.getChildAt(i).setVisibility(View.GONE);
        }
        controls = new LinearLayout(host);
        controls.setOrientation(LinearLayout.HORIZONTAL);
        controls.setGravity(Gravity.CENTER_VERTICAL);
        controls.setBackground(SyzweftDesign.surface(host, SyzweftDesign.SURFACE_ELEVATED, SyzweftDesign.RADIUS_LG));
        controls.setPadding(SyzweftDesign.dp(host, 6), SyzweftDesign.dp(host, 4),
            SyzweftDesign.dp(host, 6), SyzweftDesign.dp(host, 4));
        dockSlot.addView(controls, new ViewGroup.LayoutParams(-1, -2));

        ImageButton cancelBtn = new ImageButton(host);
        cancelBtn.setImageDrawable(SyzweftDesign.icon(host, R.drawable.chat_delete, SyzweftDesign.TEXT_SECONDARY));
        cancelBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        cancelBtn.setContentDescription("Cancel");
        cancelBtn.setBackground(SyzweftDesign.pressable(host, SyzweftDesign.SURFACE_HIGH, SyzweftDesign.RADIUS_FULL, false));
        SpringEngine.attachPress(cancelBtn);
        cancelBtn.setOnClickListener(v -> {
            SpringEngine.Haptics.tick(v);
            cancel();
        });
        controls.addView(cancelBtn, new LinearLayout.LayoutParams(
            SyzweftDesign.dp(host, 44), SyzweftDesign.dp(host, 44)));

        LinearLayout timerWrap = new LinearLayout(host);
        timerWrap.setOrientation(LinearLayout.HORIZONTAL);
        timerWrap.setGravity(Gravity.CENTER_VERTICAL);
        timerWrap.setPadding(SyzweftDesign.dp(host, 10), 0, SyzweftDesign.dp(host, 8), 0);

        recordDot = new ImageView(host);
        recordDot.setImageDrawable(SyzweftDesign.icon(host, R.drawable.chat_record_dot, SyzweftDesign.STATE_ERROR));
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(
            SyzweftDesign.dp(host, 10), SyzweftDesign.dp(host, 10));
        dotLp.setMarginEnd(SyzweftDesign.dp(host, 6));
        timerWrap.addView(recordDot, dotLp);

        if (ValueAnimator.areAnimatorsEnabled()) {
            dotPulse = ObjectAnimator.ofFloat(recordDot, View.ALPHA, 1f, 0.3f);
            dotPulse.setDuration(550);
            dotPulse.setRepeatMode(ValueAnimator.REVERSE);
            dotPulse.setRepeatCount(ValueAnimator.INFINITE);
            dotPulse.start();
        }

        timeView = new TextView(host);
        SyzweftDesign.applyText(timeView, SyzweftDesign.SECONDARY, SyzweftDesign.SEMIBOLD,
            SyzweftDesign.TEXT_PRIMARY, true);
        timeView.setText("0:00");
        timerWrap.addView(timeView);
        controls.addView(timerWrap);

        wave = new Wave();
        controls.addView(wave, new LinearLayout.LayoutParams(0, SyzweftDesign.dp(host, 34), 1));

        slideHint = new TextView(host);
        SyzweftDesign.applyText(slideHint, SyzweftDesign.CAPTION, SyzweftDesign.MEDIUM,
            SyzweftDesign.TEXT_SECONDARY, false);
        slideHint.setText("Slide left to cancel");
        slideHint.setPadding(SyzweftDesign.dp(host, 6), 0, SyzweftDesign.dp(host, 8), 0);
        slideHint.setVisibility(holdMode ? View.VISIBLE : View.GONE);
        controls.addView(slideHint);

        ImageButton sendBtn = new ImageButton(host);
        sendBtn.setImageDrawable(SyzweftDesign.icon(host, R.drawable.chat_send, SyzweftDesign.ON_CRIMSON));
        sendBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        sendBtn.setContentDescription("Send");
        sendBtn.setBackground(SyzweftDesign.pressable(host, SyzweftDesign.CRIMSON, SyzweftDesign.RADIUS_FULL, true));
        SpringEngine.attachPress(sendBtn);
        sendBtn.setOnClickListener(v -> finish(true));
        LinearLayout.LayoutParams sendLp = new LinearLayout.LayoutParams(
            SyzweftDesign.dp(host, 44), SyzweftDesign.dp(host, 44));
        sendLp.setMarginStart(SyzweftDesign.dp(host, 6));
        controls.addView(sendBtn, sendLp);

        if (ValueAnimator.areAnimatorsEnabled()) {
            controls.setScaleX(0.95f);
            controls.setScaleY(0.95f);
            controls.setAlpha(0.75f);
            SpringEngine.animateScale(controls, 1f, SpringEngine.SNAPPY, null);
            controls.animate().alpha(1f).setDuration(140).start();
        }
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (recorder == null) return;
            int elapsed = (int) (SystemClock.elapsedRealtime() - started);
            int shown = Math.min(MAX_DURATION_MS, elapsed);
            if (timeView != null) {
                timeView.setText(duration(shown));
                timeView.setTextColor(shown >= WARN_DURATION_MS
                    ? SyzweftDesign.STATE_ERROR : SyzweftDesign.TEXT_PRIMARY);
            }
            try {
                if (elapsed >= MAX_DURATION_MS) {
                    recorder.pause();
                    return;
                }
                if (wave != null) wave.push(recorder.getMaxAmplitude());
                handler.postDelayed(this, SAMPLE_INTERVAL_MS);
            } catch (RuntimeException failed) {
                cancel();
                feedback.accept("Recording interrupted.");
            }
        }
    };

    void cancel() {
        finish(false);
    }

    private void finish(boolean send) {
        handler.removeCallbacks(tick);
        if (dotPulse != null) {
            dotPulse.cancel();
            dotPulse = null;
        }
        final File file = scratch;
        final String chat = target;
        final int elapsed = (int) Math.min(MAX_DURATION_MS, SystemClock.elapsedRealtime() - started);
        scratch = null;
        holdMode = false;
        if (controls != null) {
            dockSlot.removeView(controls);
            controls = null;
            recordDot = null;
            timeView = null;
            slideHint = null;
            wave = null;
            for (int i = 0; i < dockSlot.getChildCount(); i++) {
                dockSlot.getChildAt(i).setVisibility(View.VISIBLE);
            }
            onFinished.run();
        }
        if (recorder != null) {
            try {
                recorder.stop();
            } catch (RuntimeException error) {
                if (send) {
                    feedback.accept("Hold the recording a little longer.");
                    SpringEngine.Haptics.reject(dockSlot);
                }
                send = false;
            } finally {
                recorder.release();
                recorder = null;
            }
        }
        if (file == null) return;
        if (!send) {
            SpringEngine.Haptics.gestureEnd(dockSlot);
            file.delete();
            return;
        }
        SpringEngine.Haptics.confirm(dockSlot);
        worker.execute(() -> {
            try {
                if (file.length() == 0 || file.length() > MAX_BYTES) {
                    throw new Exception("Try a shorter note.");
                }
                String bytes = Base64.encodeToString(Files.readAllBytes(file.toPath()), Base64.NO_WRAP);
                JSONObject note = new JSONObject()
                    .put("format", "mp4")
                    .put("duration_ms", Math.max(1, elapsed));
                NativeTransfer.chatAction(new JSONObject()
                    .put("action", "voice_send")
                    .put("target", chat)
                    .put("note", note)
                    .put("data", bytes)
                    .toString());
            } catch (Exception e) {
                handler.post(() -> {
                    SpringEngine.Haptics.reject(dockSlot);
                    feedback.accept("Note wasn’t sent. " + e.getMessage());
                });
            } finally {
                file.delete();
            }
        });
    }

    private final class Wave extends View {
        final float[] levels = new float[28];
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        Wave() {
            super(host);
            paint.setColor(SyzweftDesign.CRIMSON_BRIGHT);
            paint.setStrokeCap(Paint.Cap.ROUND);
        }

        void push(int amplitude) {
            System.arraycopy(levels, 1, levels, 0, levels.length - 1);
            levels[levels.length - 1] = Math.min(1f, (float) Math.sqrt(Math.max(0, amplitude) / 32768f));
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;
            float pad = SyzweftDesign.dpF(host, 4);
            float step = Math.max(1f, w - pad * 2f) / levels.length;
            float y = h / 2f;
            paint.setStrokeWidth(Math.max(SyzweftDesign.dpF(host, 2), step * 0.55f));
            for (int i = 0; i < levels.length; i++) {
                float halfH = (0.10f + levels[i] * 0.72f) * y;
                float cx = pad + (i + 0.5f) * step;
                canvas.drawLine(cx, y - halfH, cx, y + halfH, paint);
            }
        }
    }
}
