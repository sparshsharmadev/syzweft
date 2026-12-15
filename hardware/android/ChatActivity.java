package dev.syzweft.signingtest;

import android.Manifest;
import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.app.UiModeManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Canvas;
import android.graphics.Insets;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.Drawable;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.Settings;
import android.text.InputType;
import android.text.InputFilter;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.format.Formatter;
import android.util.Base64;
import android.view.ActionMode;
import android.view.Gravity;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.ListView;
import android.widget.BaseAdapter;
import android.view.ViewGroup;
import android.widget.PopupMenu;
import android.widget.ImageView;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Locale;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

public final class ChatActivity extends Activity {
    private static final int PICK_ATTACHMENT = 100, SAVE_ATTACHMENT = 101;
    private static final int NOTIFICATION_PERMISSION = 102;
    private static final int SCAN_INVITE = 103;
    private static final int SCAN_MOVE = 104;
    private static final int PICK_AVATAR = 106;
    private static final int REPLY_SELECTION = View.generateViewId();

    private final Set<String> savedAttachments = new HashSet<>();
    private String restorePeer = "";
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private static final ExecutorService FILE_WORKER = Executors.newSingleThreadExecutor();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final List<String> peers = new ArrayList<>();
    private final List<String> names = new ArrayList<>();
    private static final String[] REACTIONS = {"👍", "❤️", "😂", "😮", "😢", "🙏"};
    private int historyLimit = 60;

    private final Map<String, String> drafts = new LinkedHashMap<>();
    private final Map<String, ReplyDraft> replies = new LinkedHashMap<>();
    private final Map<String, JSONObject> quotes = new LinkedHashMap<>();
    private final List<JSONObject> inbox = new ArrayList<>();
    private int filter;
    private final Button[] filters = new Button[3];
    private LinearLayout tabs;
    private FrameLayout filterTrack, panelStage;
    private View filterThumb;
    private LinearLayout filterHost;
    private ScrollView settingsPage, conversationList;
    private Button settingsTab, scanTop;
    private int previousFilter;
    private String connectionDetail = "";
    private TextView inboxTitle;
    private Button chatsTab, callsTab, micButton, scrollLatest;
    private ImageView composeFab;
    private ObjectAnimator typingPulse;
    private float edgeX, edgeY;
    private boolean edgeArm, edgeDrag;
    private ScrollView setupScroll;
    private EditText confirmPass;
    private Button revealBtn;
    private boolean passVisible;
    private LinearLayout passMeterRow;
    private final View[] passBars = new View[4];
    private LinearLayout unlock, panel, home, contacts, thread, composeRow, mediaRow, replyStrip;
    private EditText passphrase, composer, relayUrl, search;
    private Switch directOnly;
    private ListView history;
    private final ThreadAdapter adapter = new ThreadAdapter();
    private JSONArray calls = new JSONArray();
    private InlineVoiceRecorder recorder;
    private InlineAudioPlayer audio;
    private MediaCache cache;
    private String micPeer;
    private static final int MIC_PERMISSION = 105;
    private boolean shareTyping, shareReceipts;
    private long lastTyping = -2000;
    private TextView typingStatus, threadSubtitle, blockedBannerText;
    private TextView status, networkStatus, groupInactive, threadTitle, replyLabel, unlockTitle, setupHint, passMeter;
    private Button sendButton, attachButton, unlockButton, cancelTransferBtn;
    private FrameLayout myAvatarWrap, threadAvatarWrap;
    private LinearLayout transfersBar, threadProfileCluster, blockedBanner, netPill;
    private View netDot;
    private JSONObject myProfile = new JSONObject();
    private JSONObject selfChat = null;
    private JSONArray blockedContacts = new JSONArray();
    private int reportsCount = 0;
    private String activeTransferId = "";
    private Consumer<String> avatarPicked;
    private final Runnable clearStatus = () -> { if (status != null) status.setText(""); };

    private boolean open, foreground, polling, mediaOpening;
    private String peer = "", displayed = "", draftId = "", draftText = "", deviceId = "", draftReplyKey = "";
    private Integer historyBefore;
    private String jumpTarget = "";
    private boolean canReply;
    private boolean markingRead;
    private String pendingInvite;
    private Uri sharedFile;
    private BiometricUnlock biometric;
    private Button useBiometric, usePassphrase;
    private FrameLayout passWrap;
    private LinearLayout enableBiometricRow;
    private Switch enableBiometric;
    private TextView transfers;
    private Dialog pairing;
    private String contactsSignature = "";
    private boolean attachmentBusy;
    private String attachPeer;
    private SavedAttachment selectedFile;
    private OnBackInvokedCallback threadBack;
    private String receivingMove;

    private static final class ReplyDraft {
        final JSONObject target;
        final String text;

        ReplyDraft(JSONObject target, String text) {
            this.target = target;
            this.text = text;
        }
    }

    private static final class SavedAttachment {
        final String peer;
        final String id;
        final String name;
        final String author;

        SavedAttachment(String peer, String author, String id, String name) {
            this.peer = peer;
            this.author = author;
            this.id = id;
            this.name = name;
        }
    }

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        cache = new MediaCache(this);
        audio = new InlineAudioPlayer(this, FILE_WORKER, message -> status.setText(message));
        if (state != null) restorePeer = state.getString("peer", "");
        NativeTransfer.initialize(getApplicationContext());
        FrameLayout outer = new FrameLayout(this);
        outer.setBackgroundColor(getColor(R.color.chat_background));
        LinearLayout root = column();
        root.setBackgroundColor(getColor(R.color.chat_background));
        outer.addView(root, new FrameLayout.LayoutParams(-1, -1));
        status = label("", 13);
        status.setTypeface(ChatChrome.MEDIUM);
        status.setGravity(Gravity.CENTER);
        status.setPadding(dp(18), dp(11), dp(18), dp(11));

