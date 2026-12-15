package dev.syzweft.signingtest;

import android.app.Activity;
import android.content.SharedPreferences;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.CancellationSignal;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.Arrays;
import java.util.function.Consumer;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.spec.GCMParameterSpec;

// Device-local opt-in only. The original passphrase still goes through chatStart,
// including the same KDF, device key and enrollment checks as manual entry.
final class BiometricUnlock {
    private static final String ALIAS = "syzweft.unlock.v1";
    private static final int STRONG = BiometricManager.Authenticators.BIOMETRIC_STRONG;
    private final Activity host;
    private final SharedPreferences prefs;
    private final Consumer<String> feedback;
    private CancellationSignal pending;

    BiometricUnlock(Activity host, Consumer<String> feedback) {
        this.host = host;
        this.feedback = feedback;
        prefs = host.getSharedPreferences("local_unlock",Activity.MODE_PRIVATE);
    }

    boolean available() {
        try { return host.getSystemService(BiometricManager.class).canAuthenticate(STRONG) == BiometricManager.BIOMETRIC_SUCCESS; }
        catch (SecurityException unavailable) { return false; }
    }

    boolean enabled() { return prefs.contains("ciphertext") && prefs.contains("iv"); }

    void cancel() {
        if (pending != null) pending.cancel();
        pending = null;
    }

    private KeyStore store() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        return store;
    }

    void disable() {
        cancel();
        prefs.edit().clear().apply();
        try { store().deleteEntry(ALIAS); }
        catch (Exception unavailable) { feedback.accept("Couldn’t clear the device key. Try again."); }
    }

    void enroll(String secret) {
        try {
            KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore");
            generator.init(new KeyGenParameterSpec.Builder(ALIAS,KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setUserAuthenticationRequired(true)
                .setUserAuthenticationParameters(0,KeyProperties.AUTH_BIOMETRIC_STRONG)
                .setInvalidatedByBiometricEnrollment(true)
                .build());
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE,generator.generateKey());
            prompt(cipher,true,authenticated -> {
                byte[] plain = secret.getBytes(StandardCharsets.UTF_8);
                try {
                    byte[] wrapped = authenticated.doFinal(plain);
                    prefs.edit().putString("iv",Base64.encodeToString(authenticated.getIV(),Base64.NO_WRAP))
                        .putString("ciphertext",Base64.encodeToString(wrapped,Base64.NO_WRAP)).apply();
                    feedback.accept("Biometric unlock enabled on this phone.");
                } finally { Arrays.fill(plain,(byte)0); }
            });
        } catch (Exception unavailable) { feedback.accept("Biometric setup unavailable. Keep using your passphrase."); }
    }

    void unlock(Consumer<String> start) {
        try {
            byte[] iv = Base64.decode(prefs.getString("iv",""),Base64.NO_WRAP);
            byte[] wrapped = Base64.decode(prefs.getString("ciphertext",""),Base64.NO_WRAP);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE,store().getKey(ALIAS,null),new GCMParameterSpec(128,iv));
            prompt(cipher,false,authenticated -> {
                byte[] plain = authenticated.doFinal(wrapped);
                try { start.accept(new String(plain,StandardCharsets.UTF_8)); }
                finally { Arrays.fill(plain,(byte)0); }
            });
        } catch (Exception unavailable) {
            feedback.accept("Use your passphrase, then reset biometrics in Settings.");
        }
    }

    private interface Operation { void run(Cipher cipher) throws Exception; }

    private void prompt(Cipher cipher, boolean setup, Operation op) {
        cancel();
        CancellationSignal request = pending = new CancellationSignal();
        BiometricPrompt prompt = new BiometricPrompt.Builder(host)
            .setTitle(setup ? "Enable biometric unlock" : "Unlock Syzweft")
            .setSubtitle(setup ? "Keep your passphrase for recovery." : "Confirm your identity on this phone.")
            .setAllowedAuthenticators(STRONG)
            .setNegativeButton(setup ? "Cancel" : "Use passphrase",host.getMainExecutor(),(d,w) -> cancel())
            .build();
        prompt.authenticate(new BiometricPrompt.CryptoObject(cipher),request,host.getMainExecutor(),
            new BiometricPrompt.AuthenticationCallback() {
                @Override public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                    if (pending != request || host.isDestroyed() || host.isFinishing()) return;
                    pending = null;
                    try { op.run(result.getCryptoObject().getCipher()); }
                    catch (Exception failed) { feedback.accept("Biometric unlock failed. Use your passphrase."); }
                }
                @Override public void onAuthenticationError(int error, CharSequence message) {
                    if (pending != request) return;
                    pending = null;
                    feedback.accept(message.toString());
                }
            });
    }
}
