package dev.syzweft.signingtest;

import android.app.*;
import android.content.*;
import android.graphics.*;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import android.text.format.Formatter;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import org.json.JSONObject;

final class MediaCache {
    private static final ExecutorService IO = Executors.newSingleThreadExecutor();
    // Explicit large downloads must never hold up visible thumbnails.
    private static final ExecutorService LARGE = Executors.newSingleThreadExecutor();
    private final Activity host;
    private final int width;
    private final Map<String,File> files = new ConcurrentHashMap<>();
    private volatile int generation;
    private Dialog viewer;
    private volatile File playing;
    private static final long AUTO = 16L << 20, LIMIT = 1L << 30;
    private final android.util.LruCache<String,Bitmap> posters = new android.util.LruCache<String,Bitmap>(12 << 20) {
        @Override protected int sizeOf(String key,Bitmap value) { return value.getAllocationByteCount(); }
    };
    private final Map<String,Integer> durations = new ConcurrentHashMap<>();

    // The same immutable bytes go to JNI and the local viewer. Only an outgoing
    // message whose authenticated SHA-256 matches can select this session file.
    void attach(String recipient,String name,long length,ParcelFileDescriptor source) throws Exception {
        int session = generation;
        if (length <= AUTO || length > LIMIT || !name.toLowerCase(Locale.ROOT).matches(".*[.](mp4|mov|webm|mkv)")
                || host.getCacheDir().getUsableSpace() < length*3 + (64L << 20)) {
            NativeTransfer.chatAttach(recipient,name,source.getFd());
            return;
        }
        android.system.Os.lseek(source.getFileDescriptor(),0,android.system.OsConstants.SEEK_SET);
        File copy = temporary(host,".video");
        try {
            java.security.MessageDigest hash = java.security.MessageDigest.getInstance("SHA-256");
            try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(source.getFileDescriptor()));
                 OutputStream out = new java.security.DigestOutputStream(new FileOutputStream(copy),hash)) {
                byte[] buf = new byte[262144];
                long written = 0;
                for(int n;(n=in.read(buf))!=-1;) {
                    if (generation != session || (written+=n)>length) throw new IOException("File changed during send");
                    out.write(buf,0,n);
                }
                if (written!=length) throw new IOException("File size changed. Select it again.");
            }
            org.json.JSONArray digest = new org.json.JSONArray();
            for(byte b:hash.digest()) digest.put(b&255);
            try (ParcelFileDescriptor fd=ParcelFileDescriptor.open(copy,ParcelFileDescriptor.MODE_READ_ONLY)) {
                if (session!=generation) return;
                NativeTransfer.chatAttach(recipient,name,fd.getFd());
            }
            if (remember(session,"sent:"+digest,copy)) copy=null;
        } finally { if (copy!=null) copy.delete(); }
    }

    private synchronized boolean remember(int session,String key,File file) {
        if (session!=generation) return false;
        long total=file.length();
        for (File f:files.values()) total+=f.length();
        for (Map.Entry<String,File> entry:files.entrySet()) {
            if (total<=LIMIT) break;
            File old=entry.getValue();
            if (!old.equals(playing) && files.remove(entry.getKey(),old)) {
                total-=old.length();
                old.delete();
            }
        }
        File old=files.put(key,file);
        if (old!=null && !old.equals(playing)) old.delete();
        return true;
    }

    // This is a display hint only. Rust still verifies the entire sealed file.
    private boolean local(String peer,JSONObject message) {
        if (message.optBoolean("outgoing")) return true;
        String id=message.optString("id"),author=message.optString("author");
        if (!id.matches("[0-9a-f]{32}")) return false;
        String folder;
        if (peer.matches("[0-9a-f]{64}")) folder="incoming/"+peer;
        else if (peer.matches("[0-9a-f]{32}") && author.matches("[0-9a-f]{64}"))
            folder="groups/"+peer+"/"+author;
        else return false;
        return new File(host.getFilesDir(),"transfer-state/chat-files/"+folder+"/"+id+".szw").isFile();
    }

    MediaCache(Activity host) {
        this.host = host;
        width = Math.min(dp(340),host.getResources().getDisplayMetrics().widthPixels*3/4);
    }

    private int dp(int n) { return Math.round(n*host.getResources().getDisplayMetrics().density); }
    private static File dir(Context c) { return new File(c.getCacheDir(),"media-cache"); }
    static File temporary(Context c,String suffix) throws IOException {
        File root = dir(c);
        if (!root.isDirectory() && !root.mkdirs() && !root.isDirectory()) throw new IOException("Cache unavailable");
        return File.createTempFile("media-",suffix,root);
    }

    static void clear(Context c) {
        File[] files = dir(c).listFiles();
        if (files != null) for (File f:files) f.delete();
    }

    synchronized void close() {
        posters.evictAll();
        durations.clear();
        generation++;
        if (viewer != null) viewer.dismiss();
        files.clear();
        clear(host);
    }

    static int kind(JSONObject file) {
        String name = file.optString("name").toLowerCase(Locale.ROOT);
        if (file.optLong("length") > 1073741824L) return 2;
        if (name.matches(".*[.](jpg|jpeg|png|webp|gif)")) return 0;
        if (name.matches(".*[.](mp4|webm|mov|mkv)")) return 1;
        return 2;
    }

    private static Bitmap decode(File file,int bound) {
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getPath(),opts);
        int edge = Math.max(opts.outHeight,opts.outWidth);
        if (edge <= 0 || edge > 65536) return null;
        opts.inSampleSize = 1;
        while (edge / opts.inSampleSize > bound) opts.inSampleSize *= 2;
        opts.inJustDecodeBounds = false;
        return BitmapFactory.decodeFile(file.getPath(),opts);
    }

    FrameLayout card(String peer, JSONObject message, boolean tile) {
        JSONObject attachment = message.optJSONObject("attachment");
        String name = attachment.optString("name");
        boolean video = kind(attachment)==1;
        String key = message.optBoolean("outgoing") && attachment.optJSONArray("hash") != null
            ? "sent:"+attachment.optJSONArray("hash") : peer + ":" + message.optString("author") + ":" + message.optString("id") + ":" + message.optBoolean("outgoing");
        FrameLayout root = new FrameLayout(host);
        root.setBackgroundResource(R.drawable.chat_preview);
        root.setClipToOutline(true);
        ChatChrome.springPress(root);
        root.setContentDescription("Open " + name);
        int size = tile ? dp(112) : width;
        root.setLayoutParams(new LinearLayout.LayoutParams(size,tile ? size : size*3/4));
        ImageView image = new ImageView(host);
        image.setScaleType(ImageView.ScaleType.CENTER_CROP);
        root.addView(image,new FrameLayout.LayoutParams(-1,-1));
        TextView badge = new TextView(host);
        badge.setGravity(Gravity.CENTER);
        badge.setTextColor(Color.WHITE);
        badge.setTextSize(12);
        badge.setTypeface(Typeface.DEFAULT_BOLD);
        android.graphics.drawable.GradientDrawable pillBg = new android.graphics.drawable.GradientDrawable();
        pillBg.setCornerRadius(dp(99));
        pillBg.setColor(0xb8000000);

        badge.setBackground(pillBg);
        badge.setPadding(dp(12),dp(6),dp(12),dp(6));
        root.addView(badge,new FrameLayout.LayoutParams(-2,-2,Gravity.CENTER));
        long bytes = attachment.optLong("length");
        boolean onDevice = local(peer,message);
        String sizeText = Formatter.formatFileSize(host,bytes);
        String posterKey=key+":"+size;
        badge.setText(onDevice ? (video ? "▶  Play video" : "Open photo")
            : "↓  Download  ·  " + sizeText);
        root.setContentDescription(badge.getText()+" · "+name);
        boolean[] explicit = {false};
        int session = generation;
        Runnable load = () -> {
            if (session != generation) return;
            root.setEnabled(false);
            badge.setText(onDevice ? "Opening…" : "Receiving  ·  "+sizeText);
            (bytes > AUTO ? LARGE : IO).execute(() -> {
                if (session != generation) return;
                File scratch = null;
                try {
                    File cached = files.get(key);
                    if (cached == null || !cached.exists()) {
                        scratch = temporary(host,name.substring(name.lastIndexOf('.')));
                        JSONObject request = new JSONObject().put("target",peer).put("author",message.opt("author"))
                            .put("id",message.getString("id")).put("outgoing",message.getBoolean("outgoing"))
                            .put("allow_large",bytes > AUTO);
                        try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(scratch,ParcelFileDescriptor.MODE_READ_WRITE)) {
                            NativeTransfer.chatMediaPreview(request.toString(),fd.getFd());
                        }
                        if (!remember(session,key,scratch)) return;
                        cached = scratch;
                        scratch = null;
                    }
                    final File source = cached;
                    Bitmap poster = posters.get(posterKey);
                    int duration = durations.getOrDefault(key,0);
                    if (poster == null && video) {
                        try (MediaMetadataRetriever reader = new MediaMetadataRetriever()) {
                            reader.setDataSource(source.getPath());
                            duration = Integer.parseInt(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
                            poster = reader.getScaledFrameAtTime(0,MediaMetadataRetriever.OPTION_CLOSEST_SYNC,size,size);
                        } catch (Exception unsupported) { /* Keep native playback and download available. */ }
                    } else if (poster==null) poster=decode(source,Math.min(size,960));
                    synchronized (MediaCache.this) {
                        if (session!=generation) return;
                        if (poster!=null) posters.put(posterKey,poster);
                        if (duration>0) durations.put(key,duration);
                    }
                    Bitmap thumb = poster;
                    String hint = video ? "▶  " + InlineVoiceRecorder.duration(duration) : "Open photo";
                    host.runOnUiThread(() -> {
                        if (session != generation || host.isDestroyed()) return;
                        image.setImageBitmap(thumb);
                        root.setContentDescription((video ? "Play " : "View ") + name);
                        badge.setText(hint);
                        badge.setVisibility(video || thumb == null ? View.VISIBLE : View.GONE);
                        root.setEnabled(true);
                        root.setOnClickListener(v -> {
                            if (source.exists()) show(source,name,video);
                            else cardLoad(root);
                        });
                        if (explicit[0] && root.isShown() && host.hasWindowFocus() && source.exists()) show(source,name,video);
                    });
                } catch (Exception e) {
                    host.runOnUiThread(() -> {
                        if (session!=generation) return;
                        badge.setVisibility(View.VISIBLE);
                        badge.setText(onDevice ? "Couldn’t open · Retry" : "Sender unavailable · Retry");
                        root.setEnabled(true);
                    });
                } finally { if (scratch != null) scratch.delete(); }
            });
        };
        root.setTag(R.id.preview_action,(Runnable)() -> {
            explicit[0]=true;
            badge.setVisibility(View.VISIBLE);
            load.run();
        });
        root.setOnClickListener(v -> cardLoad(root));
        if (bytes <= AUTO || files.containsKey(key)) root.post(() -> {
            if (root.isAttachedToWindow()) load.run();
        });
        return root;
    }

    private void cardLoad(View view) {
        ((Runnable)view.getTag(R.id.preview_action)).run();
    }

    private Button action(String name,Runnable run) {
        Button b = new Button(host);
        b.setText(name);
        b.setTextColor(host.getColor(R.color.chat_ink));
        b.setTextSize(13);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setAllCaps(false);
        b.setStateListAnimator(null);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(dp(48));
        b.setMinimumHeight(dp(48));
        b.setBackground(ChatChrome.weightedPill(host,host.getColor(R.color.chat_field),0,12,false));
        b.setPadding(dp(14),dp(4),dp(14),dp(4));
        ChatChrome.springPress(b);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2,-2);
        lp.setMargins(dp(4), dp(6), dp(4), dp(6));
        b.setLayoutParams(lp);
        b.setOnClickListener(v -> run.run());
        return b;
    }

    private void show(File file,String name,boolean video) {
        playing=file;
        Dialog dialog = viewer = new Dialog(host,android.R.style.Theme_Material_NoActionBar_Fullscreen);
        LinearLayout body = new LinearLayout(host);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setBackgroundColor(Color.BLACK);
        body.setOnApplyWindowInsetsListener((v,insets) -> {
            Insets safe = insets.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout());
            v.setPadding(safe.left,safe.top,safe.right,safe.bottom);
            return WindowInsets.CONSUMED;
        });
        LinearLayout actions = new LinearLayout(host);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        actions.setBackgroundColor(0xff0b0d10);
        actions.setPadding(dp(12), dp(8), dp(12), dp(8));
        Button backBtn = action("Close", dialog::dismiss);
        actions.addView(backBtn);
        TextView titleTv = new TextView(host);
        titleTv.setText(name);
        titleTv.setTextColor(Color.WHITE);
        titleTv.setTextSize(14);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        titleTv.setSingleLine(true);
        titleTv.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        titleTv.setPadding(dp(12), 0, dp(12), 0);
        actions.addView(titleTv, new LinearLayout.LayoutParams(0, -2, 1));
        actions.addView(action("Save", () -> save(file, name)));
        body.addView(actions, new LinearLayout.LayoutParams(-1, -2));
        View div = new View(host);
        div.setBackgroundColor(0xff232832);
        body.addView(div, new LinearLayout.LayoutParams(-1, 1));
        FrameLayout stage = new FrameLayout(host);
        body.addView(stage,new LinearLayout.LayoutParams(-1,0,1));
        if (android.animation.ValueAnimator.areAnimatorsEnabled()) {
            stage.setAlpha(0f);
            stage.setScaleX(0.95f);
            stage.setScaleY(0.95f);
            stage.animate().alpha(1f).scaleX(1f).scaleY(1f)
                .setInterpolator(ChatChrome.IOS_EASE).setDuration(240).start();
        }
        if (video) {
            VideoView player = new VideoView(host);
            stage.addView(player,new FrameLayout.LayoutParams(-1,-1,Gravity.CENTER));
            MediaController controls = new MediaController(host);
            player.setMediaController(controls);
            controls.setAnchorView(stage);
            player.setOnErrorListener((mp,what,extra) -> {
                Toast.makeText(host,"Format unavailable. Save to Downloads to open with another player.",Toast.LENGTH_LONG).show();
                return true;
            });
            player.setVideoURI(Uri.fromFile(file));
            player.start();
            dialog.setOnDismissListener(d -> { player.stopPlayback(); playing=null; viewer = null; });
        } else {
            ImageView image = new ImageView(host);
            image.setScaleType(ImageView.ScaleType.FIT_CENTER);
            stage.addView(image,new FrameLayout.LayoutParams(-1,-1));
            actions.addView(action("Zoom",() -> {
                float zoom = image.getScaleX()==1 ? 2.5f : 1;
                image.animate().scaleX(zoom).scaleY(zoom).translationX(0).translationY(0).setDuration(150).start();
            }));
            GestureDetector pan = new GestureDetector(host,new GestureDetector.SimpleOnGestureListener() {
                @Override public boolean onDown(android.view.MotionEvent e) {return true;}
                @Override public boolean onScroll(android.view.MotionEvent a,android.view.MotionEvent b,float x,float y) {
                    if (image.getScaleX() > 1) {
                        image.setTranslationX(image.getTranslationX()-x);
                        image.setTranslationY(image.getTranslationY()-y);
                    }
                    return true;
                }
            });
            stage.setOnTouchListener((v,e) -> pan.onTouchEvent(e));
            IO.execute(() -> {
                Bitmap photo = decode(file,3072);
                host.runOnUiThread(() -> {
                    if (dialog.isShowing()) {
                        image.setImageBitmap(photo);
                        if (photo == null) Toast.makeText(host,"Unable to display this photo.",Toast.LENGTH_SHORT).show();
                    }
                });
            });
            dialog.setOnDismissListener(d -> { playing=null; viewer = null; });
        }
        dialog.setContentView(body);
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.show();
        dialog.getWindow().setLayout(-1,-1);
    }

    private void save(File file,String name) {
        IO.execute(() -> {
            ContentResolver resolver = host.getContentResolver();
            Uri uri = null;
            try {
                ContentValues values = new ContentValues();
                values.put(MediaStore.Downloads.DISPLAY_NAME,name);
                values.put(MediaStore.Downloads.IS_PENDING,1);
                uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,values);
                if (uri == null) throw new IOException();
                try (OutputStream out = resolver.openOutputStream(uri)) { java.nio.file.Files.copy(file.toPath(),out); }
                values.clear();
                values.put(MediaStore.Downloads.IS_PENDING,0);
                if (resolver.update(uri,values,null,null)==0) throw new IOException();
                host.runOnUiThread(() -> Toast.makeText(host,"Saved to Downloads",Toast.LENGTH_SHORT).show());
            } catch (Exception e) {
                if (uri != null) resolver.delete(uri,null,null);
                host.runOnUiThread(() -> Toast.makeText(host,"Couldn’t save to Downloads",Toast.LENGTH_SHORT).show());
            }
        });
    }
}
