package dev.syzweft.signingtest;

import android.app.Activity;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.drawable.Drawable;
import android.media.MediaCodec;
import android.media.MediaDataSource;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.util.LruCache;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewParent;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * Pure-SDK inline voice note player with background PCM waveform peak extraction,
 * ViewHolder slot rebinding, drag scrubbing with haptics, and monochrome stroke controls.
 */
final class InlineAudioPlayer {
    static final int BAR_COUNT = 32;
    private static final float[] PLACEHOLDER_PEAKS = new float[BAR_COUNT];

    static {
        for (int i = 0; i < BAR_COUNT; i++) {
            PLACEHOLDER_PEAKS[i] = 0.16f;
        }
    }

    private final Activity host;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Executor worker;
    private final Consumer<String> feedback;
    private final ExecutorService peakExecutor = Executors.newFixedThreadPool(2);
    private final LruCache<String, float[]> peaksCache = new LruCache<>(256);
    private final Set<String> decodingKeys = ConcurrentHashMap.newKeySet();
    private final Map<String, String> failedKeys = new ConcurrentHashMap<>();
    private final Set<PlayerSlot> boundSlots = ConcurrentHashMap.newKeySet();

    private MediaPlayer player;
    private String currentKey;
    private boolean ready;
    private volatile int generation;

    static final class PlayerSlot {
        final LinearLayout root;
        final ImageButton playBtn;
        final WaveTrackView wave;
        final TextView clock;
        String boundKey = "";
        String peer = "";
        JSONObject message;
        int durationMs;
        boolean outgoing;
        String lastIconState = "";

        PlayerSlot(LinearLayout root, ImageButton playBtn, WaveTrackView wave, TextView clock) {
            this.root = root;
            this.playBtn = playBtn;
            this.wave = wave;
            this.clock = clock;
        }
    }

    InlineAudioPlayer(Activity host, Executor worker, Consumer<String> feedback) {
        this.host = host;
        this.worker = worker;
        this.feedback = feedback;
    }

    void stop() {
        String prev = currentKey;
        currentKey = null;
        ready = false;
        if (player != null) {
            try {
                player.release();
            } catch (RuntimeException ignored) {}
            player = null;
        }
        if (prev != null) notifySlotsChanged(prev);
    }

    void clearSession() {
        generation++;
        stop();
        peaksCache.evictAll();
        decodingKeys.clear();
        failedKeys.clear();
    }

    private void fail(MediaPlayer source, String key) {
        if (source != player) return;
        failedKeys.put(key, "Can’t play this note. Tap to retry.");
        stop();
        feedback.accept("Can’t play this note. Check your connection and try again.");
        notifySlotsChanged(key);
    }

    private void toggle(String key, String peer, JSONObject message) {
        failedKeys.remove(key);
        if (key.equals(currentKey)) {
            if (ready && player != null) {
                if (player.isPlaying()) {
                    player.pause();
                } else {
                    player.start();
                }
                notifySlotsChanged(key);
            }
            return;
        }
        stop();
        currentKey = key;
        notifySlotsChanged(key);
        final int session = generation;
        final MediaPlayer source = player = new MediaPlayer();
        source.setOnErrorListener((p, w, e) -> {
            fail(p, key);
            return true;
        });
        source.setOnPreparedListener(p -> {
            if (p == player && session == generation) {
                ready = true;
                p.start();
                notifySlotsChanged(key);
            }
        });
        source.setOnCompletionListener(p -> {
            if (p == player) stop();
        });
        worker.execute(() -> {
            File file = null;
            try {
                JSONObject request = new JSONObject()
                    .put("action", "voice_play")
                    .put("target", peer)
                    .put("author", message.opt("author"))
                    .put("id", message.getString("id"))
                    .put("outgoing", message.getBoolean("outgoing"));
                JSONObject audio = new JSONObject(NativeTransfer.chatAction(request.toString()));
                byte[] decoded = Base64.decode(audio.getString("data"), Base64.DEFAULT);
                if (peaksCache.get(key) == null && session == generation) {
                    float[] peaks = decodePeaks(decoded);
                    if (peaks != null && session == generation) {
                        peaksCache.put(key, peaks);
                    }
                }
                file = MediaCache.temporary(host, ".audio");
                try (FileOutputStream out = new FileOutputStream(file)) {
                    out.write(decoded);
                }
                final FileInputStream in = new FileInputStream(file);
                main.post(() -> {
                    try (FileInputStream input = in) {
                        if (source != player || session != generation) return;
                        source.setDataSource(input.getFD());
                        source.prepareAsync();
                        notifySlotsChanged(key);
                    } catch (Exception error) {
                        fail(source, key);
                    }
                });
            } catch (Exception error) {
                main.post(() -> fail(source, key));
            } finally {
                if (file != null) file.delete();
            }
        });
    }

