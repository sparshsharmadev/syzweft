package dev.syzweft.signingtest;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Simplified Developer & Direct File Transfer utility using shared Syzweft tokens. */
public final class SendFileActivity extends Activity {
    private static final int PICK_FILE = 1, PICK_INVITE = 2, SAVE_KEY = 3,
        PICK_APPROVER = 4, SAVE_INVITE = 5, EXPORT_DEST = 6, PICK_RETRY_INVITE = 7;
    private static final int INVITE_LIMIT = 16 * 1024;
    private static final int KEY_LIMIT = 256;

    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();

    private int activeTab = 0; // 0 = Send, 1 = Receive, 2 = Outbox
    private boolean busy, initialized, showDeviceDetails, showSendAdvanced, showReceiveAdvanced;

    private ScrollView scroll;
    private LinearLayout screen, identityCard, keyActions, sendPane, sendAdvancedBox;
    private LinearLayout receivePane, receiveAdvancedBox, rxInviteBox, outboxPane, outboxList;
    private EditText passphrase, laptopId, invitation, sendRelay, queuePassphrase;
    private EditText rxSenderId, rxPassphrase, rxRelay, expPassphrase;
    private EditText retryJobId, retryInvite, retryOutboxPass, retryRelay;
    private TextView identityBadge, phoneId, hardwareStatus, fileName, approverLabel, rxInviteView, rxSavedView, status;
    private Button tabSend, tabReceive, tabOutbox, setUp, copyId, saveKey, toggleDetailsBtn;
    private Button toggleSendAdvBtn, toggleReceiveAdvBtn;
    private Button pickFile, pickInvite, sendBtn, queueBtn;
    private Button pickApprover, clearApprover, rxListen, rxCopyInvite, rxSaveInvite, expBtn;
    private Button outboxRefresh, pickRetryInvite, retryBtn;
    private Switch sendHardwareProof;
    private ProgressBar progress;

