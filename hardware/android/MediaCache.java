package dev.syzweft.signingtest;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Outline;
import android.graphics.RectF;
import android.graphics.drawable.ColorDrawable;
import android.media.ExifInterface;
import android.media.MediaMetadataRetriever;
import android.os.ParcelFileDescriptor;
import android.text.format.Formatter;
import android.util.Base64;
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
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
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
    // A tap on a saved clip should never queue behind a remote download.
    private static final ExecutorService PLAYBACK = Executors.newSingleThreadExecutor();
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
    private Dialog viewer, editor, infoSheet;
    private DocumentReader document;

    void openDocument(String peer, JSONObject message) {
        if (document != null) document.dismiss();
        document = new DocumentReader(host, IO, peer, message);
    }
    private volatile File playing;

    MediaCache(Activity host) {
        this.host = host;
        int screenW = host.getResources().getDisplayMetrics().widthPixels;
        maxInlineWidth = Math.min(dp(280), Math.max(dp(180), screenW - dp(84)));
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

    // Display hint only; Rust validates the local original and authenticates each video range.
    static boolean hasLocalPayload(Context context, String peer, JSONObject message) {
        if (message.optBoolean("outgoing") || message.optBoolean("local_payload")) return true;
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
        if (document != null) { document.dismiss(); document=null; }
        if (infoSheet != null) infoSheet.dismiss();
        if (editor != null) editor.dismiss();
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
        // The gallery assigns its own weighted columns. Decoding must not reset them.
        if (tile) {
            return;
        }
        int w = maxInlineWidth;
        int h = Math.max(dp(96), Math.min(dp(360), Math.round(w / clampAspect(aspect))));
        // ThreadAdapter hosts inline cards in a FrameLayout, including after async decode.
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, h);
        root.setLayoutParams(lp);
    }

    // The core keeps small, encrypted posters across locks. Full decrypted
    // files and bitmaps still belong only to the current unlocked session.
    private Bitmap readPoster(JSONObject media, String key, int session) {
        try {
            String raw = NativeTransfer.chatAction(new JSONObject()
                .put("action", "media_poster").put("media", media).toString());
            if (raw == null || raw.equals("null")) return null;
            JSONObject result = new JSONObject(raw);
            byte[] jpeg = Base64.decode(result.getString("data"), Base64.DEFAULT);
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, opts);
            if (opts.outWidth <= 0 || opts.outHeight <= 0 || Math.max(opts.outWidth, opts.outHeight) > 720) return null;
            Bitmap bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
            synchronized (this) {
                if (generation != session) return null;
                if (bitmap != null) durations.put(key, result.optInt("duration_ms"));
            }
            return bitmap;
        } catch (Exception missing) {
            return null;
        }
    }

    private void writePoster(JSONObject media, Bitmap bitmap, int duration, int session) {
        try {
            float scale = Math.min(1f, 640f / Math.max(bitmap.getWidth(), bitmap.getHeight()));
            Bitmap small = Bitmap.createScaledBitmap(bitmap, Math.max(1, Math.round(bitmap.getWidth() * scale)),
                Math.max(1, Math.round(bitmap.getHeight() * scale)), true);
            ByteArrayOutputStream jpeg = new ByteArrayOutputStream();
            if (!small.compress(Bitmap.CompressFormat.JPEG, 78, jpeg) || jpeg.size() > 192 * 1024
                    || session != generation) return;
            NativeTransfer.chatAction(new JSONObject().put("action", "media_poster")
                .put("media", media).put("data", Base64.encodeToString(jpeg.toByteArray(), Base64.NO_WRAP))
                .put("duration_ms", Math.max(0, duration)).toString());
        } catch (Exception ignored) { /* A disposable thumbnail must never prevent playback. */ }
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
        pillText.setSingleLine(true);
        pillText.setEllipsize(android.text.TextUtils.TruncateAt.END);
        if (tile) {
            pill.setPadding(dp(7), dp(6), dp(7), dp(6));
            piLp.setMarginEnd(dp(3));
        }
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
        String posterKey = key;

        if (onDevice) {
            pillIcon.setVisibility(video ? View.VISIBLE : View.GONE);
            if (video) pillIcon.setImageDrawable(SyzweftDesign.icon(host, R.drawable.chat_play, SyzweftDesign.TEXT_PRIMARY));
            pillText.setText(video ? "Play video" : "Open photo");
        } else {
            pillIcon.setVisibility(View.VISIBLE);
            pillIcon.setImageDrawable(SyzweftDesign.icon(host, R.drawable.chat_download, SyzweftDesign.TEXT_PRIMARY));
            pillText.setText(tile ? sizeText : "Download · " + sizeText);
        }
        root.setContentDescription(pillText.getText() + " · " + name);

        boolean[] explicit = { false };
        int session = generation;
        int decodeBound = 640;

        Runnable load = () -> {
            if (session != generation) return;
            root.setEnabled(false);
            boolean localOnly = onDevice || !explicit[0] || hasLocalPayload(host, peer, message);
            boolean playLocal = video && localOnly && explicit[0];
            if (!playLocal) {
                pillIcon.setVisibility(View.GONE);
                pillText.setText(localOnly ? "Opening…" : "Receiving · " + sizeText);
            }
            (playLocal ? PLAYBACK : bytes > AUTO ? LARGE : IO).execute(() -> {
                if (session != generation) return;
                File scratch = null;
                try {
                    JSONObject request = new JSONObject()
                        .put("target", peer)
                        .put("author", message.opt("author"))
                        .put("id", message.getString("id"))
                        .put("outgoing", message.getBoolean("outgoing"))
                        .put("allow_large", bytes > AUTO)
                        .put("local_only", localOnly);
                    File cached = files.get(key);
                    if (cached != null && !cached.isFile()) cached = null;
                    Bitmap poster = posters.get(posterKey);
                    if (poster == null && onDevice && !explicit[0]) {
                        poster = readPoster(request, key, session);
                    }
                    if (session != generation) return;
                    boolean createPoster = poster == null;
                    if (!video && cached == null && !explicit[0] && poster == null && bytes > AUTO) {
                        host.runOnUiThread(() -> {
                            if (session != generation) return;
                            pillIcon.setVisibility(video ? View.VISIBLE : View.GONE);
                            pillText.setText(video ? "Play video" : "Open photo");
                            root.setEnabled(true);
                        });
                        return;
                    }
                    if (!video && cached == null && (poster == null || explicit[0])) {
                        int dot = name.lastIndexOf('.');
                        String suffix = dot >= 0 ? name.substring(dot) : ".bin";
                        scratch = temporary(host, suffix);
                        try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(scratch, ParcelFileDescriptor.MODE_READ_WRITE)) {
                            NativeTransfer.chatMediaPreview(request.toString(), fd.getFd());
                        }
                        if (!remember(session, key, scratch)) return;
                        cached = scratch;
                        scratch = null;
                    }
                    final File source = cached;
                    int duration = durations.getOrDefault(key, 0);
                    float detectedAspect = aspectRatios.getOrDefault(key, 0f);

                    if (poster != null && detectedAspect <= 0f) {
                        detectedAspect = clampAspect(poster.getWidth() / (float) poster.getHeight());
                    }
                    if (video && poster == null) {
                        LocalVideo.Source local = new LocalVideo.Source(request.toString(), bytes);
                        request.put("local_only", true);
                        try (LocalVideo.Source input = local;
                             MediaMetadataRetriever reader = new MediaMetadataRetriever()) {
                            reader.setDataSource(input);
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
                    } else if (!video && poster == null) {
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
                    final String localRequest = request.put("local_only", true).toString();
                    final LocalVideo.Source playback = video && explicit[0]
                        ? new LocalVideo.Source(localRequest, bytes) : null;
                    final Bitmap thumb = poster;
                    final String vidDuration = InlineVoiceRecorder.duration(duration);
                    host.runOnUiThread(() -> {
                        if (session != generation || host.isDestroyed()) {
                            if (playback != null) playback.close();
                            return;
                        }
                        applyInlineBounds(root, finalAspect, tile);
                        image.setImageBitmap(thumb);
                        if (thumb != null && android.animation.ValueAnimator.areAnimatorsEnabled()) {
                            image.setAlpha(.2f);
                            image.animate().alpha(1f).setDuration(180).start();
                        }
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
                            if (source != null && source.exists()) show(source, name, null, localRequest);
                            else cardLoad(root);
                        });
                        if (explicit[0] && root.isShown() && root.hasWindowFocus()
                                && (playback != null || (source != null && source.exists()))) {
                            show(source, name, playback, localRequest);
                        } else if (playback != null) {
                            playback.close();
                        }
                    });
                    if (createPoster && thumb != null) writePoster(request, thumb, duration, session);
                } catch (Exception e) {
                    host.runOnUiThread(() -> {
                        if (session != generation) return;
                        pill.setVisibility(View.VISIBLE);
                        pillIcon.setVisibility(View.VISIBLE);
                        pillIcon.setImageDrawable(SyzweftDesign.icon(host, R.drawable.chat_retry, SyzweftDesign.STATE_ERROR));
                        pillText.setText(localOnly ? "Couldn’t open · Retry" : "Sender unavailable · Retry");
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
        if (onDevice || files.containsKey(key)) {
            root.post(() -> {
                if (root.isAttachedToWindow() && root.isEnabled() && !explicit[0]) load.run();
            });
        }
        return root;
    }

    private void cardLoad(View view) {
        Object action = view.getTag(R.id.preview_action);
        if (action instanceof Runnable) ((Runnable) action).run();
    }

    private ImageButton lightboxAction(int id, int iconRes, String label, Runnable run) {
        ImageButton btn = new ImageButton(host);
        btn.setId(id);
        btn.setContentDescription(label);
        btn.setTooltipText(label);
        btn.setPadding(dp(12), dp(12), dp(12), dp(12));
        btn.setBackground(SyzweftDesign.pressable(host, SyzweftDesign.SCRIM_DARK, SyzweftDesign.RADIUS_FULL, false));
        btn.setImageDrawable(SyzweftDesign.icon(host, iconRes, Color.WHITE));
        SpringEngine.attachPress(btn);
        btn.setOnClickListener(v -> {
            SpringEngine.Haptics.tick(v);
            run.run();
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(48), dp(48));
        lp.setMarginStart(dp(6));
        btn.setLayoutParams(lp);
        return btn;
    }

    private void show(File file, String name, LocalVideo.Source playback, String localRequest) {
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
        FrameLayout.LayoutParams mediaBounds = new FrameLayout.LayoutParams(-1,-1);
        if (playback != null) mediaBounds.setMargins(0,dp(60),0,dp(82));
        root.addView(stage,mediaBounds);

        LinearLayout topWrap = new LinearLayout(host);
        topWrap.setOrientation(LinearLayout.VERTICAL);

        LinearLayout header = new LinearLayout(host);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(6),dp(6),dp(12),dp(8));
        header.setBackground(new android.graphics.drawable.GradientDrawable(
            android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,new int[]{0xe0000000,0x99000000,0}));
        header.addView(lightboxAction(R.id.szw_lightbox_close,R.drawable.chat_close,"Close",dialog::dismiss));
        LinearLayout caption = new LinearLayout(host);
        caption.setOrientation(LinearLayout.VERTICAL);
        caption.setPadding(dp(10),0,dp(8),0);
        TextView title = new TextView(host);
        SyzweftDesign.applyText(title,SyzweftDesign.BODY,SyzweftDesign.SEMIBOLD,Color.WHITE,false);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        title.setText(name);
        caption.addView(title);
        TextView details = new TextView(host);
        SyzweftDesign.applyText(details,SyzweftDesign.CAPTION,SyzweftDesign.MEDIUM,0xffc7cad4,false);
        String size = Formatter.formatFileSize(host,playback==null?file.length():playback.getSize());
        details.setText((playback==null?"Photo":"Video")+"  ·  "+size);
        caption.addView(details);
        header.addView(caption,new LinearLayout.LayoutParams(0,-2,1));
        header.addView(lightboxAction(View.NO_ID,R.drawable.chat_info,"File details",()->{
            LinearLayout info = new LinearLayout(host);
            TextView data = new TextView(host);
            SyzweftDesign.applyText(data,SyzweftDesign.BODY,SyzweftDesign.MEDIUM,SyzweftDesign.TEXT_PRIMARY,false);
            data.setText(name+"\n"+size);
            data.setTextIsSelectable(true);
            info.addView(data);
            infoSheet = ChatChrome.bottomSheet(host,"File details",info);
        }));
        topWrap.addView(header);
        root.addView(topWrap,new FrameLayout.LayoutParams(-1,-2,Gravity.TOP));

        LinearLayout actions = new LinearLayout(host);
        actions.setGravity(Gravity.CENTER);
        actions.setPadding(dp(2),dp(6),dp(8),dp(6));
        actions.setBackground(SyzweftDesign.surface(host,0xf21c1c21,32));
        FrameLayout.LayoutParams dock = new FrameLayout.LayoutParams(-2,-2,Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL);
        dock.bottomMargin=dp(16);
        root.addView(actions,dock);
        ImageButton saveBtn=lightboxAction(R.id.szw_lightbox_save,R.drawable.chat_download,"Save",()->save(file,name,localRequest));
        saveBtn.setBackground(SyzweftDesign.surface(host,SyzweftDesign.ACCENT,24));
        saveBtn.setColorFilter(SyzweftDesign.ACTION_INK);
        actions.addView(saveBtn);

        if (ValueAnimator.areAnimatorsEnabled()) {
            stage.setAlpha(0f);
            stage.setScaleX(0.95f);
            stage.setScaleY(0.95f);
            SpringEngine.animateScale(stage, 1f, SpringEngine.SMOOTH, null);
            stage.animate().alpha(1f).setDuration(180).start();
        }

        if (playback != null) {
            LocalVideo player = new LocalVideo(host, playback);
            actions.addView(lightboxAction(View.NO_ID,R.drawable.chat_clock,"Playback speed",player::changeSpeed),actions.indexOfChild(saveBtn));
            stage.addView(player, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
            dialog.setOnDismissListener(d -> {
                player.release();
                playing = null;
                viewer = null;
            });
        } else {
            ZoomableImageView zoomView = new ZoomableImageView(host, () -> {
                boolean hidden = topWrap.getVisibility() == View.VISIBLE;
                actions.setVisibility(hidden ? View.GONE : View.VISIBLE);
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

            actions.addView(lightboxAction(View.NO_ID,R.drawable.chat_edit,"Edit and save copy",()->{
                editor = PhotoEditor.open(host,android.net.Uri.fromFile(file),false,IO,null,bitmap->IO.execute(()->{
                    try {
                        String path = DeviceFiles.editedPhoto(host,bitmap);
                        host.runOnUiThread(()->Toast.makeText(host,"Saved to "+path,Toast.LENGTH_SHORT).show());
                    } catch(Exception e) {
                        host.runOnUiThread(()->Toast.makeText(host,"Could not save copy",Toast.LENGTH_SHORT).show());
                    } finally { bitmap.recycle(); }
                }));
            }),actions.indexOfChild(saveBtn));
            ImageButton zoomBtn = lightboxAction(R.id.szw_lightbox_zoom, R.drawable.chat_zoom, "Zoom", zoomView::toggleZoom);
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

    private void save(File file, String name, String localRequest) {
        IO.execute(() -> {
            try {
                String folder = file == null ? DeviceFiles.video(host, localRequest, name)
                    : DeviceFiles.media(host, file, name);
                host.runOnUiThread(() -> {
                    SpringEngine.Haptics.confirm(viewer == null ? null : viewer.getWindow().getDecorView());
                    Toast.makeText(host, "Saved to " + folder, Toast.LENGTH_SHORT).show();
                });
            } catch (Exception e) {
                host.runOnUiThread(() -> Toast.makeText(host, "Couldn’t save this file. Check free storage and try again.", Toast.LENGTH_LONG).show());
            }
        });
    }

    /** Pinch-to-zoom, double-tap, and clamped-pan Matrix ImageView. */
    static final class ZoomableImageView extends ImageView {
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
