package dev.syzweft.signingtest;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.system.Os;
import android.system.OsConstants;

import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;

final class DocumentFiles {
    private DocumentFiles() {}

    static ParcelFileDescriptor openPayload(Context context, Uri selected) throws Exception {
        ParcelFileDescriptor source = context.getContentResolver().openFileDescriptor(selected, "r");
        if (source == null) {
            throw new IllegalStateException("Could not open the selected file");
        }
        try {
            if (OsConstants.S_ISREG(Os.fstat(source.getFileDescriptor()).st_mode)) {
                ParcelFileDescriptor regular = source;
                source = null;
                return regular;
            }
            File temporary = File.createTempFile("send-", ".tmp", context.getCacheDir());
            try (ParcelFileDescriptor staged = ParcelFileDescriptor.open(temporary, ParcelFileDescriptor.MODE_READ_WRITE)) {
                if (!temporary.delete()) {
                    throw new IllegalStateException("Could not prepare a private file buffer");
                }
                try (OutputStream output = new ParcelFileDescriptor.AutoCloseOutputStream(
                         ParcelFileDescriptor.dup(staged.getFileDescriptor()))) {
                    InputStream input = new ParcelFileDescriptor.AutoCloseInputStream(source);
                    source = null;
                    try (InputStream ownedInput = input) {
                        byte[] bytes = new byte[128 * 1024];
                        int count;
                        while ((count = ownedInput.read(bytes)) != -1) {
                            output.write(bytes, 0, count);
                        }
                    }
                }
                return ParcelFileDescriptor.dup(staged.getFileDescriptor());
            } finally {
                temporary.delete();
            }
        } finally {
            if (source != null) {
                source.close();
            }
        }
    }

    static String displayName(Context context, Uri uri) {
        try (Cursor cursor = context.getContentResolver().query(uri,
                new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                String name = cursor.getString(0);
                if (name != null && !name.trim().isEmpty()) return name;
            }
        }
        return "Selected file";
    }

}
