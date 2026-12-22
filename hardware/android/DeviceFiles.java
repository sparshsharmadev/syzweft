package dev.syzweft.signingtest;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.webkit.MimeTypeMap;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.Locale;
import org.json.JSONObject;

/** Publish only completed, user-requested copies outside the private encrypted store. */
final class DeviceFiles {
    private interface Writer {
        void write(ContentResolver resolver, Uri uri) throws Exception;
    }

    static String document(Context context, String peer, String author, String id, String name,
                           boolean self) throws Exception {
        boolean group = peer.length() == 32;
        boolean sent = !group && "sent".equals(author);
        if (!self && !sent) {
            JSONObject request = new JSONObject().put("id", id);
            if (group) request.put("action", "download_group").put("group", peer).put("author", author);
            else request.put("action", "download").put("peer", peer);
            // An offer can arrive before any bytes. The core reuses verified local payloads.
            NativeTransfer.chatAction(request.toString());
        }
        return publish(context, name, false, (resolver, uri) -> {
            try (ParcelFileDescriptor fd = resolver.openFileDescriptor(uri, "rw")) {
                if (fd == null) throw new IOException("Cannot open Downloads");
                NativeTransfer.chatExport(peer, group || sent ? author : "", id, fd.getFd());
            }
        });
    }

    static String editedPhoto(Context context, android.graphics.Bitmap bitmap) throws Exception {
        return publish(context,"Syzweft-"+System.currentTimeMillis()+".jpg",true,(resolver,uri)->{
            try(OutputStream out=resolver.openOutputStream(uri)){
                if(out==null || !bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG,94,out))
                    throw new IOException("Cannot save copy");
            }
        });
    }

    static String video(Context context, String localRequest, String name) throws Exception {
        return publish(context, name, true, (resolver, uri) -> {
            try (ParcelFileDescriptor fd = resolver.openFileDescriptor(uri, "rw")) {
                if (fd == null) throw new IOException("Cannot open media folder");
                NativeTransfer.chatMediaPreview(localRequest, fd.getFd());
            }
        });
    }

    static String media(Context context, File file, String name) throws Exception {
        return publish(context, name, true, (resolver, uri) -> {
            try (OutputStream out = resolver.openOutputStream(uri)) {
                if (out == null) throw new IOException("Cannot open media folder");
                Files.copy(file.toPath(), out);
            }
        });
    }

    private static String publish(Context context, String name, boolean media, Writer writer) throws Exception {
        name = name.replaceAll("[\\\\/\\p{Cntrl}]", "_").trim();
        if (name.isEmpty() || name.equals(".") || name.equals("..")) name = "attachment";
        int dot = name.lastIndexOf('.');
        String mime = dot < 0 ? null : MimeTypeMap.getSingleton().getMimeTypeFromExtension(
            name.substring(dot + 1).toLowerCase(Locale.ROOT));
        if (mime == null) mime = "application/octet-stream";
        Uri collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
        String directory = Environment.DIRECTORY_DOWNLOADS;
        if (media && mime.startsWith("image/")) {
            directory = Environment.DIRECTORY_PICTURES;
            collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
        } else if (media && mime.startsWith("video/")) {
            directory = Environment.DIRECTORY_MOVIES;
            collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI;
        }
        String path = directory + "/Syzweft";
        ContentResolver resolver = context.getContentResolver();
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        values.put(MediaStore.MediaColumns.MIME_TYPE, mime);
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, path + "/");
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri uri = resolver.insert(collection, values);
        if (uri == null) throw new IOException("Cannot create file in " + path);
        try {
            writer.write(resolver, uri);
            values.clear();
            values.put(MediaStore.MediaColumns.IS_PENDING, 0);
            if (resolver.update(uri, values, null, null) != 1) throw new IOException("Cannot finish saving file");
            return directory.equals(Environment.DIRECTORY_DOWNLOADS) ? "Downloads/Syzweft" : path;
        } catch (Exception error) {
            try { resolver.delete(uri, null, null); } catch (RuntimeException ignored) {}
            throw error;
        }
    }
}
