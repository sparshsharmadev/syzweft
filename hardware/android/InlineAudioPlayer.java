package dev.syzweft.signingtest;

import android.app.Activity;
import android.graphics.*;
import android.media.MediaPlayer;
import android.os.*;
import android.util.Base64;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import org.json.JSONObject;

final class InlineAudioPlayer {
    private final Activity host;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Executor worker;
    private final Consumer<String> feedback;
    private MediaPlayer player;
    private String current;
    private boolean ready;

    InlineAudioPlayer(Activity host, Executor worker, Consumer<String> feedback) {
        this.host = host;
        this.worker = worker;
        this.feedback = feedback;
    }

    void stop() {
        current = null;
        ready = false;
        if (player != null) { player.release(); player = null; }
    }

    private void fail(MediaPlayer source) {
        if (source != player) return;
        stop();
        feedback.accept("Can’t play this note. Check your connection and try again.");
    }

    private void toggle(String key,String peer,JSONObject message) {
        if (key.equals(current)) {
            if (ready && player.isPlaying()) player.pause();
            else if (ready) player.start();
            return;
        }
        stop();
        current = key;
        final MediaPlayer source = player = new MediaPlayer();
        source.setOnErrorListener((p,w,e) -> { fail(p); return true; });
        source.setOnPreparedListener(p -> { if (p == player) { ready = true; p.start(); } });
        source.setOnCompletionListener(p -> { if (p == player) stop(); });
        worker.execute(() -> {
            File file = null;
            try {
                JSONObject request = new JSONObject().put("action","voice_play").put("target",peer)
                    .put("author",message.opt("author")).put("id",message.getString("id"))
                    .put("outgoing",message.getBoolean("outgoing"));
                JSONObject audio = new JSONObject(NativeTransfer.chatAction(request.toString()));
                file = MediaCache.temporary(host,".audio");
                try (FileOutputStream out = new FileOutputStream(file)) {
                    out.write(Base64.decode(audio.getString("data"),Base64.DEFAULT));
                }
                final FileInputStream in = new FileInputStream(file);
                main.post(() -> {
                    try (FileInputStream input = in) {
                        if (source != player) return;
                        source.setDataSource(input.getFD());
                        source.prepareAsync();
                    } catch (Exception error) { fail(source); }
                });
            } catch (Exception error) { main.post(() -> fail(source)); }
            finally { if (file != null) file.delete(); }
        });
    }

    View bar(String peer,JSONObject message,int duration) {
        String key = peer + ":" + message.optString("author") + ":" + message.optString("id");
        float density = host.getResources().getDisplayMetrics().density;
        boolean outgoing = message.optBoolean("outgoing");
        LinearLayout row = new LinearLayout(host);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, (int)(2 * density), (int)(4 * density), (int)(2 * density));
        Button play = new Button(host);
        play.setStateListAnimator(null);
        play.setPadding(0, 0, 0, 0);
        play.setMinWidth(0);
        play.setMinimumWidth(0);
        play.setMinHeight(0);
        play.setMinimumHeight(0);
        play.setGravity(Gravity.CENTER);
        play.setTextSize(14);
        play.setTypeface(Typeface.DEFAULT_BOLD);
        int fill = host.getColor(outgoing ? R.color.chat_selected : R.color.chat_primary);
        int iconTint = host.getColor(outgoing ? R.color.chat_accent : R.color.chat_on_primary);
        int stroke = host.getColor(outgoing ? R.color.chat_accent : R.color.chat_primary);
        play.setTextColor(iconTint);
        play.setBackground(ChatChrome.weightedPill(host, fill, stroke, 99, !outgoing));
        ChatChrome.springPress(play);
        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams((int)(38 * density), (int)(38 * density));
        pLp.setMarginEnd((int)(8 * density));
        row.addView(play, pLp);
        TextView clock = new TextView(host);
        int tint = outgoing ? host.getColor(R.color.chat_outgoing_ink) : host.getColor(R.color.chat_ink);
        clock.setTextColor(outgoing ? host.getColor(R.color.chat_outgoing_muted) : host.getColor(R.color.chat_muted));
        clock.setFontFeatureSettings("tnum");
        clock.setTextSize(12);
        clock.setPadding((int)(6 * density), 0, 0, 0);
        View track = new View(host) {
            final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            @Override protected void onDraw(Canvas c) {
                boolean active = key.equals(current);
                boolean running = active && ready && player.isPlaying();
                int position = active && ready ? player.getCurrentPosition() : 0;
                String symbol = running ? "Ⅱ" : active && !ready ? "…" : "▶";
                if (!symbol.contentEquals(play.getText())) {
                    play.setText(symbol);
                    play.setContentDescription(running ? "Pause note" : "Play note");
                }
                String text = InlineVoiceRecorder.duration(position > 0 ? position : duration+999);
                if (!text.contentEquals(clock.getText())) clock.setText(text);
                float step = getWidth()/34f, y = getHeight()/2f;
                p.setColor(tint);
                p.setStrokeCap(Paint.Cap.ROUND);
                p.setStrokeWidth(step*.56f);
                for (int i=2;i<32;i++) {
                    float h = y*(.16f+.6f*Math.abs((float)Math.sin(i*4.8)* (float)Math.cos(i*.45)));
                    p.setAlpha((i-2)*duration < position*30 ? 255 : 105);
                    c.drawLine(i*step,y-h,i*step,y+h,p);
                }
                if (active) postInvalidateDelayed(100);
            }
        };
        track.setOnTouchListener((v,e) -> {
            if (e.getAction()==MotionEvent.ACTION_UP && key.equals(current) && ready)
                player.seekTo((int)(duration*e.getX()/v.getWidth()));
            return true;
        });
        play.setOnClickListener(v -> { toggle(key,peer,message); track.invalidate(); });
        row.addView(track,(int)(Math.min(132*density,host.getResources().getDisplayMetrics().widthPixels*.34f)),(int)(38*density));
        row.addView(clock);
        return row;
    }
}
