package dev.syzweft.signingtest;

import android.content.Context;
import android.media.MediaDataSource;
import android.media.MediaPlayer;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.widget.MediaController;
import android.widget.Toast;

import java.io.IOException;

/** A seekable view of the private encrypted original. No URI or cleartext copy. */
final class LocalVideo extends SurfaceView implements MediaController.MediaPlayerControl {
    static final class Source extends MediaDataSource {
        private final long length;
        private long handle;

        // May unlock a file or complete its initial receive. Always open off the UI thread.
        Source(String request, long length) {
            this.length = length;
            handle = NativeTransfer.chatMediaOpen(request, length);
        }

        @Override public long getSize() { return length; }

        @Override public synchronized int readAt(long position, byte[] data, int offset, int size)
                throws IOException {
            if (handle == 0) throw new IOException("Video closed");
            try {
                return NativeTransfer.chatMediaRead(handle, position, data, offset, size);
            } catch (RuntimeException error) {
                throw new IOException("Cannot read local video", error);
            }
        }

        @Override public synchronized void close() {
            if (handle != 0) NativeTransfer.chatMediaClose(handle);
            handle = 0;
        }
    }

    private final MediaPlayer player = new MediaPlayer();
    private final MediaController controls;
    private final Source source;
    private boolean ready, released, resume = true;
    private int width, height;

    LocalVideo(Context context, Source source) {
        super(context);
        this.source = source;
        controls = new MediaController(context);
        controls.setMediaPlayer(this);
        controls.setAnchorView(this);
        setOnClickListener(v -> {
            if (controls.isShowing()) controls.hide();
            else if (ready) controls.show();
        });
        getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder holder) {
                if (released) return;
                player.setDisplay(holder);
                if (ready && resume) start();
            }
            @Override public void surfaceChanged(SurfaceHolder holder, int format, int w, int h) {}
            @Override public void surfaceDestroyed(SurfaceHolder holder) {
                if (released) return;
                if (ready) {
                    resume = isPlaying();
                    pause();
                }
                player.setDisplay(null);
            }
        });
        player.setOnVideoSizeChangedListener((mp, w, h) -> {
            width = w;
            height = h;
            requestLayout();
        });
        player.setOnPreparedListener(mp -> {
            if (released) return;
            ready = true;
            if (getHolder().getSurface().isValid()) start();
        });
        player.setOnCompletionListener(mp -> { if (ready) controls.show(0); });
        player.setOnErrorListener((mp, what, extra) -> { failed(); return true; });
        try {
            player.setDataSource(source);
            player.setScreenOnWhilePlaying(true);
            player.prepareAsync();
        } catch (RuntimeException e) {
            failed();
        }
    }

    @Override protected void onMeasure(int w, int h) {
        int x = MeasureSpec.getSize(w), y = MeasureSpec.getSize(h);
        if (width > 0 && height > 0) {
            float scale = Math.min((float) x / width, (float) y / height);
            x = Math.round(width * scale);
            y = Math.round(height * scale);
        }
        setMeasuredDimension(x, y);
    }

    private void failed() {
        if (released) return;
        release();
        Toast.makeText(getContext(), "Cannot play this video. Save to open in another player.", Toast.LENGTH_LONG).show();
    }

    void changeSpeed() {
        if (!ready) return;
        android.media.PlaybackParams params=player.getPlaybackParams();
        float rate=params.getSpeed();
        float next=rate<1?1:rate<1.25f?1.25f:rate<1.5f?1.5f:rate<2?2:.5f;
        boolean paused=!isPlaying();
        try {
            player.setPlaybackParams(params.setSpeed(next));
            if(paused) player.pause();
            Toast.makeText(getContext(),next+"×",Toast.LENGTH_SHORT).show();
        } catch (IllegalArgumentException e) {
            Toast.makeText(getContext(),"Speed unavailable",Toast.LENGTH_SHORT).show();
        }
    }

    void release() {
        if (released) return;
        released = true;
        ready = false;
        controls.hide();
        player.release();
        source.close();
    }

    @Override public void start() { if (ready) player.start(); }
    @Override public void pause() { if (ready) player.pause(); }
    @Override public boolean isPlaying() { return ready && player.isPlaying(); }
    @Override public void seekTo(int ms) { if (ready) player.seekTo(ms); }
    @Override public int getDuration() { return ready ? player.getDuration() : 0; }
    @Override public int getCurrentPosition() { return ready ? player.getCurrentPosition() : 0; }
    @Override public int getBufferPercentage() { return 100; }
    @Override public int getAudioSessionId() { return released ? 0 : player.getAudioSessionId(); }
    @Override public boolean canPause() { return true; }
    @Override public boolean canSeekBackward() { return true; }
    @Override public boolean canSeekForward() { return true; }
}
