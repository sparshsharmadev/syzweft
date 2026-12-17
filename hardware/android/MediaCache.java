package dev.syzweft.signingtest;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.Dialog;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.graphics.Outline;
import android.graphics.RectF;
import android.graphics.drawable.ColorDrawable;
import android.media.ExifInterface;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.text.TextUtils;
import android.text.format.Formatter;
import android.util.LruCache;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.MediaController;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.VideoView;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Encrypted local media cache, aspect-preserving inline photo/video previews,
 * Matrix pinch/double-tap/pan lightbox, and Downloads export.
 */
final class MediaCache {
    private static final ExecutorService IO = Executors.newSingleThreadExecutor();
    // Explicit large downloads must never block visible thumbnails.
    private static final ExecutorService LARGE = Executors.newSingleThreadExecutor();
    private static final long AUTO = 16L << 20;
    private static final long LIMIT = 1L << 30;

    private final Activity host;
    private final int maxInlineWidth;
    private final Map<String, File> files = new ConcurrentHashMap<>();
    private final Map<String, Integer> durations = new ConcurrentHashMap<>();
    private final Map<String, Float> aspectRatios = new ConcurrentHashMap<>();
    private final LruCache<String, Bitmap> posters = new LruCache<String, Bitmap>(12 << 20) {
        @Override protected int sizeOf(String key, Bitmap value) {
            return value.getAllocationByteCount();
        }
    };

    private volatile int generation;
    private Dialog viewer;
    private volatile File playing;

    MediaCache(Activity host) {
        this.host = host;
        int screenW = host.getResources().getDisplayMetrics().widthPixels;
        maxInlineWidth = Math.min(dp(280), Math.max(dp(180), screenW - dp(84)));
    }

