package dev.syzweft.signingtest;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.io.File;
import java.nio.file.Files;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Local quick resume. Never retain the account password or transfer this credential. */
final class DeviceSession {
    private static final String ALIAS = "syzweft.session.v1";
    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(ALIAS, Context.MODE_PRIVATE);
    }
    static boolean required(Context c) { return prefs(c).getBoolean("require", false); }
    static boolean available(Context c) { return !required(c) && prefs(c).contains("key"); }

    private static KeyStore vault() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        return store;
    }
    private static byte[] binding(Context c) throws Exception {
        // A restore, re-key, or account change invalidates the saved session.
        File key = new File(c.getFilesDir(), "transfer-state/device.key");
        return MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(key.toPath()));
    }
    static synchronized void forget(Context c) {
        prefs(c).edit().remove("key").remove("iv").commit();
        try { vault().deleteEntry(ALIAS); } catch (Exception ignored) {}
    }
    static synchronized boolean setRequired(Context c, boolean enabled) {
        if (enabled) forget(c);
        if (!prefs(c).edit().putBoolean("require", enabled).commit()) return false;
        if (enabled || remember(c)) return true;
        prefs(c).edit().putBoolean("require", true).commit();
        return false;
    }
    static synchronized boolean remember(Context c) {
        if (required(c)) return false;
        byte[] raw = null;
        try {
            raw = NativeTransfer.chatSessionKey();
            KeyGenerator generator = KeyGenerator.getInstance("AES", "AndroidKeyStore");
            generator.init(new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, generator.generateKey());
            cipher.updateAAD(binding(c));
            return prefs(c).edit().putString("key", Base64.encodeToString(cipher.doFinal(raw), Base64.NO_WRAP))
                .putString("iv", Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP)).commit();
        } catch (Exception unavailable) {
            forget(c);
            return false;
        } finally { if (raw != null) Arrays.fill(raw, (byte)0); }
    }
    static synchronized byte[] unwrap(Context c) throws Exception {
        if (!available(c)) throw new IllegalStateException("App locked");
        SharedPreferences p = prefs(c);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, (SecretKey)vault().getKey(ALIAS, null),
            new GCMParameterSpec(128, Base64.decode(p.getString("iv",""), Base64.NO_WRAP)));
        cipher.updateAAD(binding(c));
        return cipher.doFinal(Base64.decode(p.getString("key",""), Base64.NO_WRAP));
    }
    static synchronized boolean resume(Context c, boolean callsOnly) {
        if (!available(c)) return false;
        byte[] raw = null;
        try {
            raw = unwrap(c);
            NativeTransfer.chatResume(new File(c.getFilesDir(),"transfer-state").getAbsolutePath(), raw, callsOnly);
            return true;
        } catch (Exception unavailable) {
            android.util.Log.w("Syzweft", "Session requires sign-in");
            return false;
        } finally { if (raw != null) Arrays.fill(raw, (byte)0); }
    }
    static void endCall(Context c) {
        NativeTransfer.chatEndCallSession();
        if (PushDelivery.enabled(c)) NativeTransfer.chatReceiverIdle();
    }
}