    private void maybePrefetchPeaks(String key, String peer, JSONObject message) {
        if (peaksCache.get(key) != null || decodingKeys.contains(key)) return;
        if (!MediaCache.hasLocalPayload(host, peer, message)) return;
        if (!decodingKeys.add(key)) return;
        final int session = generation;
        peakExecutor.execute(() -> {
            try {
                if (session != generation) return;
                JSONObject request = new JSONObject()
                    .put("action", "voice_play")
                    .put("target", peer)
                    .put("author", message.opt("author"))
                    .put("id", message.getString("id"))
                    .put("outgoing", message.getBoolean("outgoing"));
                JSONObject audio = new JSONObject(NativeTransfer.chatAction(request.toString()));
                byte[] bytes = Base64.decode(audio.getString("data"), Base64.DEFAULT);
                float[] peaks = decodePeaks(bytes);
                if (peaks != null && session == generation) {
                    peaksCache.put(key, peaks);
                    main.post(() -> notifySlotsChanged(key));
                }
            } catch (Exception ignored) {
                // Keep calm uniform placeholder until explicit user play fetches it.
            } finally {
                decodingKeys.remove(key);
            }
        });
    }

    private void notifySlotsChanged(String key) {
        for (PlayerSlot slot : boundSlots) {
            if (key.equals(slot.boundKey)) {
                updateSlotVisuals(slot);
            }
        }
    }

    PlayerSlot createSlot() {
        LinearLayout row = new LinearLayout(host);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, SyzweftDesign.dp(host, 2), SyzweftDesign.dp(host, 2), SyzweftDesign.dp(host, 2));

        ImageButton play = new ImageButton(host);
        play.setId(R.id.szw_msg_voice_play);
        play.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        play.setPadding(SyzweftDesign.dp(host, 10), SyzweftDesign.dp(host, 10),
            SyzweftDesign.dp(host, 10), SyzweftDesign.dp(host, 10));
        play.setContentDescription("Play note");
        SpringEngine.attachPress(play);
        LinearLayout.LayoutParams playLp = new LinearLayout.LayoutParams(
            SyzweftDesign.dp(host, 42), SyzweftDesign.dp(host, 42));
        playLp.setMarginEnd(SyzweftDesign.dp(host, 8));
        row.addView(play, playLp);

        WaveTrackView wave = new WaveTrackView(host);
        int trackW = Math.min(SyzweftDesign.dp(host, 152),
            Math.round(host.getResources().getDisplayMetrics().widthPixels * 0.36f));
        LinearLayout.LayoutParams waveLp = new LinearLayout.LayoutParams(trackW, SyzweftDesign.dp(host, 36));
        row.addView(wave, waveLp);

        TextView clock = new TextView(host);
        SyzweftDesign.applyText(clock, SyzweftDesign.MICRO, SyzweftDesign.MEDIUM,
            SyzweftDesign.TEXT_SECONDARY, true);
        clock.setPadding(SyzweftDesign.dp(host, 8), 0, 0, 0);
        clock.setSingleLine(true);
        row.addView(clock, new LinearLayout.LayoutParams(-2, -2));