    // The same immutable bytes go to JNI and the local viewer. Only an outgoing
    // message whose authenticated SHA-256 matches can select this session file.
    void attach(String recipient, String name, long length, ParcelFileDescriptor source) throws Exception {
        int session = generation;
        if (length <= AUTO || length > LIMIT
                || !name.toLowerCase(Locale.ROOT).matches(".*[.](mp4|mov|webm|mkv)")
                || host.getCacheDir().getUsableSpace() < length * 3 + (64L << 20)) {
            NativeTransfer.chatAttach(recipient, name, source.getFd());
            return;
        }
        android.system.Os.lseek(source.getFileDescriptor(), 0, android.system.OsConstants.SEEK_SET);
        File copy = temporary(host, ".video");
        try {
            java.security.MessageDigest hash = java.security.MessageDigest.getInstance("SHA-256");
            try (java.io.InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(
                     ParcelFileDescriptor.dup(source.getFileDescriptor()));
                 OutputStream out = new java.security.DigestOutputStream(new java.io.FileOutputStream(copy), hash)) {
                byte[] buf = new byte[262144];
                long written = 0;
                for (int n; (n = in.read(buf)) != -1; ) {
                    if (generation != session || (written += n) > length) {
                        throw new IOException("File changed during send");
                    }
                    out.write(buf, 0, n);
                }
                if (written != length) {
                    throw new IOException("File size changed. Select it again.");
                }
            }
            org.json.JSONArray digest = new org.json.JSONArray();
            for (byte b : hash.digest()) digest.put(b & 255);
            try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(copy, ParcelFileDescriptor.MODE_READ_ONLY)) {
                if (session != generation) return;
                NativeTransfer.chatAttach(recipient, name, fd.getFd());
            }
            if (remember(session, "sent:" + digest, copy)) copy = null;
        } finally {
            if (copy != null) copy.delete();
        }
    }

    private synchronized boolean remember(int session, String key, File file) {
        if (session != generation) return false;
        long total = file.length();
        for (File f : files.values()) total += f.length();
        for (Map.Entry<String, File> entry : files.entrySet()) {
            if (total <= LIMIT) break;
            File old = entry.getValue();
            if (!old.equals(playing) && files.remove(entry.getKey(), old)) {
                total -= old.length();
                old.delete();
            }
        }
        File old = files.put(key, file);
        if (old != null && !old.equals(playing)) old.delete();
        return true;
    }

    // Display hint only; Rust core still verifies the entire sealed file.
    static boolean hasLocalPayload(Context context, String peer, JSONObject message) {
        if (message.optBoolean("outgoing")) return true;
        String id = message.optString("id");
        String author = message.optString("author");
        if (!id.matches("[0-9a-f]{32}")) return false;
        String folder;
        if (peer.matches("[0-9a-f]{64}")) folder = "incoming/" + peer;
        else if (peer.matches("[0-9a-f]{32}") && author.matches("[0-9a-f]{64}")) {
            folder = "groups/" + peer + "/" + author;
        } else {
            return false;
        }
        return new File(context.getFilesDir(), "transfer-state/chat-files/" + folder + "/" + id + ".szw").isFile();
    }

    private int dp(int n) {
        return SyzweftDesign.dp(host, n);
    }

    private static File dir(Context c) {
        return new File(c.getCacheDir(), "media-cache");
    }

    static File temporary(Context c, String suffix) throws IOException {
        File root = dir(c);
        if (!root.isDirectory() && !root.mkdirs() && !root.isDirectory()) {
            throw new IOException("Cache unavailable");
        }
        return File.createTempFile("media-", suffix, root);
    }

    static void clear(Context c) {
        File[] files = dir(c).listFiles();
        if (files != null) {
            for (File f : files) f.delete();
        }
    }

    synchronized void close() {
        posters.evictAll();
        durations.clear();
        aspectRatios.clear();
        generation++;
        if (viewer != null) viewer.dismiss();
        files.clear();
        clear(host);
    }

    static int kind(JSONObject file) {
        String name = file.optString("name").toLowerCase(Locale.ROOT);
        if (file.optLong("length") > 1073741824L) return 2;
        if (name.matches(".*[.](jpg|jpeg|png|webp|gif|heic)")) return 0;
        if (name.matches(".*[.](mp4|webm|mov|mkv)")) return 1;
        return 2;
    }

    private static final class DecodedPhoto {
        final Bitmap bitmap;
        final int width;
        final int height;

        DecodedPhoto(Bitmap bitmap, int width, int height) {
            this.bitmap = bitmap;
            this.width = width;
            this.height = height;
        }
    }

    private static DecodedPhoto decodePhotoWithExif(File file, int bound) {
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getPath(), opts);
        int edge = Math.max(opts.outHeight, opts.outWidth);
        if (edge <= 0 || edge > 65536) return null;
        opts.inSampleSize = 1;
        while (edge / opts.inSampleSize > bound) opts.inSampleSize *= 2;
        opts.inJustDecodeBounds = false;
        Bitmap raw = BitmapFactory.decodeFile(file.getPath(), opts);
        if (raw == null) return null;

        int rotation = 0;
        try {
            ExifInterface exif = new ExifInterface(file.getPath());
            int orient = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            if (orient == ExifInterface.ORIENTATION_ROTATE_90) rotation = 90;
            else if (orient == ExifInterface.ORIENTATION_ROTATE_180) rotation = 180;
            else if (orient == ExifInterface.ORIENTATION_ROTATE_270) rotation = 270;
        } catch (IOException ignored) {}

        if (rotation != 0) {
            Matrix m = new Matrix();
            m.postRotate(rotation);
            Bitmap rotated = Bitmap.createBitmap(raw, 0, 0, raw.getWidth(), raw.getHeight(), m, true);
            if (rotated != raw) raw.recycle();
            raw = rotated;
        }
        return new DecodedPhoto(raw, raw.getWidth(), raw.getHeight());
    }

    private static float clampAspect(float aspect) {
        if (!Float.isFinite(aspect) || aspect <= 0f) return 4f / 3f;
        return Math.max(0.5f, Math.min(2.5f, aspect));
    }

    private void applyInlineBounds(FrameLayout root, float aspect, boolean tile) {
        if (tile) {
            int size = dp(112);
            root.setLayoutParams(new LinearLayout.LayoutParams(size, size));
            return;
        }
        int w = maxInlineWidth;
        int h = Math.max(dp(96), Math.min(dp(360), Math.round(w / clampAspect(aspect))));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, h);
        root.setLayoutParams(lp);
    }

    FrameLayout card(String peer, JSONObject message, boolean tile) {
        return card(peer, message, tile, null);
    }

    FrameLayout card(String peer, JSONObject message, boolean tile, View metaOverlay) {
        JSONObject attachment = message.optJSONObject("attachment");
        String name = attachment.optString("name");
        boolean video = kind(attachment) == 1;
        String key = message.optBoolean("outgoing") && attachment.optJSONArray("hash") != null
            ? "sent:" + attachment.optJSONArray("hash")
            : peer + ":" + message.optString("author") + ":" + message.optString("id") + ":" + message.optBoolean("outgoing");

        FrameLayout root = new FrameLayout(host);
        if (!tile) root.setId(R.id.szw_msg_media);
        final float radiusPx = SyzweftDesign.dpF(host, tile ? SyzweftDesign.RADIUS_SM : SyzweftDesign.RADIUS_MD);
        root.setBackgroundColor(SyzweftDesign.SURFACE_ELEVATED);
        root.setClipToOutline(true);
        root.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), radiusPx);
            }
        });
        SpringEngine.attachPress(root);

        float initialAspect = aspectRatios.containsKey(key) ? aspectRatios.get(key) : (4f / 3f);
        applyInlineBounds(root, initialAspect, tile);

        ImageView image = new ImageView(host);
        image.setScaleType(ImageView.ScaleType.CENTER_CROP);
        root.addView(image, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout pill = new LinearLayout(host);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setBackground(SyzweftDesign.surface(host, 0xA8000000, SyzweftDesign.RADIUS_FULL));
        pill.setPadding(dp(12), dp(6), dp(12), dp(6));

        ImageView pillIcon = new ImageView(host);
        LinearLayout.LayoutParams piLp = new LinearLayout.LayoutParams(dp(14), dp(14));
        piLp.setMarginEnd(dp(6));
        pill.addView(pillIcon, piLp);

        TextView pillText = new TextView(host);
        SyzweftDesign.applyText(pillText, SyzweftDesign.CAPTION, SyzweftDesign.SEMIBOLD,
            SyzweftDesign.TEXT_PRIMARY, true);
        pill.addView(pillText);
        root.addView(pill, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));

        if (metaOverlay != null) {
            FrameLayout.LayoutParams mlp = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.END);
            mlp.setMargins(0, 0, dp(6), dp(6));
            root.addView(metaOverlay, mlp);
        }

        long bytes = attachment.optLong("length");
        boolean onDevice = hasLocalPayload(host, peer, message);
        String sizeText = Formatter.formatFileSize(host, bytes);
        String posterKey = key + ":" + (tile ? dp(112) : maxInlineWidth);

        if (onDevice) {
            pillIcon.setVisibility(video ? View.VISIBLE : View.GONE);
            if (video) pillIcon.setImageDrawable(SyzweftDesign.icon(host, R.drawable.chat_play, SyzweftDesign.TEXT_PRIMARY));
            pillText.setText(video ? "Play video" : "Open photo");
        } else {
            pillIcon.setVisibility(View.VISIBLE);
            pillIcon.setImageDrawable(SyzweftDesign.icon(host, R.drawable.chat_download, SyzweftDesign.TEXT_PRIMARY));
            pillText.setText("Download · " + sizeText);
        }
        root.setContentDescription(pillText.getText() + " · " + name);

        boolean[] explicit = { false };
        int session = generation;
        int decodeBound = tile ? dp(160) : 960;

        Runnable load = () -> {
            if (session != generation) return;
            root.setEnabled(false);
            pillIcon.setVisibility(View.GONE);
            pillText.setText(onDevice ? "Opening…" : "Receiving · " + sizeText);
            (bytes > AUTO ? LARGE : IO).execute(() -> {
                if (session != generation) return;
                File scratch = null;
                try {
                    File cached = files.get(key);
                    if (cached == null || !cached.exists()) {
                        int dot = name.lastIndexOf('.');
                        String suffix = dot >= 0 ? name.substring(dot) : ".bin";
                        scratch = temporary(host, suffix);
                        JSONObject request = new JSONObject()
                            .put("target", peer)
                            .put("author", message.opt("author"))
                            .put("id", message.getString("id"))
                            .put("outgoing", message.getBoolean("outgoing"))
                            .put("allow_large", bytes > AUTO);
                        try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(scratch, ParcelFileDescriptor.MODE_READ_WRITE)) {
                            NativeTransfer.chatMediaPreview(request.toString(), fd.getFd());
                        }
                        if (!remember(session, key, scratch)) return;
                        cached = scratch;
                        scratch = null;
                    }
                    final File source = cached;
                    Bitmap poster = posters.get(posterKey);
                    int duration = durations.getOrDefault(key, 0);
                    float detectedAspect = aspectRatios.getOrDefault(key, 0f);

                    if (video && (poster == null || detectedAspect <= 0f)) {
                        try (MediaMetadataRetriever reader = new MediaMetadataRetriever()) {
                            reader.setDataSource(source.getPath());
                            String durStr = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                            if (durStr != null) duration = Integer.parseInt(durStr);
                            String wStr = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
                            String hStr = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
                            String rotStr = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
                            if (wStr != null && hStr != null) {
                                int vw = Integer.parseInt(wStr);
                                int vh = Integer.parseInt(hStr);
                                int rot = rotStr == null ? 0 : Integer.parseInt(rotStr);
                                if (rot == 90 || rot == 270) {
                                    int t = vw; vw = vh; vh = t;
                                }
                                if (vw > 0 && vh > 0) detectedAspect = clampAspect(vw / (float) vh);
                            }
                            if (poster == null) {
                                poster = reader.getScaledFrameAtTime(
                                    0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, decodeBound, decodeBound);
                                if (poster != null && detectedAspect <= 0f && poster.getHeight() > 0) {
                                    detectedAspect = clampAspect(poster.getWidth() / (float) poster.getHeight());
                                }
                            }
                        } catch (Exception unsupported) { /* Keep native playback and download available. */ }
                    } else if (!video && (poster == null || detectedAspect <= 0f)) {
                        DecodedPhoto photo = decodePhotoWithExif(source, decodeBound);
                        if (photo != null) {
                            poster = photo.bitmap;
                            if (photo.height > 0) {
                                detectedAspect = clampAspect(photo.width / (float) photo.height);
                            }
                        }
                    }

                    final float finalAspect = detectedAspect > 0f ? detectedAspect : (4f / 3f);
                    synchronized (MediaCache.this) {
                        if (session != generation) return;
                        if (poster != null) posters.put(posterKey, poster);
                        if (duration > 0) durations.put(key, duration);
                        aspectRatios.put(key, finalAspect);
                    }
                    final Bitmap thumb = poster;
                    final String vidDuration = InlineVoiceRecorder.duration(duration);
                    host.runOnUiThread(() -> {
                        if (session != generation || host.isDestroyed()) return;
                        applyInlineBounds(root, finalAspect, tile);
                        image.setImageBitmap(thumb);
                        root.setContentDescription((video ? "Play " : "View ") + name);
                        if (video) {
                            pillIcon.setVisibility(View.VISIBLE);
                            pillIcon.setImageDrawable(SyzweftDesign.icon(host, R.drawable.chat_play, SyzweftDesign.TEXT_PRIMARY));
                            pillText.setText(vidDuration);
                            pill.setVisibility(View.VISIBLE);
                        } else if (thumb == null) {
                            pillIcon.setVisibility(View.VISIBLE);
                            pillIcon.setImageDrawable(SyzweftDesign.icon(host, R.drawable.chat_preview_photo, SyzweftDesign.TEXT_PRIMARY));
                            pillText.setText("Open photo");
                            pill.setVisibility(View.VISIBLE);
                        } else {
                            pill.setVisibility(View.GONE);
                        }
                        root.setEnabled(true);
                        root.setOnClickListener(v -> {
                            SpringEngine.Haptics.tick(v);
                            if (source.exists()) show(source, name, video);
                            else cardLoad(root);
                        });
                        if (explicit[0] && root.isShown() && host.hasWindowFocus() && source.exists()) {
                            show(source, name, video);
                        }
                    });
                } catch (Exception e) {
                    host.runOnUiThread(() -> {
                        if (session != generation) return;
                        pill.setVisibility(View.VISIBLE);
                        pillIcon.setVisibility(View.VISIBLE);
                        pillIcon.setImageDrawable(SyzweftDesign.icon(host, R.drawable.chat_retry, SyzweftDesign.STATE_ERROR));
                        pillText.setText(onDevice ? "Couldn’t open · Retry" : "Sender unavailable · Retry");
                        root.setEnabled(true);
                    });
                } finally {
                    if (scratch != null) scratch.delete();
                }
            });
        };

        root.setTag(R.id.preview_action, (Runnable) () -> {
            explicit[0] = true;
            pill.setVisibility(View.VISIBLE);
            load.run();
        });
        root.setOnClickListener(v -> {
            SpringEngine.Haptics.tick(v);
            cardLoad(root);
        });
        if (bytes <= AUTO || files.containsKey(key)) {
            root.post(() -> {
                if (root.isAttachedToWindow()) load.run();
            });
        }
        return root;
    }

    private void cardLoad(View view) {
        Object action = view.getTag(R.id.preview_action);
        if (action instanceof Runnable) ((Runnable) action).run();
    }

    private TextView lightboxAction(int id, int iconRes, String label, Runnable run) {
        TextView btn = new TextView(host);
        btn.setId(id);
        btn.setText(label);
        btn.setContentDescription(label);
        SyzweftDesign.applyText(btn, SyzweftDesign.SECONDARY, SyzweftDesign.SEMIBOLD,
            SyzweftDesign.TEXT_PRIMARY, false);
        btn.setGravity(Gravity.CENTER);
        btn.setMinHeight(dp(SyzweftDesign.TOUCH_MIN));
        btn.setPadding(dp(12), dp(8), dp(12), dp(8));
        btn.setBackground(SyzweftDesign.pressable(host, SyzweftDesign.SURFACE_ELEVATED, SyzweftDesign.RADIUS_SM, false));
        if (iconRes != 0) {
            android.graphics.drawable.Drawable d = SyzweftDesign.icon(host, iconRes, SyzweftDesign.TEXT_PRIMARY);
            if (d != null) {
                int sz = dp(16);
                d.setBounds(0, 0, sz, sz);
                btn.setCompoundDrawables(d, null, null, null);
                btn.setCompoundDrawablePadding(dp(6));
            }
        }
        SpringEngine.attachPress(btn);
        btn.setOnClickListener(v -> {
            SpringEngine.Haptics.tick(v);
            run.run();
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.setMarginStart(dp(6));
        btn.setLayoutParams(lp);
        return btn;
    }

    private void show(File file, String name, boolean video) {
        playing = file;
        Dialog dialog = viewer = new Dialog(host, android.R.style.Theme_Material_NoActionBar_Fullscreen);
        FrameLayout root = new FrameLayout(host);
        root.setBackgroundColor(SyzweftDesign.BG_AMOLED);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            return WindowInsets.CONSUMED;
        });

        FrameLayout stage = new FrameLayout(host);
        stage.setBackgroundColor(SyzweftDesign.BG_AMOLED);
        root.addView(stage, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout topWrap = new LinearLayout(host);
        topWrap.setOrientation(LinearLayout.VERTICAL);
        topWrap.setBackgroundColor(SyzweftDesign.SCRIM_DARK);

        LinearLayout actions = new LinearLayout(host);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        actions.setPadding(dp(10), dp(8), dp(10), dp(8));

        TextView closeBtn = lightboxAction(R.id.szw_lightbox_close, R.drawable.chat_close, "Close", dialog::dismiss);
        ((LinearLayout.LayoutParams) closeBtn.getLayoutParams()).setMarginStart(0);
        actions.addView(closeBtn);

        TextView titleTv = new TextView(host);
        SyzweftDesign.applyText(titleTv, SyzweftDesign.BODY, SyzweftDesign.SEMIBOLD,
            SyzweftDesign.TEXT_PRIMARY, false);
        titleTv.setText(name);
        titleTv.setSingleLine(true);
        titleTv.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        titleTv.setPadding(dp(10), 0, dp(8), 0);
        actions.addView(titleTv, new LinearLayout.LayoutParams(0, -2, 1));

        TextView saveBtn = lightboxAction(R.id.szw_lightbox_save, R.drawable.chat_download, "Save", () -> save(file, name));
        actions.addView(saveBtn);

        topWrap.addView(actions, new LinearLayout.LayoutParams(-1, -2));
        topWrap.addView(SyzweftDesign.hairline(host));
        root.addView(topWrap, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));

        if (ValueAnimator.areAnimatorsEnabled()) {
            stage.setAlpha(0f);
            stage.setScaleX(0.95f);
            stage.setScaleY(0.95f);
            SpringEngine.animateScale(stage, 1f, SpringEngine.SMOOTH, null);
            stage.animate().alpha(1f).setDuration(180).start();
        }

        if (video) {
            VideoView player = new VideoView(host);
            stage.addView(player, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
            MediaController controls = new MediaController(host);
            player.setMediaController(controls);
            controls.setAnchorView(stage);
            player.setOnErrorListener((mp, what, extra) -> {
                Toast.makeText(host, "Format unavailable. Save to Downloads to open with another player.", Toast.LENGTH_LONG).show();
                return true;
            });
            player.setVideoURI(Uri.fromFile(file));
            player.start();
            dialog.setOnDismissListener(d -> {
                player.stopPlayback();
                playing = null;
                viewer = null;
            });
        } else {
            ZoomableImageView zoomView = new ZoomableImageView(host, () -> {
                boolean hidden = topWrap.getVisibility() == View.VISIBLE;
                topWrap.animate().cancel();
                if (hidden) {
                    topWrap.animate().alpha(0f).setDuration(140).withEndAction(() -> topWrap.setVisibility(View.GONE)).start();
                } else {
                    topWrap.setVisibility(View.VISIBLE);
                    topWrap.setAlpha(0f);
                    topWrap.animate().alpha(1f).setDuration(140).start();
                }
            });
            stage.addView(zoomView, new FrameLayout.LayoutParams(-1, -1));

            TextView zoomBtn = lightboxAction(R.id.szw_lightbox_zoom, R.drawable.chat_search, "Zoom", zoomView::toggleZoom);
            actions.addView(zoomBtn, actions.indexOfChild(saveBtn));

            IO.execute(() -> {
                DecodedPhoto photo = decodePhotoWithExif(file, 3072);
                Bitmap bmp = photo == null ? null : photo.bitmap;
                host.runOnUiThread(() -> {
                    if (dialog.isShowing()) {
                        zoomView.setBitmap(bmp);
                        if (bmp == null) {
                            Toast.makeText(host, "Unable to display this photo.", Toast.LENGTH_SHORT).show();
                        }
                    }
                });
            });
            dialog.setOnDismissListener(d -> {
                playing = null;
                viewer = null;
            });
        }

        dialog.setContentView(root);
        Window win = dialog.getWindow();
        if (win != null) {
            win.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
            win.setBackgroundDrawable(new ColorDrawable(SyzweftDesign.BG_AMOLED));
            win.setStatusBarColor(SyzweftDesign.BG_AMOLED);
            win.setNavigationBarColor(SyzweftDesign.BG_AMOLED);
        }
        dialog.show();
        if (win != null) win.setLayout(-1, -1);
    }

    private void save(File file, String name) {
        IO.execute(() -> {
            ContentResolver resolver = host.getContentResolver();
            Uri uri = null;
            try {
                ContentValues values = new ContentValues();
                values.put(MediaStore.Downloads.DISPLAY_NAME, name);
                values.put(MediaStore.Downloads.IS_PENDING, 1);
                uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                if (uri == null) throw new IOException();
                try (OutputStream out = resolver.openOutputStream(uri)) {
                    java.nio.file.Files.copy(file.toPath(), out);
                }
                values.clear();
                values.put(MediaStore.Downloads.IS_PENDING, 0);
                if (resolver.update(uri, values, null, null) == 0) throw new IOException();
                host.runOnUiThread(() -> {
                    SpringEngine.Haptics.confirm(viewer == null ? null : viewer.getWindow().getDecorView());
                    Toast.makeText(host, "Saved to Downloads", Toast.LENGTH_SHORT).show();
                });
            } catch (Exception e) {
                if (uri != null) resolver.delete(uri, null, null);
                host.runOnUiThread(() -> Toast.makeText(host, "Couldn’t save to Downloads", Toast.LENGTH_SHORT).show());
            }
        });
    }

    /** Pinch-to-zoom, double-tap, and clamped-pan Matrix ImageView. */
    private static final class ZoomableImageView extends ImageView {
        private final Matrix matrix = new Matrix();
        private final float[] vals = new float[9];
        private final ScaleGestureDetector scaleDetector;
        private final GestureDetector gestureDetector;
        private float baseScale = 1f;
        private float currentScale = 1f;
        private int imgW;
        private int imgH;
        private ValueAnimator zoomAnim;

        ZoomableImageView(Context context, Runnable onSingleTap) {
            super(context);
            setScaleType(ScaleType.MATRIX);

            scaleDetector = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                @Override public boolean onScale(ScaleGestureDetector detector) {
                    if (imgW <= 0 || imgH <= 0) return false;
                    float factor = detector.getScaleFactor();
                    float nextScale = Math.max(1f, Math.min(5f, currentScale * factor));
                    float delta = nextScale / currentScale;
                    currentScale = nextScale;
                    matrix.postScale(delta, delta, detector.getFocusX(), detector.getFocusY());
                    clampTranslation();
                    setImageMatrix(matrix);
                    return true;
                }
            });

            gestureDetector = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
                @Override public boolean onDown(MotionEvent e) {
                    return true;
                }
                @Override public boolean onSingleTapConfirmed(MotionEvent e) {
                    if (onSingleTap != null) onSingleTap.run();
                    return true;
                }
                @Override public boolean onDoubleTap(MotionEvent e) {
                    if (imgW <= 0 || imgH <= 0) return false;
                    float target = currentScale > 1.25f ? 1f : 2.5f;
                    animateZoom(target, e.getX(), e.getY());
                    return true;
                }
                @Override public boolean onScroll(MotionEvent e1, MotionEvent e2, float dx, float dy) {
                    if (currentScale <= 1.01f) return false;
                    matrix.postTranslate(-dx, -dy);
                    clampTranslation();
                    setImageMatrix(matrix);
                    return true;
                }
            });
        }

        void setBitmap(Bitmap bmp) {
            setImageBitmap(bmp);
            if (bmp != null) {
                imgW = bmp.getWidth();
                imgH = bmp.getHeight();
                resetFit();
            }
        }

        void toggleZoom() {
            if (imgW <= 0 || imgH <= 0) return;
            animateZoom(currentScale > 1.25f ? 1f : 2.5f, getWidth() / 2f, getHeight() / 2f);
        }

        private void animateZoom(float targetScale, float focusX, float focusY) {
            if (zoomAnim != null) zoomAnim.cancel();
            final float startScale = currentScale;
            if (!ValueAnimator.areAnimatorsEnabled()) {
                float delta = targetScale / currentScale;
                currentScale = targetScale;
                matrix.postScale(delta, delta, focusX, focusY);
                if (targetScale <= 1.01f) resetFit();
                else clampTranslation();
                setImageMatrix(matrix);
                return;
            }
            zoomAnim = ValueAnimator.ofFloat(startScale, targetScale);
            zoomAnim.setDuration(200);
            zoomAnim.setInterpolator(ChatChrome.IOS_EASE);
            zoomAnim.addUpdateListener(anim -> {
                float s = (float) anim.getAnimatedValue();
                float delta = s / currentScale;
                currentScale = s;
                matrix.postScale(delta, delta, focusX, focusY);
                clampTranslation();
                setImageMatrix(matrix);
            });
            zoomAnim.start();
        }

        @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            if (w > 0 && h > 0 && imgW > 0 && imgH > 0) resetFit();
        }

        private void resetFit() {
            int vw = getWidth();
            int vh = getHeight();
            if (vw <= 0 || vh <= 0 || imgW <= 0 || imgH <= 0) return;
            baseScale = Math.min(vw / (float) imgW, vh / (float) imgH);
            currentScale = 1f;
            matrix.reset();
            matrix.postScale(baseScale, baseScale);
            float tx = (vw - imgW * baseScale) / 2f;
            float ty = (vh - imgH * baseScale) / 2f;
            matrix.postTranslate(tx, ty);
            setImageMatrix(matrix);
        }

        private void clampTranslation() {
            int vw = getWidth();
            int vh = getHeight();
            if (vw <= 0 || vh <= 0 || imgW <= 0 || imgH <= 0) return;
            RectF rect = new RectF(0, 0, imgW, imgH);
            matrix.mapRect(rect);
            float dx = 0f;
            float dy = 0f;
            if (rect.width() <= vw) dx = (vw - rect.width()) / 2f - rect.left;
            else if (rect.left > 0) dx = -rect.left;
            else if (rect.right < vw) dx = vw - rect.right;
            if (rect.height() <= vh) dy = (vh - rect.height()) / 2f - rect.top;
            else if (rect.top > 0) dy = -rect.top;
            else if (rect.bottom < vh) dy = vh - rect.bottom;
            matrix.postTranslate(dx, dy);
        }

        @Override public boolean onTouchEvent(MotionEvent event) {
            boolean handled = scaleDetector.onTouchEvent(event);
            handled = gestureDetector.onTouchEvent(event) || handled;
            return handled || super.onTouchEvent(event);
        }
    }
}