        status.setMaxWidth(dp(340));
        status.setBackground(ChatChrome.weightedPill(this, getColor(R.color.chat_surface), dividerColor(), 99, false));
        ChatChrome.springPress(status);
        status.setOnClickListener(view -> status.setText(""));
        status.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence text, int start, int before, int count) {
                handler.removeCallbacks(clearStatus);
                if (text.length() == 0) {
                    status.setVisibility(View.GONE);
                } else {
                    boolean firstShow = status.getVisibility() != View.VISIBLE;
                    status.setVisibility(View.VISIBLE);
                    if (firstShow && android.animation.ValueAnimator.areAnimatorsEnabled()) {
                        status.setAlpha(0);
                        status.setTranslationY(-dp(16));
                        status.animate().alpha(1).translationY(0)
                            .setInterpolator(new android.view.animation.DecelerateInterpolator(2))
                            .setDuration(220).start();
                    }
                    String msg = text.toString();
                    if (!msg.contains("…")) handler.postDelayed(clearStatus, 3800);
                }
            }
            @Override public void afterTextChanged(Editable text) {}
        });
        status.setVisibility(View.GONE);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        FrameLayout.LayoutParams statusParams = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        statusParams.topMargin = dp(66);
        outer.addView(status, statusParams);
        outer.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets safe = insets.getInsets(WindowInsets.Type.systemBars()
                | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
            boolean follow = history != null && historyBefore == null && !history.canScrollVertically(1)
                && safe.bottom != root.getPaddingBottom() && adapter.getCount()>0;
            root.setPadding(safe.left, safe.top,
                safe.right, safe.bottom);
            if (follow) history.post(() -> {
                if (adapter.getCount()>0) history.setSelection(adapter.getCount()-1);
            });
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) status.getLayoutParams();
            lp.topMargin = safe.top + dp(66);
            status.setLayoutParams(lp);
            return WindowInsets.CONSUMED;
        });
        setContentView(outer);

        unlock = column();
        unlock.setPadding(dp(4), dp(12), dp(4), dp(12));
        setupScroll = new ScrollView(this);
        setupScroll.setFillViewport(true);
        root.addView(setupScroll, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout center = column();
        center.setGravity(Gravity.CENTER);
        center.setPadding(dp(24), dp(20), dp(24), dp(20));
        setupScroll.addView(center);
        center.addView(unlock, new LinearLayout.LayoutParams(-1, -2));
        center.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            int side = Math.max(dp(18), (r - l - dp(410)) / 2);
            if (v.getPaddingLeft() != side) v.setPadding(side, dp(20), side, dp(20));
        });
        unlock.setGravity(Gravity.CENTER_HORIZONTAL);
        LinearLayout crest = column();
        crest.setGravity(Gravity.CENTER);
        crest.setBackground(roundedBorder(getColor(R.color.chat_selected),
            ChatChrome.alpha(primaryColor(), 95), 20));
        ImageView unlockLogo = new ImageView(this);
        unlockLogo.setImageResource(R.drawable.chat_brand);
        unlockLogo.setColorFilter(getColor(R.color.chat_accent));
        crest.addView(unlockLogo, new LinearLayout.LayoutParams(dp(28), dp(28)));
        LinearLayout.LayoutParams crestLp = new LinearLayout.LayoutParams(dp(58), dp(58));
        crestLp.gravity = Gravity.CENTER_HORIZONTAL;
        unlock.addView(crest, crestLp);

        TextView vaultBadge = label("E2EE DEVICE VAULT", 10);
        vaultBadge.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        vaultBadge.setLetterSpacing(0.1f);
        vaultBadge.setTextColor(getColor(R.color.chat_accent));
        vaultBadge.setBackground(roundedBorder(getColor(R.color.chat_surface), dividerColor(), 99));
        vaultBadge.setPadding(dp(10), dp(4), dp(10), dp(4));
        LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(-2, -2);
        badgeLp.topMargin = dp(12);
        badgeLp.gravity = Gravity.CENTER_HORIZONTAL;
        unlock.addView(vaultBadge, badgeLp);

        unlockTitle = label("Syzweft", 26);
        unlockTitle.setGravity(Gravity.CENTER);
        unlockTitle.setLetterSpacing(-0.035f);
        unlockTitle.setTypeface(ChatChrome.BOLD);
        unlockTitle.setPadding(0, dp(10), 0, dp(4));
        unlock.addView(unlockTitle);
        setupHint = label("", 13);
        setupHint.setGravity(Gravity.CENTER);
        setupHint.setTextColor(getColor(R.color.chat_muted));
        setupHint.setLineSpacing(dp(3), 1);
        setupHint.setPadding(dp(8), dp(2), dp(8), dp(18));
        unlock.addView(setupHint);

        LinearLayout authCard = ChatChrome.card(this, 18);
        authCard.setPadding(dp(18), dp(18), dp(18), dp(18));
        unlock.addView(authCard, new LinearLayout.LayoutParams(-1, -2));

        passphrase = field("Device passphrase", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        confirmPass = field("Confirm passphrase", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        passWrap = new FrameLayout(this);
        passphrase.setSingleLine();
        passphrase.setTextSize(15);
        passphrase.setPadding(dp(14), 0, dp(52), 0);
        passphrase.setBackground(roundedBorder(getColor(R.color.chat_field), dividerColor(), 12));
        passphrase.setMinHeight(dp(48));
        passWrap.addView(passphrase, new FrameLayout.LayoutParams(-1, -2));
        revealBtn = new Button(this);
        revealBtn.setAllCaps(false);
        revealBtn.setStateListAnimator(null);
        revealBtn.setMinWidth(0);
        revealBtn.setMinimumWidth(0);
        revealBtn.setMinHeight(0);
        revealBtn.setMinimumHeight(0);
        revealBtn.setPadding(0, 0, 0, 0);
        revealBtn.setBackground(controlBackground(Color.TRANSPARENT, 99));
        Drawable eye = getDrawable(R.drawable.chat_eye).mutate();
        eye.setTint(getColor(R.color.chat_muted));
        android.graphics.drawable.LayerDrawable eyeLayer = new android.graphics.drawable.LayerDrawable(new Drawable[]{eye});
        eyeLayer.setLayerSize(0, dp(20), dp(20));
        eyeLayer.setLayerGravity(0, Gravity.CENTER);
        revealBtn.setForeground(eyeLayer);
        ChatChrome.springPress(revealBtn);
        revealBtn.setOnClickListener(v -> setPassVisible(!passVisible));
        FrameLayout.LayoutParams revLp = new FrameLayout.LayoutParams(dp(44), dp(44), Gravity.END | Gravity.CENTER_VERTICAL);
        revLp.setMarginEnd(dp(4));
        passWrap.addView(revealBtn, revLp);
        authCard.addView(passWrap, new LinearLayout.LayoutParams(-1, -2));

        passMeterRow = row(authCard);
        passMeterRow.setPadding(dp(2), dp(8), dp(2), dp(2));
        passMeter = label("0 / 12", 11);
        passMeterRow.addView(passMeter);
        LinearLayout barsWrap = row(passMeterRow);
        LinearLayout.LayoutParams bwLp = new LinearLayout.LayoutParams(0, -2, 1);
        bwLp.setMarginStart(dp(12));
        barsWrap.setLayoutParams(bwLp);
        for (int i = 0; i < passBars.length; i++) {
            passBars[i] = new View(this);
            passBars[i].setBackground(rounded(dividerColor(), 4));
            LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(0, dp(3), 1);
            if (i > 0) bLp.setMarginStart(dp(5));
            barsWrap.addView(passBars[i], bLp);
        }
        passMeterRow.setVisibility(View.GONE);

        confirmPass.setSingleLine();
        confirmPass.setTextSize(15);
        confirmPass.setPadding(dp(14), 0, dp(14), 0);
        confirmPass.setBackground(roundedBorder(getColor(R.color.chat_field), dividerColor(), 12));
        confirmPass.setMinHeight(dp(48));
        LinearLayout.LayoutParams confirmLp = new LinearLayout.LayoutParams(-1, -2);
        confirmLp.topMargin = dp(10);
        authCard.addView(confirmPass, confirmLp);
        passphrase.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { updatePassMeter(); }
            @Override public void afterTextChanged(Editable s) {}
        });
        unlockButton = button(authCard, "Unlock", () -> {});
        unlockButton.setMinHeight(dp(48));
        unlockButton.setTextSize(15);
        unlockButton.setTypeface(ChatChrome.SEMIBOLD);
        LinearLayout.LayoutParams unlockLp = new LinearLayout.LayoutParams(-1, -2);
        unlockLp.topMargin = dp(14);
        unlockButton.setLayoutParams(unlockLp);
        biometric = new BiometricUnlock(this,message -> status.setText(message));
        useBiometric = button(authCard,"Unlock with biometrics",() -> {
            if (!open && unlockButton.isEnabled()) biometric.unlock(secret -> unlockSession(secret,false));
        });
        primary(useBiometric);
        useBiometric.setMinHeight(dp(ChatChrome.TARGET));
        useBiometric.setTypeface(ChatChrome.SEMIBOLD);
        useBiometric.setBackground(ChatChrome.weightedPill(this, primaryColor(), Color.TRANSPARENT, 12, true));
        useBiometric.setLayoutParams(new LinearLayout.LayoutParams(-1, -2));
        usePassphrase = button(authCard, "Use passphrase instead", () -> {
            biometric.cancel();
            passWrap.setVisibility(View.VISIBLE);
            unlockButton.setVisibility(View.VISIBLE);
            usePassphrase.setVisibility(View.GONE);
            useBiometric.setVisibility(View.GONE);
            enter(passWrap);
            enter(unlockButton);
            passphrase.requestFocus();
            getSystemService(android.view.inputmethod.InputMethodManager.class).showSoftInput(passphrase,0);
        });
        usePassphrase.setBackground(ChatChrome.weightedPill(this, getColor(R.color.chat_field), dividerColor(), 12, false));
        usePassphrase.setTextColor(getColor(R.color.chat_ink));
        usePassphrase.setTypeface(ChatChrome.MEDIUM);
        usePassphrase.setMinHeight(dp(46));
        LinearLayout.LayoutParams upLp = new LinearLayout.LayoutParams(-1, -2);
        upLp.topMargin = dp(10);
        usePassphrase.setLayoutParams(upLp);

        enableBiometricRow = row(authCard);
        enableBiometricRow.setGravity(Gravity.CENTER_VERTICAL);
        enableBiometricRow.setPadding(dp(12), dp(6), dp(8), dp(6));
        enableBiometricRow.setBackground(roundedBorder(getColor(R.color.chat_field), dividerColor(), 12));
        LinearLayout.LayoutParams ebRowLp = new LinearLayout.LayoutParams(-1, -2);
        ebRowLp.topMargin = dp(12);
        enableBiometricRow.setLayoutParams(ebRowLp);
        TextView ebLabel = label("Enable biometric unlock", 13);
        ebLabel.setTypeface(ChatChrome.MEDIUM);
        enableBiometricRow.addView(ebLabel, new LinearLayout.LayoutParams(0, -2, 1));
        enableBiometric = ChatChrome.styledSwitch(this, "Enable biometric unlock on this phone", false);
        enableBiometricRow.addView(enableBiometric);
        enableBiometricRow.setOnClickListener(v -> enableBiometric.toggle());

        LinearLayout advanced = column();
        advanced.setPadding(dp(14), dp(12), dp(14), dp(14));
        advanced.setBackground(roundedBorder(getColor(R.color.chat_surface), dividerColor(), 14));
        advanced.setVisibility(View.GONE);
        Button settings = button(unlock, "Network & migration options", () -> {});
        settings.setBackground(controlBackground(Color.TRANSPARENT, 99));
        settings.setTextColor(getColor(R.color.chat_muted));
        settings.setTextSize(13);
        settings.setTypeface(ChatChrome.MEDIUM);
        settings.setMinHeight(dp(44));
        LinearLayout.LayoutParams setLp = new LinearLayout.LayoutParams(-2, -2);
        setLp.topMargin = dp(12);
        settings.setLayoutParams(setLp);
        settings.setOnClickListener(view -> {
            boolean expand = advanced.getVisibility() != View.VISIBLE;
            advanced.setVisibility(expand ? View.VISIBLE : View.GONE);
            if (expand) enter(advanced);
            settings.setText(expand ? "Hide options" : "Network & migration options");
            if (expand) setupScroll.post(() -> setupScroll.smoothScrollTo(0, unlock.getHeight()));
        });
        LinearLayout.LayoutParams advLp = new LinearLayout.LayoutParams(-1, -2);
        advLp.topMargin = dp(6);
        unlock.addView(advanced, advLp);

        LinearLayout directRow = row(advanced);
        directRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView directLbl = label("Direct connections only", 13);
        directLbl.setTypeface(ChatChrome.MEDIUM);
        directRow.addView(directLbl, new LinearLayout.LayoutParams(0, -2, 1));
        directOnly = ChatChrome.styledSwitch(this, "Direct connections only", false);
        directRow.addView(directOnly);
        directRow.setOnClickListener(v -> directOnly.toggle());
        relayUrl = field("Custom HTTPS relay (optional)",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        relayUrl.setBackground(roundedBorder(getColor(R.color.chat_field), dividerColor(), 10));
        relayUrl.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(-1, -2);
        rLp.topMargin = dp(8);
        advanced.addView(relayUrl, rLp);
        directOnly.setOnCheckedChangeListener((view, checked) ->
            relayUrl.setVisibility(checked ? View.GONE : View.VISIBLE));

        configureUnlock();
        confirmPass.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_GO);
        for (EditText input : new EditText[]{passphrase, confirmPass}) {
            input.setOnEditorActionListener((view, action, event) ->
                action == android.view.inputmethod.EditorInfo.IME_ACTION_GO && unlockButton.performClick());
        }
        primary(unlockButton);
        Button moveBtn = button(advanced, "Move chats from another phone", this::moveOptions);
        moveBtn.setMinHeight(dp(46));
        moveBtn.setTextSize(13);
        moveBtn.setTypeface(ChatChrome.MEDIUM);
        moveBtn.setBackground(ChatChrome.weightedPill(this, getColor(R.color.chat_field), dividerColor(), 10, false));
        LinearLayout.LayoutParams moveLp = new LinearLayout.LayoutParams(-1, -2);
        moveLp.topMargin = dp(10);
        moveBtn.setLayoutParams(moveLp);
        unlockButton.setOnClickListener(view -> {
            String secret = passphrase.getText().toString();
            if (secret.isEmpty() || (!hasLocalIdentity() && secret.codePointCount(0, secret.length()) < 12)) {
                status.setText(hasLocalIdentity() ? "Enter your device passphrase." : "Choose a passphrase of at least 12 characters.");
                return;
            }
            if (confirmPass.getVisibility() == View.VISIBLE && !secret.contentEquals(confirmPass.getText())) {
                confirmPass.requestFocus();
                confirmPass.selectAll();
                status.setText("Passphrases don’t match. Try again.");
                return;
            }
            unlockSession(secret, enableBiometric.isChecked());
        });

        panel = column();
        root.addView(panel, new LinearLayout.LayoutParams(-1, 0, 1));
        panel.setVisibility(View.GONE);
        transfersBar = new LinearLayout(this);
        transfersBar.setOrientation(LinearLayout.HORIZONTAL);
        transfersBar.setGravity(Gravity.CENTER_VERTICAL);
        transfersBar.setPadding(dp(12), dp(8), dp(12), dp(8));
        transfersBar.setBackground(roundedBorder(getColor(R.color.chat_surface), dividerColor(), 12));
        LinearLayout.LayoutParams tbLp = new LinearLayout.LayoutParams(-1, -2);
        tbLp.setMargins(dp(16), dp(6), dp(16), dp(4));
        transfersBar.setVisibility(View.GONE);
        panel.addView(transfersBar, tbLp);
        transfers = label("", 12);
        transfers.setTextColor(getColor(R.color.chat_ink));
        transfers.setFontFeatureSettings("tnum");
        transfers.setMaxLines(2);
        transfersBar.addView(transfers, new LinearLayout.LayoutParams(0, -2, 1));
        cancelTransferBtn = new Button(this);
        cancelTransferBtn.setText("Cancel");
        cancelTransferBtn.setAllCaps(false);
        cancelTransferBtn.setStateListAnimator(null);
        cancelTransferBtn.setTextSize(12);
        cancelTransferBtn.setTypeface(ChatChrome.SEMIBOLD);
        cancelTransferBtn.setTextColor(getColor(R.color.chat_error));
        cancelTransferBtn.setBackground(roundedBorder(getColor(R.color.chat_elevated), dividerColor(), 10));
        cancelTransferBtn.setMinWidth(0);
        cancelTransferBtn.setMinimumWidth(0);
        cancelTransferBtn.setMinHeight(dp(32));
        cancelTransferBtn.setMinimumHeight(dp(32));
        cancelTransferBtn.setPadding(dp(12), 0, dp(12), 0);
        cancelTransferBtn.setVisibility(View.GONE);
        cancelTransferBtn.setOnClickListener(v -> cancelActiveTransfer());
        LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(-2, -2);
        cancelLp.setMarginStart(dp(8));
        transfersBar.addView(cancelTransferBtn, cancelLp);
        panelStage = new FrameLayout(this);
        panelStage.setClipChildren(true);
        panel.addView(panelStage, new LinearLayout.LayoutParams(-1, 0, 1));
        home = column();
        panelStage.addView(home, new FrameLayout.LayoutParams(-1, -1));
        LinearLayout top = row(home);
        top.setBackgroundColor(getColor(R.color.chat_background));
        top.setPadding(dp(16), dp(8), dp(12), dp(6));
        myAvatarWrap = new FrameLayout(this);
        myAvatarWrap.setContentDescription("My profile");
        ChatChrome.springPress(myAvatarWrap);
        myAvatarWrap.setOnClickListener(v -> myProfilePage());
        myAvatarWrap.addView(ChatChrome.avatar(this, "Me", "", null, 36, 11, true));
        LinearLayout.LayoutParams myAvLp = new LinearLayout.LayoutParams(dp(36), dp(36));
        myAvLp.setMarginEnd(dp(12));
        top.addView(myAvatarWrap, myAvLp);
        inboxTitle = label("Chats", 24);
        inboxTitle.setLetterSpacing(-.035f);
        inboxTitle.setTypeface(ChatChrome.BOLD);
        inboxTitle.setSingleLine(true);
        inboxTitle.setEllipsize(TextUtils.TruncateAt.END);
        top.addView(inboxTitle, new LinearLayout.LayoutParams(0, -2, 1));
        inboxTitle.setGravity(Gravity.CENTER_VERTICAL);
        netPill = row(top);
        netPill.setGravity(Gravity.CENTER_VERTICAL);
        netPill.setBackground(roundedBorder(getColor(R.color.chat_surface), dividerColor(), 99));
        netPill.setPadding(dp(9), dp(4), dp(9), dp(4));
        netPill.setVisibility(View.GONE);
        netPill.setOnClickListener(v -> status.setText(connectionDetail));
        LinearLayout.LayoutParams netLp = new LinearLayout.LayoutParams(-2, -2);
        netLp.setMarginEnd(dp(8));
        netPill.setLayoutParams(netLp);
        netDot = new View(this);
        netDot.setBackground(rounded(getColor(R.color.chat_muted), 99));
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(7), dp(7));
        dotLp.setMarginEnd(dp(6));
        netPill.addView(netDot, dotLp);
        networkStatus = label("", 11);
        networkStatus.setTypeface(ChatChrome.SEMIBOLD);
        networkStatus.setGravity(Gravity.CENTER);
        netPill.addView(networkStatus);
        scanTop = iconButton(top, "Scan invite", R.drawable.chat_qr, false);
        scanTop.setLayoutParams(new LinearLayout.LayoutParams(dp(42), dp(42)));
        scanTop.setBackground(roundedBorder(getColor(R.color.chat_surface), dividerColor(), 12));
        scanTop.setElevation(0);
        scanTop.setOnClickListener(v ->
            startActivityForResult(new Intent(this, InviteScannerActivity.class), SCAN_INVITE));
        filterHost = column();
        filterHost.setPadding(dp(16), dp(2), dp(16), dp(8));
        home.addView(filterHost, new LinearLayout.LayoutParams(-1, -2));

        search = field("Search chats", InputType.TYPE_CLASS_TEXT);
        search.setSingleLine(true);
        search.setTextSize(14);
        Drawable glass = getDrawable(R.drawable.chat_search).mutate();
        glass.setTint(getColor(R.color.chat_muted));
        search.setCompoundDrawablesRelativeWithIntrinsicBounds(glass, null, null, null);
        search.setCompoundDrawablePadding(dp(9));
        search.setPadding(dp(12), 0, dp(12), 0);
        search.setBackground(roundedBorder(getColor(R.color.chat_field), dividerColor(), 12));
        LinearLayout.LayoutParams searchSpace = new LinearLayout.LayoutParams(-1, -2);
        search.setMinHeight(dp(42));
        searchSpace.bottomMargin = dp(8);
        filterHost.addView(search, searchSpace);
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence text, int start, int before, int count) {
                drawConversations();
            }
            @Override public void afterTextChanged(Editable text) {}
        });

        filterTrack = new FrameLayout(this);
        filterTrack.setPadding(dp(2), dp(2), dp(2), dp(2));
        filterTrack.setBackground(roundedBorder(getColor(R.color.chat_surface), dividerColor(), 12));
        filterHost.addView(filterTrack, new LinearLayout.LayoutParams(-1, dp(36)));
        filterThumb = new View(this);
        filterThumb.setBackground(roundedBorder(getColor(R.color.chat_elevated), dividerColor(), 10));
        filterTrack.addView(filterThumb, new FrameLayout.LayoutParams(0, -1, Gravity.TOP | Gravity.LEFT));
        tabs = row(home);
        home.removeView(tabs);
        filterTrack.addView(tabs, new FrameLayout.LayoutParams(-1, -1));
        String[] names = {"All", "Unread", "Groups"};
        for (int i = 0; i < names.length; i++) {
            final int index = i;
            filters[i] = button(tabs, names[i], () -> {
                chooseFilter(index);
                drawConversations();
            });
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, -1, 1);
            filters[i].setLayoutParams(params);
            filters[i].setMinimumWidth(0);
            filters[i].setMinWidth(0);
            filters[i].setMinHeight(0);
            filters[i].setMinimumHeight(0);
            filters[i].setTextSize(ChatChrome.SECONDARY);
            filters[i].setTypeface(ChatChrome.SEMIBOLD);
            filters[i].setBackground(controlBackground(Color.TRANSPARENT, 10));
            filters[i].setPadding(dp(6), 0, dp(6), 0);
        }
        filterTrack.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (r - l != or - ol) positionFilterThumb(false);
        });
        home.addView(ChatChrome.divider(this));
        FrameLayout stage = new FrameLayout(this);
        home.addView(stage,new LinearLayout.LayoutParams(-1,0,1));
        ScrollView list = new ScrollView(this);
        list.setContentDescription("Conversations");
        list.setClipToPadding(false);
        list.setPadding(0,0,0,dp(88));
        contacts = column();
        list.addView(contacts);
        stage.addView(list,new FrameLayout.LayoutParams(-1,-1));
        conversationList = list;
        composeFab = new ImageView(this);
        composeFab.setImageResource(R.drawable.chat_compose);
        composeFab.setContentDescription("New chat");
        composeFab.setColorFilter(onPrimaryColor());
        composeFab.setBackground(ChatChrome.weightedPill(this, primaryColor(), Color.TRANSPARENT, 16, true));

        composeFab.setPadding(dp(16),dp(16),dp(16),dp(16));
        composeFab.setOnClickListener(this::newChatMenu);
        ChatChrome.springPress(composeFab);
        FrameLayout.LayoutParams fab = new FrameLayout.LayoutParams(dp(56),dp(56),Gravity.END|Gravity.BOTTOM);
        fab.setMargins(dp(16),dp(16),dp(16),dp(16));
        stage.addView(composeFab,fab);
        View navHair = new View(this);
        navHair.setBackgroundColor(dividerColor());
        home.addView(navHair, new LinearLayout.LayoutParams(-1, 1));
        LinearLayout nav = row(home);
        nav.setBackgroundColor(getColor(R.color.chat_background));
        nav.setPadding(dp(8),dp(4),dp(8),dp(4));
        chatsTab = navigation(nav,"Chats",R.drawable.chat_chats,() -> switchSection(0));
        callsTab = navigation(nav,"Calls",R.drawable.chat_phone,() -> switchSection(3));
        settingsTab = navigation(nav,"Settings",R.drawable.chat_settings,this::settings);
        settingsPage = new ScrollView(this);
        settingsPage.setVisibility(View.GONE);
        stage.addView(settingsPage,new FrameLayout.LayoutParams(-1,-1));
        chooseFilter(0);
        thread = column();
        panelStage.addView(thread, new FrameLayout.LayoutParams(-1, -1));
        thread.setBackgroundColor(getColor(R.color.chat_thread_bg));
        thread.setVisibility(View.GONE);
        LinearLayout threadHeader = row(thread);
        threadHeader.setPadding(dp(4), dp(6), dp(6), dp(6));
        threadHeader.setBackgroundColor(getColor(R.color.chat_background));
        Button backBtn = iconButton(threadHeader, "Back to chats", R.drawable.chat_back, false);
        backBtn.setBackground(controlBackground(Color.TRANSPARENT, 99));
        backBtn.setElevation(0);
        backBtn.setOnClickListener(view -> backToChats());
        threadProfileCluster = new LinearLayout(this);
        threadProfileCluster.setOrientation(LinearLayout.HORIZONTAL);
        threadProfileCluster.setGravity(Gravity.CENTER_VERTICAL);
        threadProfileCluster.setBackground(controlBackground(Color.TRANSPARENT, 12));
        threadProfileCluster.setPadding(dp(4), dp(4), dp(6), dp(4));
        ChatChrome.springPress(threadProfileCluster);
        threadProfileCluster.setOnClickListener(view -> openCurrentProfile());
        threadAvatarWrap = new FrameLayout(this);
        threadProfileCluster.addView(threadAvatarWrap, new LinearLayout.LayoutParams(dp(40), dp(40)));
        LinearLayout threadName = column();
        threadName.setGravity(Gravity.CENTER_VERTICAL);
        threadName.setPadding(dp(10), 0, dp(4), 0);
        threadTitle = label("", 16);
        threadTitle.setSingleLine(true);
        threadTitle.setEllipsize(TextUtils.TruncateAt.END);
        threadTitle.setGravity(Gravity.CENTER_VERTICAL);
        threadTitle.setTypeface(ChatChrome.BOLD);
        threadName.addView(threadTitle, new LinearLayout.LayoutParams(-1, -2));
        threadSubtitle = label("", 12);
        threadSubtitle.setTextColor(getColor(R.color.chat_muted));
        threadSubtitle.setSingleLine(true);
        threadSubtitle.setEllipsize(TextUtils.TruncateAt.END);
        threadSubtitle.setPadding(0, dp(1), 0, 0);
        threadName.addView(threadSubtitle, new LinearLayout.LayoutParams(-1, -2));
        typingStatus = label("", 12);
        typingStatus.setTextColor(getColor(R.color.chat_accent));
        typingStatus.setTypeface(ChatChrome.SEMIBOLD);
        typingStatus.setSingleLine(true);
        typingStatus.setEllipsize(TextUtils.TruncateAt.END);
        typingStatus.setPadding(0, dp(1), 0, 0);
        typingStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        typingStatus.setVisibility(View.GONE);
        threadName.addView(typingStatus);
        threadProfileCluster.addView(threadName, new LinearLayout.LayoutParams(0, -2, 1));
        threadHeader.addView(threadProfileCluster, new LinearLayout.LayoutParams(0, dp(48), 1));
        mediaRow = row(threadHeader);
        mediaRow.setLayoutParams(new LinearLayout.LayoutParams(-2, -2));
        Button voiceCallBtn = iconButton(mediaRow, "Voice call", R.drawable.chat_phone, false);
        voiceCallBtn.setBackground(controlBackground(Color.TRANSPARENT, 99));
        voiceCallBtn.setElevation(0);
        voiceCallBtn.setOnClickListener(view -> call(false));
        Button videoCallBtn = iconButton(mediaRow, "Video call", R.drawable.chat_video, false);
        videoCallBtn.setBackground(controlBackground(Color.TRANSPARENT, 99));
        videoCallBtn.setElevation(0);
        videoCallBtn.setOnClickListener(view -> call(true));
        Button moreBtn = iconButton(threadHeader, "Chat options", R.drawable.chat_more, false);
        moreBtn.setBackground(controlBackground(Color.TRANSPARENT, 99));
        moreBtn.setElevation(0);
        moreBtn.setOnClickListener(view -> chatMenu(view));
        View line = new View(this);
        line.setBackgroundColor(getColor(R.color.chat_divider));
        thread.addView(line, new LinearLayout.LayoutParams(-1, 1));
        FrameLayout threadStage = new FrameLayout(this);
        thread.addView(threadStage, new LinearLayout.LayoutParams(-1, 0, 1));
        history = new ListView(this) {
            // Capture bottom anchoring before the IME or another line of text
            // shrinks this list. A post-layout visibility check is too late.
            private boolean pin;
            @Override protected void onSizeChanged(int w,int h,int oldW,int oldH) {
                if (oldH>0 && h!=oldH && historyBefore==null && getCount()>0
                        && getLastVisiblePosition()==getCount()-1) {
                    View last=getChildAt(getChildCount()-1);
                    pin=last!=null && last.getBottom()<=oldH+dp(4);
                }
                super.onSizeChanged(w,h,oldW,oldH);
            }
            @Override protected void onLayout(boolean changed,int l,int t,int r,int b) {
                super.onLayout(changed,l,t,r,b);
                if (pin) {
                    pin=false;
                    if (getCount()>0) setSelection(getCount()-1);
                }
            }
        };
        history.setContentDescription("Message history");
        history.setDivider(null);
        history.setStackFromBottom(true);
        history.setClipToPadding(true);
        history.setBackgroundColor(getColor(R.color.chat_thread_bg));
        history.setPadding(dp(12),dp(10),dp(12),dp(14));
        history.setAdapter(adapter);
        threadStage.addView(history, new FrameLayout.LayoutParams(-1, -1));
        scrollLatest = new Button(this);
        scrollLatest.setText("↓");
        scrollLatest.setTextSize(18);
        scrollLatest.setTypeface(ChatChrome.MEDIUM);
        scrollLatest.setTextColor(getColor(R.color.chat_ink));
        scrollLatest.setStateListAnimator(null);
        scrollLatest.setPadding(0, 0, 0, 0);
        scrollLatest.setContentDescription("Scroll to latest messages");
        scrollLatest.setBackground(ChatChrome.weightedPill(this, getColor(R.color.chat_surface), dividerColor(), 99, false));

        scrollLatest.setVisibility(View.GONE);
        ChatChrome.springPress(scrollLatest);
        scrollLatest.setOnClickListener(v -> {
            history.smoothScrollToPosition(Math.max(0, adapter.getCount() - 1));
            scrollLatest.setVisibility(View.GONE);
        });
        FrameLayout.LayoutParams slLp = new FrameLayout.LayoutParams(dp(44), dp(44), Gravity.BOTTOM | Gravity.END);
        slLp.setMargins(dp(14), dp(14), dp(14), dp(14));
        threadStage.addView(scrollLatest, slLp);
        history.setOnScrollListener(new android.widget.AbsListView.OnScrollListener() {
            @Override public void onScrollStateChanged(android.widget.AbsListView view, int scrollState) {}
            @Override public void onScroll(android.widget.AbsListView view, int first, int visible, int total) {
                syncScrollLatest();
            }
        });
        replyStrip = row(thread);
        replyStrip.setVisibility(View.GONE);
        replyStrip.setBackground(roundedBorder(getColor(R.color.chat_selected), dividerColor(), 14));
        replyStrip.setPadding(dp(12), dp(8), dp(10), dp(8));
        LinearLayout.LayoutParams rsLp = new LinearLayout.LayoutParams(-1, -2);
        rsLp.setMargins(dp(12), dp(6), dp(12), 0);
        replyStrip.setLayoutParams(rsLp);
        View replyBar = new View(this);
        replyBar.setBackground(rounded(primaryColor(), 2));
        LinearLayout.LayoutParams rbLp = new LinearLayout.LayoutParams(dp(3), dp(24));
        rbLp.setMarginEnd(dp(10));
        replyStrip.addView(replyBar, rbLp);
        replyLabel = label("", 12);
        replyLabel.setMaxLines(2);
        replyLabel.setEllipsize(TextUtils.TruncateAt.END);
        replyStrip.addView(replyLabel, new LinearLayout.LayoutParams(0, -2, 1));
        Button cancelReply = iconButton(replyStrip, "Cancel reply", R.drawable.chat_close, false);
        cancelReply.setOnClickListener(view -> {
            replies.remove(peer);
            updateReplyStrip();
        });
        composeRow = row(thread);
        composeRow.setBackground(roundedBorder(getColor(R.color.chat_field), dividerColor(), 14));
        composeRow.setPadding(dp(4), dp(2), dp(6), dp(2));
        composeRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams composerSpace = new LinearLayout.LayoutParams(-1, -2);
        composerSpace.setMargins(dp(12), dp(6), dp(12), dp(12));
        composeRow.setLayoutParams(composerSpace);

        attachButton = iconButton(composeRow, "Attach file", R.drawable.chat_clip, false);
        attachButton.setLayoutParams(new LinearLayout.LayoutParams(dp(42), dp(42)));
        attachButton.setBackground(controlBackground(Color.TRANSPARENT, 99));
        attachButton.setElevation(0);
        attachButton.setOnClickListener(view -> pickAttachment());
        composer = field("Message", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        composer.setMaxLines(4);
        composer.setTextSize(15);
        composer.setBackgroundColor(Color.TRANSPARENT);
        composer.setPadding(dp(4), dp(10), dp(6), dp(10));
        composer.setMinHeight(dp(44));
        composer.setGravity(Gravity.CENTER_VERTICAL);
        composer.setHorizontallyScrolling(false);
        composer.setImeOptions(android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        composeRow.addView(composer, new LinearLayout.LayoutParams(0, -2, 1));
        composer.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence text, int start, int before, int count) {
                syncComposer();
                if (!text.toString().trim().isEmpty()) publishTyping();
            }
            @Override public void afterTextChanged(Editable text) {}
        });
        recorder = new InlineVoiceRecorder(this, composeRow, FILE_WORKER, message -> status.setText(message), this::syncComposer);
        micButton = iconButton(composeRow, "Record voice note", R.drawable.chat_mic, false);
        micButton.setLayoutParams(new LinearLayout.LayoutParams(dp(40), dp(40)));
        micButton.setBackground(controlBackground(Color.TRANSPARENT, 99));
        micButton.setElevation(0);
        micButton.setOnClickListener(view -> startVoice());
        sendButton = iconButton(composeRow, "Send", R.drawable.chat_send, true);
        LinearLayout.LayoutParams sendLp = new LinearLayout.LayoutParams(dp(38), dp(38));
        sendLp.setMarginStart(dp(2));
        sendButton.setLayoutParams(sendLp);
        sendButton.setBackground(ChatChrome.weightedPill(this, primaryColor(), Color.TRANSPARENT, 10, true));
        sendButton.setOnClickListener(view -> send());
        syncComposer();
        blockedBanner = row(thread);
        blockedBanner.setGravity(Gravity.CENTER);
        blockedBanner.setPadding(dp(14), dp(12), dp(14), dp(12));
        blockedBanner.setBackground(roundedBorder(getColor(R.color.chat_surface), getColor(R.color.chat_error), 12));
        LinearLayout.LayoutParams bbLp = new LinearLayout.LayoutParams(-1, -2);
        bbLp.setMargins(dp(12), dp(6), dp(12), dp(10));
        blockedBanner.setLayoutParams(bbLp);
        blockedBannerText = label("You blocked this contact · Tap to unblock", 14);
        blockedBannerText.setTypeface(ChatChrome.SEMIBOLD);
        blockedBannerText.setTextColor(getColor(R.color.chat_error));
        blockedBanner.addView(blockedBannerText);
        blockedBanner.setOnClickListener(v -> {
            String target = peer;
            if (!target.isEmpty() && !isGroup(target)) {
                confirmSheet("Unblock contact", "Allow messages and calls from this contact again?", "Unblock", false, () ->
                    run(null, null, () -> setBlockedAction(target, false), ignored -> refresh()));
            }
        });
        blockedBanner.setVisibility(View.GONE);
        groupInactive = label("You’re no longer a member of this group.", 13);
        groupInactive.setPadding(dp(16), dp(12), dp(16), dp(12));
        groupInactive.setGravity(Gravity.CENTER);
        groupInactive.setTextColor(getColor(R.color.chat_muted));
        thread.addView(groupInactive);
        groupInactive.setVisibility(View.GONE);
        if (DeliveryKey.configured(this)) {
            try { startForegroundService(new Intent(this, MessageService.class)); }
            catch (IllegalStateException | SecurityException blocked) {
                status.setText("Open chats to resume alerts.");
            }
        }
        receiveInvite(getIntent());
        run(null, null, () -> {
            try {
                return action("snapshot");
            } catch (RuntimeException locked) {
                return null;
            }
        }, snapshot -> {
            if (snapshot != null) showSession(snapshot);
        });
        run(null, null, () -> new JSONObject(NativeTransfer.chatNetwork(chatState())), network -> {
            if (open) return;
            relayUrl.setText(network.optString("relay_url"));
            directOnly.setChecked(network.optBoolean("direct_only"));
        });
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        receiveInvite(intent);
    }

    private void receiveInvite(Intent intent) {
        if (Intent.ACTION_SEND.equals(intent.getAction())) {
            Object stream;
            try {
                stream = intent.getParcelableExtra(Intent.EXTRA_STREAM);
                ClipData data = intent.getClipData();
                if (stream == null && data != null && data.getItemCount() == 1) stream = data.getItemAt(0).getUri();
            } catch (RuntimeException invalid) { stream = null; }
            intent.setAction(null);
            intent.removeExtra(Intent.EXTRA_STREAM);
            if (!(stream instanceof Uri) || !"content".equals(((Uri)stream).getScheme())) {
                status.setText("Choose an image, video or file to share.");
                return;
            }
            sharedFile = (Uri)stream;
            if (open) chooseRecipient();
            else status.setText("Unlock chats to share this file.");
            return;
        }
        if (!Intent.ACTION_VIEW.equals(intent.getAction())) return;
        String link = intent.getDataString();
        if (link == null || !link.startsWith("syzweft://invite/") || link.length() > 44_000) return;
        intent.setData(null);
        pendingInvite = link;
        if (open) showPendingInvite();
        else status.setText("Unlock messages to review the contact invite.");
    }

    private void chooseRecipient() {
        if (!open || sharedFile == null) return;
        if (attachmentBusy) { status.setText("Finish the current attachment first."); return; }
        Uri uri = sharedFile;
        sharedFile = null;
        LinearLayout body = column();
        Dialog dialog = sheet("Share with",body);
        if (inbox.isEmpty()) body.addView(label("Start a chat first, then share the file again.",14));
        for (JSONObject chat : inbox) {
            String target = chat.optString("id");
            sheetRow(body,chat.has("members") ? R.drawable.chat_group : R.drawable.chat_chats,
                chat.optString("label"),"Review before sending",false,() -> {
                    if (!open || attachmentBusy) return;
                    dialog.dismiss();
                    pickPeer(target);
                    setAttachmentBusy(true);
                    inspectFile(uri,target);
                });
        }
    }

    private void showPendingInvite() {
        if (!open || isFinishing() || pendingInvite == null || pairing != null) return;
        String link = pendingInvite;
        pendingInvite = null;
        pairDialog(link);
    }

    private boolean hasLocalIdentity() {
        return new File(chatState(), "device.key").isFile();
    }

    private void unlockSession(String secret, boolean enroll) {
        if (open || !unlockButton.isEnabled()) return;
        biometric.cancel();
        setPassVisible(false);
        confirmPass.setText("");
        Intent background = new Intent(this, MessageService.class);
        try {
            startForegroundService(background);
        } catch (RuntimeException failure) {
            showError(failure);
            return;
        }

        passphrase.setText("");
        boolean useDirectOnly = directOnly.isChecked();
        String customRelay = relayUrl.getText().toString().trim();
        run(unlockButton, "Unlocking messages…", () -> {
            try {
                JSONObject result = new JSONObject(NativeTransfer.chatStart(chatState(), secret, useDirectOnly, customRelay));
                if (!DeliveryKey.start(this, true)) return result.put("receiverUnavailable", true);
                return action("snapshot");
            } catch (Exception failure) {
                if (!DeliveryKey.configured(this)) stopService(background);
                throw failure;
            }
        }, snapshot -> {
            showSession(snapshot);
            if (snapshot.optBoolean("receiverUnavailable"))
                status.setText("Background delivery unavailable. Lock and unlock to retry.");
            if (enroll && foreground) biometric.enroll(secret);
        }, error -> {
            configureUnlock();
            showError(error);
        });
    }

    private void configureUnlock() {
        boolean existing = hasLocalIdentity();
        boolean available = biometric.available();
        boolean quick = existing && available && biometric.enabled();
        passWrap.setVisibility(quick ? View.GONE : View.VISIBLE);
        unlockButton.setVisibility(quick ? View.GONE : View.VISIBLE);
        useBiometric.setVisibility(quick ? View.VISIBLE : View.GONE);
        usePassphrase.setVisibility(quick ? View.VISIBLE : View.GONE);
        enableBiometric.setChecked(false);
        enableBiometricRow.setVisibility(available && !biometric.enabled() ? View.VISIBLE : View.GONE);
        unlockTitle.setText(existing ? "Syzweft" : "Welcome to Syzweft");
        setupHint.setText(existing ? "Unlock your private conversations."
            : "Use at least 12 characters to protect your chats. Keep your passphrase safe. Syzweft can’t reset it.");
        confirmPass.setVisibility(existing ? View.GONE : View.VISIBLE);
        passMeterRow.setVisibility(existing ? View.GONE : View.VISIBLE);
        passphrase.setImeOptions(existing ? android.view.inputmethod.EditorInfo.IME_ACTION_GO
            : android.view.inputmethod.EditorInfo.IME_ACTION_NEXT);
        unlockButton.setText(existing ? "Unlock" : "Set up this device");
        passphrase.setHint(existing ? "Device passphrase" : "Choose a passphrase (12+ chars)");
        setPassVisible(false);
        updatePassMeter();
    }

    private void setPassVisible(boolean visible) {
        passVisible = visible;
        int cursor = passphrase.getSelectionStart();
        passphrase.setTransformationMethod(visible ? null
            : android.text.method.PasswordTransformationMethod.getInstance());
        passphrase.setSelection(Math.max(0, cursor));
        confirmPass.setTransformationMethod(visible ? null
            : android.text.method.PasswordTransformationMethod.getInstance());
        if (revealBtn != null) revealBtn.setContentDescription(visible ? "Hide passphrase" : "Show passphrase");
    }

    private void updatePassMeter() {
        if (passMeterRow == null || passMeterRow.getVisibility() != View.VISIBLE) return;
        String text = passphrase.getText().toString();
        int count = text.codePointCount(0, text.length());
        boolean ready = count >= 12;
        passMeter.setText(ready ? count + " chars · Ready" : count + " / 12");
        passMeter.setTextColor(getColor(ready ? R.color.chat_ok : R.color.chat_muted));
        int level = count == 0 ? 0 : count < 6 ? 1 : count < 12 ? 2 : count < 18 ? 3 : 4;
        int fill = level == 1 ? getColor(R.color.chat_error)
            : level == 2 ? 0xfff59e0b
            : level == 3 ? primaryColor() : getColor(R.color.chat_ok);
        for (int i = 0; i < passBars.length; i++) {
            passBars[i].setBackground(rounded(i < level ? fill : dividerColor(), 4));
        }
    }

    private void toggleTheme() { ((ChatTheme)getApplication()).toggle(); }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putString("peer", peer);
        super.onSaveInstanceState(state);
    }

    private String chatState() {
        return new File(getFilesDir(), "transfer-state").getAbsolutePath();
    }

    @Override protected void onStart() {
        super.onStart();
        foreground = true;
        handler.post(poll);
    }

    @Override protected void onStop() {
        foreground = false;
        recorder.cancel();
        audio.stop();
        handler.removeCallbacks(poll);
        super.onStop();
    }

    @Override protected void onResume() {
        super.onResume();
        mediaOpening = false;
        if (open) maybeRequestNotifications();
    }

    @Override protected void onPause() {
        MessageService.setChatVisible(this, false);
        super.onPause();
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        MessageService.setChatVisible(this, focused && open);
        if (focused && foreground) refresh();
    }

    private void showSession(JSONObject snapshot) {
        hideKeyboard();
        open = true;
        MessageService.setChatVisible(this, hasWindowFocus());
        setupScroll.setVisibility(View.GONE);
        panel.setVisibility(View.VISIBLE);
        enter(panel);
        status.setText("");
        renderContacts(snapshot);
        if (!restorePeer.isEmpty()) {
            String target = restorePeer;
            restorePeer = "";
            if (conversationSummary(target) != null) pickPeer(target);
        }
        if (sharedFile != null) chooseRecipient();
        else if (pendingInvite != null) showPendingInvite();
        else if (foreground && hasWindowFocus()) maybeRequestNotifications();
        refresh();
    }

    private void maybeRequestNotifications() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU
                || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
                || getPreferences(MODE_PRIVATE).getBoolean("asked_notifications", false)) return;
        getPreferences(MODE_PRIVATE).edit().putBoolean("asked_notifications", true).apply();
        requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, NOTIFICATION_PERMISSION);
    }

    private void openNotificationSettings() {
        Intent settings = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
        startActivity(settings);
    }

    private final Runnable poll = new Runnable() {
        @Override public void run() {
            if (!foreground) return;
            refresh();
            handler.postDelayed(this, 700);
        }
    };

    private void refresh() {
        if (!open || polling) return;
        polling = true;
        final String selected = peer;
        final Integer selectedBefore = historyBefore;
        final int selectedLimit = historyLimit;
        WORKER.execute(() -> {
            try {
                JSONObject snapshot = action("snapshot");
                JSONObject history = selected.isEmpty() ? null : conversation(selected, selectedBefore, selectedLimit);

                runOnUiThread(() -> {
                    if (!isDestroyed() && open) {
                        renderContacts(snapshot);
                        if (history != null && selected.equals(peer) && Objects.equals(selectedBefore, historyBefore) && selectedLimit == historyLimit) {
                            renderMessages(history);
                        }

                    }
                });
            } catch (Exception failure) {
                runOnUiThread(() -> { if (!isDestroyed() && open) showError(failure); });
            } finally {
                runOnUiThread(() -> polling = false);
            }
        });
    }

    private void renderContacts(JSONObject snapshot) {
        JSONArray jobs = snapshot.optJSONArray("transfers");
        StringBuilder report = new StringBuilder();
        activeTransferId = "";
        for (int i = 0; jobs != null && i < jobs.length(); i++) {
            JSONObject job = jobs.optJSONObject(i);
            if (job == null) continue;
            if (activeTransferId.isEmpty()) activeTransferId = job.optString("id");
            long bytes = job.optLong("bytes"), total = job.optLong("total");
            if (i > 0) report.append("\n");
            report.append(job.optString("phase")).append(" · ")
                .append((int) (bytes * 100.0 / Math.max(1, total))).append("% · ")
                .append(Formatter.formatShortFileSize(this, bytes)).append(" / ")
                .append(Formatter.formatShortFileSize(this, total)).append(" · ").append(job.optString("name"));
        }
        transfersBar.setVisibility(report.length() == 0 ? View.GONE : View.VISIBLE);
        transfers.setText(report.toString());
        if (cancelTransferBtn != null) cancelTransferBtn.setVisibility(activeTransferId.isEmpty() ? View.GONE : View.VISIBLE);
        deviceId = snapshot.optString("device_id");
        JSONObject nextProfile = snapshot.optJSONObject("profile");
        myProfile = nextProfile == null ? new JSONObject() : nextProfile;
        selfChat = snapshot.optJSONObject("self_chat");
        JSONArray nextBlocked = snapshot.optJSONArray("blocked_contacts");
        blockedContacts = nextBlocked == null ? new JSONArray() : nextBlocked;
        reportsCount = snapshot.optInt("reports_count");
        if (myAvatarWrap != null) {
            myAvatarWrap.removeAllViews();
            String myName = myProfile.optString("name").trim();
            if (myName.isEmpty()) myName = "Me";
            myAvatarWrap.addView(ChatChrome.avatar(this, myName, deviceId, myProfile.optString("avatar"), 36, 11, true));
        }
        JSONObject privacy = snapshot.optJSONObject("privacy");
        shareTyping = privacy != null && privacy.optBoolean("typing");
        shareReceipts = privacy != null && privacy.optBoolean("receipts");
        String network = snapshot.optString("network");
        boolean connected = getSystemService(android.net.ConnectivityManager.class).getActiveNetwork() != null;
        boolean direct = "direct".equals(network), relay = "internet".equals(network);
        String net = !connected ? "Offline" : direct ? "Direct" : relay ? "Relay" : "Connecting";
        connectionDetail = !connected ? "No active network. Queued messages retry automatically."
            : direct ? "Direct connections only. Delivery requires a reachable contact."
            : relay ? "Relay available if needed. Your contact may still be offline."
            : "Connecting to the relay. Direct delivery can still work.";
        networkStatus.setText(net);
        netPill.setContentDescription(net + ". " + connectionDetail);
        int dotTint = getColor(!connected ? R.color.chat_error : (direct || relay) ? R.color.chat_accent : R.color.chat_muted);
        netDot.setBackground(rounded(dotTint, 99));
        networkStatus.setTextColor(getColor((direct || relay) && connected ? R.color.chat_ink : R.color.chat_muted));
        netPill.setVisibility(filter == 4 ? View.GONE : View.VISIBLE);
        List<JSONObject> next = new ArrayList<>();
        if (selfChat != null) next.add(selfChat);
        for (String key : new String[] {"contacts", "groups"}) {
            JSONArray items = snapshot.optJSONArray(key);
            for (int i = 0; items != null && i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                if (item != null) {
                    if ("contacts".equals(key)) displayContact(item, "id");
                    next.add(item);
                }
            }
        }
        next.sort((a, b) -> {
            JSONObject la = a.optJSONObject("last"), lb = b.optJSONObject("last");
            long ta = la == null ? (a.optBoolean("is_self") ? 1 : 0) : la.optLong("time");
            long tb = lb == null ? (b.optBoolean("is_self") ? 1 : 0) : lb.optLong("time");
            int cmp = Long.compare(tb, ta);
            if (cmp != 0) return cmp;
            return a.optString("label").compareToIgnoreCase(b.optString("label"));
        });
        calls = snapshot.optJSONArray("calls");
        if (calls == null) calls = new JSONArray();
        for (int i = 0; i < calls.length(); i++) displayContact(calls.optJSONObject(i), "target");
        String signature = new JSONArray(next).toString() + calls + myProfile + blockedContacts + reportsCount;
        if (signature.equals(contactsSignature)) return;
        contactsSignature = signature;
        inbox.clear();
        inbox.addAll(next);
        peers.clear();
        names.clear();
        for (JSONObject item : inbox) {
            peers.add(item.optString("id"));
            names.add(item.optString("label"));
            if (peer.equals(item.optString("id"))) {
                showThreadTitle(item.optString("label"), peer);
                syncThreadAccess(item);
            }
        }
        drawConversations();
    }

    // Only replace the generated device label in the UI. A saved name always wins.
    private void displayContact(JSONObject item, String key) {
        if (item == null) return;
        String id = item.optString(key);
        if (id.length() != 64 || !item.optString("label").equals("Device " + id.substring(0,8))) return;
        try {
            item.put("label", "Contact " + String.format(Locale.ROOT,"%06d",
                Long.parseLong(id.substring(0,8),16) % 1000000));
        } catch (org.json.JSONException ignored) { /* Keep the original short label. */ }
    }

    private JSONObject conversationSummary(String target) {
        for (JSONObject item : inbox) if (target.equals(item.optString("id"))) return item;
        return null;
    }

    private void markVisibleRead(int end) {
        JSONObject summary = conversationSummary(peer);
        if (!open || !foreground || !hasWindowFocus() || mediaOpening || historyBefore != null
                || history.canScrollVertically(1) || markingRead || summary == null || summary.optInt("unread") == 0) return;
        String target = peer;
        markingRead = true;
        WORKER.execute(() -> {
            try {
                JSONObject request = new JSONObject().put("action", "mark_read")
                    .put("target", target).put("through", end);
                NativeTransfer.chatAction(request.toString());
            } catch (Exception ignored) {
                // A locked or closed session can retry after its next refresh.
            } finally {
                runOnUiThread(() -> markingRead = false);
            }
        });
    }

    private void drawConversations() {
        contacts.removeAllViews();
        String query = search.getText().toString().trim().toLowerCase(Locale.ROOT);
        if (filter == 4) return;
        if (filter == 3) {
            int callRendered = 0;
            for (int i = 0; i < calls.length(); i++) {
                JSONObject call = calls.optJSONObject(i);
                if (!call.optString("label").toLowerCase(Locale.ROOT).contains(query)) continue;
                int start = i;
                while (i + 1 < calls.length() && sameCalls(call, calls.optJSONObject(i + 1))) i++;
                if (callRendered++ > 0) {
                    View div = ChatChrome.divider(this);
                    LinearLayout.LayoutParams dlp = (LinearLayout.LayoutParams) div.getLayoutParams();
                    dlp.setMargins(dp(76), 0, dp(16), 0);
                    div.setLayoutParams(dlp);
                    contacts.addView(div);
                }
                callRow(contacts, call, true, i - start + 1);
            }
            if (callRendered == 0) {
                LinearLayout emptyBox = column();
                emptyBox.setGravity(Gravity.CENTER_HORIZONTAL);
                emptyBox.setPadding(dp(24), dp(42), dp(24), dp(24));
                ImageView phone = new ImageView(this);
                phone.setImageResource(R.drawable.chat_phone);
                phone.setColorFilter(getColor(R.color.chat_muted));
                emptyBox.addView(phone, new LinearLayout.LayoutParams(dp(36), dp(36)));
                TextView emptyTitle = label(query.isEmpty() ? "No recent calls" : "No matching calls", 17);
                emptyTitle.setTypeface(ChatChrome.SEMIBOLD);
                emptyTitle.setPadding(0, dp(12), 0, dp(4));
                emptyBox.addView(emptyTitle);
                TextView emptySub = label("Start an encrypted voice or video call inside any conversation.", 13);
                emptySub.setTextColor(getColor(R.color.chat_muted));
                emptySub.setGravity(Gravity.CENTER);
                emptyBox.addView(emptySub);
                contacts.addView(emptyBox);
            }
            return;
        }
        int rendered = 0;
        int externalCount = 0;
        for (JSONObject item : inbox) {
            boolean self = item.optBoolean("is_self");
            if (!self) externalCount++;
            String id = item.optString("id");
            String name = item.optString("label");
            if (filter == 1 && item.optInt("unread") == 0) continue;
            if (filter == 2 && !item.has("members")) continue;
            if (!name.toLowerCase(Locale.ROOT).contains(query)) continue;
            boolean blocked = item.optBoolean("blocked");
            boolean muted = item.optBoolean("muted");
            if (rendered++ > 0) {
                View div = ChatChrome.divider(this);
                LinearLayout.LayoutParams dlp = (LinearLayout.LayoutParams) div.getLayoutParams();
                dlp.setMargins(dp(82), 0, dp(16), 0);
                div.setLayoutParams(dlp);
                contacts.addView(div);
            }
            LinearLayout entry = row(contacts);
            entry.setMinimumHeight(dp(76));
            entry.setPadding(dp(16), dp(9), dp(16), dp(9));
            entry.setBackground(controlBackground(Color.TRANSPARENT, 0));
            ChatChrome.row(entry);
            entry.setFocusable(true);
            entry.setOnClickListener(view -> pickPeer(id));
            entry.setOnLongClickListener(view -> {
                contactSheet(item);
                return true;
            });
            FrameLayout avatarView = ChatChrome.avatar(this, name, id, item.optString("avatar"), 52, 14, self);
            entry.addView(avatarView, new LinearLayout.LayoutParams(dp(52), dp(52)));
            LinearLayout text = column();
            text.setPadding(dp(14), 0, 0, 0);
            entry.addView(text, new LinearLayout.LayoutParams(0, -2, 1));
            int unread = item.optInt("unread");
            JSONObject last = item.optJSONObject("last");
            LinearLayout heading = row(text);
            heading.setGravity(Gravity.CENTER_VERTICAL);
            TextView title = label(name, ChatChrome.NAME);
            title.setTypeface(ChatChrome.SEMIBOLD);
            title.setLetterSpacing(-.016f);
            title.setTextColor(getColor(blocked ? R.color.chat_muted : R.color.chat_ink));
            title.setSingleLine(true);
            title.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(-2, -2);
            heading.addView(title, titleLp);
            if (self) {
                TextView chip = label("YOU", 10);
                chip.setTypeface(ChatChrome.BOLD);
                chip.setTextColor(getColor(R.color.chat_accent));
                chip.setBackground(roundedBorder(getColor(R.color.chat_surface), dividerColor(), 6));
                chip.setPadding(dp(5), dp(1), dp(5), dp(1));
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(-2, -2);
                clp.setMarginStart(dp(6));
                heading.addView(chip, clp);
            } else if (blocked) {
                TextView chip = label("BLOCKED", 10);
                chip.setTypeface(ChatChrome.BOLD);
                chip.setTextColor(getColor(R.color.chat_error));
                chip.setBackground(roundedBorder(getColor(R.color.chat_surface), getColor(R.color.chat_error), 6));
                chip.setPadding(dp(5), dp(1), dp(5), dp(1));
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(-2, -2);
                clp.setMarginStart(dp(6));
                heading.addView(chip, clp);
            }
            if (muted) {
                ImageView muteIcon = new ImageView(this);
                muteIcon.setImageResource(R.drawable.chat_mute);
                muteIcon.setColorFilter(getColor(R.color.chat_muted));
                LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(dp(14), dp(14));
                mlp.setMarginStart(dp(6));
                heading.addView(muteIcon, mlp);
            }
            View headingSpacer = new View(this);
            heading.addView(headingSpacer, new LinearLayout.LayoutParams(0, 1, 1));
            if (last != null && last.optLong("time") > 0) {
                Date date = new Date(last.optLong("time") * 1000);
                DateFormat day = DateFormat.getDateInstance(DateFormat.SHORT);
                DateFormat format = day.format(date).equals(day.format(new Date()))
                    ? DateFormat.getTimeInstance(DateFormat.SHORT) : day;
                TextView stamp = label(format.format(date), 12);
                stamp.setFontFeatureSettings("tnum");
                stamp.setTextColor(getColor(unread > 0 ? R.color.chat_accent : R.color.chat_muted));
                stamp.setPadding(dp(6), 0, 0, 0);
                heading.addView(stamp);
            }
            String preview = item.has("members") ? item.optInt("members") + " members"
                : self ? "Notes to self · Saved privately on device" : "Encrypted chat";
            if (last != null) {
                JSONObject file = last.optJSONObject("attachment");
                preview = file == null ? last.optString("text")
                    : file.optJSONObject("voice") == null ? file.optString("name") : "Voice note";
            }
            String draft = drafts.getOrDefault(id, "").trim();
            if (!draft.isEmpty()) preview = "Draft · " + draft;
            LinearLayout subRow = row(text);
            subRow.setGravity(Gravity.CENTER_VERTICAL);
            subRow.setPadding(0, dp(4), 0, 0);
            TextView snippet = label(preview, ChatChrome.SECONDARY);
            if (last != null && draft.isEmpty()) {
                JSONObject file = last.optJSONObject("attachment");
                if (file != null && file.optJSONObject("voice") != null) {
                    int ms = file.optJSONObject("voice").optInt("duration_ms");
                    snippet.setText("Voice note · " + InlineVoiceRecorder.duration(ms + 999));
                } else if (file != null && MediaCache.kind(file) < 2) {
                    snippet.setText(MediaCache.kind(file) == 0 ? "Photo" : "Video");
                }
                if (last.optBoolean("outgoing")) {
                    snippet.setText((last.optBoolean("delivered") ? "✓✓  " : "◷  ") + snippet.getText());
                }
            }
            if (unread > 0) snippet.setTypeface(ChatChrome.MEDIUM);
            snippet.setTextColor(getColor(!draft.isEmpty() ? R.color.chat_sub : unread > 0 ? R.color.chat_ink : R.color.chat_muted));
            snippet.setSingleLine(true);
            snippet.setEllipsize(TextUtils.TruncateAt.END);
            subRow.addView(snippet, new LinearLayout.LayoutParams(0, -2, 1));
            if (unread > 0) {
                TextView badge = label(unread > 99 ? "99+" : Integer.toString(unread), 11);
                badge.setTypeface(ChatChrome.BOLD);
                badge.setFontFeatureSettings("tnum");
                badge.setGravity(Gravity.CENTER);
                badge.setTextColor(onPrimaryColor());
                badge.setBackground(rounded(primaryColor(), 99));
                badge.setMinWidth(dp(22));
                badge.setMinHeight(dp(22));
                badge.setPadding(dp(7), dp(2), dp(7), dp(2));
                badge.setContentDescription(unread + " unread");
                LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(-2, -2);
                bLp.setMarginStart(dp(8));
                subRow.addView(badge, bLp);
            }
        }
        if (externalCount == 0 && query.isEmpty() && filter == 0) {
            LinearLayout start = ChatChrome.card(this, 18);
            start.setGravity(Gravity.CENTER_HORIZONTAL);
            start.setPadding(dp(22), dp(24), dp(22), dp(22));
            LinearLayout.LayoutParams startLp = new LinearLayout.LayoutParams(-1, -2);
            startLp.setMargins(dp(16), rendered > 0 ? dp(14) : dp(22), dp(16), dp(16));
            contacts.addView(start, startLp);
            ImageView emblemMark = new ImageView(this);
            emblemMark.setImageResource(R.drawable.chat_brand);
            emblemMark.setColorFilter(getColor(R.color.chat_ink));
            start.addView(emblemMark, new LinearLayout.LayoutParams(dp(40), dp(40)));
            TextView heading = label("End-to-end encrypted chats", 18);
            heading.setTypeface(ChatChrome.SEMIBOLD);
            heading.setGravity(Gravity.CENTER);
            heading.setPadding(0, dp(12), 0, 0);
            start.addView(heading);
            TextView help = label("Share a single-use link or scan a QR code. Stay open until connected.", 13);
            help.setTextColor(getColor(R.color.chat_muted));
            help.setGravity(Gravity.CENTER);
            help.setLineSpacing(dp(3), 1);
            help.setPadding(0, dp(6), 0, dp(16));
            start.addView(help);
            Button invite = button(start, "Invite someone", () -> {});
            invite.setOnClickListener(view -> run(invite, null, () -> action("share_invite"), this::showInvite));
            primary(invite);
            invite.setLayoutParams(new LinearLayout.LayoutParams(-1, -2));
            Button add = button(start, "I have a link or QR", () -> pairDialog(null));
            add.setBackground(ChatChrome.weightedPill(this, getColor(R.color.chat_field), dividerColor(), 99, false));
            add.setTextColor(getColor(R.color.chat_ink));
            add.setTypeface(ChatChrome.SEMIBOLD);
            add.setMinHeight(dp(48));
            LinearLayout.LayoutParams addLp = new LinearLayout.LayoutParams(-1, -2);
            addLp.topMargin = dp(10);
            add.setLayoutParams(addLp);
            return;
        }
        if (rendered == 0) {
            TextView empty = label(!query.isEmpty() ? "No matching chats." : filter == 1 ? "You’re all caught up." : "No groups yet.", 15);
            empty.setTextColor(getColor(R.color.chat_muted));
            empty.setPadding(dp(20), dp(22), dp(20), 0);
            contacts.addView(empty);
        }
    }

    private void pickPeer(String next) {
        if (next.equals(peer)) return;
        audio.stop();
        recorder.cancel();
        boolean fromHome = peer.isEmpty();
        if (fromHome && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            threadBack = this::backToChats;
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT, threadBack);
        }
        if (!fromHome) drafts.put(peer, composer.getText().toString());
        hideKeyboard();
        peer = next;
        showTyping(null);
        int index = peers.indexOf(next);
        showThreadTitle(index < 0 ? "" : names.get(index), next);
        groupInactive.setVisibility(View.GONE);
        syncThreadAccess(conversationSummary(next));
        resetHistory();
        draftId = "";
        canReply = true;
        composer.setText(drafts.getOrDefault(next, ""));
        updateReplyStrip();
        adapter.clear();
        if (scrollLatest != null) scrollLatest.setVisibility(View.GONE);
        if (fromHome && panelStage.getWidth() > 0) {
            ChatChrome.pushTransition(thread, home, false, panelStage.getWidth(), null);
        } else {
            home.setVisibility(View.GONE);
            thread.setVisibility(View.VISIBLE);
            enter(thread);
        }
        status.setText("");
        refresh();
    }

    private void publishTyping() {
        long now = SystemClock.elapsedRealtime();
        if (!open || !shareTyping || peer.isEmpty() || !foreground || !hasWindowFocus()
                || !composer.hasFocus() || now - lastTyping < 2000) return;
        lastTyping = now;
        String target = peer;
        WORKER.execute(() -> {
            if (SystemClock.elapsedRealtime() - now > 1500) return;
            try {
                JSONObject request = new JSONObject().put("action", "typing").put("target", target);
                NativeTransfer.chatAction(request.toString());
            } catch (Exception ignored) {
                // Typing signals expire and do not retry.
            }
        });
    }

    private void showTyping(JSONArray names) {
        int count = shareTyping && names != null ? names.length() : 0;
        String text = "";
        if (count == 1) text = names.optString(0) + " is typing…";
        else if (count == 2) text = names.optString(0) + " and " + names.optString(1) + " are typing…";
        else if (count > 2) text = count + " people are typing…";
        if (!text.contentEquals(typingStatus.getText())) typingStatus.setText(text);
        if (count == 0) {
            if (typingPulse != null) { typingPulse.cancel(); typingPulse = null; }
            typingStatus.setAlpha(1f);
            typingStatus.setVisibility(View.GONE);
        } else {
            if (typingStatus.getVisibility() != View.VISIBLE) {
                typingStatus.setVisibility(View.VISIBLE);
                if (ValueAnimator.areAnimatorsEnabled()) {
                    typingPulse = ObjectAnimator.ofFloat(typingStatus, View.ALPHA, 1f, 0.45f);
                    typingPulse.setDuration(680);
                    typingPulse.setRepeatMode(ValueAnimator.REVERSE);
                    typingPulse.setRepeatCount(ValueAnimator.INFINITE);
                    typingPulse.start();
                }
            }
        }
    }

    private boolean isSelf(String id) {
        return id != null && !id.isEmpty() && id.equals(deviceId);
    }

    private void syncThreadAccess(JSONObject summary) {
        boolean blocked = summary != null && summary.optBoolean("blocked");
        boolean self = isSelf(peer);
        boolean allowWrite = canReply && !blocked;
        composeRow.setVisibility(allowWrite ? View.VISIBLE : View.GONE);
        mediaRow.setVisibility(allowWrite && !self ? View.VISIBLE : View.GONE);
        if (blockedBanner != null) {
            blockedBanner.setVisibility(blocked ? View.VISIBLE : View.GONE);
            if (blocked && blockedBannerText != null) {
                String label = summary == null ? "this contact" : summary.optString("label", "this contact");
                blockedBannerText.setText("You blocked " + label + ". Unblock to message or call.");
            }
        }
    }

    private void showThreadTitle(String name, String id) {
        JSONObject summary = conversationSummary(id);
        boolean self = isSelf(id) || (summary != null && summary.optBoolean("is_self"));
        boolean blocked = summary != null && summary.optBoolean("blocked");
        String display = name == null || name.isEmpty() ? (self ? "You" : id) : name;
        threadTitle.setText(display);
        if (threadAvatarWrap != null) {
            threadAvatarWrap.removeAllViews();
            String avatar = summary != null ? summary.optString("avatar")
                : self ? myProfile.optString("avatar") : "";
            threadAvatarWrap.addView(ChatChrome.avatar(this, display, id, avatar, 40, 12, self));
        }
        if (threadSubtitle != null) {
            String sub;
            if (blocked) {
                sub = "Blocked contact · Tap for options";
                threadSubtitle.setTextColor(getColor(R.color.chat_error));
            } else if (self) {
                sub = "Notes to self · On this device";
                threadSubtitle.setTextColor(getColor(R.color.chat_muted));
            } else if (isGroup(id)) {
                int members = summary == null ? 0 : summary.optInt("members");
                sub = members > 0 ? members + " members · Tap for info" : "Encrypted group · Tap for info";
                threadSubtitle.setTextColor(getColor(R.color.chat_muted));
            } else {
                String handle = summary == null ? "" : summary.optString("handle").trim();
                String bio = summary == null ? "" : summary.optString("bio").trim();
                sub = !handle.isEmpty() ? handle : !bio.isEmpty() ? bio : "Encrypted chat · Tap for profile";
                threadSubtitle.setTextColor(getColor(R.color.chat_muted));
            }
            threadSubtitle.setText(sub);
        }
    }

    private void hideKeyboard() {
        View focus = getCurrentFocus();
        if (focus != null) focus.clearFocus();
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(panel.getWindowToken(), 0);
    }

    private void backToChats() {
        recorder.cancel();
        audio.stop();
        unregisterThreadBack();
        hideKeyboard();
        if (!peer.isEmpty()) drafts.put(peer, composer.getText().toString());
        peer = "";
        showTyping(null);
        status.setText("");
        if (scrollLatest != null) scrollLatest.setVisibility(View.GONE);
        drawConversations();
        if (panelStage.getWidth() > 0 && thread.getVisibility() == View.VISIBLE) {
            ChatChrome.pushTransition(home, thread, true, panelStage.getWidth(), adapter::clear);
        } else {
            adapter.clear();
            thread.setVisibility(View.GONE);
            home.setVisibility(View.VISIBLE);
            enter(home);
        }
    }

    private void syncScrollLatest() {
        if (scrollLatest == null || history == null) return;
        boolean show = peer.length() > 0 && adapter.getCount() > 0 && history.canScrollVertically(1);
        if (show && scrollLatest.getVisibility() != View.VISIBLE) {
            scrollLatest.setVisibility(View.VISIBLE);
            ChatChrome.springPop(scrollLatest);
        } else if (!show && scrollLatest.getVisibility() == View.VISIBLE) {
            scrollLatest.setVisibility(View.GONE);
        }
    }

    @Override public boolean dispatchTouchEvent(android.view.MotionEvent ev) {
        if (open && !peer.isEmpty() && panelStage != null && panelStage.getWidth() > 0
                && thread.getVisibility() == View.VISIBLE) {
            int action = ev.getActionMasked();
            if (action == android.view.MotionEvent.ACTION_DOWN) {
                edgeDrag = false;
                edgeArm = ev.getPointerCount() == 1 && ev.getX() < dp(28) && ev.getY() > dp(120);
                edgeX = ev.getX();
                edgeY = ev.getY();
            } else if (action == android.view.MotionEvent.ACTION_MOVE && edgeArm) {
                float dx = ev.getX() - edgeX;
                float dy = Math.abs(ev.getY() - edgeY);
                if (!edgeDrag && (dy > dp(24) && dy > dx)) {
                    edgeArm = false;
                } else if (!edgeDrag && dx > dp(16) && dx > dy * 1.5f) {
                    edgeDrag = true;
                    home.setVisibility(View.VISIBLE);
                    android.view.MotionEvent cancel = android.view.MotionEvent.obtain(ev);
                    cancel.setAction(android.view.MotionEvent.ACTION_CANCEL);
                    super.dispatchTouchEvent(cancel);
                    cancel.recycle();
                }
                if (edgeDrag) {
                    int w = panelStage.getWidth();
                    float p = Math.max(0f, Math.min(w, dx));
                    thread.setTranslationX(p);
                    home.setTranslationX(-w * 0.24f * (1f - p / w));
                    home.setAlpha(0.55f + 0.45f * (p / w));
                    return true;
                }
            } else if ((action == android.view.MotionEvent.ACTION_UP || action == android.view.MotionEvent.ACTION_CANCEL)) {
                if (edgeDrag) {
                    edgeArm = false;
                    edgeDrag = false;
                    int w = panelStage.getWidth();
                    if (action == android.view.MotionEvent.ACTION_UP && thread.getTranslationX() > w * 0.28f) {
                        backToChats();
                    } else {
                        thread.animate().translationX(0).setInterpolator(ChatChrome.IOS_EASE).setDuration(220).start();
                        home.animate().translationX(-w * 0.24f).alpha(0.55f).setInterpolator(ChatChrome.IOS_EASE).setDuration(220)
                            .withEndAction(() -> {
                                if (!peer.isEmpty()) {
                                    home.setVisibility(View.GONE);
                                    home.setTranslationX(0);
                                    home.setAlpha(1f);
                                }
                            }).start();
                    }
                    return true;
                }
                edgeArm = false;
            }
        }
        return super.dispatchTouchEvent(ev);
    }

    @Override public void onBackPressed() {
        if (open && filter==4) switchSection(previousFilter);
        else if (open && !peer.isEmpty()) backToChats();
        else super.onBackPressed();
    }

    private void unregisterThreadBack() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && threadBack != null) {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(threadBack);
            threadBack = null;
        }
    }

    static void lockAfterExit(android.content.Context context) {
        WORKER.execute(() -> {
            NativeTransfer.chatLock();
            MediaCache.clear(context);
        });
    }

    @Override protected void onDestroy() {
        if (isFinishing() && open) lockAfterExit(getApplicationContext());
        biometric.cancel();
        recorder.cancel();
        audio.stop();
        cache.close();
        if (receivingMove != null) NativeTransfer.chatMoveCancel(receivingMove);
        unregisterThreadBack();
        super.onDestroy();
    }

    private boolean sameRun(JSONObject first, JSONObject second, DateFormat dayFormat) {
        long start = first.optLong("time");
        long end = second.optLong("time");
        return !first.has("answered") && !second.has("answered") && first.optBoolean("outgoing") == second.optBoolean("outgoing")
            && first.optString("author").equals(second.optString("author"))
            && Math.abs(end - start) <= 180
            && dayFormat.format(new Date(start * 1000)).equals(dayFormat.format(new Date(end * 1000)));
    }

    private void resetHistory() {
        displayed = "";
        historyLimit = 60;
        quotes.clear();
        historyBefore = null;
        jumpTarget = "";
    }

    private static String referenceKey(JSONObject target) {
        return target == null ? "" : target.optString("author") + ":" + target.optString("id");
    }

    private JSONObject messageReference(JSONObject message) {
        String author = message.optString("author", message.optBoolean("outgoing") ? deviceId : peer);
        JSONObject ref = new JSONObject();
        try {
            ref.put("author", author).put("id", message.optString("id"));
        } catch (org.json.JSONException malformed) {
            throw new IllegalStateException(malformed);
        }
        return ref;
    }

    private void mergeQuotes(JSONObject incoming) {
        if (incoming != null) {
            incoming.keys().forEachRemaining(key -> {
                JSONObject quote = incoming.optJSONObject(key);
                if (quote != null) quotes.put(key, quote);
            });
        }
    }

    private void updateReplyStrip() {
        ReplyDraft draft = replies.get(peer);
        replyStrip.setVisibility(draft != null && canReply ? View.VISIBLE : View.GONE);
        replyLabel.setText(draft == null ? "" : "Replying to " + draft.text);
    }

    private void selectReply(JSONObject message, String text) {
        if (!canReply || peer.isEmpty()) return;
        int length = text.codePointCount(0, text.length());
        String preview = text.substring(0, text.offsetByCodePoints(0, Math.min(180, length)));
        replies.put(peer, new ReplyDraft(messageReference(message), preview));
        updateReplyStrip();
        composer.requestFocus();
        getSystemService(InputMethodManager.class).showSoftInput(composer, InputMethodManager.SHOW_IMPLICIT);
    }

    private void jumpTo(JSONObject item) {
        resetHistory();
        historyBefore = item.optInt("position") + 16;
        jumpTarget = referenceKey(item.optJSONObject("target"));
        refresh();
    }

    private void findInChat() {
        String target = peer;
        LinearLayout body = column();
        Dialog dialog = ChatChrome.page(this, "Find in chat", "Search messages and file names", null, null, body);
        EditText query = field("Search messages…", InputType.TYPE_CLASS_TEXT);
        query.setSingleLine(true);
        query.setTextSize(15);
        query.setBackground(roundedBorder(getColor(R.color.chat_field), dividerColor(), 12));
        query.setPadding(dp(14), dp(12), dp(14), dp(12));
        query.setFilters(new InputFilter[] { new InputFilter.LengthFilter(160) });
        LinearLayout searchBar = row(body);
        searchBar.addView(query, new LinearLayout.LayoutParams(0, -2, 1));
        Button searchButton = button(searchBar, "Search", () -> {});
        primary(searchButton);
        searchButton.setMinHeight(dp(44));
        searchButton.setMinimumHeight(dp(44));
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(-2, -2);
        sbLp.setMarginStart(dp(8));
        searchBar.addView(searchButton, sbLp);
        TextView feedback = label("Enter a word or filename to search this conversation.", 13);
        feedback.setTextColor(getColor(R.color.chat_muted));
        feedback.setPadding(0, dp(10), 0, dp(8));
        body.addView(feedback);
        LinearLayout resultsBox = column();
        body.addView(resultsBox);
        Runnable runSearch = () -> {
            String text = query.getText().toString().trim();
            if (text.isEmpty()) return;
            feedback.setText("Searching…");
            resultsBox.removeAllViews();
            run(searchButton, null, () -> {
                JSONObject request = new JSONObject().put("action", "search_conversation")
                    .put("target", target).put("query", text);
                return new JSONObject().put("hits", new JSONArray(NativeTransfer.chatAction(request.toString())));
            }, result -> {
                if (!dialog.isShowing() || !target.equals(peer)) return;
                JSONArray matches = result.optJSONArray("hits");
                if (matches == null || matches.length() == 0) {
                    feedback.setText("No messages matched \"" + text + "\".");
                    return;
                }
                feedback.setText(matches.length() + (matches.length() == 1 ? " result" : " results"));
                DateFormat time = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT);
                for (int index = 0; index < matches.length(); index++) {
                    JSONObject hit = matches.optJSONObject(index);
                    if (index > 0) resultsBox.addView(ChatChrome.divider(this));
                    LinearLayout row = column();
                    row.setPadding(dp(4), dp(12), dp(4), dp(12));
                    row.setBackground(controlBackground(Color.TRANSPARENT, 8));
                    TextView stamp = label(time.format(new Date(hit.optLong("time") * 1000)), 12);
                    stamp.setFontFeatureSettings("tnum");
                    stamp.setTextColor(getColor(R.color.chat_muted));
                    row.addView(stamp);
                    TextView excerpt = label(hit.optString("text"), 14);
                    excerpt.setMaxLines(3);
                    excerpt.setEllipsize(TextUtils.TruncateAt.END);
                    excerpt.setPadding(0, dp(3), 0, 0);
                    row.addView(excerpt);
                    row.setOnClickListener(v -> {
                        dialog.dismiss();
                        if (target.equals(peer)) jumpTo(hit);
                    });
                    resultsBox.addView(row);
                }
            }, error -> feedback.setText(error.getMessage()));
        };
        searchButton.setOnClickListener(v -> runSearch.run());
        query.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        query.setOnEditorActionListener((v, id, ev) -> {
            runSearch.run();
            return true;
        });
    }

    private void updateMessage(String conversation, JSONObject message, String type, String value) {
        JSONObject reference = messageReference(message);
        run(null, null, () -> {
            JSONObject change = new JSONObject().put("type", type);
            if ("edit".equals(type)) change.put("text", value);
            if ("react".equals(type)) change.put("emoji", value == null ? JSONObject.NULL : value);
            JSONObject request = new JSONObject().put("action", "mutate_message")
                .put("target", conversation).put("message", reference).put("change", change);
            NativeTransfer.chatAction(request.toString());
            return null;
        }, ignored -> refresh());
    }

    private void retryQueuedMessage(String conversation, JSONObject message) {
        String msgId = message.optString("id");
        if (msgId.isEmpty()) return;
        run(null, "Resending message…", () -> action("retry_message", "target", conversation, "id", msgId), ignored -> {
            status.setText("Resend queued.");
            refresh();
        });
    }

    private void cancelQueuedMessage(String conversation, JSONObject message) {
        String msgId = message.optString("id");
        if (msgId.isEmpty()) return;
        run(null, "Cancelling send…", () -> action("cancel_message", "target", conversation, "id", msgId), ignored -> {
            status.setText("Message cancelled before delivery.");
            refresh();
        });
    }

    private void deleteLocalMessage(String conversation, JSONObject message) {
        String msgId = message.optString("id");
        if (msgId.isEmpty()) return;
        String author = message.optString("author");
        run(null, null, () -> {
            JSONObject req = new JSONObject().put("action", "delete_local_message")
                .put("target", conversation).put("id", msgId);
            if (!author.isEmpty()) req.put("author", author);
            NativeTransfer.chatAction(req.toString());
            return null;
        }, ignored -> {
            status.setText("Message deleted on this device.");
            refresh();
        });
    }

    private void cancelActiveTransfer() {
        String transferId = activeTransferId;
        if (transferId.isEmpty()) return;
        run(cancelTransferBtn, null, () -> action("cancel_transfer", "id", transferId), ignored -> {
            status.setText("Transfer cancelled.");
            refresh();
        });
    }

    private String myReaction(JSONObject message) {
        JSONObject marks = message.optJSONObject("marks");
        JSONObject reactions = marks == null ? null : marks.optJSONObject("reactions");
        JSONObject mine = reactions == null ? null : reactions.optJSONObject(deviceId);
        return mine == null || mine.isNull("emoji") ? "" : mine.optString("emoji");
    }

    private void showMessageOptions(JSONObject message, String text) {
        String selected = peer;
        boolean self = isSelf(selected);
        boolean outgoing = message.optBoolean("outgoing");
        boolean group = isGroup(selected);
        int delivered = message.optInt("delivered_count");
        boolean pending = outgoing && (group ? delivered == 0 : !message.optBoolean("delivered"));
        LinearLayout body = column();
        Dialog sheetDialog = sheet("Message options", body);
        LinearLayout reactionsRow = row(body);
        reactionsRow.setPadding(0, dp(2), 0, dp(12));
        String currentReaction = myReaction(message);
        for (int i = 0; i < REACTIONS.length; i++) {
            String emoji = REACTIONS[i];
            Button chip = button(reactionsRow, emoji, () -> {
                sheetDialog.dismiss();
                if (!selected.equals(peer)) return;
                updateMessage(selected, message, "react", emoji.equals(currentReaction) ? null : emoji);
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(48), 1);
            if (i > 0) lp.setMarginStart(dp(6));
            chip.setLayoutParams(lp);
            chip.setMinWidth(0);
            chip.setMinimumWidth(0);
            chip.setPadding(0, 0, 0, 0);
            chip.setTextSize(20);
            boolean activeEmoji = emoji.equals(currentReaction);
            chip.setBackground(ChatChrome.weightedPill(this,
                activeEmoji ? getColor(R.color.chat_selected) : getColor(R.color.chat_field),
                activeEmoji ? primaryColor() : dividerColor(), 14, false));
        }
        sheetRow(body, R.drawable.chat_reply, "Reply", "Quote this message in your reply", false, () -> {
            sheetDialog.dismiss();
            if (selected.equals(peer)) selectReply(message, text);
        });
        if (!text.trim().isEmpty()) {
            sheetRow(body, R.drawable.chat_copy, "Copy text", null, false, () -> {
                sheetDialog.dismiss();
                getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("Message", text));
                status.setText("Message copied.");
            });
        }
        if (outgoing && pending && !self) {
            sheetRow(body, R.drawable.chat_retry, "Resend now", "Retry delivery right away", false, () -> {
                sheetDialog.dismiss();
                retryQueuedMessage(selected, message);
            });
            sheetRow(body, R.drawable.chat_close, "Cancel sending", "Stop delivery and remove queued item", true, () -> {
                sheetDialog.dismiss();
                cancelQueuedMessage(selected, message);
            });
        }
        if (outgoing && message.optJSONObject("attachment") == null) {
            sheetRow(body, R.drawable.chat_edit, "Edit message", "Update text for this message", false, () -> {
                sheetDialog.dismiss();
                if (!selected.equals(peer)) return;
                editTextSheet("Edit message", "Message", text, "Save", revised -> {
                    if (!revised.trim().isEmpty() && !revised.equals(text)) {
                        updateMessage(selected, message, "edit", revised);
                    }
                });
            });
        }
        sheetRow(body, R.drawable.chat_delete, "Delete for me", "Remove from this device only", true, () -> {
            sheetDialog.dismiss();
            if (selected.equals(peer)) deleteLocalMessage(selected, message);
        });
        if (outgoing && !self) {
            sheetRow(body, R.drawable.chat_delete, "Delete for everyone", "Withdraw message for all participants", true, () -> {
                sheetDialog.dismiss();
                if (!selected.equals(peer)) return;
                confirmSheet("Delete for everyone?", "This message will be replaced with a deleted notice for participants.",
                    "Delete", true, () -> updateMessage(selected, message, "delete", null));
            });
        }
        if (!outgoing && !self) {
            String authorLabel = message.optString("author_label");
            if (authorLabel.isEmpty()) authorLabel = threadTitle.getText().toString();
            final String reportTarget = group ? message.optString("author") : selected;
            final String label = authorLabel;
            if (!reportTarget.isEmpty()) {
                sheetRow(body, R.drawable.chat_flag, "Report message", "Flag abuse and optionally block", true, () -> {
                    sheetDialog.dismiss();
                    reportDialog(reportTarget, label);
                });
            }
        }
    }

    private void showReactions(LinearLayout bubble, JSONObject message, JSONObject marks, boolean active) {
        JSONObject reactions = marks == null ? null : marks.optJSONObject("reactions");
        if (reactions == null) return;
        Map<String, Integer> counts = new LinkedHashMap<>();
        reactions.keys().forEachRemaining(actor -> {
            JSONObject reaction = reactions.optJSONObject(actor);
            if (reaction != null && !reaction.isNull("emoji")) {
                counts.merge(reaction.optString("emoji"), 1, Integer::sum);
            }
        });
        if (counts.isEmpty()) return;
        LinearLayout reactionsBox = column();
        bubble.addView(reactionsBox);
        LinearLayout row = row(reactionsBox);
        String selected = peer;
        String current = myReaction(message);
        for (Map.Entry<String, Integer> reaction : counts.entrySet()) {
            if (row.getChildCount() == 3) row = row(reactionsBox);
            String emoji = reaction.getKey();
            Button chip = button(row, emoji + " " + reaction.getValue(), () ->
                updateMessage(selected, message, "react", emoji.equals(current) ? null : emoji));
            chip.setEnabled(active);
            chip.setSelected(emoji.equals(current));
            chip.setPadding(dp(4), 0, dp(4), 0);
            chip.setMinWidth(0);
            chip.setMinimumWidth(0);
            chip.setBackground(controlBackground(getColor(
                emoji.equals(current) ? R.color.chat_selected : R.color.chat_surface), 10));
        }
    }

    private boolean sameCalls(JSONObject first,JSONObject next) {
        if (next==null || !first.optString("target").equals(next.optString("target"))) return false;
        for (String k:new String[]{"outgoing","video","answered","declined"})
            if (first.optBoolean(k)!=next.optBoolean(k)) return false;
        return Math.abs(first.optLong("time")-next.optLong("time")) < 3600;
    }

    private void callRow(LinearLayout parent, JSONObject event, boolean sidebar) {
        callRow(parent, event, sidebar, 1);
    }

    private void callRow(LinearLayout parent, JSONObject event, boolean sidebar, int count) {
        boolean video = event.optBoolean("video");
        String state = event.optBoolean("declined") ? "Declined" : event.optBoolean("outgoing") ? "Outgoing"
            : event.optBoolean("answered") ? "Incoming" : "Missed";
        LinearLayout card = row(parent);
        card.setBackground(sidebar
            ? controlBackground(Color.TRANSPARENT, 0)
            : roundedBorder(getColor(R.color.chat_surface), dividerColor(), 12));
        ChatChrome.springPress(card);
        if (sidebar) card.setPadding(dp(16), dp(10), dp(14), dp(10));
        else card.setPadding(dp(12), dp(7), dp(14), dp(7));
        LinearLayout.LayoutParams space = new LinearLayout.LayoutParams(sidebar ? -1 : -2, -2);
        space.gravity = Gravity.CENTER_HORIZONTAL;
        space.topMargin = sidebar ? 0 : dp(6);
        space.bottomMargin = sidebar ? 0 : dp(2);
        card.setLayoutParams(space);
        ImageView icon = new ImageView(this);
        icon.setImageResource(video ? R.drawable.chat_video : R.drawable.chat_phone);
        icon.setColorFilter(getColor("Missed".equals(state) ? R.color.chat_error : R.color.chat_muted));
        String target = event.optString("target");
        String targetLabel = event.optString("label");
        if (sidebar) {
            card.addView(ChatChrome.avatar(this, targetLabel, target, event.optString("avatar"), 48, 13, false));
        } else {
            card.addView(icon, dp(16), dp(16));
        }
        String type = state + (video ? " video call" : " voice call");
        Date stamp = new Date(event.optLong("time") * 1000);
        DateFormat day = DateFormat.getDateInstance(DateFormat.SHORT);
        String when = DateFormat.getTimeInstance(DateFormat.SHORT).format(stamp);
        if (!day.format(stamp).equals(day.format(new Date())))
            when = new java.text.SimpleDateFormat("MMM d", Locale.getDefault()).format(stamp) + ", " + when;
        if (sidebar) {
            LinearLayout details = column();
            details.setPadding(dp(12), 0, dp(8), 0);
            TextView title = label(targetLabel + (count > 1 ? " (" + count + ")" : ""), 16);
            title.setTypeface(ChatChrome.SEMIBOLD);
            title.setSingleLine(true);
            title.setEllipsize(TextUtils.TruncateAt.END);
            if ("Missed".equals(state)) title.setTextColor(getColor(R.color.chat_error));
            details.addView(title);
            TextView date = label(type + " · " + when, 13);
            date.setPadding(0, dp(3), 0, 0);
            date.setFontFeatureSettings("tnum");
            date.setTextColor(getColor(R.color.chat_muted));
            details.addView(date);
            card.addView(details, new LinearLayout.LayoutParams(0, -2, 1));
            icon.setPadding(dp(10), dp(10), dp(10), dp(10));
            icon.setContentDescription(video ? "Video call" : "Voice call");
            icon.setBackground(roundedBorder(getColor(R.color.chat_surface), dividerColor(), 12));
            icon.setOnClickListener(view -> {
                if (conversationSummary(target) != null) { pickPeer(target); call(video); }
            });
            card.addView(icon, dp(42), dp(42));
        } else {
            TextView compact = label(type + " · " + when, 12);
            compact.setPadding(dp(8), 0, 0, 0);
            compact.setFontFeatureSettings("tnum");
            compact.setTypeface(ChatChrome.MEDIUM);
            compact.setTextColor(getColor("Missed".equals(state) ? R.color.chat_error : R.color.chat_muted));
            card.addView(compact);
        }
        card.setOnClickListener(v -> {
            if (sidebar) pickPeer(target);
            else call(video);
        });
    }

    private final class Holder {
        final LinearLayout root = column();
        String signature;
        Holder() { root.setTag(this); }
    }

    private final class ThreadAdapter extends BaseAdapter {
        final List<JSONObject> rows = new ArrayList<>();
        final DateFormat timeFormat = DateFormat.getTimeInstance(DateFormat.SHORT);
        final DateFormat dayFormat = DateFormat.getDateInstance(DateFormat.MEDIUM);
        boolean latest, earlier, active;
        int earlierEnd;

        void clear() {
            rows.clear();
            latest = earlier = false;
            notifyDataSetChanged();
        }

        int offset() { return (latest ? 1 : 0) + (earlier ? 1 : 0); }
        public int getCount() { return offset() + rows.size(); }
        public JSONObject getItem(int position) {
            int index = position-offset();
            return index < 0 || index >= rows.size() ? null : rows.get(index);
        }
        public long getItemId(int position) { return position; }
        public boolean isEnabled(int position) { return false; }
        public View getView(int position,View convert,ViewGroup parent) {
            Holder holder = convert == null ? new Holder() : (Holder)convert.getTag();
            LinearLayout container = holder.root;
            JSONObject message = getItem(position);
            JSONObject prev = getItem(position-1), next = getItem(position+1);
            boolean continued = prev != null && message != null && sameRun(prev,message,dayFormat);
            boolean runEnd = next == null || message == null || !sameRun(message,next,dayFormat);
            String lastDay = prev == null ? "" : dayFormat.format(new Date(prev.optLong("time")*1000));
            String signature = peer + position + ":" + message + continued + runEnd + lastDay + active
                + shareReceipts + jumpTarget + latest + earlierEnd + savedAttachments.size();
            if (message != null && message.optJSONObject("reply_to") != null) signature += quotes.get(referenceKey(message.optJSONObject("reply_to")));
            if (signature.equals(holder.signature)) return container;
            holder.signature = signature;
            container.removeAllViews();
            if (message == null) {
                if (latest && position == 0) button(container,"Back to latest",() -> {resetHistory();refresh();});
                else button(container,"Earlier messages",() -> {
                    if (historyLimit < 480) historyLimit += 60;
                    else {historyBefore = earlierEnd-420; jumpTarget = "";}
                    refresh();
                });
            } else if (message.has("answered")) callRow(container,message,false);
            else bindBubble(container,message,continued,runEnd,lastDay);
            return container;
        }

        private void bindBubble(LinearLayout container, JSONObject message, boolean continued, boolean runEnd, String lastDay) {
            Date sentAt = new Date(message.optLong("time") * 1000);
            String day = dayFormat.format(sentAt);
            if (!day.equals(lastDay)) {
                TextView divider = label(day.equals(dayFormat.format(new Date())) ? "Today" : day, 11);
                divider.setTextColor(getColor(R.color.chat_muted));
                divider.setTypeface(ChatChrome.SEMIBOLD);
                divider.setFontFeatureSettings("tnum");
                divider.setGravity(Gravity.CENTER);
                divider.setPadding(dp(12), dp(4), dp(12), dp(4));
                divider.setBackground(roundedBorder(getColor(R.color.chat_surface), dividerColor(), 12));
                LinearLayout.LayoutParams daySpace = new LinearLayout.LayoutParams(-2, -2);
                daySpace.gravity = Gravity.CENTER_HORIZONTAL;
                daySpace.setMargins(0, dp(14), 0, dp(8));
                container.addView(divider, daySpace);
            }
            boolean outgoing = message.optBoolean("outgoing");
            boolean self = isSelf(peer);
            LinearLayout bubble = column();
            bubble.setPadding(dp(12), dp(8), dp(12), dp(7));
            GradientDrawable shape = new GradientDrawable();
            float r = dp(ChatChrome.BUBBLE_RADIUS);
            float topLeft = !outgoing && continued ? dp(5) : r;
            float topRight = outgoing && continued ? dp(5) : r;
            float botLeft = !outgoing && !runEnd ? dp(5) : r;
            float botRight = outgoing && !runEnd ? dp(5) : r;
            shape.setCornerRadii(new float[] { topLeft, topLeft, topRight, topRight, botRight, botRight, botLeft, botLeft });
            shape.setColor(getColor(outgoing ? R.color.chat_outgoing : R.color.chat_incoming));
            boolean highlighted = !jumpTarget.isEmpty() && jumpTarget.equals(referenceKey(messageReference(message)));
            int strokeColor = highlighted ? primaryColor()
                : outgoing ? ChatChrome.alpha(primaryColor(), ChatChrome.darkMode(ChatActivity.this) ? 95 : 55)
                : dividerColor();
            shape.setStroke(highlighted ? dp(2) : Math.max(1, dp(1)), strokeColor);
            bubble.setBackground(shape);
            JSONObject original = message.optJSONObject("reply_to");
            if (original != null) {
                JSONObject quote = quotes.get(referenceKey(original));
                TextView excerpt = label(quote == null ? "Original message unavailable" : "↪ " + quote.optString("text"), 12);
                excerpt.setTextColor(outgoing ? outgoingMutedColor() : getColor(R.color.chat_muted));
                excerpt.setMaxLines(2);
                excerpt.setEllipsize(TextUtils.TruncateAt.END);
                excerpt.setPadding(dp(8), dp(5), dp(8), dp(5));
                excerpt.setBackground(roundedBorder(getColor(R.color.chat_surface), dividerColor(), 8));
                LinearLayout.LayoutParams qLp = new LinearLayout.LayoutParams(-1, -2);
                qLp.bottomMargin = dp(4);
                if (quote != null) excerpt.setOnClickListener(view -> jumpTo(quote));
                bubble.addView(excerpt, qLp);
            }
            if (!continued && !outgoing && message.has("author_label")) {
                TextView sender = label(message.optString("author_label"), 12);
                sender.setTypeface(ChatChrome.SEMIBOLD);
                sender.setTextColor(getColor(R.color.chat_accent));
                sender.setPadding(0, 0, 0, dp(2));
                bubble.addView(sender);
            }
            JSONObject file = message.optJSONObject("attachment");
            JSONObject voice = file == null ? null : file.optJSONObject("voice");
            String messageLabel = file == null ? message.optString("text")
                : voice == null ? file.optString("name") : "Voice note";
            TextView text = label(messageLabel, file != null ? 14 : ChatChrome.BODY);
            text.setLineSpacing(dp(3), 1);
            text.setTypeface(Typeface.create(Typeface.DEFAULT, 450, false));
            text.setTextColor(getColor(outgoing ? R.color.chat_outgoing_ink : R.color.chat_ink));
            if (file != null) {
                text.setTypeface(ChatChrome.MEDIUM);
                text.setMaxLines(3);
                text.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                text.setPadding(0, 0, 0, 0);
            }
            JSONObject marks = message.optJSONObject("marks");
            JSONObject content = marks == null ? null : marks.optJSONObject("content");
            boolean deleted = content != null && content.optBoolean("deleted");
            if (deleted) {
                text.setTypeface(Typeface.DEFAULT, Typeface.ITALIC);
                text.setTextColor(outgoing ? outgoingMutedColor() : getColor(R.color.chat_muted));
            }
            text.setTextIsSelectable(!deleted);
            if (active && !deleted) {
                bubble.setOnLongClickListener(view -> {
                    showMessageOptions(message, messageLabel);
                    return true;
                });
                text.setCustomSelectionActionModeCallback(new ActionMode.Callback() {
                    @Override public boolean onCreateActionMode(ActionMode mode, Menu menu) {
                        menu.add(0, REPLY_SELECTION, Menu.NONE, "Message options");
                        return true;
                    }
                    @Override public boolean onPrepareActionMode(ActionMode mode, Menu menu) { return false; }
                    @Override public boolean onActionItemClicked(ActionMode mode, MenuItem item) {
                        if (item.getItemId() != REPLY_SELECTION) return false;
                        mode.finish();
                        showMessageOptions(message, messageLabel);
                        return true;
                    }
                    @Override public void onDestroyActionMode(ActionMode mode) {}
                });
            } else if (active && deleted) {
                bubble.setOnLongClickListener(view -> {
                    confirmSheet("Delete message?", "Remove this deleted placeholder from your device.",
                        "Delete", true, () -> deleteLocalMessage(peer, message));
                    return true;
                });
            }
            text.setMaxWidth(Math.min(dp(330), Math.max(dp(200), getResources().getDisplayMetrics().widthPixels - dp(88))));
            FrameLayout preview = null;
            if (!deleted && voice != null) {
                bubble.addView(audio.bar(peer, message, voice.optInt("duration_ms")));
            } else if (!deleted && file != null && MediaCache.kind(file) != 2) {
                bubble.setPadding(dp(4), dp(4), dp(4), dp(4));
                preview = cache.card(peer, message, false);
                bubble.addView(preview);
            } else if (!deleted && file != null) {
                bubble.setMinimumWidth(dp(236));
                LinearLayout fileHead = row(bubble);
                fileHead.setGravity(Gravity.CENTER_VERTICAL);
                fileHead.setPadding(0, dp(2), 0, dp(2));
                TextView badge = typeBadge(messageLabel);
                if (outgoing) {
                    badge.setBackground(roundedBorder(getColor(R.color.chat_selected), dividerColor(), 10));
                    badge.setTextColor(getColor(R.color.chat_outgoing_ink));
                }
                fileHead.addView(badge);
                LinearLayout fileInfo = column();
                fileInfo.setPadding(dp(10), 0, dp(8), 0);
                text.setSingleLine(true);
                text.setMaxLines(1);
                fileInfo.addView(text);
                String fileDetail = voice == null ? Formatter.formatFileSize(ChatActivity.this, file.optLong("length"))
                    : ((voice.optInt("duration_ms") + 999) / 1000) + "s";
                TextView size = label(fileDetail, 12);
                size.setPadding(0, dp(2), 0, 0);
                size.setTextColor(outgoing ? outgoingMutedColor() : getColor(R.color.chat_muted));
                fileInfo.addView(size);
                fileHead.addView(fileInfo, new LinearLayout.LayoutParams(0, -2, 1));
                if (!outgoing) {
                    String author = message.optString("author");
                    String msgId = message.optString("id");
                    String key = peer + ":" + author + ":" + msgId;
                    boolean saved = savedAttachments.contains(key);
                    SavedAttachment attachment = new SavedAttachment(peer, author, msgId, file.optString("name"));
                    Button save = button(fileHead, saved ? "✓ Saved" : "↓ Save", () -> downloadAttachment(attachment));
                    save.setMinHeight(dp(34));
                    save.setMinimumHeight(dp(34));
                    save.setTextSize(12);
                    save.setPadding(dp(12), 0, dp(12), 0);
                    save.setTypeface(ChatChrome.MEDIUM);
                    if (saved) {
                        save.setBackground(controlBorderBackground(getColor(R.color.chat_selected), primaryColor(), 99));
                        save.setTextColor(getColor(R.color.chat_accent));
                    } else {
                        save.setBackground(ChatChrome.weightedPill(ChatActivity.this, primaryColor(), Color.TRANSPARENT, 99, true));
                        save.setTextColor(onPrimaryColor());
                    }
                    save.setContentDescription("Save " + attachment.name);
                }
            } else {
                // Single-line short messages flow cleanly inline with their timestamp just like WhatsApp.
            }
            boolean hasActiveReaction = false;
            if (!deleted && marks != null) {
                JSONObject rObj = marks.optJSONObject("reactions");
                if (rObj != null) {
                    java.util.Iterator<String> it = rObj.keys();
                    while (it.hasNext()) {
                        JSONObject entry = rObj.optJSONObject(it.next());
                        if (entry != null && !entry.isNull("emoji")) { hasActiveReaction = true; break; }
                    }
                }
            }
            boolean compactInline = !deleted && file == null && preview == null && !hasActiveReaction
                && (content == null || content.optLong("revision") == 0)
                && messageLabel.length() <= 22 && messageLabel.indexOf('\n') < 0;
            LinearLayout inlineLine = null;
            if (compactInline) {
                inlineLine = row(bubble);
                inlineLine.setLayoutParams(new LinearLayout.LayoutParams(-2, -2));
                inlineLine.setGravity(Gravity.BOTTOM);
                inlineLine.addView(text, new LinearLayout.LayoutParams(-2, -2));
            } else if (file == null || deleted) {
                bubble.addView(text);
            }
            if (!deleted) showReactions(bubble, message, marks, active);
            if (!deleted && content != null && content.optLong("revision") > 0) {
                TextView edited = label("Edited", 11);
                edited.setTextColor(outgoing ? outgoingMutedColor() : getColor(R.color.chat_muted));
                bubble.addView(edited);
            }
            boolean group = isGroup(peer);
            int delivered = message.optInt("delivered_count");
            boolean pending = !self && outgoing && (group ? delivered == 0 : !message.optBoolean("delivered"));
            boolean partial = !self && outgoing && group && delivered < message.optInt("recipient_count");
            JSONArray readers = marks == null ? null : marks.optJSONArray("read_by");
            int readCount = !self && outgoing && shareReceipts && readers != null ? readers.length() : 0;
            {
                String stamp = timeFormat.format(sentAt);
                String receipt = "";
                String description = "";
                if (self) {
                    receipt = "Saved";
                    description = "Saved on this device";
                } else if (readCount > 0) {
                    receipt = group ? "Read by " + readCount + " of " + message.optInt("recipient_count") : "Read";
                    description = receipt;
                } else if (outgoing) {
                    if (pending) {
                        receipt = "Queued";
                        description = receipt;
                    } else {
                        description = file == null ? "Delivered" : "File offered";
                        receipt = group ? delivered + "/" + message.optInt("recipient_count") : "✓";
                        if (group) description += " to " + delivered + " of " + message.optInt("recipient_count");
                    }
                }
                if (!self && outgoing) receipt = pending ? "Queued" : partial ? "✓" : "✓✓";
                TextView meta = label(receipt.isEmpty() ? stamp : stamp + "  " + receipt, ChatChrome.META);
                meta.setTextColor(outgoing ? outgoingMutedColor() : getColor(R.color.chat_muted));
                meta.setGravity(Gravity.END);
                meta.setPadding(inlineLine != null ? dp(10) : 0, dp(3), 0, 0);
                if (!description.isEmpty()) meta.setContentDescription(stamp + ", " + description);
                meta.setFontFeatureSettings("tnum");
                meta.setIncludeFontPadding(false);
                if (readCount > 0) meta.setTextColor(getColor(R.color.chat_sub));
                if (preview != null) {
                    meta.setPadding(dp(7), dp(3), dp(7), dp(3));
                    meta.setBackground(rounded(0xb8000000, 15));
                    if (readCount == 0) meta.setTextColor(Color.WHITE);
                    FrameLayout.LayoutParams pill = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.END);
                    pill.setMargins(0, 0, dp(7), dp(7));
                    preview.addView(meta, pill);
                } else if (inlineLine != null) {
                    inlineLine.addView(meta, new LinearLayout.LayoutParams(-2, -2));
                } else bubble.addView(meta, new LinearLayout.LayoutParams(-1, -2));
            }
            if (pending && active && !deleted) {
                LinearLayout sendOps = row(bubble);
                sendOps.setGravity(Gravity.END);
                LinearLayout.LayoutParams opsLp = (LinearLayout.LayoutParams) sendOps.getLayoutParams();
                opsLp.topMargin = dp(6);
                sendOps.setLayoutParams(opsLp);
                Button retryBtn = miniAction(sendOps, "Resend", false, () -> retryQueuedMessage(peer, message));
                LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(-2, -2);
                cancelLp.setMarginStart(dp(6));
                Button cancelBtn = miniAction(sendOps, "Cancel", true, () -> cancelQueuedMessage(peer, message));
                cancelBtn.setLayoutParams(cancelLp);
                if (preview != null) sendOps.setPadding(dp(4), 0, dp(4), dp(4));
                retryBtn.setMinHeight(dp(28));
                cancelBtn.setMinHeight(dp(28));
            }
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-2, -2);
            params.gravity = outgoing ? Gravity.END : Gravity.START;
            params.setMargins(outgoing ? dp(52) : dp(12), dp(continued ? 3 : 8), outgoing ? dp(12) : dp(52), 0);
            container.addView(bubble, params);
        }
    }

    private Button miniAction(LinearLayout parent, String title, boolean danger, Runnable onClick) {
        Button b = new Button(this);
        b.setText(title);
        b.setAllCaps(false);
        b.setStateListAnimator(null);
        b.setTextSize(11);
        b.setTypeface(ChatChrome.SEMIBOLD);
        b.setTextColor(getColor(danger ? R.color.chat_error : R.color.chat_ink));
        b.setBackground(roundedBorder(getColor(R.color.chat_surface),
            danger ? getColor(R.color.chat_error) : dividerColor(), 8));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinimumHeight(dp(28));
        b.setPadding(dp(10), dp(2), dp(10), dp(2));
        b.setOnClickListener(v -> onClick.run());
        parent.addView(b);
        return b;
    }

    private void renderMessages(JSONObject response) {
        boolean active = response.optBoolean("active", true);
        canReply = active;
        showTyping(response.optJSONArray("typing"));
        updateReplyStrip();
        syncThreadAccess(conversationSummary(peer));
        groupInactive.setVisibility(active ? View.GONE : View.VISIBLE);
        JSONArray items = response.optJSONArray("messages");
        if (items == null) return;
        quotes.clear();
        mergeQuotes(response.optJSONObject("quotes"));
        int end = response.optInt("end", response.optInt("total"));
        String signature = items + new JSONObject(quotes).toString() + shareReceipts + calls + active;
        if (signature.equals(displayed)) {
            markVisibleRead(end);
            return;
        }
        boolean firstRender = displayed.isEmpty();
        boolean scrollToEnd = firstRender || !history.canScrollVertically(1);
        int first = history.getFirstVisiblePosition();
        int top = history.getChildCount() == 0 ? 0 : history.getChildAt(0).getTop();
        int oldCount = adapter.getCount();
        displayed = signature;
        adapter.rows.clear();
        adapter.latest = historyBefore != null;
        adapter.earlier = end > items.length();
        adapter.earlierEnd = end;
        adapter.active = active;
        for (int i=0;i<items.length();i++) adapter.rows.add(items.optJSONObject(i));
        long start = adapter.earlier && items.length()>0 ? items.optJSONObject(0).optLong("time") : 0;
        long finish = adapter.latest && items.length()>0 ? items.optJSONObject(items.length()-1).optLong("time") : Long.MAX_VALUE;
        for (int i=calls.length()-1;i>=0;i--) {
            JSONObject event = calls.optJSONObject(i);
            long at = event.optLong("time");
            if (!peer.equals(event.optString("target")) || at < start || at > finish) continue;
            int index = adapter.rows.size();
            while (index > 0 && adapter.rows.get(index-1).optLong("time") > at) index--;
            adapter.rows.add(index,event);
        }
        adapter.notifyDataSetChanged();
        int focus = -1;
        if (!jumpTarget.isEmpty() && firstRender) {
            for (int i=0;i<adapter.rows.size();i++) {
                if (jumpTarget.equals(referenceKey(messageReference(adapter.rows.get(i))))) focus = i + adapter.offset();
            }
        }
        if (focus >= 0) history.setSelectionFromTop(focus,history.getHeight()/3);
        else if (scrollToEnd) history.setSelection(Math.max(0,adapter.getCount()-1));
        else history.setSelectionFromTop(first + (first < 2 ? Math.max(0,adapter.getCount()-oldCount) : 0),top);
        boolean animateNew = !firstRender && scrollToEnd && adapter.getCount() > oldCount;
        String viewed = peer;
        history.post(() -> {
            if (viewed.equals(peer)) {
                markVisibleRead(end);
                syncScrollLatest();
                if (animateNew && history.getChildCount() > 0 && ValueAnimator.areAnimatorsEnabled()) {
                    View latestView = history.getChildAt(history.getChildCount() - 1);
                    if (latestView != null) {
                        latestView.setAlpha(0f);
                        latestView.setTranslationY(dp(16));
                        latestView.setScaleX(0.96f);
                        latestView.setScaleY(0.96f);
                        latestView.animate().alpha(1f).translationY(0).scaleX(1f).scaleY(1f)
                            .setInterpolator(ChatChrome.IOS_SPRING).setDuration(260).start();
                    }
                }
            }
        });
    }

    private void showInvite(JSONObject data) {
        String link = data.optString("link");
        LinearLayout body = column();
        Dialog dialog = sheet("Invite a contact", body);
        if (data.optJSONObject("qr") != null) {
            LinearLayout frame = column();
            frame.setGravity(Gravity.CENTER);
            frame.setPadding(dp(12), dp(12), dp(12), dp(12));
            frame.setBackground(roundedBorder(Color.WHITE, dividerColor(), 14));
            frame.addView(inviteQr(data.optJSONObject("qr")));
            LinearLayout.LayoutParams fLp = new LinearLayout.LayoutParams(-2, -2);
            fLp.gravity = Gravity.CENTER_HORIZONTAL;
            fLp.bottomMargin = dp(12);
            body.addView(frame, fLp);
        }
        TextView hint = label("Share with one person you trust. Keep Syzweft open while they connect.", 13);
        hint.setTextColor(getColor(R.color.chat_muted));
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(0, 0, 0, dp(14));
        body.addView(hint);
        Button shareBtn = button(body, "Share invite link", () -> {
            dialog.dismiss();
            Intent share = new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, link);
            startActivity(Intent.createChooser(share, "Share Syzweft invite"));
        });
        primary(shareBtn);
        Button copyBtn = button(body, "Copy link", () -> {
            getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("Syzweft invite", link));
            dialog.dismiss();
            status.setText("Invite link copied.");
        });
        copyBtn.setBackground(controlBorderBackground(getColor(R.color.chat_field), dividerColor(), 11));
        copyBtn.setTypeface(ChatChrome.MEDIUM);
        LinearLayout.LayoutParams copyLp = (LinearLayout.LayoutParams) copyBtn.getLayoutParams();
        copyLp.topMargin = dp(8);
        copyBtn.setLayoutParams(copyLp);
    }

    private View inviteQr(JSONObject matrix) {
        int width = matrix.optInt("width");
        String modules = matrix.optString("modules");
        View qr = new View(this) {
            private final Paint ink = new Paint();

            @Override protected void onDraw(Canvas canvas) {
                canvas.drawColor(Color.WHITE);
                float unit = (float) Math.floor((double) getWidth() / (width + 8));
                float margin = (getWidth() - width * unit) / 2;
                for (int i = 0; i < modules.length(); i++) {
                    if (modules.charAt(i) != '1') continue;
                    float left = margin + (i % width) * unit;
                    float top = margin + (i / width) * unit;
                    canvas.drawRect(left, top, left + unit, top + unit, ink);
                }
            }
        };
        qr.setContentDescription("Syzweft QR code");
        int size = Math.min(dp(216), getResources().getDisplayMetrics().widthPixels - dp(96));
        LinearLayout.LayoutParams square = new LinearLayout.LayoutParams(size, size);
        square.gravity = Gravity.CENTER_HORIZONTAL;
        qr.setLayoutParams(square);
        return qr;
    }

    private void moveOptions() {
        if (hasLocalIdentity()) {
            LinearLayout body = column();
            Dialog dialog = sheet("Move chats to a new phone", body);
            TextView msg = label("On the new phone, open Syzweft and tap Move chats before unlocking. Keep both phones open until the move finishes.", 14);
            msg.setLineSpacing(dp(3), 1);
            msg.setTextColor(getColor(R.color.chat_muted));
            msg.setPadding(0, 0, 0, dp(16));
            body.addView(msg);
            Button scan = button(body, "Scan new phone", () -> {
                dialog.dismiss();
                startActivityForResult(
                    new Intent(this, InviteScannerActivity.class).putExtra(InviteScannerActivity.SCAN_MOVE, true), SCAN_MOVE);
            });
            primary(scan);
            scan.setLayoutParams(new LinearLayout.LayoutParams(-1, -2));
        } else {
            movePassword("Receive chats", "Enter the passphrase you use on the old phone.", this::receiveMove);
        }
    }

    private void movePassword(String title, String help, Consumer<String> proceed) {
        LinearLayout body = column();
        Dialog dialog = sheet(title, body);
        TextView helpView = label(help, 14);
        helpView.setTextColor(getColor(R.color.chat_muted));
        helpView.setLineSpacing(dp(3), 1);
        helpView.setPadding(0, 0, 0, dp(12));
        body.addView(helpView);
        EditText password = field("Old phone’s passphrase",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        password.setSingleLine();
        password.setPadding(dp(14), dp(12), dp(14), dp(12));
        password.setBackground(roundedBorder(getColor(R.color.chat_field), dividerColor(), 12));
        body.addView(password, new LinearLayout.LayoutParams(-1, -2));
        TextView err = label("", 12);
        err.setTextColor(getColor(R.color.chat_error));
        err.setPadding(0, dp(8), 0, dp(6));
        body.addView(err);
        Button next = button(body, "Continue", () -> {
            String secret = password.getText().toString();
            if (secret.isEmpty()) {
                err.setText("Enter the passphrase from the old phone.");
                return;
            }
            password.setText("");
            dialog.dismiss();
            proceed.accept(secret);
        });
        primary(next);
        next.setLayoutParams(new LinearLayout.LayoutParams(-1, -2));
    }

    private void receiveMove(String secret) {
        String job = UUID.randomUUID().toString();
        receivingMove = job;
        LinearLayout body = column();
        body.setGravity(Gravity.CENTER_HORIZONTAL);
        Dialog dialog = sheet("Receive chats", body);
        TextView detail = label("Preparing a private connection…", 14);
        detail.setTextColor(getColor(R.color.chat_muted));
        detail.setGravity(Gravity.CENTER);
        detail.setLineSpacing(dp(3), 1);
        detail.setPadding(0, dp(6), 0, dp(14));
        body.addView(detail);
        Button cancel = button(body, "Cancel transfer", dialog::dismiss);
        cancel.setBackground(controlBorderBackground(getColor(R.color.chat_surface), dividerColor(), 12));
        cancel.setLayoutParams(new LinearLayout.LayoutParams(-1, -2));
        dialog.setOnDismissListener(closed -> {
            NativeTransfer.chatMoveCancel(job);
            if (job.equals(receivingMove)) receivingMove = null;
        });
        if (dialog.getWindow() != null) dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        boolean moveDirectOnly = directOnly.isChecked();
        String moveRelay = relayUrl.getText().toString().trim();
        runOn(FILE_WORKER, null, null, () -> {
            NativeTransfer.chatMoveReceive(chatState(), secret, job, moveDirectOnly, moveRelay, json -> runOnUiThread(() -> {
                if (!dialog.isShowing() || isDestroyed()) {
                    NativeTransfer.chatMoveCancel(job);
                    return;
                }
                try {
                    LinearLayout frame = column();
                    frame.setPadding(dp(12), dp(12), dp(12), dp(12));
                    frame.setBackground(roundedBorder(Color.WHITE, dividerColor(), 14));
                    frame.addView(inviteQr(new JSONObject(json).getJSONObject("qr")));
                    LinearLayout.LayoutParams fLp = new LinearLayout.LayoutParams(-2, -2);
                    fLp.bottomMargin = dp(10);
                    body.addView(frame, 0, fLp);
                    detail.setText("Scan this code with the old phone. Keep both phones open until the move finishes.");
                } catch (Exception error) {
                    NativeTransfer.chatMoveCancel(job);
                    detail.setText("Could not show the move QR code.");
                }
            }));
            return new JSONObject(NativeTransfer.chatNetwork(chatState()));
        }, network -> {
            dialog.dismiss();
            relayUrl.setText(network.optString("relay_url"));
            directOnly.setChecked(network.optBoolean("direct_only"));
            configureUnlock();
            status.setText("Chats received. Unlock with your old phone’s passphrase.");
        }, error -> {
            if (dialog.isShowing()) {
                dialog.dismiss();
                showError(error);
            }
        });
    }

    private void sendMove(String invite, String secret) {
        LinearLayout body = column();
        Dialog progress = sheet("Moving chats", body);
        progress.setCancelable(false);
        TextView msg = label("Keep both phones open. This phone’s chats will lock once the move starts.", 14);
        msg.setTextColor(getColor(R.color.chat_muted));
        msg.setLineSpacing(dp(3), 1);
        msg.setPadding(0, dp(4), 0, dp(8));
        body.addView(msg);
        if (progress.getWindow() != null) progress.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        run(null, null, () -> {
            try {
                NativeTransfer.chatMoveSend(chatState(), secret, invite);
                return null;
            } finally {
                stopService(new Intent(this, MessageService.class));
            }
        }, ignored -> {
            progress.dismiss();
            resetChat();
            status.setText("Chats moved. Open Syzweft on your new phone.");
        }, error -> {
            progress.dismiss();
            resetChat();
            showError(error);
        });
    }

    private void pairDialog(String preset) {
        if (pairing != null) return;
        LinearLayout body = column();
        Dialog dialog = sheet(preset == null ? "Add contact" : "Connect with contact", body);
        EditText input = field("Paste Syzweft invite link or code",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.setMaxLines(4);
        input.setTextSize(14);
        input.setPadding(dp(12), dp(10), dp(12), dp(10));
        input.setBackground(roundedBorder(getColor(R.color.chat_field), dividerColor(), 11));
        EditText name = field("Name (optional)", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        name.setSingleLine();
        name.setTextSize(14);
        name.setPadding(dp(12), dp(10), dp(12), dp(10));
        name.setBackground(roundedBorder(getColor(R.color.chat_field), dividerColor(), 11));
        if (preset == null) {
            sheetRow(body, R.drawable.chat_qr, "Scan QR code", "Use camera to scan friend’s invite", false, () -> {
                dialog.dismiss();
                startActivityForResult(new Intent(this, InviteScannerActivity.class), SCAN_INVITE);
            });
            LinearLayout inviteHead = row(body);
            inviteHead.setPadding(0, dp(12), 0, dp(4));
            TextView inviteLbl = label("Invite link or code", 12);
            inviteLbl.setTextColor(getColor(R.color.chat_muted));
            inviteHead.addView(inviteLbl, new LinearLayout.LayoutParams(0, -2, 1));
            Button paste = button(inviteHead, "Paste", () -> {
                ClipData clip = getSystemService(ClipboardManager.class).getPrimaryClip();
                if (clip != null && clip.getItemCount() > 0 && clip.getItemAt(0).getText() != null) {
                    input.setText(clip.getItemAt(0).getText().toString().trim());
                    name.requestFocus();
                }
            });
            paste.setMinHeight(dp(28));
            paste.setMinimumHeight(dp(28));
            paste.setTextSize(11);
            paste.setPadding(dp(10), 0, dp(10), 0);
            paste.setBackground(controlBorderBackground(getColor(R.color.chat_field), dividerColor(), 8));
            body.addView(input, new LinearLayout.LayoutParams(-1, -2));
        } else {
            input.setText(preset);
            TextView warn = label("Only connect if you trust who shared this invite.", 13);
            warn.setTextColor(getColor(R.color.chat_muted));
            warn.setPadding(0, dp(2), 0, dp(8));
            body.addView(warn);
        }
        LinearLayout.LayoutParams nameLp = new LinearLayout.LayoutParams(-1, -2);
        nameLp.topMargin = dp(10);
        body.addView(name, nameLp);
        TextView pairingStatus = label("", 12);
        pairingStatus.setTextColor(getColor(R.color.chat_error));
        pairingStatus.setPadding(0, dp(8), 0, dp(4));
        body.addView(pairingStatus);
        Button connect = button(body, "Connect", () -> {});
        primary(connect);
        LinearLayout.LayoutParams conLp = (LinearLayout.LayoutParams) connect.getLayoutParams();
        conLp.topMargin = dp(6);
        connect.setLayoutParams(conLp);
        connect.setOnClickListener(view -> {
            String code = input.getText().toString().trim();
            String labelText = name.getText().toString();
            pairingStatus.setTextColor(getColor(R.color.chat_muted));
            pairingStatus.setText("Connecting…");
            run(connect, null, () -> action("pair", "invite", code, "label", labelText), result -> {
                dialog.dismiss();
                pickPeer(result.optString("peer"));
                status.setText("Contact connected.");
                refresh();
            }, error -> {
                pairingStatus.setTextColor(getColor(R.color.chat_error));
                pairingStatus.setText(error.getMessage());
            });
        });
        pairing = dialog;
        dialog.setOnDismissListener(dismissed -> {
            pairing = null;
            showPendingInvite();
        });
    }

    private static boolean isGroup(String id) { return id.length() == 32; }

    private JSONObject conversation(String selected, Integer before, int limit) throws Exception {
        boolean group = isGroup(selected);
        JSONObject request = new JSONObject().put("action", group ? "group_conversation" : "conversation")
            .put(group ? "group" : "peer", selected);
        if (before != null) request.put("before", before);
        request.put("limit", limit);
        return new JSONObject(NativeTransfer.chatAction(request.toString()));
    }

    private void groupDialog() {
        LinearLayout body = column();
        Dialog dialog = ChatChrome.page(this, "New group", "End-to-end encrypted group chat", null, null, body);
        EditText name = field("Group name", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        name.setSingleLine();
        name.setPadding(dp(14), dp(12), dp(14), dp(12));
        name.setBackground(roundedBorder(getColor(R.color.chat_field), dividerColor(), 12));
        body.addView(name, new LinearLayout.LayoutParams(-1, -2));
        TextView hint = label("Choose at least two contacts", 13);
        hint.setTextColor(getColor(R.color.chat_muted));
        hint.setPadding(0, dp(10), 0, dp(8));
        body.addView(hint);
        LinearLayout card = ChatChrome.card(this, 16);
        Map<Switch, String> choices = new LinkedHashMap<>();
        int rowCount = 0;
        for (int i = 0; i < peers.size(); i++) {
            String candidateId = peers.get(i);
            if (isGroup(candidateId) || isSelf(candidateId)) continue;
            JSONObject summary = conversationSummary(candidateId);
            if (summary != null && summary.optBoolean("blocked")) continue;
            if (rowCount++ > 0) card.addView(ChatChrome.divider(this));
            LinearLayout r = row(card);
            r.setPadding(dp(12), dp(10), dp(12), dp(10));
            r.addView(ChatChrome.avatar(this, names.get(i), candidateId,
                summary == null ? "" : summary.optString("avatar"), 40, 12, false));
            TextView lbl = label(names.get(i), 15);
            lbl.setTypeface(ChatChrome.MEDIUM);
            lbl.setPadding(dp(12), 0, dp(8), 0);
            r.addView(lbl, new LinearLayout.LayoutParams(0, -2, 1));
            Switch toggle = ChatChrome.styledSwitch(this, names.get(i), false);
            r.addView(toggle);
            r.setOnClickListener(v -> toggle.performClick());
            choices.put(toggle, candidateId);
        }
        if (choices.size() < 2) {
            dialog.dismiss();
            status.setText("Add at least two contacts to start a group.");
            return;
        }
        body.addView(card, new LinearLayout.LayoutParams(-1, -2));
        Button create = button(body, "Create group", () -> {});
        primary(create);
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(-1, -2);
        cLp.topMargin = dp(16);
        create.setLayoutParams(cLp);
        create.setOnClickListener(view -> {
            JSONArray members = new JSONArray();
            choices.forEach((option, member) -> { if (option.isChecked()) members.put(member); });
            String labelText = name.getText().toString().trim();
            run(create, null, () -> {
                JSONObject request = new JSONObject().put("action", "create_group")
                    .put("label", labelText).put("members", members);
                return new JSONObject(NativeTransfer.chatAction(request.toString()));
            }, result -> {
                dialog.dismiss();
                pickPeer(result.optString("group"));
                status.setText("Group created. Invitations will arrive when contacts are available.");
                refresh();
            }, error -> {
                hint.setTextColor(getColor(R.color.chat_error));
                hint.setText(error.getMessage());
            });
        });
    }

    private void groupInfoDialog() {
        String group = peer;
        run(null, null, () -> action("group_details", "group", group),
            details -> showGroupDetails(group, details));
    }

    private void showGroupDetails(String group, JSONObject details) {
        long revision = details.optLong("revision");
        String role = details.optString("role");
        boolean owner = "owner".equals(role);
        boolean admin = "admin".equals(role);
        LinearLayout controls = column();
        Dialog dialog = ChatChrome.page(this, details.optString("label"), "Your role: " + roleLabel(role), null, null, controls);
        TextView feedback = label("", 13);
        feedback.setTextColor(getColor(R.color.chat_error));
        feedback.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        controls.addView(feedback);

        if (owner || admin) {
            LinearLayout renameCard = ChatChrome.card(this, 16);
            renameCard.setPadding(dp(12), dp(12), dp(12), dp(12));
            EditText name = field("Group name", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
            name.setText(details.optString("label"));
            name.setSingleLine();
            name.setPadding(dp(12), dp(10), dp(12), dp(10));
            name.setBackground(roundedBorder(getColor(R.color.chat_field), dividerColor(), 10));
            renameCard.addView(name, new LinearLayout.LayoutParams(-1, -2));
            Button saveName = button(renameCard, "Save group name", () ->
                submitGroupChange(dialog, feedback, group, revision, "rename", "label", name.getText().toString()));
            LinearLayout.LayoutParams sLp = (LinearLayout.LayoutParams) saveName.getLayoutParams();
            sLp.topMargin = dp(10);
            saveName.setLayoutParams(sLp);
            controls.addView(renameCard);
        }

        section(controls, "Members");
        LinearLayout membersCard = ChatChrome.card(this, 16);
        JSONArray members = details.optJSONArray("members");
        if (members != null) {
            for (int i = 0; i < members.length(); i++) {
                JSONObject member = members.optJSONObject(i);
                if (member == null) continue;
                if (i > 0) membersCard.addView(ChatChrome.divider(this));
                String name = member.optString("label");
                String memberRole = member.optString("role");
                String id = member.optString("id");
                boolean self = member.optBoolean("is_self");
                LinearLayout mRow = row(membersCard);
                mRow.setPadding(dp(12), dp(10), dp(12), dp(10));
                mRow.addView(ChatChrome.avatar(this, name, id, member.optString("avatar"), 40, 12, self));
                LinearLayout mCol = column();
                mCol.setPadding(dp(12), 0, dp(8), 0);
                TextView line = label(name + (self ? " (you)" : ""), 15);
                line.setTypeface(ChatChrome.SEMIBOLD);
                mCol.addView(line);
                TextView rLbl = label(roleLabel(memberRole), 12);
                rLbl.setTextColor(getColor(R.color.chat_muted));
                mCol.addView(rLbl);
                mRow.addView(mCol, new LinearLayout.LayoutParams(0, -2, 1));
                if (!self) {
                    mRow.setBackground(controlBackground(Color.TRANSPARENT, 0));
                    mRow.setOnClickListener(v -> {
                        dialog.dismiss();
                        contactProfilePage(id);
                    });
                }
                if (self || "owner".equals(memberRole)) continue;
                LinearLayout actions = row(membersCard);
                actions.setPadding(dp(64), 0, dp(12), dp(10));
                if (owner) {
                    boolean promote = !"admin".equals(memberRole);
                    Button admBtn = miniAction(actions, promote ? "Make admin" : "Remove admin", false, () ->
                        submitGroupChange(dialog, feedback, group, revision, "set_admin",
                            "member", id, "enabled", Boolean.toString(promote)));
                    LinearLayout.LayoutParams aLp = new LinearLayout.LayoutParams(-2, -2);
                    aLp.setMarginEnd(dp(8));
                    admBtn.setLayoutParams(aLp);
                }
                if (owner || (admin && "member".equals(memberRole))) {
                    miniAction(actions, "Remove", true, () -> confirmGroupChange("Remove " + name + " from this group?",
                        () -> submitGroupChange(dialog, feedback, group, revision, "remove", "member", id)));
                }
            }
        }
        controls.addView(membersCard);

        JSONArray candidates = details.optJSONArray("add_candidates");
        if (candidates != null && candidates.length() > 0) {
            section(controls, "Add member");
            LinearLayout addCard = ChatChrome.card(this, 16);
            addCard.setPadding(dp(12), dp(12), dp(12), dp(12));
            List<String> labels = new ArrayList<>();
            List<String> ids = new ArrayList<>();
            for (int i = 0; i < candidates.length(); i++) {
                JSONObject candidate = candidates.optJSONObject(i);
                if (candidate == null) continue;
                labels.add(candidate.optString("label"));
                ids.add(candidate.optString("id"));
            }
            Spinner picker = new Spinner(this);
            picker.setContentDescription("Contact to add");
            ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, labels);
            adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
            picker.setAdapter(adapter);
            addCard.addView(picker, new LinearLayout.LayoutParams(-1, -2));
            Button addBtn = button(addCard, "Add member", () -> {
                int selected = picker.getSelectedItemPosition();
                if (selected >= 0 && selected < ids.size()) {
                    submitGroupChange(dialog, feedback, group, revision, "add", "member", ids.get(selected));
                }
            });
            primary(addBtn);
            LinearLayout.LayoutParams abLp = (LinearLayout.LayoutParams) addBtn.getLayoutParams();
            abLp.topMargin = dp(10);
            addBtn.setLayoutParams(abLp);
            controls.addView(addCard);
        }

        section(controls, "Conversation");
        LinearLayout opsCard = ChatChrome.card(this, 16);
        sheetRow(opsCard, R.drawable.chat_files, "Shared Media", "Browse group photos, videos and files", false, () -> {
            dialog.dismiss();
            sharedFiles(group, null);
        });
        opsCard.addView(ChatChrome.divider(this));
        sheetRow(opsCard, R.drawable.chat_delete, "Clear chat history", "Remove messages on this device", true, () -> {
            confirmSheet("Clear group history?", "Delete all local messages in this group on this device?",
                "Clear", true, () -> run(null, "Clearing chat…", () -> action("clear_chat", "target", group), ignored -> {
                    dialog.dismiss();
                    displayed = "";
                    refresh();
                }));
        });
        if ("member".equals(role) || admin) {
            opsCard.addView(ChatChrome.divider(this));
            sheetRow(opsCard, R.drawable.chat_close, "Leave group", "Stop receiving group messages", true, () ->
                confirmGroupChange("Leave this group?", () -> submitGroupChange(dialog, feedback, group, revision, "leave")));
        }
        controls.addView(opsCard);
    }

    private static String roleLabel(String role) {
        if ("owner".equals(role)) return "Owner";
        if ("admin".equals(role)) return "Admin";
        if ("former_member".equals(role)) return "Former member";
        return "Member";
    }

    private void confirmGroupChange(String question, Runnable change) {
        confirmSheet("Confirm group change", question, "Confirm", true, change);
    }

    private void submitGroupChange(Dialog dialog, TextView feedback, String group, long revision,
            String type, String... fields) {
        if (Boolean.TRUE.equals(feedback.getTag())) return;
        feedback.setTag(true);
        feedback.setText("Saving group change…");
        run(null, null, () -> {
            JSONObject edit = new JSONObject().put("type", type);
            for (int i = 0; i < fields.length; i += 2) {
                if ("enabled".equals(fields[i])) edit.put(fields[i], Boolean.parseBoolean(fields[i + 1]));
                else edit.put(fields[i], fields[i + 1]);
            }
            JSONObject request = new JSONObject().put("action", "manage_group").put("group", group)
                .put("revision", revision).put("change", edit);
            NativeTransfer.chatAction(request.toString());
            return null;
        }, ignored -> {
            dialog.dismiss();
            status.setText("Group change saved. Members will sync when reachable.");
            refresh();
        }, failure -> {
            feedback.setTag(false);
            feedback.setText(failure.getMessage());
        });
    }

    private void renameDialog() {
        if (peer.isEmpty() || isGroup(peer) || isSelf(peer) || !peers.contains(peer)) return;
        String selected = peer;
        editTextSheet("Rename contact", "Display name", names.get(peers.indexOf(selected)), "Save", labelText ->
            run(null, null, () -> action("rename", "peer", selected, "label", labelText), value -> refresh()));
    }

    private void send() {
        String selected = peer;
        String text = composer.getText().toString();
        if (selected.isEmpty() || text.trim().isEmpty()) return;
        ReplyDraft reply = replies.get(selected);
        String quoteKey = referenceKey(reply == null ? null : reply.target);
        if (draftId.isEmpty() || !draftText.equals(text) || !draftReplyKey.equals(quoteKey)) {
            draftId = UUID.randomUUID().toString().replace("-", "");
            draftText = text;
            draftReplyKey = quoteKey;
        }
        String id = draftId;
        run(sendButton, null, () -> {
            boolean group = isGroup(selected);
            JSONObject payload = new JSONObject().put("action", group ? "send_group" : "send")
                .put(group ? "group" : "peer", selected).put("id", id).put("text", text);
            if (reply != null) payload.put("reply_to", reply.target);
            NativeTransfer.chatAction(payload.toString());
            return null;
        }, ignored -> {
            if (selected.equals(peer) && composer.getText().toString().equals(text)) composer.setText("");
            if (text.equals(drafts.get(selected))) drafts.remove(selected);
            if (replies.get(selected) == reply) replies.remove(selected);
            if (draftId.equals(id)) draftId = "";
            if (selected.equals(peer)) {
                updateReplyStrip();
                if (historyBefore != null) resetHistory();
            }
            refresh();
        });
    }

    private void startVoice() {
        if (!open || peer.isEmpty()) return;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            micPeer = peer;
            requestPermissions(new String[] { Manifest.permission.RECORD_AUDIO },MIC_PERMISSION);
            return;
        }
        audio.stop();
        hideKeyboard();
        recorder.begin(peer);
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request,permissions,results);
        if (request == MIC_PERMISSION && peer.equals(micPeer)) {
            micPeer = null;
            if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) startVoice();
            else status.setText("Allow microphone access in Settings to record notes.");
        }
    }

    private void call(boolean video) {
        if (!open || mediaOpening || peer.isEmpty() || isSelf(peer)) return;
        JSONObject summary = conversationSummary(peer);
        if (summary != null && summary.optBoolean("blocked")) {
            status.setText("Unblock this contact before calling.");
            return;
        }
        recorder.cancel();
        audio.stop();
        try {
            JSONObject options = new JSONObject().put("mode", "call").put("target", peer).put("video", video);
            if (summary != null) {
                options.put("label", summary.optString("label"));
                String av = summary.optString("avatar");
                if (!av.isEmpty()) options.put("avatar", av);
            } else if (!threadTitle.getText().toString().isEmpty()) {
                options.put("label", threadTitle.getText().toString());
            }
            mediaOpening = true;
            startActivity(new Intent(this, MediaActivity.class).putExtra("options", options.toString()));
        } catch (Exception error) {
            mediaOpening = false;
            showError(error);
        }
    }

    private void pickAttachment() {
        if (!open || peer.isEmpty() || attachmentBusy) return;
        LinearLayout body = column();
        body.setPadding(dp(14), dp(8), dp(14), dp(14));
        String targetName = isSelf(peer) ? "Notes to self" : threadTitle.getText().toString();
        Dialog menu = sheet("Send to " + targetName, body);
        String recipient = peer;
        int[] icons = { R.drawable.chat_preview_photo, R.drawable.chat_video, R.drawable.chat_mic, R.drawable.chat_files };
        int[] tints = { getColor(R.color.chat_sub), getColor(R.color.chat_accent), getColor(R.color.chat_primary), getColor(R.color.chat_ink) };
        String[] titles = { "Photo", "Video", "Audio", "Document" };
        String[] subtitles = { "Gallery image", "Clip or screen", "Voice / music", "PDF & files" };
        String[] types = { "image/*", "video/*", "audio/*", "*/*" };
        for (int r = 0; r < 2; r++) {
            LinearLayout gridRow = row(body);
            if (r > 0) {
                LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(-1, -2);
                glp.topMargin = dp(10);
                gridRow.setLayoutParams(glp);
            }
            for (int c = 0; c < 2; c++) {
                int i = r * 2 + c;
                final String type = types[i];
                LinearLayout tile = column();
                tile.setGravity(Gravity.CENTER_HORIZONTAL);
                tile.setPadding(dp(12), dp(16), dp(12), dp(14));
                tile.setBackground(ChatChrome.weightedPill(this, getColor(R.color.chat_field), dividerColor(), 14, false));
                ChatChrome.springPress(tile);
                tile.setOnClickListener(v -> {
                    menu.dismiss();
                    if (open && recipient.equals(peer)) openPicker(type);
                });
                LinearLayout badge = column();
                badge.setGravity(Gravity.CENTER);
                badge.setBackground(roundedBorder(getColor(R.color.chat_selected), ChatChrome.alpha(tints[i], 90), 14));
                ImageView iv = new ImageView(this);
                iv.setImageResource(icons[i]);
                iv.setColorFilter(tints[i]);
                badge.addView(iv, new LinearLayout.LayoutParams(dp(22), dp(22)));
                tile.addView(badge, new LinearLayout.LayoutParams(dp(46), dp(46)));
                TextView t = label(titles[i], 14);
                t.setTypeface(ChatChrome.SEMIBOLD);
                t.setPadding(0, dp(10), 0, dp(2));
                tile.addView(t);
                TextView s = label(subtitles[i], 11);
                s.setTextColor(getColor(R.color.chat_muted));
                tile.addView(s);
                LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, -2, 1);
                if (c > 0) tlp.setMarginStart(dp(10));
                gridRow.addView(tile, tlp);
            }
        }
    }

    private void pickAvatarImage(Consumer<String> onPicked) {
        if (!open) return;
        avatarPicked = onPicked;
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE).setType("image/*");
        try {
            startActivityForResult(picker, PICK_AVATAR);
        } catch (RuntimeException error) {
            avatarPicked = null;
            showError(error);
        }
    }

    private void openPicker(String type) {
        setAttachmentBusy(true);
        attachPeer = peer;
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE).setType(type);
        try {
            startActivityForResult(picker, PICK_ATTACHMENT);
        } catch (RuntimeException error) {
            fileFailure(error);
        }
    }

    private void downloadAttachment(SavedAttachment file) {
        if (!open || attachmentBusy) return;
        setAttachmentBusy(true);
        runOn(FILE_WORKER, null, "Receiving " + file.name + "…",
            () -> isGroup(file.peer)
                ? action("download_group", "group", file.peer, "author", file.author, "id", file.id)
                : action("download", "peer", file.peer, "id", file.id), ignored -> {
                if (!open) {
                    setAttachmentBusy(false);
                    return;
                }
                selectedFile = file;
                Intent picker = new Intent(Intent.ACTION_CREATE_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE).setType("application/octet-stream")
                    .putExtra(Intent.EXTRA_TITLE, file.name);
                try {
                    startActivityForResult(picker, SAVE_ATTACHMENT);
                } catch (RuntimeException error) {
                    fileFailure(error);
                }
            }, this::fileFailure);
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == PICK_AVATAR) {
            Consumer<String> cb = avatarPicked;
            avatarPicked = null;
            Uri uri = data == null ? null : data.getData();
            if (result != RESULT_OK || uri == null || cb == null || !open) return;
            runOn(FILE_WORKER, null, "Preparing photo…",
                () -> new JSONObject().put("avatar", encodeAvatarDataUri(uri)),
                res -> {
                    String dataUri = res == null ? "" : res.optString("avatar");
                    if (open && !dataUri.isEmpty()) cb.accept(dataUri);
                }, this::showError);
            return;
        }
        if (request == SCAN_MOVE) {
            if (result == RESULT_OK && data != null) {
                String invite = data.getStringExtra(InviteScannerActivity.RESULT_LINK);
                if (invite != null) movePassword("Send chats to the new phone",
                    "Confirm this phone’s passphrase to move your chats and identity.",
                    secret -> sendMove(invite, secret));
            }
            return;
        }
        if (request == SCAN_INVITE) {
            if (result == RESULT_OK && data != null && open) {
                pendingInvite = data.getStringExtra(InviteScannerActivity.RESULT_LINK);
                showPendingInvite();
            }
            return;
        }
        if (request != PICK_ATTACHMENT && request != SAVE_ATTACHMENT) return;
        Uri uri = data == null ? null : data.getData();
        if (result != RESULT_OK || uri == null || !open) {
            selectedFile = null;
            attachPeer = null;
            setAttachmentBusy(false);
            status.setText(request == SAVE_ATTACHMENT ? "Choose Save file to export it later." : "File selection cancelled.");
            return;
        }

        if (request == PICK_ATTACHMENT && attachPeer != null) {
            String recipient = attachPeer;
            attachPeer = null;
            inspectFile(uri, recipient);
        } else if (request == SAVE_ATTACHMENT && selectedFile != null) {
            SavedAttachment file = selectedFile;
            selectedFile = null;
            runOn(FILE_WORKER, null, "Saving " + file.name + "…", () -> {
                try (ParcelFileDescriptor output = getContentResolver().openFileDescriptor(uri, "rw")) {
                    if (output == null) throw new IllegalStateException("Could not open the save location");
                    NativeTransfer.chatExport(file.peer, file.author, file.id, output.getFd());
                }
                return null;
            }, ignored -> {
                setAttachmentBusy(false);
                savedAttachments.add(file.peer + ":" + file.author + ":" + file.id);
                displayed = "";
                refresh();
                status.setText("Saved " + file.name + ".");
            }, this::fileFailure);
        } else {
            setAttachmentBusy(false);
        }
    }

    private String encodeAvatarDataUri(Uri uri) throws Exception {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (InputStream s = getContentResolver().openInputStream(uri)) {
            if (s != null) BitmapFactory.decodeStream(s, null, bounds);
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw new IllegalArgumentException("Could not read image");
        int sample = 1;
        while (Math.max(bounds.outWidth, bounds.outHeight) / sample > 512) sample *= 2;
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        Bitmap decoded;
        try (InputStream s = getContentResolver().openInputStream(uri)) {
            decoded = s == null ? null : BitmapFactory.decodeStream(s, null, opts);
        }
        if (decoded == null) throw new IllegalArgumentException("Unsupported image format");
        int side = Math.min(decoded.getWidth(), decoded.getHeight());
        Bitmap cropped = Bitmap.createBitmap(decoded, (decoded.getWidth() - side) / 2, (decoded.getHeight() - side) / 2, side, side);
        if (cropped != decoded) decoded.recycle();
        Bitmap scaled = Bitmap.createScaledBitmap(cropped, 160, 160, true);
        if (scaled != cropped) cropped.recycle();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] encoded = null;
        for (int quality : new int[] { 82, 68, 52, 38 }) {
            out.reset();
            scaled.compress(Bitmap.CompressFormat.JPEG, quality, out);
            byte[] candidate = out.toByteArray();
            encoded = candidate;
            if (candidate.length <= 16500) break;
        }
        scaled.recycle();
        return "data:image/jpeg;base64," + Base64.encodeToString(encoded, Base64.NO_WRAP);
    }

    private void setAttachmentBusy(boolean busy) {
        attachmentBusy = busy;
        attachButton.setEnabled(!busy);
    }

    private void fileFailure(Exception error) {
        attachPeer = null;
        selectedFile = null;
        setAttachmentBusy(false);
        showError(error);
    }

    private void resetChat() {
        biometric.cancel();
        recorder.cancel();
        audio.stop();
        cache.close();
        calls = new JSONArray();
        quotes.clear();
        deviceId = "";
        open = false;
        MessageService.setChatVisible(this, false);
        restorePeer = "";
        savedAttachments.clear();
        unregisterThreadBack();
        attachPeer = null;
        selectedFile = null;
        setAttachmentBusy(false);
        peer = "";
        draftId = "";
        draftText = "";
        displayed = "";
        contactsSignature = "";
        peers.clear();
        names.clear();
        historyLimit = 60;
        composer.setText("");
        adapter.clear();
        drafts.clear();
        replies.clear();
        resetHistory();
        updateReplyStrip();
        inbox.clear();
        chooseFilter(0);
        search.setText("");
        contacts.removeAllViews();
        home.setVisibility(View.VISIBLE);
        thread.setVisibility(View.GONE);
        panel.setVisibility(View.GONE);
        configureUnlock();
        setupScroll.setVisibility(View.VISIBLE);
        status.setText("");
    }

    private JSONObject action(String type, String... values) throws Exception {
        JSONObject request = new JSONObject().put("action", type);
        for (int i = 0; i < values.length; i += 2) request.put(values[i], values[i + 1]);
        String response = NativeTransfer.chatAction(request.toString());
        return "null".equals(response) ? null : new JSONObject(response);
    }

    private interface Task { JSONObject run() throws Exception; }
    private interface Done { void run(JSONObject result); }

    private void run(Button trigger, String note, Task task, Done done) {
        run(trigger, note, task, done, this::showError);
    }

    private void run(Button trigger, String note, Task task, Done done, Consumer<Exception> failed) {
        runOn(WORKER, trigger, note, task, done, failed);
    }

    private void runOn(ExecutorService executor, Button trigger, String note, Task task, Done done,
            Consumer<Exception> failed) {
        if (trigger != null) trigger.setEnabled(false);
        if (note != null) status.setText(note);
        executor.execute(() -> {
            try {
                JSONObject result = task.run();
                runOnUiThread(() -> { if (!isDestroyed()) done.run(result); });
            } catch (Exception error) {
                runOnUiThread(() -> { if (!isDestroyed()) failed.accept(error); });
            } finally {
                runOnUiThread(() -> { if (trigger != null) trigger.setEnabled(true); });
            }
        });
    }

    private void showError(Exception error) {
        status.setText(error.getMessage() == null ? "Could not complete the chat action." : error.getMessage());
    }

    private LinearLayout column() {
        LinearLayout result = new LinearLayout(this);
        result.setOrientation(LinearLayout.VERTICAL);
        return result;
    }

    private LinearLayout row(LinearLayout parent) {
        LinearLayout result = new LinearLayout(this);
        result.setGravity(Gravity.CENTER_VERTICAL);
        parent.addView(result, new LinearLayout.LayoutParams(-1, -2));
        return result;
    }

    private Button button(LinearLayout parent, String title, Runnable action) {
        Button button = new Button(this);
        button.setAllCaps(false);
        pressEffect(button);
        button.setStateListAnimator(null);
        button.setText(title);
        button.setTextSize(14);
        button.setTypeface(ChatChrome.MEDIUM);
        button.setTextColor(getColor(R.color.chat_ink));
        button.setBackground(controlBorderBackground(getColor(R.color.chat_field), dividerColor(), 12));
        button.setMinHeight(dp(ChatChrome.TARGET));
        button.setMinimumHeight(dp(48));
        button.setPadding(dp(16), 0, dp(16), 0);
        button.setOnClickListener(view -> action.run());
        parent.addView(button);
        return button;
    }

    private void addBrand(LinearLayout parent) {
        LinearLayout chip = column();
        chip.setGravity(Gravity.CENTER);
        chip.setBackground(roundedBorder(getColor(R.color.chat_brand_background), dividerColor(), 10));
        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.chat_brand);
        icon.setColorFilter(getColor(R.color.chat_ink));
        chip.addView(icon, new LinearLayout.LayoutParams(dp(19), dp(19)));
        LinearLayout.LayoutParams spacing = new LinearLayout.LayoutParams(dp(36), dp(36));
        spacing.setMarginEnd(dp(10));
        parent.addView(chip, spacing);
    }

    private GradientDrawable rounded(int color, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setCornerRadius(dp(radius));
        shape.setColor(color);
        return shape;
    }

    private GradientDrawable roundedBorder(int color, int strokeColor, int radius) {
        GradientDrawable shape = rounded(color, radius);
        if (strokeColor != 0) shape.setStroke(Math.max(1, dp(1)), strokeColor);
        return shape;
    }

    private int primaryColor() { return getColor(R.color.chat_primary); }
    private int onPrimaryColor() { return getColor(R.color.chat_on_primary); }
    private int outgoingMutedColor() { return getColor(R.color.chat_outgoing_muted); }
    private int dividerColor() { return getColor(R.color.chat_divider); }

    private void sheetRow(LinearLayout parent, int iconRes, String titleText, String subtitleText,
            boolean danger, Runnable onClick) {
        LinearLayout row = row(parent);
        ChatChrome.row(row);
        row.setPadding(dp(16),dp(12),dp(16),dp(12));
        row.addView(ChatChrome.iconBadge(this,iconRes,0,getColor(danger ? R.color.chat_error : R.color.chat_ink)));
        LinearLayout textCol = column();
        TextView titleView = label(titleText, ChatChrome.NAME);
        titleView.setTypeface(ChatChrome.MEDIUM);
        titleView.setTextColor(getColor(danger ? R.color.chat_error : R.color.chat_ink));
        textCol.addView(titleView);
        if (subtitleText != null && !subtitleText.isEmpty()) {
            TextView sub = label(subtitleText, 13);
            sub.setTextColor(getColor(R.color.chat_muted));
            sub.setPadding(0, dp(2), 0, 0);
            textCol.addView(sub);
        }
        row.addView(textCol, new LinearLayout.LayoutParams(0, -2, 1));
        row.setFocusable(true);
        row.setOnClickListener(view -> onClick.run());
    }

    private Drawable controlBackground(int color, int radius) {
        if (color == Color.TRANSPARENT) {
            return new RippleDrawable(ColorStateList.valueOf(ChatChrome.alpha(primaryColor(), 40)), null, rounded(Color.WHITE, radius));
        }
        return ChatChrome.weightedPill(this, color, Color.TRANSPARENT, radius, color == primaryColor());
    }

    private Drawable controlBorderBackground(int color, int strokeColor, int radius) {
        if (color == Color.TRANSPARENT && strokeColor == Color.TRANSPARENT) {
            return new RippleDrawable(ColorStateList.valueOf(ChatChrome.alpha(primaryColor(), 40)), null, rounded(Color.WHITE, radius));
        }
        return ChatChrome.weightedPill(this, color, strokeColor, radius, false);
    }

    private Button iconButton(LinearLayout parent, String description, int resource, boolean primary) {
        Button control = new Button(this);
        control.setStateListAnimator(null);
        pressEffect(control);
        control.setContentDescription(description);
        control.setTooltipText(description);
        control.setMinWidth(0);
        control.setMinimumWidth(0);
        control.setMinHeight(0);
        control.setMinimumHeight(0);
        control.setPadding(0, 0, 0, 0);
        control.setGravity(Gravity.CENTER);
        Drawable icon = getDrawable(resource).mutate();
        icon.setTint(primary ? onPrimaryColor() : getColor(R.color.chat_ink));
        android.graphics.drawable.LayerDrawable glyph = new android.graphics.drawable.LayerDrawable(new Drawable[]{icon});
        int iconPx = dp(ChatChrome.ICON);
        glyph.setLayerSize(0, iconPx, iconPx);
        glyph.setLayerGravity(0, Gravity.CENTER);
        control.setForeground(glyph);
        control.setBackground(primary
            ? ChatChrome.weightedPill(this, primaryColor(), Color.TRANSPARENT, 99, true)
            : controlBackground(Color.TRANSPARENT, 99));
        parent.addView(control, new LinearLayout.LayoutParams(dp(ChatChrome.TARGET), dp(ChatChrome.TARGET)));
        return control;
    }

    private void newChatMenu(View anchor) {
        LinearLayout body = column();
        Dialog dialog = sheet("New chat", body);
        if (deviceId != null && !deviceId.isEmpty()) {
            sheetRow(body, R.drawable.chat_bookmark, "Message yourself", "Notes, links and files saved on this device", false, () -> {
                dialog.dismiss();
                pickPeer(deviceId);
            });
            body.addView(ChatChrome.divider(this));
        }
        sheetRow(body, R.drawable.chat_qr, "Scan QR code", "Use your camera", false, () -> {
            dialog.dismiss();
            startActivityForResult(new Intent(this, InviteScannerActivity.class), SCAN_INVITE);
        });
        sheetRow(body, R.drawable.chat_compose, "Paste invite", "Connect with a link", false, () -> {
            dialog.dismiss();
            pairDialog(null);
        });
        sheetRow(body, R.drawable.chat_qr, "Share my QR & link", "Create a single-use invitation", false, () -> {
            dialog.dismiss();
            run(null, null, () -> action("share_invite"), this::showInvite);
        });
        sheetRow(body, R.drawable.chat_group, "New group", "Start a group chat with contacts", false, () -> {
            dialog.dismiss();
            groupDialog();
        });
    }

    private Switch privacySwitch(LinearLayout card, String title, String hint, boolean value, Runnable onToggle) {
        LinearLayout line = row(card);
        ChatChrome.row(line);
        line.setPadding(dp(14), dp(14), dp(14), dp(14));
        LinearLayout copy = column();
        TextView name = label(title, 16);
        name.setTypeface(ChatChrome.SEMIBOLD);
        copy.addView(name);
        TextView detail = label(hint, 13);
        detail.setTextColor(getColor(R.color.chat_muted));
        detail.setPadding(0, dp(3), dp(12), 0);
        detail.setLineSpacing(dp(2), 1);
        copy.addView(detail);
        line.addView(copy, new LinearLayout.LayoutParams(0, -2, 1));
        Switch toggle = ChatChrome.styledSwitch(this, title, value);
        line.addView(toggle);
        line.setOnClickListener(v -> toggle.performClick());
        toggle.setOnCheckedChangeListener((btn, checked) -> {
            if (onToggle != null) onToggle.run();
        });
        return toggle;
    }

    private void privacyDialog() {
        LinearLayout body = column();
        Dialog page = ChatChrome.page(this, "Chat privacy", "Control read receipts, typing & safety", null, null, body);
        TextView syncBadge = label("Changes sync immediately on this device.", 12);
        syncBadge.setTextColor(getColor(R.color.chat_muted));
        syncBadge.setPadding(0, 0, 0, dp(10));
        body.addView(syncBadge);

        LinearLayout signalCard = ChatChrome.card(this, 16);
        final Switch[] refs = new Switch[2];
        Runnable syncNow = () -> {
            boolean t = refs[0] != null && refs[0].isChecked();
            boolean r = refs[1] != null && refs[1].isChecked();
            syncBadge.setTextColor(getColor(R.color.chat_accent));
            syncBadge.setText("Saving…");
            run(null, null, () -> {
                JSONObject privacy = new JSONObject().put("typing", t).put("receipts", r);
                NativeTransfer.chatAction(new JSONObject().put("action", "set_privacy").put("privacy", privacy).toString());
                return null;
            }, ignored -> {
                shareTyping = t;
                shareReceipts = r;
                if (!t) showTyping(null);
                syncBadge.setTextColor(getColor(R.color.chat_accent));
                syncBadge.setText("Saved ✓");
                refresh();
            }, err -> {
                syncBadge.setTextColor(getColor(R.color.chat_error));
                syncBadge.setText(err.getMessage());
            });
        };
        refs[0] = privacySwitch(signalCard, "Typing indicators", "Let people see when you are typing.", shareTyping, syncNow);
        signalCard.addView(ChatChrome.divider(this));
        refs[1] = privacySwitch(signalCard, "Read receipts", "Tell contacts when you read their messages.", shareReceipts, syncNow);
        body.addView(signalCard);

        section(body, "Safety & access");
        LinearLayout safetyCard = ChatChrome.card(this, 16);
        int blockedCount = blockedContacts == null ? 0 : blockedContacts.length();
        sheetRow(safetyCard, R.drawable.chat_block, "Blocked contacts",
            blockedCount == 0 ? "No contacts blocked" : blockedCount + (blockedCount == 1 ? " blocked contact" : " blocked contacts"),
            false, () -> {
                page.dismiss();
                blockedContactsSheet();
            });
        safetyCard.addView(ChatChrome.divider(this));
        sheetRow(safetyCard, R.drawable.chat_flag, "Abuse reports",
            reportsCount == 0 ? "No local reports submitted" : reportsCount + (reportsCount == 1 ? " local report logged" : " local reports logged"),
            false, () -> status.setText("Reports are stored privately in your local log on this device."));
        if (biometric.enabled()) {
            safetyCard.addView(ChatChrome.divider(this));
            sheetRow(safetyCard, R.drawable.chat_lock, "Disable biometric unlock",
                "Require your passphrase every time you open Syzweft", true, () -> {
                    biometric.disable();
                    page.dismiss();
                    if (filter == 4) settings();
                    status.setText("Biometric unlock disabled.");
                });
        }
        body.addView(safetyCard);
    }

    private void blockedContactsSheet() {
        LinearLayout body = column();
        Dialog dialog = ChatChrome.page(this, "Blocked contacts", "Blocked contacts cannot message or call you", null, null, body);
        if (blockedContacts == null || blockedContacts.length() == 0) {
            LinearLayout emptyCard = ChatChrome.card(this, 16);
            emptyCard.setPadding(dp(18), dp(20), dp(18), dp(20));
            TextView title = label("No blocked contacts", 16);
            title.setTypeface(ChatChrome.SEMIBOLD);
            emptyCard.addView(title);
            TextView sub = label("Open any contact’s profile or hold a conversation row to block them.", 13);
            sub.setTextColor(getColor(R.color.chat_muted));
            sub.setPadding(0, dp(4), 0, 0);
            sub.setLineSpacing(dp(2), 1);
            emptyCard.addView(sub);
            body.addView(emptyCard);
            return;
        }
        LinearLayout listCard = ChatChrome.card(this, 16);
        for (int i = 0; i < blockedContacts.length(); i++) {
            JSONObject blocked = blockedContacts.optJSONObject(i);
            if (blocked == null) continue;
            if (i > 0) listCard.addView(ChatChrome.divider(this));
            String id = blocked.optString("id");
            String name = blocked.optString("label", id.length() > 8 ? id.substring(0, 8) : id);
            LinearLayout r = row(listCard);
            r.setPadding(dp(12), dp(11), dp(12), dp(11));
            r.addView(ChatChrome.avatar(this, name, id, "", 42, 12, false));
            LinearLayout col = column();
            col.setPadding(dp(12), 0, dp(8), 0);
            TextView tv = label(name, 15);
            tv.setTypeface(ChatChrome.SEMIBOLD);
            col.addView(tv);
            TextView idView = label(id.length() > 16 ? id.substring(0, 16) + "…" : id, 12);
            idView.setTypeface(Typeface.MONOSPACE);
            idView.setTextColor(getColor(R.color.chat_muted));
            col.addView(idView);
            r.addView(col, new LinearLayout.LayoutParams(0, -2, 1));
            Button unblock = button(r, "Unblock", () -> run(null, "Unblocking…",
                () -> setBlockedAction(id, false), ignored -> {
                    dialog.dismiss();
                    status.setText("Unblocked " + name + ".");
                    refresh();
                }));
            unblock.setMinHeight(dp(34));
            unblock.setMinimumHeight(dp(34));
            unblock.setTextSize(12);
            unblock.setPadding(dp(12), 0, dp(12), 0);
            unblock.setBackground(controlBorderBackground(getColor(R.color.chat_surface), dividerColor(), 10));
        }
        body.addView(listCard);
    }

    private JSONObject setBlockedAction(String peerId, boolean block) throws Exception {
        NativeTransfer.chatAction(new JSONObject().put("action", "set_blocked")
            .put("peer", peerId).put("blocked", block).toString());
        return null;
    }

    private JSONObject setMutedAction(String target, boolean mute) throws Exception {
        NativeTransfer.chatAction(new JSONObject().put("action", "set_muted")
            .put("target", target).put("muted", mute).toString());
        return null;
    }

    private void enter(View view) {
        if (!ValueAnimator.areAnimatorsEnabled()) return;
        view.setAlpha(0);
        view.setTranslationY(dp(18));
        view.animate().alpha(1).translationY(0).setInterpolator(ChatChrome.IOS_EASE).setDuration(290).start();
    }

    private GradientDrawable gradient(int a,int b,int radius) {
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TL_BR,new int[]{a,b});
        g.setCornerRadius(dp(radius));
        return g;
    }

    private void syncComposer() {
        if (sendButton == null || micButton == null) return;
        boolean text = !composer.getText().toString().trim().isEmpty();
        ChatChrome.swapComposerAction(text ? sendButton : micButton, text ? micButton : sendButton);
    }

    private Button navigation(LinearLayout nav,String title,int icon,Runnable action) {
        Button item = button(nav,title,action);
        item.setLayoutParams(new LinearLayout.LayoutParams(0,dp(58),1));
        item.setTextSize(12);
        item.setGravity(Gravity.CENTER);
        item.setPadding(0,dp(2),0,dp(2));
        item.setCompoundDrawablePadding(dp(4));
        item.setCompoundDrawablesWithIntrinsicBounds(0,icon,0,0);
        styleNav(item,false);
        return item;
    }

    private void styleNav(Button item,boolean active) {
        if (item == null) return;
        int tint = getColor(active ? R.color.chat_accent : R.color.chat_muted);

        item.setTextColor(tint);
        item.setTypeface(active ? ChatChrome.SEMIBOLD : Typeface.DEFAULT);
        item.setSelected(active);
        item.setBackground(controlBackground(Color.TRANSPARENT,16));
        Drawable glyph = item.getCompoundDrawables()[1];
        if (glyph instanceof android.graphics.drawable.LayerDrawable)
            glyph = ((android.graphics.drawable.LayerDrawable)glyph).getDrawable(1);
        glyph = glyph.mutate();
        glyph.setTint(tint);
        Drawable bg = rounded(active ? getColor(R.color.chat_selected) : Color.TRANSPARENT, 16);
        android.graphics.drawable.LayerDrawable pill = new android.graphics.drawable.LayerDrawable(new Drawable[]{bg, glyph});
        int pw = dp(58), ph = dp(30), iw = dp(20);
        pill.setLayerSize(0, pw, ph);
        pill.setLayerGravity(0, Gravity.CENTER);
        pill.setLayerSize(1, iw, iw);
        pill.setLayerGravity(1, Gravity.CENTER);
        pill.setBounds(0, 0, pw, ph);
        item.setCompoundDrawables(null,pill,null,null);
    }

    private void switchSection(int index) {
        hideKeyboard();
        search.setText("");
        chooseFilter(index);
        drawConversations();
        enter(contacts);
    }

    private void chooseFilter(int index) {
        if (filter == 4) unregisterThreadBack();
        filter = index;
        boolean preferences = index == 4;
        settingsPage.setVisibility(preferences ? View.VISIBLE : View.GONE);
        conversationList.setVisibility(preferences ? View.GONE : View.VISIBLE);
        filterHost.setVisibility(preferences ? View.GONE : View.VISIBLE);
        scanTop.setVisibility(index == 3 || preferences ? View.GONE : View.VISIBLE);
        if (myAvatarWrap != null) myAvatarWrap.setVisibility(preferences ? View.GONE : View.VISIBLE);
        if (netPill != null) netPill.setVisibility(preferences ? View.GONE : View.VISIBLE);
        styleNav(settingsTab, preferences);
        boolean calls = index == 3;
        if (filterTrack != null) filterTrack.setVisibility(calls ? View.GONE : View.VISIBLE);
        else tabs.setVisibility(calls ? View.GONE : View.VISIBLE);
        composeFab.setVisibility(calls || preferences ? View.GONE : View.VISIBLE);

        inboxTitle.setText(preferences ? "Settings" : calls ? "Calls" : "Chats");
        search.setHint(calls ? "Search calls" : "Search chats");
        styleNav(chatsTab, !calls && !preferences);
        styleNav(callsTab, calls);
        for (int i = 0; i < filters.length; i++) {
            boolean active = i == index;
            filters[i].setSelected(active);
            filters[i].setTextColor(getColor(active ? R.color.chat_ink : R.color.chat_muted));
            filters[i].setTypeface(active ? ChatChrome.SEMIBOLD : ChatChrome.MEDIUM);
            filters[i].setBackground(controlBackground(Color.TRANSPARENT, 10));
        }
        if (!calls && !preferences) positionFilterThumb(true);
    }

    private void positionFilterThumb(boolean animate) {
        if (filterThumb == null || filterTrack == null || filter < 0 || filter >= filters.length) return;
        int trackWidth = filterTrack.getWidth() - filterTrack.getPaddingLeft() - filterTrack.getPaddingRight();
        if (trackWidth <= 0) return;
        int segment = trackWidth / filters.length;
        ViewGroup.LayoutParams lp = filterThumb.getLayoutParams();
        int indicator = Math.max(dp(24), segment);
        if (lp.width != indicator) {
            lp.width = indicator;
            filterThumb.setLayoutParams(lp);
        }
        float targetX = segment * (filterTrack.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL ? 2 - filter : filter);
        filterThumb.animate().cancel();
        if (animate && ValueAnimator.areAnimatorsEnabled()) {
            filterThumb.animate().translationX(targetX)
                .setInterpolator(ChatChrome.IOS_EASE).setDuration(220).start();
        } else {
            filterThumb.setTranslationX(targetX);
        }
    }

    private void pressEffect(View view) {
        ChatChrome.springPress(view);
    }

    private void primary(Button button) {
        button.setBackground(ChatChrome.weightedPill(this, primaryColor(), Color.TRANSPARENT, 99, true));
        button.setMinHeight(dp(ChatChrome.TARGET));
        button.setMinimumHeight(dp(48));
        button.setTextColor(onPrimaryColor());
        button.setTextSize(15);
        button.setTypeface(ChatChrome.MEDIUM);
    }

    private TextView typeBadge(String name) {
        int dot = name.lastIndexOf('.');
        String ext = dot < 0 ? "" : name.substring(dot + 1);
        String upper = ext.matches("[a-zA-Z0-9]{1,5}") ? ext.toUpperCase(Locale.ROOT) : "FILE";
        int bg = getColor(R.color.chat_field);
        TextView badge = label(upper, 10);
        badge.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        badge.setGravity(Gravity.CENTER);
        badge.setMinWidth(dp(40));
        badge.setMinHeight(dp(48));
        badge.setPadding(dp(6), dp(6), dp(6), dp(6));
        badge.setBackground(roundedBorder(bg, dividerColor(), 8));
        badge.setTextColor(getColor(R.color.chat_ink));
        badge.setLayoutParams(new LinearLayout.LayoutParams(-2, -2));
        return badge;
    }

    private TextView voiceBadge() {
        TextView badge = label("♫", 15);
        badge.setTypeface(ChatChrome.MEDIUM);
        badge.setGravity(Gravity.CENTER);
        badge.setMinWidth(dp(40));
        badge.setMinHeight(dp(48));
        badge.setPadding(dp(6), dp(6), dp(6), dp(6));
        badge.setBackground(rounded(primaryColor(), 10));
        badge.setTextColor(onPrimaryColor());
        badge.setLayoutParams(new LinearLayout.LayoutParams(-2, -2));
        return badge;
    }

    private Dialog sheet(String title, LinearLayout body) {
        hideKeyboard();
        return ChatChrome.bottomSheet(this, title, body);
    }

    private void files() {
        LinearLayout body = column();
        Dialog dialog = ChatChrome.page(this, "Shared media", "Browse photos, videos & documents by chat", null, null, body);
        if (inbox.isEmpty()) {
            LinearLayout card = ChatChrome.card(this, 16);
            card.setPadding(dp(18), dp(20), dp(18), dp(20));
            TextView empty = label("Connect with someone to share files.", 15);
            empty.setTextColor(getColor(R.color.chat_muted));
            empty.setPadding(0, 0, 0, dp(14));
            card.addView(empty);
            primary(button(card, "Add contact", () -> { dialog.dismiss(); pairDialog(null); }));
            body.addView(card);
            return;
        }
        LinearLayout listCard = ChatChrome.card(this, 16);
        int idx = 0;
        for (JSONObject contact : inbox) {
            if (idx++ > 0) listCard.addView(ChatChrome.divider(this));
            String id = contact.optString("id");
            String name = contact.optString("label");
            boolean self = contact.optBoolean("is_self");
            LinearLayout row = row(listCard);
            row.setPadding(dp(12), dp(11), dp(14), dp(11));
            row.setBackground(controlBackground(Color.TRANSPARENT, 0));
            row.addView(ChatChrome.avatar(this, name, id, contact.optString("avatar"), 44, 12, self));
            LinearLayout col = column();
            col.setPadding(dp(12), 0, dp(8), 0);
            TextView title = label(name, ChatChrome.NAME);
            title.setTypeface(ChatChrome.SEMIBOLD);
            title.setLetterSpacing(-.016f);
            col.addView(title);
            TextView sub = label(self ? "Notes to self" : contact.has("members") ? contact.optInt("members") + " members" : "Encrypted chat", 12);
            sub.setTextColor(getColor(R.color.chat_muted));
            col.addView(sub);
            row.addView(col, new LinearLayout.LayoutParams(0, -2, 1));
            TextView chev = label("›", 22);
            chev.setTextColor(getColor(R.color.chat_muted));
            row.addView(chev);
            pressEffect(row);
            row.setOnClickListener(v -> { dialog.dismiss(); sharedFiles(id, null, true); });
        }
        body.addView(listCard);
    }

    private void sharedFiles(String id, Integer before) {
        sharedFiles(id, before, false);
    }

    private void sharedFiles(String id, Integer before, boolean fromPicker) {
        JSONObject contact = conversationSummary(id);
        if (contact == null) return;
        boolean blocked = contact.optBoolean("blocked");
        LinearLayout body = column();
        final Dialog[] dialogRef = new Dialog[1];
        Dialog dialog = ChatChrome.page(this, contact.optString("label"),
            fromPicker ? "All chats › Shared Media" : "Photos, videos & documents",
            blocked ? null : "Send file", () -> {
                if (dialogRef[0] != null) dialogRef[0].dismiss();
                if (filter == 4) switchSection(0);
                pickPeer(id);
                pickAttachment();
            }, body);
        dialogRef[0] = dialog;
        TextView caption = label("Loading shared media…", 13);
        caption.setTextColor(getColor(R.color.chat_muted));
        caption.setPadding(0, dp(4), 0, dp(10));
        body.addView(caption);
        run(null, null, () -> conversation(id, before, 120), page -> {
            if (!dialog.isShowing() || !open) return;
            JSONArray items = page.optJSONArray("messages");
            if (items == null) return;
            int[] counts = new int[3];
            for (int i = 0; i < items.length(); i++) {
                JSONObject m = items.optJSONObject(i);
                JSONObject file = m == null ? null : m.optJSONObject("attachment");
                if (file == null || file.optJSONObject("voice") != null) continue;
                int k = MediaCache.kind(file);
                if (k >= 0 && k < 3) counts[k]++;
            }
            LinearLayout tabTrack = row(body);
            tabTrack.setPadding(dp(3), dp(3), dp(3), dp(3));
            tabTrack.setBackground(roundedBorder(getColor(R.color.chat_surface), dividerColor(), 12));
            LinearLayout.LayoutParams trackLp = (LinearLayout.LayoutParams) tabTrack.getLayoutParams();
            trackLp.bottomMargin = dp(12);
            tabTrack.setLayoutParams(trackLp);
            LinearLayout gallery = column();
            body.addView(gallery);
            final Button[] choices = new Button[3];
            final int[] selected = { counts[0] > 0 ? 0 : counts[1] > 0 ? 1 : counts[2] > 0 ? 2 : 0 };
            final Runnable[] redraw = new Runnable[1];
            String[] tabNames = { "Photos", "Videos", "Docs" };
            for (int i = 0; i < 3; i++) {
                final int tab = i;
                choices[i] = button(tabTrack, tabNames[i] + " (" + counts[i] + ")", () -> {
                    selected[0] = tab;
                    redraw[0].run();
                });
                choices[i].setLayoutParams(new LinearLayout.LayoutParams(0, dp(36), 1));
                choices[i].setMinimumHeight(dp(36));
                choices[i].setMinHeight(dp(36));
                choices[i].setTextSize(13);
                choices[i].setPadding(dp(4), 0, dp(4), 0);
            }
            redraw[0] = () -> {
                gallery.removeAllViews();
                for (int i = 0; i < 3; i++) {
                    boolean activeTab = i == selected[0];
                    choices[i].setTextColor(getColor(activeTab ? R.color.chat_ink : R.color.chat_muted));
                    choices[i].setTypeface(activeTab ? ChatChrome.SEMIBOLD : ChatChrome.MEDIUM);
                    choices[i].setBackground(activeTab
                        ? roundedBorder(getColor(R.color.chat_elevated), dividerColor(), 9)
                        : controlBackground(Color.TRANSPARENT, 9));
                }
                LinearLayout strip = null;
                LinearLayout docsCard = null;
                int count = 0;
                for (int i = items.length() - 1; i >= 0; i--) {
                    JSONObject m = items.optJSONObject(i);
                    JSONObject file = m == null ? null : m.optJSONObject("attachment");
                    if (file == null || file.optJSONObject("voice") != null) continue;
                    int kind = MediaCache.kind(file);
                    if (kind != selected[0]) continue;
                    if (kind != 2) {
                        if (count % 3 == 0) strip = row(gallery);
                        count++;
                        FrameLayout tile = cache.card(id, m, true);
                        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(0, dp(108), 1);
                        size.setMargins(dp(3), dp(3), dp(3), dp(3));
                        strip.addView(tile, size);
                        continue;
                    }
                    if (docsCard == null) {
                        docsCard = ChatChrome.card(this, 16);
                        gallery.addView(docsCard);
                    }
                    if (count++ > 0) docsCard.addView(ChatChrome.divider(this));
                    String name = file.optString("name");
                    boolean outgoing = m.optBoolean("outgoing");
                    LinearLayout row = row(docsCard);
                    row.setPadding(dp(12), dp(11), dp(12), dp(11));
                    row.addView(typeBadge(name));
                    LinearLayout details = column();
                    details.setPadding(dp(11), 0, dp(8), 0);
                    TextView filename = label(name, 14);
                    filename.setTypeface(ChatChrome.SEMIBOLD);
                    filename.setMaxLines(2);
                    filename.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                    details.addView(filename);
                    TextView description = label((outgoing ? "Sent · " : "Received · ")
                        + Formatter.formatFileSize(this, file.optLong("length")), 12);
                    description.setTextColor(getColor(R.color.chat_muted));
                    description.setFontFeatureSettings("tnum");
                    details.addView(description);
                    row.addView(details, new LinearLayout.LayoutParams(0, -2, 1));
                    if (!outgoing) {
                        String author = m.optString("author");
                        String msgId = m.optString("id");
                        String key = id + ":" + author + ":" + msgId;
                        boolean saved = savedAttachments.contains(key);
                        SavedAttachment attachment = new SavedAttachment(id, author, msgId, name);
                        Button save = button(row, saved ? "✓ Saved" : "Save", () -> { dialog.dismiss(); downloadAttachment(attachment); });
                        save.setMinHeight(dp(34));
                        save.setMinimumHeight(dp(34));
                        save.setTextSize(12);
                        save.setPadding(dp(12), 0, dp(12), 0);
                        save.setTypeface(ChatChrome.MEDIUM);
                        if (saved) {
                            save.setBackground(controlBorderBackground(getColor(R.color.chat_selected), primaryColor(), 99));
                            save.setTextColor(getColor(R.color.chat_accent));
                        } else {
                            save.setBackground(ChatChrome.weightedPill(ChatActivity.this, primaryColor(), Color.TRANSPARENT, 99, true));
                            save.setTextColor(onPrimaryColor());
                        }
                        save.setMinWidth(dp(70));
                        save.setMinimumWidth(dp(70));
                    }
                }
                if (selected[0] != 2 && strip != null && count % 3 != 0) {
                    int fillers = 3 - (count % 3);
                    for (int f = 0; f < fillers; f++) {
                        View filler = new View(this);
                        LinearLayout.LayoutParams fLp = new LinearLayout.LayoutParams(0, dp(108), 1);
                        fLp.setMargins(dp(3), dp(3), dp(3), dp(3));
                        strip.addView(filler, fLp);
                    }
                }
                int totalFiles = counts[0] + counts[1] + counts[2];
                caption.setText(totalFiles == 0 ? "No files shared in this conversation yet." : totalFiles + (totalFiles == 1 ? " item in recent history" : " items in recent history"));
                if (count == 0) {
                    LinearLayout emptyCard = ChatChrome.card(this, 16);
                    emptyCard.setGravity(Gravity.CENTER_HORIZONTAL);
                    emptyCard.setPadding(dp(20), dp(26), dp(20), dp(26));
                    String emptyMsg = selected[0] == 0 ? "No photos yet" : selected[0] == 1 ? "No videos yet" : "No documents yet";
                    TextView emptyTitle = label(emptyMsg, 15);
                    emptyTitle.setTypeface(ChatChrome.SEMIBOLD);
                    emptyCard.addView(emptyTitle);
                    TextView emptySub = label("Files sent or received in this chat appear here.", 13);
                    emptySub.setTextColor(getColor(R.color.chat_muted));
                    emptySub.setPadding(0, dp(4), 0, 0);
                    emptyCard.addView(emptySub);
                    gallery.addView(emptyCard);
                }
            };
            redraw[0].run();
            int earlier = page.optInt("end") - items.length();
            if (earlier > 0 || before != null) {
                LinearLayout navRow = row(body);
                navRow.setPadding(0, dp(12), 0, 0);
                if (earlier > 0) {
                    Button prev = button(navRow, "Earlier files", () -> { dialog.dismiss(); sharedFiles(id, earlier, fromPicker); });
                    prev.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
                }
                if (before != null) {
                    Button latest = button(navRow, "Latest files", () -> { dialog.dismiss(); sharedFiles(id, null, fromPicker); });
                    LinearLayout.LayoutParams lLp = new LinearLayout.LayoutParams(0, -2, 1);
                    if (earlier > 0) lLp.setMarginStart(dp(8));
                    latest.setLayoutParams(lLp);
                }
            }
        }, err -> caption.setText(err.getMessage()));
    }

    private void inspectFile(Uri uri, String recipient) {
        final Bitmap[] previewHolder = new Bitmap[1];
        runOn(FILE_WORKER, null, null, () -> {
            String name = DocumentFiles.displayName(this, uri);
            long size = -1;
            try (android.database.Cursor cursor = getContentResolver().query(uri,
                    new String[] { android.provider.OpenableColumns.SIZE }, null, null, null)) {
                if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) size = cursor.getLong(0);
            } catch (RuntimeException ignored) { /* Size is optional for document providers. */ }
            String mime = getContentResolver().getType(uri);
            if (mime == null) mime = "";
            previewHolder[0] = decodePreviewBitmap(uri, mime, name);
            return new JSONObject().put("name", name).put("size", size).put("mime", mime);
        }, info -> reviewAttachment(uri, recipient, info, previewHolder[0]), err -> {
            if (previewHolder[0] != null && !previewHolder[0].isRecycled()) previewHolder[0].recycle();
            fileFailure(err);
        });
    }

    private Bitmap decodePreviewBitmap(Uri uri, String mime, String name) {
        String lower = name == null ? "" : name.toLowerCase(Locale.ROOT);
        boolean isImage = mime.startsWith("image/") || lower.endsWith(".jpg") || lower.endsWith(".jpeg")
            || lower.endsWith(".png") || lower.endsWith(".webp") || lower.endsWith(".gif") || lower.endsWith(".heic");
        boolean isVideo = mime.startsWith("video/") || lower.endsWith(".mp4") || lower.endsWith(".webm")
            || lower.endsWith(".mov") || lower.endsWith(".mkv");
        try {
            if (isImage) {
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                try (InputStream s = getContentResolver().openInputStream(uri)) {
                    if (s != null) BitmapFactory.decodeStream(s, null, bounds);
                }
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
                int sample = 1;
                while (Math.max(bounds.outWidth, bounds.outHeight) / sample > 900) sample *= 2;
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inSampleSize = sample;
                try (InputStream s = getContentResolver().openInputStream(uri)) {
                    return s == null ? null : BitmapFactory.decodeStream(s, null, opts);
                }
            }
            if (isVideo) {
                MediaMetadataRetriever mmr = new MediaMetadataRetriever();
                try {
                    mmr.setDataSource(this, uri);
                    Bitmap frame = mmr.getFrameAtTime();
                    if (frame == null) return null;
                    int maxDim = Math.max(frame.getWidth(), frame.getHeight());
                    if (maxDim > 900) {
                        float scale = 900f / maxDim;
                        Bitmap scaled = Bitmap.createScaledBitmap(frame,
                            Math.max(1, Math.round(frame.getWidth() * scale)),
                            Math.max(1, Math.round(frame.getHeight() * scale)), true);
                        if (scaled != frame) frame.recycle();
                        return scaled;
                    }
                    return frame;
                } finally {
                    try { mmr.release(); } catch (Exception ignored) {}
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private void reviewAttachment(Uri uri, String recipient, JSONObject info, Bitmap previewBmp) {
        JSONObject contact = conversationSummary(recipient);
        if (!open || contact == null || !recipient.equals(peer)) {
            if (previewBmp != null && !previewBmp.isRecycled()) previewBmp.recycle();
            setAttachmentBusy(false);
            return;
        }
        String name = info.optString("name");
        String mime = info.optString("mime");
        long length = info.optLong("size", -1);
        String lower = name.toLowerCase(Locale.ROOT);
        boolean isVideo = mime.startsWith("video/") || lower.endsWith(".mp4") || lower.endsWith(".mov") || lower.endsWith(".webm");
        boolean isAudio = mime.startsWith("audio/") || lower.endsWith(".m4a") || lower.endsWith(".mp3") || lower.endsWith(".ogg") || lower.endsWith(".wav");
        LinearLayout body = column();
        if (previewBmp != null && !previewBmp.isRecycled()) {
            FrameLayout mediaBox = new FrameLayout(this);
            mediaBox.setBackground(roundedBorder(getColor(R.color.chat_elevated), dividerColor(), 14));
            mediaBox.setPadding(dp(1), dp(1), dp(1), dp(1));
            ImageView iv = new ImageView(this);
            iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            iv.setImageBitmap(previewBmp);
            iv.setClipToOutline(true);
            iv.setOutlineProvider(new ViewOutlineProvider() {
                @Override public void getOutline(View view, Outline outline) {
                    outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), dp(13));
                }
            });
            mediaBox.addView(iv, new FrameLayout.LayoutParams(-1, dp(210)));
            if (isVideo) {
                TextView badge = label("VIDEO", 11);
                badge.setTypeface(ChatChrome.BOLD);
                badge.setTextColor(Color.WHITE);
                badge.setBackground(rounded(0xb8000000, 8));
                badge.setPadding(dp(8), dp(3), dp(8), dp(3));
                FrameLayout.LayoutParams bLp = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.START);
                bLp.setMargins(dp(10), 0, 0, dp(10));
                mediaBox.addView(badge, bLp);
            }
            LinearLayout.LayoutParams mLp = new LinearLayout.LayoutParams(-1, -2);
            mLp.bottomMargin = dp(12);
            body.addView(mediaBox, mLp);
        } else {
            LinearLayout card = ChatChrome.card(this, 14);
            card.setOrientation(LinearLayout.HORIZONTAL);
            card.setGravity(Gravity.CENTER_VERTICAL);
            card.setPadding(dp(14), dp(14), dp(14), dp(14));
            card.addView(isAudio ? ChatChrome.iconBadge(this, R.drawable.chat_mic, getColor(R.color.chat_selected), getColor(R.color.chat_accent)) : typeBadge(name));
            TextView kindLbl = label(isAudio ? "Audio attachment ready to encrypt" : "Document ready to encrypt", 14);
            kindLbl.setPadding(dp(12), 0, 0, 0);
            kindLbl.setTextColor(getColor(R.color.chat_muted));
            card.addView(kindLbl, new LinearLayout.LayoutParams(0, -2, 1));
            LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(-1, -2);
            cLp.bottomMargin = dp(12);
            body.addView(card, cLp);
        }
        TextView filename = label(name, 17);
        filename.setTypeface(ChatChrome.SEMIBOLD);
        filename.setMaxLines(2);
        filename.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        body.addView(filename);
        TextView summary = label((length >= 0 ? Formatter.formatFileSize(this, length) + " · " : "")
            + "To " + contact.optString("label"), 14);
        summary.setTextColor(getColor(R.color.chat_muted));
        summary.setPadding(0, dp(4), 0, dp(18));
        body.addView(summary);
        Dialog dialog = sheet(isVideo ? "Send video" : previewBmp != null ? "Send photo" : isAudio ? "Send audio" : "Send file", body);
        dialog.setOnDismissListener(ignored -> {
            if (previewBmp != null && !previewBmp.isRecycled()) previewBmp.recycle();
            setAttachmentBusy(false);
        });
        String btnText = isVideo ? "Send video" : previewBmp != null ? "Send photo" : isAudio ? "Send audio" : "Send file";
        Button send = button(body, btnText, () -> {});
        primary(send);
        send.setLayoutParams(new LinearLayout.LayoutParams(-1, -2));
        send.setOnClickListener(view -> {
            if (!open || !recipient.equals(peer)) { dialog.dismiss(); return; }
            dialog.setOnDismissListener(null);
            dialog.dismiss();
            if (previewBmp != null && !previewBmp.isRecycled()) previewBmp.recycle();
            runOn(FILE_WORKER, null, "Encrypting…", () -> {
                try (ParcelFileDescriptor source = DocumentFiles.openPayload(this, uri)) {
                    cache.attach(recipient, name, length, source);
                }
                return null;
            }, ignored -> {
                setAttachmentBusy(false);
                status.setText("");
                refresh();
            }, this::fileFailure);
        });
    }

    private void deliverySettings() {
        LinearLayout body = column();
        Dialog dialog = sheet("Background delivery", body);
        boolean vivo = "vivo".equalsIgnoreCase(android.os.Build.MANUFACTURER)
            || "iQOO".equalsIgnoreCase(android.os.Build.BRAND);
        TextView help = label("Messages stay encrypted until you unlock. If alerts arrive late, allow unrestricted battery use for Syzweft. This can use more battery.", 14);
        help.setTextColor(getColor(R.color.chat_muted));
        help.setLineSpacing(dp(3), 1);
        help.setPadding(dp(4), dp(4), dp(4), dp(14));
        body.addView(help);
        sheetRow(body, R.drawable.chat_bell, "App battery usage", "Allow background usage → Unrestricted", false, () -> {
            dialog.dismiss();
            Uri app = Uri.parse("package:" + getPackageName());
            try { startActivity(new Intent("android.settings.VIEW_ADVANCED_POWER_USAGE_DETAIL", app)); }
            catch (android.content.ActivityNotFoundException | SecurityException denied) {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, app));
            }
        });
        if (vivo) sheetRow(body, R.drawable.chat_settings, "vivo battery settings",
            "Background power control → Syzweft → Allow background power usage", false, () -> {
                dialog.dismiss();
                try { startActivity(new Intent("android.intent.action.POWER_USAGE_SUMMARY")); }
                catch (android.content.ActivityNotFoundException | SecurityException unavailable) {
                    startActivity(new Intent(Settings.ACTION_SETTINGS));
                }
            });
    }

    private void section(LinearLayout body, String name) {
        TextView header = label(name, 12);
        header.setPadding(dp(16), body.getChildCount() > 0 ? dp(18) : dp(8), dp(16), dp(6));
        header.setTextColor(getColor(R.color.chat_accent));
        header.setAllCaps(true);
        header.setLetterSpacing(.09f);
        header.setTypeface(ChatChrome.BOLD);
        header.setAccessibilityHeading(true);
        body.addView(header);
    }

    private void settings() {
        LinearLayout body = column();
        body.setPadding(dp(16), dp(12), dp(16), dp(28));
        hideKeyboard();
        if (filter != 4) previousFilter = filter;
        settingsPage.removeAllViews();
        settingsPage.addView(body);
        chooseFilter(4);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            threadBack = () -> switchSection(previousFilter);
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, threadBack);
        }

        String myName = myProfile.optString("name").trim();
        String handle = myProfile.optString("handle").trim();
        String bio = myProfile.optString("bio").trim();
        LinearLayout profileCard = ChatChrome.card(this, 18);
        LinearLayout pRow = row(profileCard);
        pRow.setPadding(dp(14), dp(14), dp(14), dp(14));
        pRow.addView(ChatChrome.avatar(this, myName.isEmpty() ? "Me" : myName, deviceId, myProfile.optString("avatar"), 56, 16, true));
        LinearLayout pCol = column();
        pCol.setPadding(dp(14), 0, dp(8), 0);
        TextView pTitle = label(myName.isEmpty() ? "Set up your profile" : myName, 17);
        pTitle.setTypeface(ChatChrome.BOLD);
        pCol.addView(pTitle);
        String pSubText = !handle.isEmpty() ? handle + (bio.isEmpty() ? "" : " · " + bio)
            : !bio.isEmpty() ? bio : "Add profile picture, name & bio";
        TextView pSub = label(pSubText, 13);
        pSub.setTextColor(getColor(R.color.chat_muted));
        pSub.setSingleLine(true);
        pSub.setEllipsize(TextUtils.TruncateAt.END);
        pSub.setPadding(0, dp(2), 0, 0);
        pCol.addView(pSub);
        pRow.addView(pCol, new LinearLayout.LayoutParams(0, -2, 1));
        TextView chev = label("›", 22);
        chev.setTextColor(getColor(R.color.chat_muted));
        pRow.addView(chev);
        ChatChrome.springPress(profileCard);
        profileCard.setOnClickListener(v -> myProfilePage());
        body.addView(profileCard);

        section(body, "Preferences");
        LinearLayout prefCard = ChatChrome.card(this, 16);
        sheetRow(prefCard, R.drawable.chat_shield, "Chat privacy", "Typing indicators, read receipts & blocked list", false, this::privacyDialog);
        prefCard.addView(ChatChrome.divider(this));
        sheetRow(prefCard, R.drawable.chat_theme, "Appearance",
            ChatChrome.darkMode(this) ? "OLED Dark mode · Tap to switch" : "Daylight Light mode · Tap to switch", false, this::toggleTheme);
        prefCard.addView(ChatChrome.divider(this));
        sheetRow(prefCard, R.drawable.chat_bell, "Notifications", "System alerts and channels", false, this::openNotificationSettings);
        prefCard.addView(ChatChrome.divider(this));
        sheetRow(prefCard, R.drawable.chat_shield, "Background delivery", "Keep calls and messages arriving while locked", false, this::deliverySettings);
        body.addView(prefCard);

        section(body, "Data & Safety");
        LinearLayout dataCard = ChatChrome.card(this, 16);
        sheetRow(dataCard, R.drawable.chat_files, "Shared Media", "Photos, videos and documents by chat", false, this::files);
        dataCard.addView(ChatChrome.divider(this));
        int bCount = blockedContacts == null ? 0 : blockedContacts.length();
        sheetRow(dataCard, R.drawable.chat_block, "Blocked contacts",
            bCount == 0 ? "Manage blocked senders" : bCount + (bCount == 1 ? " blocked contact" : " blocked contacts"),
            false, this::blockedContactsSheet);
        dataCard.addView(ChatChrome.divider(this));
        sheetRow(dataCard, R.drawable.chat_move, "Move chats", "Transfer chats to another phone", false, this::moveOptions);
        body.addView(dataCard);

        section(body, "Device & Tools");
        LinearLayout devCard = ChatChrome.card(this, 16);
        sheetRow(devCard, R.drawable.chat_settings, "Developer & File Tools", "Simplified P2P file send, receive & device ID", false,
            () -> startActivity(new Intent(this, SendFileActivity.class)));
        if (deviceId != null && !deviceId.isEmpty()) {
            devCard.addView(ChatChrome.divider(this));
            String shortId = deviceId.length() > 16 ? deviceId.substring(0, 12) + "…" + deviceId.substring(deviceId.length() - 8) : deviceId;
            sheetRow(devCard, R.drawable.chat_copy, "My Device ID", shortId + " · Tap to copy", false, () -> {
                getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("Syzweft Device ID", deviceId));
                status.setText("Device ID copied.");
            });
        }
        devCard.addView(ChatChrome.divider(this));
        sheetRow(devCard, R.drawable.chat_lock, "Lock Syzweft", "Keep receiving private alerts while locked", true, () -> {
            run(null, "Locking chats…", () -> {
                NativeTransfer.chatLock();
                if (!DeliveryKey.configured(this)) stopService(new Intent(this, MessageService.class));
                return null;
            }, ignored -> resetChat());
        });
        body.addView(devCard);
    }

    private void chatMenu(View anchor) {
        LinearLayout body = column();
        boolean group = isGroup(peer);
        boolean self = isSelf(peer);
        String target = peer;
        JSONObject summary = conversationSummary(target);
        boolean blocked = summary != null && summary.optBoolean("blocked");
        String labelText = summary != null ? summary.optString("label") : threadTitle.getText().toString();
        Dialog dialog = sheet(labelText, body);
        sheetRow(body, group ? R.drawable.chat_group : R.drawable.chat_person,
            group ? "Group info" : self ? "My profile" : "View profile",
            group ? "Manage members and group name" : self ? "Edit your photo, name and bio" : "Safety controls, bio & device ID",
            false, () -> {
                dialog.dismiss();
                openCurrentProfile();
            });
        sheetRow(body, R.drawable.chat_files, "Shared Media", "Browse files sent in this chat", false, () -> {
            dialog.dismiss();
            sharedFiles(target, null);
        });
        sheetRow(body, R.drawable.chat_search, "Find in chat", "Search messages and filenames", false, () -> {
            dialog.dismiss();
            findInChat();
        });
        if (summary != null) {
            boolean muted = summary.optBoolean("muted");
            sheetRow(body, R.drawable.chat_mute, muted ? "Unmute alerts" : "Mute alerts",
                muted ? "Resume push notifications" : "Silence alerts for this chat", false, () -> {
                    dialog.dismiss();
                    run(null, null, () -> {
                        JSONObject request = new JSONObject().put("action", "set_muted")
                            .put("target", target).put("muted", !muted);
                        NativeTransfer.chatAction(request.toString());
                        return null;
                    }, ignored -> refresh());
                });
        }
        if (!group && !self) {
            sheetRow(body, R.drawable.chat_edit, "Edit nickname", "Set a custom label on this device", false, () -> {
                dialog.dismiss();
                renameDialog();
            });
            sheetRow(body, R.drawable.chat_block, blocked ? "Unblock contact" : "Block contact",
                blocked ? "Allow incoming messages and calls again" : "Stop messages, calls & typing from this sender",
                !blocked, () -> {
                    dialog.dismiss();
                    run(null, blocked ? "Unblocking…" : "Blocking…",
                        () -> setBlockedAction(target, !blocked),
                        ignored -> refresh());
                });
            sheetRow(body, R.drawable.chat_flag, "Report contact", "Log a report and optionally block", true, () -> {
                dialog.dismiss();
                reportDialog(target, labelText);
            });
        }
        sheetRow(body, R.drawable.chat_delete, "Clear chat history", "Delete all messages on this device", true, () -> {
            dialog.dismiss();
            confirmSheet("Clear chat history?", "Messages will be removed from this device only.",
                "Clear", true, () -> run(null, "Clearing chat…", () -> action("clear_chat", "target", target), ignored -> {
                    displayed = "";
                    refresh();
                }));
        });
        if (!group && !self) {
            sheetRow(body, R.drawable.chat_close, "Delete contact", "Remove contact and conversation history", true, () -> {
                dialog.dismiss();
                confirmSheet("Delete " + labelText + "?", "Removes contact keys and all conversation history from this device.",
                    "Delete", true, () -> run(null, "Deleting contact…", () -> action("delete_contact", "target", target), ignored -> {
                        if (target.equals(peer)) backToChats();
                        refresh();
                    }));
            });
        }
    }

    private void contactSheet(JSONObject item) {
        String id = item.optString("id");
        String labelText = item.optString("label");
        boolean group = item.has("members");
        boolean self = item.optBoolean("is_self");
        boolean muted = item.optBoolean("muted");
        boolean blocked = item.optBoolean("blocked");
        LinearLayout body = column();
        Dialog dialog = sheet(labelText, body);
        sheetRow(body, group ? R.drawable.chat_group : R.drawable.chat_person,
            group ? "Group info" : self ? "My profile" : "View profile",
            null, false, () -> {
                dialog.dismiss();
                if (self) myProfilePage();
                else if (group) { pickPeer(id); groupInfoDialog(); }
                else contactProfilePage(id);
            });
        sheetRow(body, R.drawable.chat_mute, muted ? "Unmute alerts" : "Mute alerts", null, false, () -> {
            dialog.dismiss();
            run(null, null, () -> setMutedAction(id, !muted), ignored -> refresh());
        });
        if (!group && !self) {
            sheetRow(body, R.drawable.chat_block, blocked ? "Unblock contact" : "Block contact", null, !blocked, () -> {
                dialog.dismiss();
                run(null, null, () -> setBlockedAction(id, !blocked), ignored -> refresh());
            });
            sheetRow(body, R.drawable.chat_flag, "Report contact", null, true, () -> {
                dialog.dismiss();
                reportDialog(id, labelText);
            });
        }
        sheetRow(body, R.drawable.chat_delete, "Clear chat history", null, true, () -> {
            dialog.dismiss();
            confirmSheet("Clear chat history?", "Delete all local messages for " + labelText + "?",
                "Clear", true, () -> run(null, null, () -> action("clear_chat", "target", id), ignored -> refresh()));
        });
        if (!group && !self) {
            sheetRow(body, R.drawable.chat_close, "Delete contact", null, true, () -> {
                dialog.dismiss();
                confirmSheet("Delete " + labelText + "?", "Remove contact and all messages on this device?",
                    "Delete", true, () -> run(null, null, () -> action("delete_contact", "target", id), ignored -> {
                        if (id.equals(peer)) backToChats();
                        refresh();
                    }));
            });
        }
    }

    private void openCurrentProfile() {
        if (peer.isEmpty()) return;
        if (isSelf(peer)) myProfilePage();
        else if (isGroup(peer)) groupInfoDialog();
        else contactProfilePage(peer);
    }

    private void myProfilePage() {
        LinearLayout body = column();
        Dialog dialog = ChatChrome.page(this, "My profile", "Shared privately with connected contacts", null, null, body);
        final String[] draftAvatar = { myProfile.optString("avatar") };
        LinearLayout hero = ChatChrome.card(this, 18);
        hero.setGravity(Gravity.CENTER_HORIZONTAL);
        hero.setPadding(dp(20), dp(22), dp(20), dp(18));
        FrameLayout avatarHost = new FrameLayout(this);
        hero.addView(avatarHost, new LinearLayout.LayoutParams(dp(92), dp(92)));
        LinearLayout btnRow = row(hero);
        btnRow.setGravity(Gravity.CENTER_HORIZONTAL);
        btnRow.setPadding(0, dp(14), 0, 0);
        Button pickBtn = button(btnRow, "Change photo", () -> {});
        pickBtn.setMinHeight(dp(38));
        pickBtn.setMinimumHeight(dp(38));
        pickBtn.setTextSize(13);
        Button removeBtn = button(btnRow, "Remove", () -> {});
        removeBtn.setMinHeight(dp(38));
        removeBtn.setMinimumHeight(dp(38));
        removeBtn.setTextSize(13);
        removeBtn.setTextColor(getColor(R.color.chat_error));
        LinearLayout.LayoutParams rmLp = new LinearLayout.LayoutParams(-2, -2);
        rmLp.setMarginStart(dp(8));
        removeBtn.setLayoutParams(rmLp);
        body.addView(hero);

        String myNameInit = myProfile.optString("name");
        Runnable renderHeroAvatar = () -> {
            avatarHost.removeAllViews();
            String disp = myNameInit.trim().isEmpty() ? "Me" : myNameInit.trim();
            avatarHost.addView(ChatChrome.avatar(this, disp, deviceId, draftAvatar[0], 92, 24, true));
            removeBtn.setVisibility(draftAvatar[0] == null || draftAvatar[0].isEmpty() ? View.GONE : View.VISIBLE);
        };
        renderHeroAvatar.run();
        pickBtn.setOnClickListener(v -> pickAvatarImage(dataUri -> {
            draftAvatar[0] = dataUri;
            renderHeroAvatar.run();
        }));
        removeBtn.setOnClickListener(v -> {
            draftAvatar[0] = "";
            renderHeroAvatar.run();
        });

        section(body, "Identity");
        LinearLayout formCard = ChatChrome.card(this, 16);
        formCard.setPadding(dp(14), dp(14), dp(14), dp(14));
        TextView nameLbl = label("Display name", 12);
        nameLbl.setTextColor(getColor(R.color.chat_muted));
        formCard.addView(nameLbl);
        EditText nameInput = field("Your name", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        nameInput.setSingleLine();
        nameInput.setText(myProfile.optString("name"));
        nameInput.setPadding(dp(12), dp(10), dp(12), dp(10));
        nameInput.setBackground(roundedBorder(getColor(R.color.chat_field), dividerColor(), 10));
        LinearLayout.LayoutParams niLp = new LinearLayout.LayoutParams(-1, -2);
        niLp.setMargins(0, dp(4), 0, dp(12));
        formCard.addView(nameInput, niLp);

        TextView handleLbl = label("Handle", 12);
        handleLbl.setTextColor(getColor(R.color.chat_muted));
        formCard.addView(handleLbl);
        EditText handleInput = field("@username", InputType.TYPE_CLASS_TEXT);
        handleInput.setSingleLine();
        handleInput.setText(myProfile.optString("handle"));
        handleInput.setPadding(dp(12), dp(10), dp(12), dp(10));
        handleInput.setBackground(roundedBorder(getColor(R.color.chat_field), dividerColor(), 10));
        LinearLayout.LayoutParams hiLp = new LinearLayout.LayoutParams(-1, -2);
        hiLp.setMargins(0, dp(4), 0, dp(12));
        formCard.addView(handleInput, hiLp);

        TextView bioLbl = label("About / Bio", 12);
        bioLbl.setTextColor(getColor(R.color.chat_muted));
        formCard.addView(bioLbl);
        EditText bioInput = field("Write a short bio", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        bioInput.setMinLines(2);
        bioInput.setMaxLines(4);
        bioInput.setText(myProfile.optString("bio"));
        bioInput.setPadding(dp(12), dp(10), dp(12), dp(10));
        bioInput.setBackground(roundedBorder(getColor(R.color.chat_field), dividerColor(), 10));
        LinearLayout.LayoutParams biLp = new LinearLayout.LayoutParams(-1, -2);
        biLp.topMargin = dp(4);
        formCard.addView(bioInput, biLp);
        body.addView(formCard);

        Button save = button(body, "Save profile", () -> {});
        primary(save);
        LinearLayout.LayoutParams sLp = (LinearLayout.LayoutParams) save.getLayoutParams();
        sLp.topMargin = dp(14);
        save.setLayoutParams(sLp);
        save.setOnClickListener(v -> run(save, "Saving profile…", () -> {
            JSONObject req = new JSONObject().put("action", "set_profile")
                .put("name", nameInput.getText().toString().trim())
                .put("handle", handleInput.getText().toString().trim())
                .put("bio", bioInput.getText().toString().trim())
                .put("avatar", draftAvatar[0] == null || draftAvatar[0].isEmpty() ? JSONObject.NULL : draftAvatar[0]);
            NativeTransfer.chatAction(req.toString());
            return null;
        }, ignored -> {
            dialog.dismiss();
            status.setText("Profile saved & syncing to peers.");
            refresh();
        }));

        if (deviceId != null && !deviceId.isEmpty()) {
            section(body, "Device identity");
            LinearLayout idCard = ChatChrome.card(this, 16);
            idCard.setPadding(dp(14), dp(14), dp(14), dp(14));
            TextView hex = label(deviceId, 12);
            hex.setTypeface(Typeface.MONOSPACE);
            hex.setTextIsSelectable(true);
            hex.setTextColor(getColor(R.color.chat_muted));
            idCard.addView(hex);
            LinearLayout idBtns = row(idCard);
            idBtns.setPadding(0, dp(12), 0, 0);
            Button copyBtn = button(idBtns, "Copy ID", () -> {
                getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("Device ID", deviceId));
                status.setText("Device ID copied.");
            });
            copyBtn.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
            Button qrBtn = button(idBtns, "Share invite QR", () -> {
                dialog.dismiss();
                run(null, null, () -> action("share_invite"), this::showInvite);
            });
            LinearLayout.LayoutParams qrLp = new LinearLayout.LayoutParams(0, -2, 1);
            qrLp.setMarginStart(dp(8));
            qrBtn.setLayoutParams(qrLp);
            body.addView(idCard);
        }
    }

    private void contactProfilePage(String id) {
        if (id == null || id.isEmpty()) return;
        JSONObject summary = conversationSummary(id);
        String display = summary != null ? summary.optString("label") : (id.length() > 12 ? "Contact " + id.substring(0, 8) : id);
        String remoteName = summary == null ? "" : summary.optString("remote_name").trim();
        String handle = summary == null ? "" : summary.optString("handle").trim();
        String bio = summary == null ? "" : summary.optString("bio").trim();
        String avatar = summary == null ? "" : summary.optString("avatar");
        boolean muted = summary != null && summary.optBoolean("muted");
        boolean blocked = summary != null && summary.optBoolean("blocked");

        LinearLayout body = column();
        Dialog dialog = ChatChrome.page(this, display, blocked ? "Blocked contact" : "End-to-end encrypted profile", null, null, body);

        LinearLayout hero = ChatChrome.card(this, 18);
        hero.setGravity(Gravity.CENTER_HORIZONTAL);
        hero.setPadding(dp(20), dp(22), dp(20), dp(18));
        hero.addView(ChatChrome.avatar(this, display, id, avatar, 86, 22, false));
        TextView nameTv = label(display, 21);
        nameTv.setTypeface(ChatChrome.BOLD);
        nameTv.setGravity(Gravity.CENTER);
        nameTv.setPadding(0, dp(12), 0, 0);
        hero.addView(nameTv);
        if (!remoteName.isEmpty() && !remoteName.equals(display)) {
            TextView rm = label("Profile name: " + remoteName, 13);
            rm.setTextColor(getColor(R.color.chat_muted));
            rm.setPadding(0, dp(2), 0, 0);
            hero.addView(rm);
        }
        if (!handle.isEmpty()) {
            TextView hTv = label(handle, 14);
            hTv.setTextColor(getColor(R.color.chat_accent));
            hTv.setTypeface(ChatChrome.MEDIUM);
            hTv.setPadding(0, dp(4), 0, 0);
            hero.addView(hTv);
        }
        if (!bio.isEmpty()) {
            TextView bioTv = label(bio, 14);
            bioTv.setGravity(Gravity.CENTER);
            bioTv.setLineSpacing(dp(2), 1);
            bioTv.setPadding(dp(8), dp(10), dp(8), 0);
            hero.addView(bioTv);
        }
        LinearLayout actions = row(hero);
        actions.setPadding(0, dp(16), 0, 0);
        if (!blocked) {
            actions.addView(profileQuickTile(R.drawable.chat_phone, "Voice", () -> {
                dialog.dismiss();
                pickPeer(id);
                call(false);
            }), new LinearLayout.LayoutParams(0, -2, 1));
            View gap1 = new View(this);
            actions.addView(gap1, new LinearLayout.LayoutParams(dp(8), 1));
            actions.addView(profileQuickTile(R.drawable.chat_video, "Video", () -> {
                dialog.dismiss();
                pickPeer(id);
                call(true);
            }), new LinearLayout.LayoutParams(0, -2, 1));
            View gap2 = new View(this);
            actions.addView(gap2, new LinearLayout.LayoutParams(dp(8), 1));
        }
        actions.addView(profileQuickTile(R.drawable.chat_search, "Search", () -> {
            dialog.dismiss();
            pickPeer(id);
            findInChat();
        }), new LinearLayout.LayoutParams(0, -2, 1));
        View gap3 = new View(this);
        actions.addView(gap3, new LinearLayout.LayoutParams(dp(8), 1));
        actions.addView(profileQuickTile(R.drawable.chat_mute, muted ? "Unmute" : "Mute", () ->
            run(null, null, () -> setMutedAction(id, !muted),
                ignored -> { dialog.dismiss(); refresh(); contactProfilePage(id); })),
            new LinearLayout.LayoutParams(0, -2, 1));
        body.addView(hero);

        section(body, "Contact details");
        LinearLayout infoCard = ChatChrome.card(this, 16);
        if (peers.contains(id)) {
            sheetRow(infoCard, R.drawable.chat_edit, "Edit nickname", "Current: " + display, false, () -> {
                dialog.dismiss();
                editTextSheet("Rename contact", "Display name", display, "Save", labelText ->
                    run(null, null, () -> action("rename", "peer", id, "label", labelText), ignored -> refresh()));
            });
            infoCard.addView(ChatChrome.divider(this));
        }
        if (summary != null) {
            sheetRow(infoCard, R.drawable.chat_files, "Shared Media", "Photos, videos and documents", false, () -> {
                dialog.dismiss();
                sharedFiles(id, null);
            });
            infoCard.addView(ChatChrome.divider(this));
        }
        String shortHex = id.length() > 16 ? id.substring(0, 12) + "…" + id.substring(id.length() - 8) : id;
        sheetRow(infoCard, R.drawable.chat_copy, "Device ID", shortHex + " · Tap to copy full key", false, () -> {
            getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("Contact ID", id));
            status.setText("Contact Device ID copied.");
        });
        body.addView(infoCard);

        section(body, "Safety & Actions");
        LinearLayout safetyCard = ChatChrome.card(this, 16);
        sheetRow(safetyCard, R.drawable.chat_delete, "Clear chat history", "Remove messages from this device", true, () -> {
            confirmSheet("Clear chat history?", "Delete all local messages with " + display + "?",
                "Clear", true, () -> run(null, "Clearing…", () -> action("clear_chat", "target", id), ignored -> {
                    dialog.dismiss();
                    displayed = "";
                    refresh();
                }));
        });
        safetyCard.addView(ChatChrome.divider(this));
        sheetRow(safetyCard, R.drawable.chat_block, blocked ? "Unblock " + display : "Block " + display,
            blocked ? "Resume receiving messages and calls" : "Stop incoming messages and calls", !blocked, () ->
                run(null, blocked ? "Unblocking…" : "Blocking…",
                    () -> setBlockedAction(id, !blocked), ignored -> {
                        dialog.dismiss();
                        refresh();
                    }));
        safetyCard.addView(ChatChrome.divider(this));
        sheetRow(safetyCard, R.drawable.chat_flag, "Report " + display, "Record a safety report and optionally block", true, () -> {
            dialog.dismiss();
            reportDialog(id, display);
        });
        safetyCard.addView(ChatChrome.divider(this));
        sheetRow(safetyCard, R.drawable.chat_close, "Delete contact", "Remove contact keys & all local history", true, () -> {
            confirmSheet("Delete " + display + "?", "Removes contact keys and all conversation history from this device.",
                "Delete", true, () -> run(null, "Deleting…", () -> action("delete_contact", "target", id), ignored -> {
                    dialog.dismiss();
                    if (id.equals(peer)) backToChats();
                    refresh();
                }));
        });
        body.addView(safetyCard);
    }

    private LinearLayout profileQuickTile(int iconRes, String labelText, Runnable onClick) {
        LinearLayout tile = column();
        tile.setGravity(Gravity.CENTER_HORIZONTAL);
        tile.setPadding(dp(6), dp(12), dp(6), dp(12));
        tile.setBackground(controlBorderBackground(getColor(R.color.chat_elevated), dividerColor(), 12));
        ChatChrome.springPress(tile);
        ImageView iv = new ImageView(this);
        iv.setImageResource(iconRes);
        iv.setColorFilter(getColor(R.color.chat_accent));
        tile.addView(iv, new LinearLayout.LayoutParams(dp(20), dp(20)));
        TextView tv = label(labelText, 12);
        tv.setTypeface(ChatChrome.SEMIBOLD);
        tv.setPadding(0, dp(6), 0, 0);
        tile.addView(tv);
        tile.setOnClickListener(v -> onClick.run());
        return tile;
    }

    private void reportDialog(String target, String labelText) {
        LinearLayout body = column();
        Dialog dialog = sheet("Report " + labelText, body);
        TextView info = label("Reports are saved locally on this device. You can also block and clear this chat right now.", 13);
        info.setTextColor(getColor(R.color.chat_muted));
        info.setLineSpacing(dp(2), 1);
        info.setPadding(0, 0, 0, dp(12));
        body.addView(info);
        String[] reasons = { "Spam", "Harassment", "Impersonation", "Abuse" };
        final String[] picked = { reasons[0] };
        LinearLayout chips = row(body);
        chips.setPadding(0, 0, 0, dp(12));
        Button[] chipBtns = new Button[reasons.length];
        Runnable syncChips = () -> {
            for (int i = 0; i < reasons.length; i++) {
                boolean active = reasons[i].equals(picked[0]);
                chipBtns[i].setTextColor(getColor(active ? R.color.chat_ink : R.color.chat_muted));
                chipBtns[i].setBackground(controlBorderBackground(
                    getColor(active ? R.color.chat_selected : R.color.chat_field),
                    active ? primaryColor() : dividerColor(), 10));
            }
        };
        for (int i = 0; i < reasons.length; i++) {
            final String r = reasons[i];
            chipBtns[i] = button(chips, r, () -> { picked[0] = r; syncChips.run(); });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(38), 1);
            if (i > 0) lp.setMarginStart(dp(6));
            chipBtns[i].setLayoutParams(lp);
            chipBtns[i].setMinWidth(0);
            chipBtns[i].setMinimumWidth(0);
            chipBtns[i].setMinHeight(dp(38));
            chipBtns[i].setMinimumHeight(dp(38));
            chipBtns[i].setTextSize(12);
            chipBtns[i].setPadding(dp(4), 0, dp(4), 0);
        }
        syncChips.run();
        EditText noteInput = field("Additional details (optional)", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        noteInput.setMinLines(2);
        noteInput.setMaxLines(4);
        noteInput.setPadding(dp(12), dp(10), dp(12), dp(10));
        noteInput.setBackground(roundedBorder(getColor(R.color.chat_field), dividerColor(), 12));
        body.addView(noteInput, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout blockRow = row(body);
        blockRow.setPadding(0, dp(12), 0, dp(12));
        TextView blkLbl = label("Block & remove conversation", 14);
        blkLbl.setTypeface(ChatChrome.MEDIUM);
        blockRow.addView(blkLbl, new LinearLayout.LayoutParams(0, -2, 1));
        Switch blkSwitch = ChatChrome.styledSwitch(this, "Block and delete", !isGroup(target));
        blockRow.addView(blkSwitch);
        blockRow.setOnClickListener(v -> blkSwitch.performClick());
        Button submit = button(body, "Submit report", () -> {});
        submit.setBackground(ChatChrome.weightedPill(this, getColor(R.color.chat_error), 0, 99, true));
        submit.setTextColor(Color.WHITE);
        submit.setTypeface(ChatChrome.SEMIBOLD);
        submit.setLayoutParams(new LinearLayout.LayoutParams(-1, -2));
        submit.setOnClickListener(v -> {
            boolean blockAndDel = blkSwitch.isChecked();
            String note = noteInput.getText().toString().trim();
            run(submit, "Submitting report…", () -> {
                JSONObject req = new JSONObject().put("action", "report_contact")
                    .put("target", target).put("reason", picked[0]).put("note", note)
                    .put("block_and_delete", blockAndDel);
                NativeTransfer.chatAction(req.toString());
                return null;
            }, ignored -> {
                dialog.dismiss();
                if (blockAndDel && target.equals(peer)) backToChats();
                status.setText("Report submitted.");
                refresh();
            });
        });
    }

    private void confirmSheet(String titleText, String bodyText, String confirmLabel, boolean danger, Runnable onConfirm) {
        LinearLayout body = column();
        Dialog dialog = sheet(titleText, body);
        TextView msg = label(bodyText, 14);
        msg.setTextColor(getColor(R.color.chat_muted));
        msg.setLineSpacing(dp(3), 1);
        msg.setPadding(0, 0, 0, dp(16));
        body.addView(msg);
        LinearLayout btns = row(body);
        Button cancel = button(btns, "Cancel", dialog::dismiss);
        cancel.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        Button confirm = button(btns, confirmLabel, () -> {
            dialog.dismiss();
            onConfirm.run();
        });
        if (danger) {
            confirm.setBackground(ChatChrome.weightedPill(this, getColor(R.color.chat_error), 0, 99, true));
            confirm.setTextColor(Color.WHITE);
            confirm.setTypeface(ChatChrome.SEMIBOLD);
        } else {
            primary(confirm);
        }
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, -2, 1);
        cLp.setMarginStart(dp(8));
        confirm.setLayoutParams(cLp);
    }

    private void editTextSheet(String titleText, String hint, String initial, String saveLabel, Consumer<String> onSave) {
        LinearLayout body = column();
        Dialog dialog = sheet(titleText, body);
        EditText input = field(hint, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.setText(initial);
        input.setPadding(dp(14), dp(12), dp(14), dp(12));
        input.setBackground(roundedBorder(getColor(R.color.chat_field), dividerColor(), 12));
        body.addView(input, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout btns = row(body);
        btns.setPadding(0, dp(14), 0, 0);
        Button cancel = button(btns, "Cancel", dialog::dismiss);
        cancel.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        Button save = button(btns, saveLabel, () -> {
            String value = input.getText().toString();
            dialog.dismiss();
            onSave.accept(value);
        });
        primary(save);
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(0, -2, 1);
        sLp.setMarginStart(dp(8));
        save.setLayoutParams(sLp);
        input.requestFocus();
    }

    private EditText field(String hint, int inputType) {
        EditText field = new EditText(this);
        field.setHint(hint);
        field.setInputType(inputType);
        field.setSaveEnabled(false);
        field.setTextColor(getColor(R.color.chat_ink));
        field.setHintTextColor(getColor(R.color.chat_muted));
        return field;
    }

    private TextView label(String text, int size) {
        TextView label = new TextView(this);
        label.setText(text);
        ChatChrome.text(label, size, Typeface.DEFAULT);
        return label;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
