package dev.syzweft.signingtest;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.Bundle;
import android.util.Base64;

import java.nio.charset.StandardCharsets;

import org.json.JSONObject;

public final class SigningTest extends Instrumentation {
    private static final byte[] DOMAIN =
        "syzweft-device-proof-v1\0".getBytes(StandardCharsets.US_ASCII);
    private Bundle arguments;

    @Override
    public void onCreate(Bundle args) {
        super.onCreate(args);
        arguments = args;
        start();
    }

    @Override
    public void onStart() {
        Bundle result = new Bundle();
        try {
            String transferProof = arguments.getString("transfer_proof");
            if (transferProof == null) {
                result.putString("proof", sign(arguments.getString("challenge")).toString());
            } else {
                result.putString("transfer_signature", signTransfer(transferProof));
            }
            finish(Activity.RESULT_OK, result);
        } catch (Exception error) {
            result.putString("error", error.toString());
            finish(Activity.RESULT_CANCELED, result);
        }
    }

    private String signTransfer(String encoded) throws Exception {
        // Three fixed 32-byte fields: receiver challenge, sender ID and TLS binding.
        if (!encoded.matches("[A-Za-z0-9+/]{128}")) {
            throw new IllegalArgumentException("Invalid transfer proof payload");
        }
        byte[] payload = Base64.decode(encoded, Base64.NO_WRAP);
        HardwareSigner signer = HardwareSigner.open(getTargetContext());
        return Base64.encodeToString(signer.signTransfer(payload), Base64.NO_WRAP);
    }

    private JSONObject sign(String challenge) throws Exception {
        if (challenge == null || !challenge.matches("[A-Fa-f0-9]{64}")) {
            throw new IllegalArgumentException("Supply a 32-byte hexadecimal challenge");
        }
        byte[] bytes = new byte[32];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) Integer.parseInt(challenge.substring(2 * i, 2 * i + 2), 16);
        }
        HardwareSigner signer = HardwareSigner.open(getTargetContext());
        JSONObject proof = new JSONObject();
        proof.put("security_level", signer.securityLevel);
        proof.put("public_key", Base64.encodeToString(signer.publicKey.getEncoded(), Base64.NO_WRAP));
        proof.put("signature", Base64.encodeToString(signer.sign(DOMAIN, bytes), Base64.NO_WRAP));
        return proof;
    }
}