        PlayerSlot slot = new PlayerSlot(row, play, wave, clock);
        wave.attachSlot(slot);
        play.setOnClickListener(v -> {
            if (slot.message == null || slot.boundKey.isEmpty()) return;
            SpringEngine.Haptics.tick(v);
            toggle(slot.boundKey, slot.peer, slot.message);
        });
        row.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View v) {
                boundSlots.add(slot);
                updateSlotVisuals(slot);
            }
            @Override public void onViewDetachedFromWindow(View v) {
                boundSlots.remove(slot);
                slot.wave.stopTicker();
            }
        });
        return slot;
    }

    void bind(PlayerSlot slot, String peer, JSONObject message, int durationMs) {
        String key = peer + ":" + message.optString("author") + ":" + message.optString("id");
        boolean outgoing = message.optBoolean("outgoing");
        slot.boundKey = key;
        slot.peer = peer;
        slot.message = message;
        slot.durationMs = Math.max(1000, durationMs);
        slot.outgoing = outgoing;
        slot.lastIconState = "";
        updateSlotVisuals(slot);
        maybePrefetchPeaks(key, peer, message);
    }

    View bar(String peer, JSONObject message, int duration) {
        PlayerSlot slot = createSlot();
        bind(slot, peer, message, duration);
        return slot.root;
    }

    private void updateSlotVisuals(PlayerSlot slot) {
        if (slot.boundKey.isEmpty()) return;
        boolean active = slot.boundKey.equals(currentKey);
        boolean running = active && ready && player != null && player.isPlaying();
        boolean loading = active && !ready;
        boolean failed = !active && failedKeys.containsKey(slot.boundKey);

        int btnFill = slot.outgoing
            ? SyzweftDesign.alpha(SyzweftDesign.ON_CRIMSON, 36)
            : SyzweftDesign.CRIMSON;
        int btnTint = slot.outgoing ? SyzweftDesign.ON_CRIMSON : SyzweftDesign.ON_CRIMSON;
        int waveActive = slot.outgoing ? SyzweftDesign.ON_CRIMSON : SyzweftDesign.CRIMSON_BRIGHT;
        int waveIdle = slot.outgoing
            ? SyzweftDesign.alpha(SyzweftDesign.ON_CRIMSON, 95)
            : SyzweftDesign.alpha(SyzweftDesign.TEXT_SECONDARY, 110);
        int clockColor = slot.outgoing ? SyzweftDesign.ON_CRIMSON_MUTED : SyzweftDesign.TEXT_SECONDARY;

        String iconState = (slot.outgoing ? "o:" : "i:") + (running ? "pause" : loading ? "loading" : failed ? "retry" : "play");
        if (!iconState.equals(slot.lastIconState)) {
            slot.lastIconState = iconState;
            slot.playBtn.setBackground(SyzweftDesign.pressable(host, btnFill, SyzweftDesign.RADIUS_FULL, !slot.outgoing));
            int iconRes = running ? R.drawable.chat_pause
                : failed ? R.drawable.chat_retry
                : R.drawable.chat_play;
            int tint = failed ? (slot.outgoing ? SyzweftDesign.ON_CRIMSON : SyzweftDesign.STATE_ERROR) : btnTint;
            Drawable d = SyzweftDesign.icon(host, iconRes, tint);
            slot.playBtn.setImageDrawable(d);
            slot.playBtn.setAlpha(loading ? 0.55f : 1f);
            slot.playBtn.setContentDescription(running ? "Pause note" : failed ? "Retry note" : "Play note");
        }

        float[] peaks = peaksCache.get(slot.boundKey);
        slot.wave.configure(peaks != null ? peaks : PLACEHOLDER_PEAKS, waveActive, waveIdle);
        slot.clock.setTextColor(clockColor);

        if (active && ready && player != null) {
            int pos = Math.max(0, player.getCurrentPosition());
            int total = Math.max(slot.durationMs, player.getDuration() > 0 ? player.getDuration() : slot.durationMs);
            if (!slot.wave.scrubbing) {
                slot.wave.setProgress(Math.min(1f, pos / (float) total));
                slot.clock.setText(InlineVoiceRecorder.duration(pos > 0 ? pos : total));
            }
            if (running) slot.wave.startTicker();
            else slot.wave.stopTicker();
        } else {
            slot.wave.stopTicker();
            if (!slot.wave.scrubbing) {
                slot.wave.setProgress(0f);
                slot.clock.setText(loading ? "…" : InlineVoiceRecorder.duration(slot.durationMs + 500));
            }
        }
    }

    private final class WaveTrackView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int touchSlop;
        private PlayerSlot slot;
        private float[] peaks = PLACEHOLDER_PEAKS;
        private float progress;
        private int activeColor = SyzweftDesign.CRIMSON_BRIGHT;
        private int idleColor = SyzweftDesign.TEXT_TERTIARY;
        private boolean scrubbing;
        private float scrubFraction;
        private int lastHapticBar = -1;
        private float downX;
        private boolean ticking;

        private final Runnable tickRunnable = new Runnable() {
            @Override public void run() {
                if (!ticking || slot == null || !slot.boundKey.equals(currentKey)
                        || !ready || player == null || !player.isPlaying()) {
                    ticking = false;
                    return;
                }
                updateSlotVisuals(slot);
                postDelayed(this, 60);
            }
        };

        WaveTrackView(Context context) {
            super(context);
            paint.setStrokeCap(Paint.Cap.ROUND);
            touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        }

        void attachSlot(PlayerSlot slot) {
            this.slot = slot;
        }

        void configure(float[] peaks, int activeColor, int idleColor) {
            this.peaks = peaks;
            this.activeColor = activeColor;
            this.idleColor = idleColor;
            invalidate();
        }

        void setProgress(float fraction) {
            float clamped = Math.max(0f, Math.min(1f, fraction));
            if (Math.abs(clamped - progress) > 0.002f) {
                progress = clamped;
                invalidate();
            }
        }

        void startTicker() {
            if (!ticking && isAttachedToWindow()) {
                ticking = true;
                removeCallbacks(tickRunnable);
                post(tickRunnable);
            }
        }

        void stopTicker() {
            ticking = false;
            removeCallbacks(tickRunnable);
        }

        @Override protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;
            float pad = SyzweftDesign.dpF(getContext(), 3);
            float usableW = Math.max(1f, w - pad * 2f);
            float step = usableW / BAR_COUNT;
            float barW = Math.max(SyzweftDesign.dpF(getContext(), 2), step * 0.56f);
            paint.setStrokeWidth(barW);
            float cy = h / 2f;
            float shownProgress = scrubbing ? scrubFraction : progress;
            float cutoff = shownProgress * BAR_COUNT;

            for (int i = 0; i < BAR_COUNT; i++) {
                float norm = i < peaks.length ? peaks[i] : 0.16f;
                float halfH = Math.max(barW * 0.6f, norm * (cy - SyzweftDesign.dpF(getContext(), 4)));
                float cx = pad + (i + 0.5f) * step;
                paint.setColor((i + 0.35f) <= cutoff ? activeColor : idleColor);
                canvas.drawLine(cx, cy - halfH, cx, cy + halfH, paint);
            }
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            if (slot == null || !slot.boundKey.equals(currentKey) || !ready || player == null) {
                return false;
            }
            int action = event.getActionMasked();
            int w = Math.max(1, getWidth());
            float frac = Math.max(0f, Math.min(1f, event.getX() / w));
            if (action == MotionEvent.ACTION_DOWN) {
                downX = event.getX();
                scrubbing = true;
                scrubFraction = frac;
                lastHapticBar = Math.round(frac * (BAR_COUNT - 1));
                ViewParent p = getParent();
                if (p != null) p.requestDisallowInterceptTouchEvent(true);
                SpringEngine.Haptics.gestureStart(this);
                updateScrubClock(frac);
                invalidate();
                return true;
            }
            if (action == MotionEvent.ACTION_MOVE && scrubbing) {
                scrubFraction = frac;
                int bar = Math.round(frac * (BAR_COUNT - 1));
                if (bar != lastHapticBar && Math.abs(event.getX() - downX) > touchSlop / 2f) {
                    lastHapticBar = bar;
                    SpringEngine.Haptics.tick(this);
                }
                updateScrubClock(frac);
                invalidate();
                return true;
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                boolean commit = action == MotionEvent.ACTION_UP && scrubbing;
                scrubbing = false;
                ViewParent p = getParent();
                if (p != null) p.requestDisallowInterceptTouchEvent(false);
                if (commit && player != null && ready) {
                    int dur = player.getDuration() > 0 ? player.getDuration() : slot.durationMs;
                    int seekMs = Math.max(0, Math.min(dur, Math.round(dur * frac)));
                    player.seekTo(seekMs);
                    progress = frac;
                    SpringEngine.Haptics.gestureEnd(this);
                }
                updateSlotVisuals(slot);
                invalidate();
                return true;
            }
            return super.onTouchEvent(event);
        }

        private void updateScrubClock(float frac) {
            if (slot == null) return;
            int dur = player != null && ready && player.getDuration() > 0 ? player.getDuration() : slot.durationMs;
            slot.clock.setText(InlineVoiceRecorder.duration(Math.round(dur * frac)));
        }
    }

    private static float[] decodePeaks(byte[] encodedBytes) {
        if (encodedBytes == null || encodedBytes.length == 0) return null;
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec codec = null;
        try {
            MediaDataSource source = new MediaDataSource() {
                @Override public int readAt(long position, byte[] buffer, int offset, int size) {
                    if (position >= encodedBytes.length) return -1;
                    int avail = (int) Math.min(size, encodedBytes.length - position);
                    System.arraycopy(encodedBytes, (int) position, buffer, offset, avail);
                    return avail;
                }
                @Override public long getSize() {
                    return encodedBytes.length;
                }
                @Override public void close() {}
            };
            extractor.setDataSource(source);
            int track = -1;
            MediaFormat format = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat candidate = extractor.getTrackFormat(i);
                String mime = candidate.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    track = i;
                    format = candidate;
                    break;
                }
            }
            if (track < 0 || format == null) return null;
            extractor.selectTrack(track);
            String mime = format.getString(MediaFormat.KEY_MIME);
            codec = MediaCodec.createDecoderByType(mime);
            codec.configure(format, null, null, 0);
            codec.start();

            double[] bucketSumSq = new double[BAR_COUNT];
            int[] bucketCounts = new int[BAR_COUNT];
            long durationUs = format.containsKey(MediaFormat.KEY_DURATION)
                ? Math.max(1L, format.getLong(MediaFormat.KEY_DURATION)) : 0L;
            int channels = format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                ? Math.max(1, format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)) : 1;
            int sampleRate = format.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                ? Math.max(8000, format.getInteger(MediaFormat.KEY_SAMPLE_RATE)) : 44100;

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false;
            boolean outputDone = false;
            long totalFramesSeen = 0;

            while (!outputDone) {
                if (!inputDone) {
                    int inIdx = codec.dequeueInputBuffer(5000);
                    if (inIdx >= 0) {
                        ByteBuffer inBuf = codec.getInputBuffer(inIdx);
                        int sampleSize = inBuf == null ? -1 : extractor.readSampleData(inBuf, 0);
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            codec.queueInputBuffer(inIdx, 0, sampleSize, extractor.getSampleTime(), 0);
                            extractor.advance();
                        }
                    }
                }
                int outIdx = codec.dequeueOutputBuffer(info, 5000);
                if (outIdx >= 0) {
                    ByteBuffer outBuf = codec.getOutputBuffer(outIdx);
                    if (outBuf != null && info.size > 0) {
                        outBuf.position(info.offset);
                        outBuf.limit(info.offset + info.size);
                        ShortBuffer pcm = outBuf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
                        int samples = pcm.remaining();
                        int frames = Math.max(1, samples / channels);
                        long ptsUs = info.presentationTimeUs > 0
                            ? info.presentationTimeUs
                            : (totalFramesSeen * 1_000_000L) / sampleRate;
                        int bucket;
                        if (durationUs > 0) {
                            bucket = Math.max(0, Math.min(BAR_COUNT - 1,
                                (int) ((ptsUs * BAR_COUNT) / durationUs)));
                        } else {
                            bucket = Math.max(0, Math.min(BAR_COUNT - 1,
                                (int) ((totalFramesSeen / Math.max(1, sampleRate / 10)) % BAR_COUNT)));
                        }
                        for (int i = 0; i < samples; i += channels) {
                            float s = pcm.get(i) / 32768f;
                            bucketSumSq[bucket] += s * s;
                            bucketCounts[bucket]++;
                        }
                        totalFramesSeen += frames;
                    }
                    codec.releaseOutputBuffer(outIdx, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true;
                    }
                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat outFmt = codec.getOutputFormat();
                    if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        channels = Math.max(1, outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT));
                    }
                    if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        sampleRate = Math.max(8000, outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE));
                    }
                }
            }

            float[] peaks = new float[BAR_COUNT];
            float maxRms = 0.001f;
            for (int i = 0; i < BAR_COUNT; i++) {
                if (bucketCounts[i] > 0) {
                    float rms = (float) Math.sqrt(bucketSumSq[i] / bucketCounts[i]);
                    peaks[i] = rms;
                    if (rms > maxRms) maxRms = rms;
                }
            }
            for (int i = 0; i < BAR_COUNT; i++) {
                float normalized = (float) Math.pow(peaks[i] / maxRms, 0.65);
                peaks[i] = Math.max(0.12f, Math.min(1f, normalized));
            }
            return peaks;
        } catch (Exception ignored) {
            return null;
        } finally {
            if (codec != null) {
                try { codec.stop(); } catch (Exception ignored) {}
                try { codec.release(); } catch (Exception ignored) {}
            }
            try { extractor.release(); } catch (Exception ignored) {}
        }
    }
}