    private Uri fileUri;
    private byte[] hardwareKey;
    private byte[] approverDer;
    private String lastInviteJson = "";
    private String lastSealedPath = "";

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(SyzweftDesign.BG_AMOLED);
        screen = new LinearLayout(this);
        screen.setOrientation(LinearLayout.VERTICAL);
        screen.setPadding(dp(16), dp(14), dp(16), dp(28));
        scroll.addView(screen);
        scroll.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars()
                | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return WindowInsets.CONSUMED;
        });
        setContentView(scroll);

        // Clean single top header
        LinearLayout topBar = row(screen);
        topBar.setPadding(0, 0, 0, dp(12));
        LinearLayout titleCol = col(topBar, new LinearLayout.LayoutParams(0, -2, 1));
        TextView titleView = label(titleCol, "Developer tools", 24, true, false);
        titleView.setLetterSpacing(-0.03f);
        label(titleCol, "Direct P2P file transfers & vault keys", 12, false, true);

        Button messagesBtn = compactButton(topBar, "Chats", false, () -> {
            Intent chat = new Intent(this, ChatActivity.class);
            chat.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(chat);
        });
        android.graphics.drawable.Drawable backIcon = SyzweftDesign.icon(
            this, R.drawable.chat_back, SyzweftDesign.TEXT_PRIMARY);
        backIcon.setBounds(0, 0, dp(16), dp(16));
        messagesBtn.setCompoundDrawables(backIcon, null, null, null);
        messagesBtn.setCompoundDrawablePadding(dp(6));
        messagesBtn.setMinHeight(dp(40));

        // Vault Unlock & Identity card
        identityCard = card(screen);
        LinearLayout idHead = row(identityCard);
        TextView idTitle = label(idHead, "Vault identity", 15, true, false);
        idTitle.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        identityBadge = badge(idHead, "Locked", false);

        LinearLayout unlockRow = row(identityCard);
        unlockRow.setPadding(0, dp(8), 0, 0);
        passphrase = field(null, "Device passphrase",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, 256, false);
        passphrase.setSaveEnabled(false);
        LinearLayout.LayoutParams pwLp = new LinearLayout.LayoutParams(0, -2, 1);
        pwLp.setMarginEnd(dp(8));
        unlockRow.addView(passphrase, pwLp);
        setUp = compactButton(unlockRow, "Unlock", true, this::prepare);
        setUp.setMinHeight(dp(44));

        hardwareStatus = label(identityCard, "", 12, false, false);
        hardwareStatus.setTextColor(getColor(R.color.chat_ok));
        hardwareStatus.setVisibility(View.GONE);

        toggleDetailsBtn = compactButton(identityCard, "Show Device ID & Key", false, () -> {
            showDeviceDetails = !showDeviceDetails;
            syncVisibility();
        });
        toggleDetailsBtn.setLayoutParams(marginTop(8));
        phoneId = label(identityCard, "Unlock vault above to inspect your 64-hex Device ID.", 12, false, true);
        phoneId.setTypeface(Typeface.MONOSPACE);
        phoneId.setTextIsSelectable(true);
        keyActions = row(identityCard);
        keyActions.setPadding(0, dp(6), 0, 0);
        copyId = rowButton(keyActions, "Copy Device ID", false, this::copyPhoneId, true);
        saveKey = rowButton(keyActions, "Save key (.der)", false, this::chooseKeyDestination, false);

        // Status / progress banner
        LinearLayout statusRow = row(screen);
        statusRow.setPadding(dp(2), dp(10), dp(2), dp(4));
        progress = new ProgressBar(this);
        progress.setIndeterminateTintList(ColorStateList.valueOf(getColor(R.color.chat_primary)));
        progress.setVisibility(View.GONE);
        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(dp(20), dp(20));
        pLp.setMarginEnd(dp(8));
        statusRow.addView(progress, pLp);
        status = label(statusRow, "", 13, false, true);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        status.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));

        // Segmented navigation tabs: Send | Receive | Outbox
        LinearLayout tabTrack = new LinearLayout(this);
        tabTrack.setOrientation(LinearLayout.HORIZONTAL);
        tabTrack.setPadding(dp(4), dp(4), dp(4), dp(4));
        tabTrack.setBackground(SyzweftDesign.surface(this, SyzweftDesign.SURFACE_SUBTLE, SyzweftDesign.RADIUS_MD));
        LinearLayout.LayoutParams trackLp = new LinearLayout.LayoutParams(-1, -2);
        trackLp.setMargins(0, dp(8), 0, dp(12));
        screen.addView(tabTrack, trackLp);
        tabSend = tabButton(tabTrack, "Send", () -> selectTab(0));
        tabReceive = tabButton(tabTrack, "Receive", () -> selectTab(1));
        tabOutbox = tabButton(tabTrack, "Outbox", () -> {
            selectTab(2);
            refreshOutbox();
        });

        // SEND PANE
        sendPane = card(screen);
        label(sendPane, "Send a file directly", 17, true, false);
        label(sendPane, "Stream an encrypted file directly or queue it for offline pickup.", 12, false, true);

        LinearLayout recipHead = row(sendPane);
        recipHead.setPadding(0, dp(10), 0, dp(2));
        label(recipHead, "Recipient Device ID (64 hex)", 12, true, true)
            .setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        tinyPasteButton(recipHead, () -> laptopId);
        laptopId = field(sendPane, "64-hex recipient ID",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, 128, false);

        LinearLayout invHead = row(sendPane);
        invHead.setPadding(0, dp(10), 0, dp(2));
        label(invHead, "Receiver invitation JSON", 12, true, true)
            .setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        tinyPasteButton(invHead, () -> invitation);
        invitation = field(sendPane, "Paste invitation JSON or pick file below",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, INVITE_LIMIT, true);
        pickInvite = blockButton(sendPane, "Open invitation JSON file", false, () -> pick(PICK_INVITE));

        LinearLayout fileCard = new LinearLayout(this);
        fileCard.setOrientation(LinearLayout.HORIZONTAL);
        fileCard.setGravity(Gravity.CENTER_VERTICAL);
        fileCard.setPadding(dp(12), dp(10), dp(12), dp(10));
        fileCard.setBackground(SyzweftDesign.surface(this, SyzweftDesign.SURFACE_ELEVATED, 12));
        LinearLayout.LayoutParams fcLp = new LinearLayout.LayoutParams(-1, -2);
        fcLp.setMargins(0, dp(12), 0, dp(8));
        sendPane.addView(fileCard, fcLp);
        fileName = label(fileCard, "No file selected", 14, true, false);
        fileName.setSingleLine(true);
        fileName.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        fileName.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        pickFile = compactButton(fileCard, "Choose file", false, () -> pick(PICK_FILE));

        sendBtn = blockButton(sendPane, "Send file directly", true, this::sendFile);

        toggleSendAdvBtn = compactButton(sendPane, "Advanced options (relay, Keystore, offline queue)", false, () -> {
            showSendAdvanced = !showSendAdvanced;
            syncVisibility();
        });
        toggleSendAdvBtn.setLayoutParams(marginTop(12));
        sendAdvancedBox = col(sendPane, marginTop(8));
        sendRelay = field(sendAdvancedBox, "Custom HTTPS relay (optional)",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI, 512, false);
        LinearLayout hwRow = row(sendAdvancedBox);
        hwRow.setPadding(0, dp(10), 0, dp(6));
        TextView hwLbl = label(hwRow, "Require Keystore hardware proof", 13, false, false);
        hwLbl.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        sendHardwareProof = ChatChrome.styledSwitch(this, "Hardware proof", false);
        hwRow.addView(sendHardwareProof);
        hwRow.setOnClickListener(v -> sendHardwareProof.performClick());
        queuePassphrase = field(sendAdvancedBox, "Outbox passphrase (for offline queue)",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, 256, false);
        queuePassphrase.setSaveEnabled(false);
        queueBtn = blockButton(sendAdvancedBox, "Queue offline (age-v1)", false, this::queueFile);

        // RECEIVE & EXPORT PANE
        receivePane = card(screen);
        label(receivePane, "Receive & export", 17, true, false);
        label(receivePane, "Generate a one-time invitation for an approved sender.", 12, false, true);

        LinearLayout rxHead = row(receivePane);
        rxHead.setPadding(0, dp(10), 0, dp(2));
        label(rxHead, "Approved sender Device ID", 12, true, true)
            .setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        tinyPasteButton(rxHead, () -> rxSenderId);
        rxSenderId = field(receivePane, "64-hex sender ID",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, 128, false);
        rxPassphrase = field(receivePane, "Receive file passphrase (12+ chars)",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, 256, false);
        rxPassphrase.setSaveEnabled(false);
        rxListen = blockButton(receivePane, "Listen & create invite", true, this::startReceive);

        rxInviteBox = col(receivePane, marginTop(10));
        rxInviteBox.setPadding(dp(12), dp(10), dp(12), dp(10));
        rxInviteBox.setBackground(SyzweftDesign.surface(this, SyzweftDesign.SURFACE_ELEVATED, 12));
        rxInviteView = label(rxInviteBox, "Invitation JSON will appear here.", 11, false, true);
        rxInviteView.setTypeface(Typeface.MONOSPACE);
        rxInviteView.setTextIsSelectable(true);
        rxInviteView.setMaxLines(4);
        rxInviteView.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout rxInviteActions = row(rxInviteBox);
        rxInviteActions.setPadding(0, dp(8), 0, 0);
        rxCopyInvite = rowButton(rxInviteActions, "Copy invite", false, this::copyInvite, true);
        rxSaveInvite = rowButton(rxInviteActions, "Save invite.json", false, this::saveInviteFile, false);

        receivePane.addView(SyzweftDesign.hairline(this), marginTop(12));
        rxSavedView = label(receivePane, "No sealed file received yet.", 13, true, true);
        rxSavedView.setPadding(0, dp(10), 0, dp(4));
        expPassphrase = field(receivePane, "Passphrase to decrypt sealed file",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, 256, false);
        expPassphrase.setSaveEnabled(false);
        expBtn = blockButton(receivePane, "Export decrypted copy", false, this::chooseExportDestination);

        toggleReceiveAdvBtn = compactButton(receivePane, "Advanced receive options", false, () -> {
            showReceiveAdvanced = !showReceiveAdvanced;
            syncVisibility();
        });
        toggleReceiveAdvBtn.setLayoutParams(marginTop(12));
        receiveAdvancedBox = col(receivePane, marginTop(8));
        rxRelay = field(receiveAdvancedBox, "Custom HTTPS relay (optional)",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI, 512, false);
        approverLabel = label(receiveAdvancedBox, "Hardware approval: optional (any approved sender ID)", 12, false, true);
        approverLabel.setPadding(0, dp(8), 0, dp(4));
        LinearLayout approverRow = row(receiveAdvancedBox);
        pickApprover = rowButton(approverRow, "Load approver.der", false, () -> pick(PICK_APPROVER), true);
        clearApprover = rowButton(approverRow, "Clear", false, () -> {
            approverDer = null;
            approverLabel.setText("Hardware approval: optional (any approved sender ID)");
        }, false);

        // OUTBOX PANE
        outboxPane = card(screen);
        LinearLayout outHead = row(outboxPane);
        label(outHead, "Encrypted outbox", 17, true, false)
            .setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        outboxRefresh = compactButton(outHead, "Refresh", false, this::refreshOutbox);
        outboxList = col(outboxPane, marginTop(8));
        outboxPane.addView(SyzweftDesign.hairline(this), marginTop(12));
        label(outboxPane, "Retry queued transfer", 14, true, false).setPadding(0, dp(10), 0, dp(2));
        retryJobId = field(outboxPane, "Job ID (job-...)",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, 64, false);
        retryInvite = field(outboxPane, "Paste receiver invitation JSON",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, INVITE_LIMIT, true);
        pickRetryInvite = blockButton(outboxPane, "Open invitation JSON", false, () -> pick(PICK_RETRY_INVITE));
        retryOutboxPass = field(outboxPane, "Outbox passphrase",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, 256, false);
        retryOutboxPass.setSaveEnabled(false);
        retryRelay = field(outboxPane, "Custom HTTPS relay (optional)",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI, 512, false);
        retryBtn = blockButton(outboxPane, "Retry queued job", true, this::retryOutboxJob);

        if (state != null) {
            laptopId.setText(state.getString("laptop"));
            invitation.setText(state.getString("invitation"));
            fileUri = state.getParcelable("file");
            if (fileUri != null) {
                fileName.setText(state.getString("file_name", "File selected"));
            }
            activeTab = state.getInt("tab", 0);
            lastSealedPath = state.getString("last_sealed", "");
            if (!lastSealedPath.isEmpty()) {
                rxSavedView.setText("Sealed file ready: " + new File(lastSealedPath).getName());
            }
        }

        try {
            NativeTransfer.initialize(getApplicationContext());
            initialized = true;
        } catch (RuntimeException | LinkageError error) {
            showError(error);
        }

        selectTab(activeTab);
        syncVisibility();
        updateActions();
    }

    private void syncVisibility() {
        phoneId.setVisibility(showDeviceDetails ? View.VISIBLE : View.GONE);
        keyActions.setVisibility(showDeviceDetails ? View.VISIBLE : View.GONE);
        toggleDetailsBtn.setText(showDeviceDetails ? "Hide Device ID & Key" : "Show Device ID & Key");
        sendAdvancedBox.setVisibility(showSendAdvanced ? View.VISIBLE : View.GONE);
        toggleSendAdvBtn.setText(showSendAdvanced ? "Hide advanced options" : "Advanced options (relay, Keystore, queue)");
        receiveAdvancedBox.setVisibility(showReceiveAdvanced ? View.VISIBLE : View.GONE);
        toggleReceiveAdvBtn.setText(showReceiveAdvanced ? "Hide advanced options" : "Advanced options (relay, hardware approver)");
        rxInviteBox.setVisibility(lastInviteJson.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void selectTab(int tab) {
        activeTab = tab;
        sendPane.setVisibility(tab == 0 ? View.VISIBLE : View.GONE);
        receivePane.setVisibility(tab == 1 ? View.VISIBLE : View.GONE);
        outboxPane.setVisibility(tab == 2 ? View.VISIBLE : View.GONE);
        styleTab(tabSend, tab == 0);
        styleTab(tabReceive, tab == 1);
        styleTab(tabOutbox, tab == 2);
    }

    private void styleTab(Button btn, boolean active) {
        btn.setTextColor(active ? SyzweftDesign.TEXT_PRIMARY : SyzweftDesign.TEXT_SECONDARY);
        btn.setTypeface(active ? SyzweftDesign.SEMIBOLD : SyzweftDesign.MEDIUM);
        btn.setBackground(active
            ? SyzweftDesign.surface(this, SyzweftDesign.SURFACE_ELEVATED, 9)
            : null);
    }

    private void prepare() {
        String secret = passphrase.getText().toString();
        if (secret.isEmpty()) {
            passphrase.setError("Enter your device passphrase");
            return;
        }
        work("Opening phone identity…", () -> {
            HardwareSigner signer = HardwareSigner.open(getApplicationContext());
            String id = NativeTransfer.deviceId(deviceState(), secret);
            byte[] publicKey = signer.publicKey.getEncoded();
            complete(() -> {
                hardwareKey = publicKey;
                identityBadge.setText("Unlocked");
                identityBadge.setTextColor(getColor(R.color.chat_ok));
                phoneId.setText(id);
                hardwareStatus.setText("Keystore ready · " + signer.securityLevel);
                hardwareStatus.setVisibility(View.VISIBLE);
                status.setText("");
            });
        });
    }

    private void sendFile() {
        String secret = passphrase.getText().toString();
        String recipient = laptopId.getText().toString().trim();
        byte[] invite = invitation.getText().toString().trim().getBytes(StandardCharsets.UTF_8);
        String relay = sendRelay.getText().toString().trim();
        Uri selected = fileUri;
        if (secret.isEmpty()) {
            passphrase.setError("Enter your device passphrase");
            return;
        }
        if (!recipient.matches("(?i)[0-9a-f]{64}")) {
            laptopId.setError("Enter the verified 64-character recipient ID");
            return;
        }
        if (invite.length == 0 || invite.length > INVITE_LIMIT) {
            invitation.setError("Open or paste the receiver invitation");
            return;
        }
        if (selected == null) {
            status.setText("Choose a file to send.");
            return;
        }
        String name = fileName.getText().toString();
        boolean proof = sendHardwareProof.isChecked();
        work("Sending " + name + "…", () -> {
            HardwareSigner signer = proof ? HardwareSigner.open(getApplicationContext()) : null;
            try (ParcelFileDescriptor input = openPayload(selected)) {
                NativeTransfer.send(deviceState(), secret, recipient, invite, relay, proof, input.getFd(), signer);
            }
            complete(() -> {
                status.setTextColor(getColor(R.color.chat_ok));
                status.setText("Delivered " + name + ". Receiver confirmed save receipt.");
            });
        });
    }

    private void queueFile() {
        String recipient = laptopId.getText().toString().trim();
        String outPass = queuePassphrase.getText().toString();
        Uri selected = fileUri;
        if (!recipient.matches("(?i)[0-9a-f]{64}")) {
            laptopId.setError("Enter the verified 64-character recipient ID");
            return;
        }
        if (outPass.isEmpty()) {
            queuePassphrase.setError("Enter an outbox passphrase");
            return;
        }
        if (selected == null) {
            status.setText("Choose a file to queue.");
            return;
        }
        String name = fileName.getText().toString();
        work("Sealing " + name + " into age-v1 outbox…", () -> {
            String jobId;
            try (ParcelFileDescriptor input = openPayload(selected)) {
                jobId = NativeTransfer.queueFile(deviceState(), recipient, name, input.getFd(), outPass);
            }
            complete(() -> {
                retryJobId.setText(jobId);
                status.setTextColor(getColor(R.color.chat_ok));
                status.setText("Queued offline as " + jobId);
            });
        });
    }

    private void startReceive() {
        String secret = passphrase.getText().toString();
        String sender = rxSenderId.getText().toString().trim();
        String filePass = rxPassphrase.getText().toString();
        String relay = rxRelay.getText().toString().trim();
        if (secret.isEmpty()) {
            passphrase.setError("Enter your device passphrase");
            return;
        }
        if (!sender.matches("(?i)[0-9a-f]{64}")) {
            rxSenderId.setError("Enter the verified 64-character sender ID");
            return;
        }
        if (filePass.length() < 12) {
            rxPassphrase.setError("Use at least 12 characters");
            return;
        }
        File rxDir = new File(getFilesDir(), "received");
        if (!rxDir.exists() && !rxDir.mkdirs()) {
            showError(new IllegalStateException("Could not create received directory"));
            return;
        }
        String outPath = new File(rxDir, "rx-" + System.currentTimeMillis() + ".szw").getAbsolutePath();
        byte[] der = approverDer;

        work("Binding QUIC listener…", () -> {
            NativeTransfer.receive(deviceState(), secret, sender, relay, der, outPath, filePass, inviteJson ->
                runOnUiThread(() -> {
                    lastInviteJson = inviteJson;
                    rxInviteView.setText(inviteJson);
                    status.setTextColor(getColor(R.color.chat_accent));
                    status.setText("Listening. Copy or save the invitation JSON for the sender.");
                    syncVisibility();
                    updateActions();
                })
            );
            complete(() -> {
                lastSealedPath = outPath;
                rxSavedView.setText("Sealed file ready: " + new File(outPath).getName());
                status.setTextColor(getColor(R.color.chat_ok));
                status.setText("Received & verified encrypted file. Tap Export to save a readable copy.");
            });
        });
    }

    private void chooseExportDestination() {
        if (lastSealedPath.isEmpty()) {
            status.setText("Receive a sealed file first.");
            return;
        }
        if (expPassphrase.getText().toString().isEmpty()) {
            expPassphrase.setError("Enter your receive file passphrase");
            return;
        }
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*")
            .putExtra(Intent.EXTRA_TITLE, "syzweft-received");
        startActivityForResult(intent, EXPORT_DEST);
    }

    private void exportToUri(Uri dest) {
        String sealed = lastSealedPath;
        String pass = expPassphrase.getText().toString();
        work("Decrypting & verifying SHA-256…", () -> {
            long bytes;
            try (ParcelFileDescriptor out = getContentResolver().openFileDescriptor(dest, "rw")) {
                if (out == null) throw new IllegalStateException("Could not open destination file");
                bytes = NativeTransfer.exportFile(sealed, out.getFd(), pass);
            }
            complete(() -> {
                status.setTextColor(getColor(R.color.chat_ok));
                status.setText("Exported verified copy (" + bytes + " bytes).");
            });
        });
    }

    private void refreshOutbox() {
        work("Reading outbox…", () -> {
            String raw = NativeTransfer.listOutbox(deviceState());
            JSONArray arr = new JSONArray(raw);
            complete(() -> renderOutboxList(arr));
        });
    }

    private void renderOutboxList(JSONArray arr) {
        outboxList.removeAllViews();
        if (arr.length() == 0) {
            label(outboxList, "Outbox is empty.", 13, false, true);
            return;
        }
        for (int i = 0; i < arr.length(); i++) {
            JSONObject obj = arr.optJSONObject(i);
            if (obj == null) continue;
            if (i > 0) outboxList.addView(SyzweftDesign.hairline(this));
            String id = obj.optString("id");
            boolean done = obj.optBoolean("delivered");
            String to = obj.optString("to");
            String fmt = obj.optString("format");
            String line = id + "  ·  " + (done ? "delivered" : "pending") + "\n" + fmt + " -> " + to;
            TextView row = label(outboxList, line, 12, !done, done);
            row.setTypeface(Typeface.MONOSPACE);
            row.setPadding(dp(4), dp(10), dp(4), dp(10));
            if (!done) {
                row.setTextColor(getColor(R.color.chat_accent));
                row.setOnClickListener(v -> {
                    retryJobId.setText(id);
                    status.setText("Selected " + id + " for retry.");
                });
            }
        }
    }

    private void retryOutboxJob() {
        String secret = passphrase.getText().toString();
        String job = retryJobId.getText().toString().trim();
        byte[] invite = retryInvite.getText().toString().trim().getBytes(StandardCharsets.UTF_8);
        String outPass = retryOutboxPass.getText().toString();
        String relay = retryRelay.getText().toString().trim();
        if (secret.isEmpty()) {
            passphrase.setError("Enter your device passphrase");
            return;
        }
        if (job.isEmpty()) {
            retryJobId.setError("Enter or tap a pending job ID");
            return;
        }
        if (invite.length == 0 || invite.length > INVITE_LIMIT) {
            retryInvite.setError("Open or paste the receiver invitation");
            return;
        }
        boolean proof = sendHardwareProof.isChecked();
        work("Retrying " + job + "…", () -> {
            HardwareSigner signer = proof ? HardwareSigner.open(getApplicationContext()) : null;
            NativeTransfer.retryJob(deviceState(), secret, job, invite, outPass, relay, proof, signer);
            complete(() -> {
                status.setTextColor(getColor(R.color.chat_ok));
                status.setText("Delivered outbox job " + job + ".");
                refreshOutbox();
            });
        });
    }

    private String deviceState() {
        return new File(getFilesDir(), "transfer-state").getAbsolutePath();
    }

    private ParcelFileDescriptor openPayload(Uri selected) throws Exception {
        return DocumentFiles.openPayload(this, selected);
    }

    private void copyPhoneId() {
        getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("Syzweft phone ID", phoneId.getText()));
        status.setText("Phone ID copied.");
    }

    private void copyInvite() {
        if (lastInviteJson.isEmpty()) return;
        getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("Syzweft invitation", lastInviteJson));
        status.setText("Invitation JSON copied.");
    }

    private void saveInviteFile() {
        if (lastInviteJson.isEmpty()) return;
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE).setType("application/json")
            .putExtra(Intent.EXTRA_TITLE, "invite.json");
        startActivityForResult(intent, SAVE_INVITE);
    }

    private void chooseKeyDestination() {
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE).setType("application/octet-stream")
            .putExtra(Intent.EXTRA_TITLE, "syzweft-phone.der");
        startActivityForResult(intent, SAVE_KEY);
    }

    private void pick(int request) {
        startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), request);
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        if (request == PICK_FILE) {
            fileUri = uri;
            work("Opening selected file…", () -> {
                String name = displayName(uri);
                complete(() -> {
                    fileName.setText(name);
                    status.setText("");
                });
            });
        } else if (request == PICK_INVITE || request == PICK_RETRY_INVITE) {
            boolean isRetry = request == PICK_RETRY_INVITE;
            work("Opening invitation…", () -> {
                byte[] raw = readBoundedUri(uri, INVITE_LIMIT, "Invitation is too large");
                String text = new String(raw, StandardCharsets.UTF_8);
                complete(() -> {
                    if (isRetry) retryInvite.setText(text);
                    else invitation.setText(text);
                    status.setText("Invitation loaded.");
                });
            });
        } else if (request == PICK_APPROVER) {
            work("Reading approver key…", () -> {
                byte[] raw = readBoundedUri(uri, KEY_LIMIT, "Approver key is too large");
                String name = displayName(uri);
                complete(() -> {
                    approverDer = raw;
                    approverLabel.setText("Hardware approval required: " + name);
                    status.setText("Loaded approver public key.");
                });
            });
        } else if (request == SAVE_KEY && hardwareKey != null) {
            byte[] key = hardwareKey;
            work("Saving public key…", () -> {
                writeUriBytes(uri, key);
                complete(() -> status.setText("Phone public key saved."));
            });
        } else if (request == SAVE_INVITE && !lastInviteJson.isEmpty()) {
            byte[] inv = lastInviteJson.getBytes(StandardCharsets.UTF_8);
            work("Saving invite.json…", () -> {
                writeUriBytes(uri, inv);
                complete(() -> status.setText("Saved invite.json."));
            });
        } else if (request == EXPORT_DEST) {
            exportToUri(uri);
        }
    }

    private byte[] readBoundedUri(Uri uri, int limit, String tooLargeMsg) throws Exception {
        try (InputStream input = getContentResolver().openInputStream(uri)) {
            if (input == null) throw new IllegalStateException("Could not open selected file");
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] block = new byte[4096];
            int count;
            while ((count = input.read(block)) != -1) {
                if (bytes.size() + count > limit) throw new IllegalArgumentException(tooLargeMsg);
                bytes.write(block, 0, count);
            }
            return bytes.toByteArray();
        }
    }

    private void writeUriBytes(Uri uri, byte[] bytes) throws Exception {
        try (OutputStream output = getContentResolver().openOutputStream(uri, "wt")) {
            if (output == null) throw new IllegalStateException("Could not save file");
            output.write(bytes);
        }
    }

    private String displayName(Uri uri) {
        return DocumentFiles.displayName(this, uri);
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        state.putString("laptop", laptopId.getText().toString());
        state.putString("invitation", invitation.getText().toString());
        state.putParcelable("file", fileUri);
        state.putString("file_name", fileName.getText().toString());
        state.putInt("tab", activeTab);
        state.putString("last_sealed", lastSealedPath);
        super.onSaveInstanceState(state);
    }

    private interface Work {
        void run() throws Exception;
    }

    private void work(String message, Work action) {
        if (busy) return;
        busy = true;
        status.setTextColor(getColor(R.color.chat_accent));
        status.setText(message);
        updateActions();
        WORKER.execute(() -> {
            try {
                action.run();
            } catch (Exception | LinkageError error) {
                complete(() -> showError(error));
            }
        });
    }

    private void complete(Runnable result) {
        runOnUiThread(() -> {
            if (!isDestroyed()) {
                busy = false;
                result.run();
                updateActions();
            }
        });
    }

    private void showError(Throwable error) {
        status.setTextColor(getColor(R.color.chat_error));
        status.setText(error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage());
    }

    private void updateActions() {
        setUp.setEnabled(initialized && !busy);
        copyId.setEnabled(hardwareKey != null && !busy);
        saveKey.setEnabled(hardwareKey != null && !busy);
        pickFile.setEnabled(initialized && !busy);
        pickInvite.setEnabled(initialized && !busy);
        sendBtn.setEnabled(hardwareKey != null && fileUri != null && !busy);
        queueBtn.setEnabled(initialized && fileUri != null && !busy);
        pickApprover.setEnabled(initialized && !busy);
        clearApprover.setEnabled(!busy);
        rxListen.setEnabled(initialized && !busy);
        rxCopyInvite.setEnabled(!lastInviteJson.isEmpty() && !busy);
        rxSaveInvite.setEnabled(!lastInviteJson.isEmpty() && !busy);
        expBtn.setEnabled(initialized && !lastSealedPath.isEmpty() && !busy);
        outboxRefresh.setEnabled(initialized && !busy);
        pickRetryInvite.setEnabled(initialized && !busy);
        retryBtn.setEnabled(hardwareKey != null && !busy);
        progress.setVisibility(busy ? View.VISIBLE : View.GONE);
    }

    private LinearLayout card(LinearLayout parent) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(SyzweftDesign.surface(this, SyzweftDesign.SURFACE_CARD, SyzweftDesign.RADIUS_LG));
        box.setPadding(dp(14), dp(14), dp(14), dp(14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = dp(12);
        parent.addView(box, lp);
        return box;
    }

    private LinearLayout row(LinearLayout parent) {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        parent.addView(r, new LinearLayout.LayoutParams(-1, -2));
        return r;
    }

    private LinearLayout col(LinearLayout parent, LinearLayout.LayoutParams lp) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        parent.addView(c, lp);
        return c;
    }

    private LinearLayout.LayoutParams marginTop(int topDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(topDp);
        return lp;
    }

    private TextView badge(LinearLayout parent, String txt, boolean accent) {
        TextView tv = new TextView(this);
        tv.setText(txt);
        SyzweftDesign.applyText(tv, SyzweftDesign.CAPTION, SyzweftDesign.SEMIBOLD,
            accent ? SyzweftDesign.CRIMSON_BRIGHT : SyzweftDesign.TEXT_SECONDARY, false);
        tv.setBackground(SyzweftDesign.surface(this, accent ? SyzweftDesign.CRIMSON_WASH : SyzweftDesign.SURFACE_ELEVATED, 8));
        tv.setPadding(dp(10), dp(4), dp(10), dp(4));
        parent.addView(tv);
        return tv;
    }

    private TextView label(LinearLayout parent, String value, int size, boolean bold, boolean muted) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTypeface(bold ? SyzweftDesign.SEMIBOLD : SyzweftDesign.REGULAR);
        view.setTextColor(muted ? SyzweftDesign.TEXT_SECONDARY : SyzweftDesign.TEXT_PRIMARY);
        parent.addView(view);
        return view;
    }

    private EditText field(LinearLayout parent, String hint, int type, int max, boolean multiline) {
        EditText input = new EditText(this);
        input.setHint(hint);
        input.setInputType(type | (multiline ? InputType.TYPE_TEXT_FLAG_MULTI_LINE : 0));
        input.setSingleLine(!multiline);
        input.setMaxLines(multiline ? 3 : 1);
        input.setFilters(new InputFilter[] { new InputFilter.LengthFilter(max) });
        input.setTextSize(14);
        input.setTypeface(SyzweftDesign.REGULAR);
        input.setTextColor(SyzweftDesign.TEXT_PRIMARY);
        input.setHintTextColor(SyzweftDesign.TEXT_TERTIARY);
        input.setBackground(SyzweftDesign.surface(this, SyzweftDesign.SURFACE_ELEVATED, SyzweftDesign.RADIUS_SM));
        input.setPadding(dp(12), dp(10), dp(12), dp(10));
        input.setMinHeight(dp(44));
        if (parent != null) {
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
            params.setMargins(0, dp(6), 0, dp(4));
            parent.addView(input, params);
        }
        return input;
    }

    private void tinyPasteButton(LinearLayout parent, java.util.function.Supplier<EditText> target) {
        Button p = new Button(this);
        p.setText("Paste");
        p.setAllCaps(false);
        p.setStateListAnimator(null);
        p.setTextSize(11);
        p.setTypeface(SyzweftDesign.MEDIUM);
        p.setTextColor(SyzweftDesign.TEXT_PRIMARY);
        p.setBackground(SyzweftDesign.pressable(this, SyzweftDesign.SURFACE_ELEVATED, SyzweftDesign.RADIUS_XS, false));
        SpringEngine.attachPress(p);
        p.setMinWidth(0);
        p.setMinimumWidth(0);
        p.setMinHeight(dp(28));
        p.setMinimumHeight(dp(28));
        p.setPadding(dp(10), 0, dp(10), 0);
        p.setOnClickListener(v -> {
            ClipData clip = getSystemService(ClipboardManager.class).getPrimaryClip();
            if (clip != null && clip.getItemCount() > 0 && clip.getItemAt(0).getText() != null) {
                target.get().setText(clip.getItemAt(0).getText().toString().trim());
            }
        });
        parent.addView(p);
    }

    private Button tabButton(LinearLayout parent, String label, Runnable action) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setStateListAnimator(null);
        b.setTextSize(13);
        b.setMinHeight(dp(36));
        b.setMinimumHeight(dp(36));
        b.setOnClickListener(v -> action.run());
        parent.addView(b, new LinearLayout.LayoutParams(0, dp(36), 1));
        return b;
    }

    private Button compactButton(LinearLayout parent, String label, boolean primary, Runnable action) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setStateListAnimator(null);
        b.setTextSize(13);
        b.setTypeface(primary ? SyzweftDesign.SEMIBOLD : SyzweftDesign.MEDIUM);
        b.setTextColor(primary ? SyzweftDesign.ON_CRIMSON : SyzweftDesign.TEXT_PRIMARY);
        b.setBackground(primary
            ? SyzweftDesign.pressable(this, SyzweftDesign.CRIMSON, SyzweftDesign.RADIUS_MD, true)
            : SyzweftDesign.pressable(this, SyzweftDesign.SURFACE_ELEVATED, SyzweftDesign.RADIUS_MD, false));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(dp(40));
        b.setMinimumHeight(dp(40));
        b.setPadding(dp(12), dp(6), dp(12), dp(6));
        b.setOnClickListener(v -> action.run());
        SpringEngine.attachPress(b);
        parent.addView(b);
        return b;
    }

    private Button blockButton(LinearLayout parent, String label, boolean primary, Runnable action) {
        Button b = compactButton(parent, label, primary, action);
        b.setMinHeight(dp(46));
        b.setMinimumHeight(dp(46));
        b.setLayoutParams(marginTop(8));
        return b;
    }

    private Button rowButton(LinearLayout parent, String label, boolean primary, Runnable action, boolean endMargin) {
        Button b = compactButton(parent, label, primary, action);
        b.setMinHeight(dp(42));
        b.setMinimumHeight(dp(42));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
        if (endMargin) lp.setMarginEnd(dp(8));
        b.setLayoutParams(lp);
        return b;
    }

    private GradientDrawable bordered(int fill, int stroke, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(radiusDp));
        if (stroke != 0 && stroke != Color.TRANSPARENT) {
            g.setStroke(Math.max(1, dp(1)), stroke);
        }
        return g;
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
