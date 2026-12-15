package dev.syzweft.signingtest;

import android.app.Activity;
import android.os.Bundle;
import android.util.AtomicFile;
import android.util.Base64;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Locale;

import org.json.JSONObject;

public final class LinkApproval extends Activity {
    private static final byte[] MAGIC = "SZLINK1\0".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] APPROVE =
        "syzweft-approve-device-v1\0".getBytes(StandardCharsets.US_ASCII);
    private static final int MAX_TOKEN_CHARS = 512;
    private static final int SIGNED_FIELDS = 8 + 8 + 32 + 32 + 32 + 2;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout screen = new LinearLayout(this);
        screen.setOrientation(LinearLayout.VERTICAL);
        screen.setBackgroundColor(getColor(R.color.chat_background));
        int padding = Math.round(24 * getResources().getDisplayMetrics().density);
        screen.setPadding(padding, padding, padding, padding);
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(getColor(R.color.chat_background));
        scroll.addView(screen);
        scroll.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets bars = insets.getInsets(android.view.WindowInsets.Type.systemBars());
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return android.view.WindowInsets.CONSUMED;
        });
        setContentView(scroll);
        android.widget.ImageView mark = new android.widget.ImageView(this);
        mark.setImageResource(R.drawable.chat_brand);
        mark.setColorFilter(getColor(R.color.chat_accent));
        screen.addView(mark, new LinearLayout.LayoutParams(padding * 2, padding * 2));

        TextView title = text(screen, "Link your laptop", 26);
        TextView detail = text(screen, "", 15);
        detail.setTextColor(getColor(R.color.chat_muted));
        try {
            HardwareSigner signer = HardwareSigner.open(this);
            Request request = readRequest(getIntent().getStringExtra("request"), signer);
            detail.setText("Compare this code with your laptop before approving.");
            String code = request.code();
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            int cardPad = Math.round(18 * getResources().getDisplayMetrics().density);
            card.setPadding(cardPad, cardPad, cardPad, cardPad);
            android.graphics.drawable.GradientDrawable cardBg = new android.graphics.drawable.GradientDrawable();
            cardBg.setColor(getColor(R.color.chat_surface));
            cardBg.setCornerRadius(cardPad);
            cardBg.setStroke(Math.round(getResources().getDisplayMetrics().density), getColor(R.color.chat_divider));
            card.setBackground(cardBg);
            LinearLayout.LayoutParams cardParams = new LinearLayout.LayoutParams(-1, -2);
            cardParams.bottomMargin = cardPad;
            screen.addView(card, cardParams);
            text(card, code, 32);
            TextView idLine = text(card, "Laptop device ID\n" + hex(request.transportId), 13);
            idLine.setTextColor(getColor(R.color.chat_muted));
            idLine.setPadding(0, 0, 0, 0);
            float dp = getResources().getDisplayMetrics().density;
            Button approve = new Button(this);
            approve.setText("Approve laptop");
            approve.setTextColor(getColor(R.color.chat_on_primary));
            approve.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            approve.setTextSize(15);
            android.graphics.drawable.GradientDrawable approveBg = new android.graphics.drawable.GradientDrawable();
            approveBg.setColor(getColor(R.color.chat_primary));
            approveBg.setCornerRadius(12 * dp);
            approve.setBackground(approveBg);
            approve.setStateListAnimator(null);
            approve.setMinimumHeight(Math.round(48 * dp));
            approve.setAllCaps(false);
            approve.setFilterTouchesWhenObscured(true);
            LinearLayout.LayoutParams btnParams = new LinearLayout.LayoutParams(-1, -2);
            btnParams.bottomMargin = Math.round(10 * dp);
            screen.addView(approve, btnParams);
            Button cancel = new Button(this);
            cancel.setText("Cancel");
            cancel.setTextColor(getColor(R.color.chat_ink));
            cancel.setTextSize(15);
            android.graphics.drawable.GradientDrawable cancelBg = new android.graphics.drawable.GradientDrawable();
            cancelBg.setColor(getColor(R.color.chat_field));
            cancelBg.setStroke(Math.round(dp), getColor(R.color.chat_divider));
            cancelBg.setCornerRadius(12 * dp);
            cancel.setBackground(cancelBg);
            cancel.setStateListAnimator(null);
            cancel.setMinimumHeight(Math.round(48 * dp));
            cancel.setAllCaps(false);
            cancel.setOnClickListener(view -> finish());
            screen.addView(cancel, new LinearLayout.LayoutParams(-1, -2));
            approve.setOnClickListener(view -> {
                approve.setEnabled(false);
                try {
                    validExpiry(request.expires);
                    byte[] signature = signer.sign(APPROVE, request.digest);
                    saveApproval(request.digest, signature);
                    title.setText("Laptop approved");
                    detail.setText("Approval signed by this phone's hardware key.");
                } catch (Exception error) {
                    title.setText("Approval failed");
                    detail.setText(error.getMessage());
                }
            });
        } catch (Exception error) {
            title.setText("Linking request rejected");
            detail.setText(error.getMessage());
        }
    }

    private TextView text(LinearLayout screen, String value, int size) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(getColor(size == 32 ? R.color.chat_accent : R.color.chat_ink));
        if (size > 20) view.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        view.setPadding(0, 0, 0, 20);
        screen.addView(view);
        return view;
    }

    private void saveApproval(byte[] digest, byte[] signature) throws Exception {
        File folder = new File(getFilesDir(), "link-approvals");
        if (!folder.isDirectory() && !folder.mkdirs()) {
            throw new IllegalStateException("Cannot open the approval store");
        }
        String name = hex(digest);
        JSONObject record = new JSONObject();
        record.put("request_sha256", name);
        record.put("signature", Base64.encodeToString(signature, Base64.NO_WRAP));
        AtomicFile target = new AtomicFile(new File(folder, name + ".json"));
        FileOutputStream stream = target.startWrite();
        try {
            stream.write(record.toString().getBytes(StandardCharsets.UTF_8));
            target.finishWrite(stream);
        } catch (Exception error) {
            target.failWrite(stream);
            throw error;
        }
    }

    private static Request readRequest(String token, HardwareSigner signer) throws Exception {
        if (token == null || token.length() > MAX_TOKEN_CHARS) {
            throw new IllegalArgumentException("Invalid request size");
        }
        byte[] bytes = Base64.decode(token, Base64.NO_WRAP);
        ByteBuffer parsed = ByteBuffer.wrap(bytes);
        if (parsed.remaining() < SIGNED_FIELDS || !Arrays.equals(take(parsed, 8), MAGIC)) {
            throw new IllegalArgumentException("Unknown linking request format");
        }
        long expires = parsed.getLong();
        validExpiry(expires);
        take(parsed, 32); // Fresh request nonce, covered by both signatures.
        byte[] transportId = take(parsed, 32);
        byte[] approver = take(parsed, 32);
        if (!MessageDigest.isEqual(approver, sha256(signer.publicKey.getEncoded()))) {
            throw new IllegalArgumentException("This request names a different approving phone");
        }
        byte[] key = take(parsed, parsed.getShort() & 0xffff);
        int signedLength = parsed.position();
        byte[] signed = Arrays.copyOf(bytes, signedLength);
        byte[] signature = take(parsed, parsed.remaining());
        ECPublicKey laptop = (ECPublicKey) KeyFactory.getInstance("EC")
            .generatePublic(new X509EncodedKeySpec(key));
        ECParameterSpec actual = laptop.getParams();
        ECParameterSpec expected = ((ECPublicKey) signer.publicKey).getParams();
        if (!actual.getCurve().equals(expected.getCurve())
                || !actual.getGenerator().equals(expected.getGenerator())
                || !actual.getOrder().equals(expected.getOrder())
                || actual.getCofactor() != expected.getCofactor()) {
            throw new IllegalArgumentException("Laptop signing key must use P-256");
        }
        Signature verifier = Signature.getInstance("SHA256withECDSA");
        verifier.initVerify(laptop);
        verifier.update(signed);
        if (!verifier.verify(signature)) {
            throw new IllegalArgumentException("Laptop signature does not match this request");
        }
        return new Request(expires, transportId, sha256(signed));
    }

    private static void validExpiry(long expires) {
        long now = System.currentTimeMillis() / 1000;
        if (expires <= now || expires - now > 600) {
            throw new IllegalArgumentException("This linking request has expired or has an invalid deadline");
        }
    }

    private static byte[] take(ByteBuffer buffer, int count) {
        if (count <= 0 || count > buffer.remaining()) {
            throw new IllegalArgumentException("Incomplete linking request");
        }
        byte[] result = new byte[count];
        buffer.get(result);
        return result;
    }

    private static byte[] sha256(byte[] bytes) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(bytes);
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            result.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        }
        return result.toString();
    }

    private static final class Request {
        final long expires;
        final byte[] transportId;
        final byte[] digest;

        Request(long expires, byte[] transportId, byte[] digest) {
            this.expires = expires;
            this.transportId = transportId;
            this.digest = digest;
        }

        String code() {
            long prefix = Integer.toUnsignedLong(ByteBuffer.wrap(digest).getInt());
            return String.format(Locale.ROOT, "%08d", prefix % 100_000_000L);
        }
    }
}
