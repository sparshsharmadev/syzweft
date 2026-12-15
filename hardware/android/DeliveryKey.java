package dev.syzweft.signingtest;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.io.File;
import java.io.IOException;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** A transport credential for receiving sealed packets. Cannot open chats or sign as the user. */
final class DeliveryKey {
    private static final String ALIAS = "syzweft.incoming.v1";

    private static SharedPreferences settings(Context context) {
        return context.getSharedPreferences(ALIAS, Context.MODE_PRIVATE);
    }

    static boolean configured(Context context) {
        File state = new File(context.getFilesDir(), "transfer-state");
        return settings(context).contains("wrapped") && new File(state, "chat.enc").isFile()
            && !new File(state, "chat-moved").exists();
    }

    static synchronized boolean start(Context context, boolean provision) {
        if (!provision && !configured(context)) return false;
        byte[] seed = null;
        try {
            KeyStore keys = KeyStore.getInstance("AndroidKeyStore");
            keys.load(null);
            SharedPreferences prefs = settings(context);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            if (!prefs.contains("wrapped")) {
                if (!provision) return false;
                KeyGenerator generator = KeyGenerator.getInstance("AES", "AndroidKeyStore");
                generator.init(new KeyGenParameterSpec.Builder(ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
                cipher.init(Cipher.ENCRYPT_MODE, generator.generateKey());
                seed = new byte[32];
                new SecureRandom().nextBytes(seed);
                if (!prefs.edit().putString("iv", Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP))
                    .putString("wrapped", Base64.encodeToString(cipher.doFinal(seed), Base64.NO_WRAP))
                    .commit()) throw new IOException("Could not save incoming key");
            } else {
                SecretKey key = (SecretKey)keys.getKey(ALIAS, null);
                cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128,
                    Base64.decode(prefs.getString("iv", ""), Base64.NO_WRAP)));
                seed = cipher.doFinal(Base64.decode(prefs.getString("wrapped", ""), Base64.NO_WRAP));
            }
            NativeTransfer.chatMailboxStart(new File(context.getFilesDir(),"transfer-state").getAbsolutePath(), seed);
            return true;
        } catch (Exception failure) {
            android.util.Log.w("Syzweft", "Background delivery unavailable: " + failure.getClass().getSimpleName());
            return false;
        } finally {
            if (seed != null) Arrays.fill(seed, (byte)0);
        }
    }
}
