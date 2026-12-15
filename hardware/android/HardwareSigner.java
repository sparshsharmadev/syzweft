package dev.syzweft.signingtest;

import android.content.Context;
import android.content.pm.PackageManager;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyInfo;
import android.security.keystore.KeyProperties;
import android.security.keystore.StrongBoxUnavailableException;

import java.security.KeyFactory;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.nio.charset.StandardCharsets;

final class HardwareSigner {
    private static final String ALIAS = "syzweft-signing-test-v1";
    private static final byte[] TRANSFER_DOMAIN =
        "syzweft-phone-transfer-proof-v1\0".getBytes(StandardCharsets.US_ASCII);
    private final PrivateKey privateKey;
    final PublicKey publicKey;
    final String securityLevel;

    private HardwareSigner(PrivateKey privateKey, PublicKey publicKey, String securityLevel) {
        this.privateKey = privateKey;
        this.publicKey = publicKey;
        this.securityLevel = securityLevel;
    }

    static synchronized HardwareSigner open(Context context) throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (!store.containsAlias(ALIAS)) {
            boolean strongBox = context.getPackageManager()
                .hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE);
            try {
                generate(strongBox);
            } catch (StrongBoxUnavailableException unavailable) {
                if (!strongBox) {
                    throw unavailable;
                }
                generate(false);
            }
        }

        PrivateKey key = (PrivateKey) store.getKey(ALIAS, null);
        KeyInfo info = KeyFactory.getInstance("EC", "AndroidKeyStore").getKeySpec(key, KeyInfo.class);
        String level;
        if (info.getSecurityLevel() == KeyProperties.SECURITY_LEVEL_STRONGBOX) {
            level = "StrongBox";
        } else if (info.getSecurityLevel() == KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT) {
            level = "TEE";
        } else {
            throw new IllegalStateException("Hardware-backed Android key required");
        }
        if (info.getOrigin() != KeyProperties.ORIGIN_GENERATED || key.getEncoded() != null) {
            throw new IllegalStateException("Expected a generated, non-exportable Android Keystore key");
        }
        return new HardwareSigner(key, store.getCertificate(ALIAS).getPublicKey(), level);
    }

    byte[] sign(byte[] domain, byte[] message) throws Exception {
        Signature signature = Signature.getInstance("SHA256withECDSA");
        signature.initSign(privateKey);
        signature.update(domain);
        signature.update(message);
        return signature.sign();
    }

    byte[] signTransfer(byte[] payload) throws Exception {
        if (payload.length != 96) {
            throw new IllegalArgumentException("Invalid transfer proof payload");
        }
        return sign(TRANSFER_DOMAIN, payload);
    }

    private static void generate(boolean strongBox) throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC", "AndroidKeyStore");
        KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setIsStrongBoxBacked(strongBox)
            .build();
        generator.initialize(spec);
        generator.generateKeyPair();
    }
}
