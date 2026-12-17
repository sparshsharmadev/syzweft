package dev.syzweft.signingtest;

import android.Manifest;
import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Insets;
import android.media.MediaMetadataRetriever;
import android.net.ConnectivityManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsAnimation;
import android.view.WindowInsetsController;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * Slim controller shell coordinating unlock, HomeController, ConversationView,
 * modular secondary sheets, JNI calls, WindowInsetsAnimation IME sync, and
 * edge swipe-back transitions.
 */
public final class ChatActivity extends Activity {
    private static final int PICK_ATTACHMENT = 100;
    private static final int SAVE_ATTACHMENT = 101;
    private static final int NOTIFICATION_PERMISSION = 102;
    private static final int SCAN_INVITE = 103;
    private static final int SCAN_MOVE = 104;
    private static final int MIC_PERMISSION = 105;
    private static final int PICK_AVATAR = 106;
    private static final long MAX_ATTACHMENT_BYTES = 1L << 30;
    private static final int HISTORY_STEP = 60;

    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private static final ExecutorService FILE_WORKER = Executors.newSingleThreadExecutor();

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
        final String author;
        final String id;
        final String name;

        SavedAttachment(String peer, String author, String id, String name) {
            this.peer = peer;
            this.author = author;
            this.id = id;
            this.name = name;
        }
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Set<String> savedAttachments = new HashSet<>();
    private final Map<String, String> drafts = new LinkedHashMap<>();
    private final Map<String, ReplyDraft> replies = new LinkedHashMap<>();
    private final Map<String, JSONObject> quotes = new LinkedHashMap<>();
    private final List<JSONObject> inbox = new ArrayList<>();

    private JSONArray calls = new JSONArray();
    private JSONArray blockedContacts = new JSONArray();
    private JSONArray lastActiveTransfers = new JSONArray();
    private JSONArray lastFailedTransfers = new JSONArray();
    private JSONArray currentThreadMessages = new JSONArray();
    private JSONObject myProfile = new JSONObject();
    private JSONObject selfChat;

    private FrameLayout rootFrame;
    private UnlockScreen unlockScreen;
    private HomeController homeController;
    private ConversationView conversationView;
    private LinearLayout toastBanner;
    private TextView toastText;

    private MediaCache cache;
    private InlineAudioPlayer audio;
    private BiometricUnlock biometric;

    private boolean open;
    private boolean foreground;
    private boolean polling;
    private boolean mediaOpening;
    private boolean attachmentBusy;
    private boolean markingRead;
    private boolean shareTyping;
    private boolean shareReceipts;
    private boolean lastDirectOnly;

    private int reportsCount;
    private int historyLimit = HISTORY_STEP;
    private int lastAppliedBottomInset;
    private boolean imeAnimating;
    private boolean imeWasAtBottom;
    private boolean transitioningThread;

    private float edgeX;
    private float edgeY;
    private boolean edgeArm;
    private boolean edgeDrag;

    private long lastTyping = -2000L;
    private String peer = "";
    private String restorePeer = "";
    private String deviceId = "";
    private String lastNetworkMode = "connecting";
    private String lastRelayUrl = "";
    private String connectionDetail = "";
    private String contactsSignature = "";
    private String draftId = "";
    private String draftText = "";
    private String draftReplyKey = "";
    private String jumpTarget = "";
    private String pendingInvite;
    private String attachPeer;
    private String micPeer;
    private Uri sharedFile;
    private SavedAttachment selectedFile;
    private Integer historyBefore;
    private Dialog pairing;
    private Consumer<String> avatarPicked;
    private OnBackInvokedCallback threadBack;
    private final Runnable hideToast = this::dismissToast;

    @Override
    public void onCreate(Bundle savedState) {
        super.onCreate(savedState);
        if (savedState != null) restorePeer = savedState.getString("peer", "");

        NativeTransfer.initialize(getApplicationContext());
        configureSystemBars();

        cache = new MediaCache(this);
        audio = new InlineAudioPlayer(this, FILE_WORKER, this::showFeedback);
        biometric = new BiometricUnlock(this, this::showFeedback);

        rootFrame = new FrameLayout(this);
        rootFrame.setBackgroundColor(SyzweftDesign.BG_AMOLED);

        unlockScreen = new UnlockScreen(this, new UnlockScreen.Host() {
            @Override public boolean hasLocalIdentity() { return ChatActivity.this.hasLocalIdentity(); }
            @Override public void onUnlock(String secret, boolean enroll) { unlockSession(secret, enroll); }
            @Override public void onMoveChats() { openMoveChatsSheet(); }
        }, biometric);
        rootFrame.addView(unlockScreen.getView(), new FrameLayout.LayoutParams(-1, -1));

        homeController = new HomeController(this, createHomeHost());
        homeController.setVisibility(View.GONE);
        rootFrame.addView(homeController, new FrameLayout.LayoutParams(-1, -1));

        conversationView = new ConversationView(this, createConversationHost(), cache, audio, WORKER);
        conversationView.setVisibility(View.GONE);
        rootFrame.addView(conversationView, new FrameLayout.LayoutParams(-1, -1));

        toastBanner = new LinearLayout(this);
        toastBanner.setOrientation(LinearLayout.HORIZONTAL);
        toastBanner.setGravity(Gravity.CENTER_VERTICAL);
        toastBanner.setPadding(dp(16), dp(10), dp(16), dp(10));
        toastBanner.setBackground(SyzweftDesign.surface(this, SyzweftDesign.SURFACE_ELEVATED, SyzweftDesign.RADIUS_MD));
        toastBanner.setVisibility(View.GONE);
        toastBanner.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        toastBanner.setOnClickListener(v -> dismissToast());
        toastText = new TextView(this);
        SyzweftDesign.applyText(toastText, SyzweftDesign.SECONDARY, SyzweftDesign.MEDIUM, SyzweftDesign.TEXT_PRIMARY, false);
        toastBanner.addView(toastText, new LinearLayout.LayoutParams(-2, -2));
        FrameLayout.LayoutParams toastLp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        toastLp.topMargin = dp(60);
        toastLp.leftMargin = dp(20);
        toastLp.rightMargin = dp(20);
        rootFrame.addView(toastBanner, toastLp);

        installWindowInsets();
        setContentView(rootFrame);

        unlockScreen.configure();
        if (DeliveryKey.configured(this)) {
            try {
                startForegroundService(new Intent(this, MessageService.class));
            } catch (RuntimeException ignored) {
                // Service retries smoothly on unlock if background launch is throttled.
            }
        }

        handleIncomingIntent(getIntent());
        bootstrapExistingSession();
    }

    private void configureSystemBars() {
        Window w = getWindow();
        w.setDecorFitsSystemWindows(false);
        w.setStatusBarColor(SyzweftDesign.BG_AMOLED);
        w.setNavigationBarColor(SyzweftDesign.SURFACE_SUBTLE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            w.getDecorView().post(() -> {
                WindowInsetsController ctrl = w.getInsetsController();
                if (ctrl != null) {
                    ctrl.setSystemBarsAppearance(0,
                        WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                            | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
                }
            });
        }
    }

    private void installWindowInsets() {
        rootFrame.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            Insets ime = insets.getInsets(WindowInsets.Type.ime());
            int bottom = Math.max(bars.bottom, ime.bottom);
            lastAppliedBottomInset = bottom;
            view.setPadding(bars.left, bars.top, bars.right, bottom);
            return WindowInsets.CONSUMED;
        });

        rootFrame.setWindowInsetsAnimationCallback(new WindowInsetsAnimation.Callback(
                WindowInsetsAnimation.Callback.DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
            @Override
            public void onPrepare(WindowInsetsAnimation animation) {
                if ((animation.getTypeMask() & WindowInsets.Type.ime()) != 0 && !peer.isEmpty()) {
                    imeAnimating = true;
                    imeWasAtBottom = conversationView.isAtBottomBeforeIme();
                }
            }

            @Override
            public WindowInsets onProgress(WindowInsets insets, List<WindowInsetsAnimation> running) {
                if (imeAnimating && !peer.isEmpty()) {
                    int barsBottom = insets.getInsets(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout()).bottom;
                    int currentIme = insets.getInsets(WindowInsets.Type.ime()).bottom;
                    float ty = lastAppliedBottomInset - Math.max(barsBottom, currentIme);
                    conversationView.applyImeProgressTranslation(ty, imeWasAtBottom);
                }
                return insets;
            }

            @Override
            public void onEnd(WindowInsetsAnimation animation) {
                if ((animation.getTypeMask() & WindowInsets.Type.ime()) != 0 && imeAnimating) {
                    imeAnimating = false;
                    conversationView.resetImeTransforms(imeWasAtBottom);
                }
            }
        });
    }

    private void bootstrapExistingSession() {
        runWorker(null, () -> {
            JSONObject network = new JSONObject(NativeTransfer.chatNetwork(chatState()));
            if (!network.optBoolean("open")) {
                return new JSONObject().put("locked", true).put("network", network);
            }
            return action("snapshot").put("network_defaults", network);
        }, result -> {
            JSONObject netDefaults = result.optJSONObject("network_defaults");
            if (netDefaults != null) {
                unlockScreen.setNetworkDefaults(
                    netDefaults.optString("relay"), netDefaults.optBoolean("direct"));
            }
            if (!result.optBoolean("locked")) {
                showSession(result);
            } else {
                JSONObject lockedNet = result.optJSONObject("network");
                if (lockedNet != null) {
                    unlockScreen.setNetworkDefaults(
                        lockedNet.optString("relay"), lockedNet.optBoolean("direct"));
                }
                unlockScreen.configure();
                if (!open && biometric.available() && biometric.enabled()) {
                    biometric.unlock(secret -> unlockSession(secret, false));
                }
            }
        }, error -> unlockScreen.configure());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIncomingIntent(intent);
    }

    private void handleIncomingIntent(Intent intent) {
        if (intent == null) return;
        if (Intent.ACTION_SEND.equals(intent.getAction())) {
            Object stream;
            try {
                stream = intent.getParcelableExtra(Intent.EXTRA_STREAM);
                ClipData clip = intent.getClipData();
                if (stream == null && clip != null && clip.getItemCount() == 1) {
                    stream = clip.getItemAt(0).getUri();
                }
            } catch (RuntimeException invalid) {
                stream = null;
            }
            intent.setAction(null);
            intent.removeExtra(Intent.EXTRA_STREAM);
            if (!(stream instanceof Uri) || !"content".equals(((Uri) stream).getScheme())) {
                showFeedback("Choose an image, video or file to share.");
                return;
            }
            sharedFile = (Uri) stream;
            if (open) chooseShareRecipient();
            else unlockScreen.showError("Unlock Syzweft to share this file.");
            return;
        }
        if (Intent.ACTION_VIEW.equals(intent.getAction())) {
            String link = intent.getDataString();
            if (link == null || !link.startsWith("syzweft://invite/") || link.length() > 44_000) return;
            intent.setData(null);
            pendingInvite = link;
            if (open) showPendingInvite();
            else unlockScreen.showError("Unlock Syzweft to review this invite link.");
        }
    }

    private void chooseShareRecipient() {
        if (!open || sharedFile == null) return;
        if (attachmentBusy) {
            showFeedback("Finish staging the current attachment first.");
            return;
        }
        Uri uri = sharedFile;
        sharedFile = null;
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        Dialog dialog = ChatChrome.bottomSheet(this, "Share with", body);
        if (inbox.isEmpty()) {
            TextView empty = new TextView(this);
            SyzweftDesign.applyText(empty, SyzweftDesign.SECONDARY, SyzweftDesign.REGULAR,
                SyzweftDesign.TEXT_SECONDARY, false);
            empty.setText("Add a contact first, then share again.");
            empty.setPadding(dp(4), dp(4), dp(4), dp(12));
            body.addView(empty);
            return;
        }
        for (JSONObject chat : inbox) {
            String target = chat.optString("id");
            sheetRow(body, chat.has("members") ? R.drawable.chat_group : R.drawable.chat_chats,
                chat.optString("label"), "Attach to message", false, () -> {
                    if (!open || attachmentBusy) return;
                    dialog.dismiss();
                    pickPeer(target);
                    inspectFileForComposer(uri, target);
                });
        }
    }

    private void showPendingInvite() {
        if (!open || isFinishing() || pendingInvite == null || pairing != null) return;
        String link = pendingInvite;
        pendingInvite = null;
        openPairDialog(link);
    }

    private boolean hasLocalIdentity() {
        return new File(chatState(), "device.key").isFile();
    }

    private void unlockSession(String secret, boolean enroll) {
        if (open) return;
        biometric.cancel();
        unlockScreen.setBusy(true);
        unlockScreen.clearError();
        unlockScreen.clearSecrets();

        Intent background = new Intent(this, MessageService.class);
        try {
            startForegroundService(background);
        } catch (RuntimeException failure) {
            unlockScreen.setBusy(false);
            showError(failure);
            return;
        }

        final boolean useDirectOnly = unlockScreen.isDirectOnly();
        final String customRelay = unlockScreen.getRelayUrl();
        lastDirectOnly = useDirectOnly;
        lastRelayUrl = customRelay;

        runWorker(null, () -> {
            try {
                JSONObject result = new JSONObject(
                    NativeTransfer.chatStart(chatState(), secret, useDirectOnly, customRelay));
                if (!DeliveryKey.start(this, true)) {
                    return action("snapshot").put("receiverUnavailable", true);
                }
                return action("snapshot");
            } catch (Exception failure) {
                if (!DeliveryKey.configured(this)) stopService(background);
                throw failure;
            }
        }, snapshot -> {
            unlockScreen.setBusy(false);
            showSession(snapshot);
            if (snapshot.optBoolean("receiverUnavailable")) {
                showFeedback("Background delivery unavailable. Lock and unlock to retry.");
            }
            if (enroll && foreground) biometric.enroll(secret);
        }, error -> {
            unlockScreen.setBusy(false);
            unlockScreen.configure();
            showError(error);
        });
    }

    private void showSession(JSONObject snapshot) {
        open = true;
        unlockScreen.setUnlocked(true);
        homeController.setVisibility(View.VISIBLE);
        if (peer.isEmpty()) conversationView.setVisibility(View.GONE);
        MessageService.setChatVisible(this, hasWindowFocus());
        renderSnapshot(snapshot);
        if (!restorePeer.isEmpty()) {
            String target = restorePeer;
            restorePeer = "";
            if (conversationSummary(target) != null) pickPeer(target);
        }
        if (sharedFile != null) chooseShareRecipient();
        else if (pendingInvite != null) showPendingInvite();
        else if (foreground && hasWindowFocus()) maybeRequestNotifications();
        refresh();
    }

    private void lockSession() {
        if (!open) return;
        open = false;
        peer = "";
        restorePeer = "";
        contactsSignature = "";
        currentThreadMessages = new JSONArray();
        conversationView.closeThread();
        conversationView.setVisibility(View.GONE);
        homeController.setVisibility(View.GONE);
        unlockScreen.setUnlocked(false);
        unlockScreen.configure();
        unregisterThreadBack();
        audio.stop();
        audio.clearSession();
        cache.close();
        WORKER.execute(() -> {
            NativeTransfer.chatLock();
            MediaCache.clear(getApplicationContext());
            if (!DeliveryKey.configured(getApplicationContext())) {
                runOnUiThread(() -> {
                    if (!isDestroyed()) stopService(new Intent(this, MessageService.class));
                });
            }
        });
    }

    @Override
    protected void onStart() {
        super.onStart();
        foreground = true;
        handler.post(poll);
    }

    @Override
    protected void onStop() {
        foreground = false;
        conversationView.getComposer().cancelVoice();
        audio.stop();
        handler.removeCallbacks(poll);
        super.onStop();
    }

    @Override
    protected void onResume() {
        super.onResume();
        mediaOpening = false;
        if (open) maybeRequestNotifications();
    }

    @Override
    protected void onPause() {
        MessageService.setChatVisible(this, false);
        super.onPause();
    }

    @Override
    public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        MessageService.setChatVisible(this, focused && open);
        if (focused && foreground) refresh();
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        state.putString("peer", peer);
        super.onSaveInstanceState(state);
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (isFinishing() && open) lockAfterExit(getApplicationContext());
        biometric.cancel();
        conversationView.cleanup();
        audio.stop();
        cache.close();
        unregisterThreadBack();
        super.onDestroy();
    }

    static void lockAfterExit(Context context) {
        WORKER.execute(() -> {
            NativeTransfer.chatLock();
            MediaCache.clear(context);
        });
    }

    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            if (!foreground) return;
            refresh();
            handler.postDelayed(this, 700L);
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
                JSONObject history = selected.isEmpty() ? null
                    : fetchConversation(selected, selectedBefore, selectedLimit);
                runOnUiThread(() -> {
                    if (isDestroyed() || !open) return;
                    renderSnapshot(snapshot);
                    if (history != null && selected.equals(peer)
                            && Objects.equals(selectedBefore, historyBefore)
                            && selectedLimit == historyLimit) {
                        JSONArray msgs = history.optJSONArray("messages");
                        currentThreadMessages = msgs == null ? new JSONArray() : msgs;
                        conversationView.renderConversation(
                            history, calls, quotes, savedAttachments,
                            historyBefore, historyLimit, jumpTarget, false);
                        jumpTarget = "";
                    }
                });
            } catch (Exception failure) {
                runOnUiThread(() -> {
                    if (!isDestroyed() && open) showError(failure);
                });
            } finally {
                runOnUiThread(() -> polling = false);
            }
        });
    }

    private JSONObject fetchConversation(String selected, Integer before, int limit) throws Exception {
        boolean group = isGroup(selected);
        JSONObject req = new JSONObject()
            .put("action", group ? "group_conversation" : "conversation")
            .put(group ? "group" : "peer", selected)
            .put("limit", limit);
        if (before != null) req.put("before", before);
        return action(req);
    }

    private void renderSnapshot(JSONObject snapshot) {
        deviceId = snapshot.optString("device_id");
        JSONObject nextProfile = snapshot.optJSONObject("profile");
        myProfile = nextProfile == null ? new JSONObject() : nextProfile;
        selfChat = snapshot.optJSONObject("self_chat");
        JSONArray nextBlocked = snapshot.optJSONArray("blocked_contacts");
        blockedContacts = nextBlocked == null ? new JSONArray() : nextBlocked;
        reportsCount = snapshot.optInt("reports_count");

        JSONObject privacy = snapshot.optJSONObject("privacy");
        shareTyping = privacy != null && privacy.optBoolean("typing");
        shareReceipts = privacy != null && privacy.optBoolean("receipts");

        lastActiveTransfers = snapshot.optJSONArray("transfers");
        if (lastActiveTransfers == null) lastActiveTransfers = new JSONArray();
        lastFailedTransfers = snapshot.optJSONArray("failed_transfers");
        if (lastFailedTransfers == null) lastFailedTransfers = new JSONArray();

        String network = snapshot.optString("network");
        boolean osOnline = isOsOnline();
        boolean direct = "direct".equals(network);
        boolean internet = "internet".equals(network);
        lastNetworkMode = !osOnline ? "offline" : network;
        connectionDetail = !osOnline
            ? "No active network. Queued messages and files wait locally until connectivity returns."
            : direct ? "Direct connections only. Contacts must be directly reachable."
            : internet ? "Connected. Encrypted relay standby is ready if a peer isn't directly reachable."
            : "Connecting to encrypted transport. Direct delivery may still complete.";

        List<JSONObject> nextInbox = new ArrayList<>();
        if (selfChat != null) nextInbox.add(selfChat);
        for (String key : new String[] { "contacts", "groups" }) {
            JSONArray items = snapshot.optJSONArray(key);
            if (items == null) continue;
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.optJSONObject(i);
                if (item == null) continue;
                if ("contacts".equals(key)) displayContact(item, "id");
                nextInbox.add(item);
            }
        }
        nextInbox.sort((a, b) -> {
            JSONObject la = a.optJSONObject("last");
            JSONObject lb = b.optJSONObject("last");
            long ta = la == null ? (a.optBoolean("is_self") ? 1L : 0L) : la.optLong("time");
            long tb = lb == null ? (b.optBoolean("is_self") ? 1L : 0L) : lb.optLong("time");
            int cmp = Long.compare(tb, ta);
            if (cmp != 0) return cmp;
            return a.optString("label").compareToIgnoreCase(b.optString("label"));
        });

        calls = snapshot.optJSONArray("calls");
        if (calls == null) calls = new JSONArray();
        for (int i = 0; i < calls.length(); i++) {
            displayContact(calls.optJSONObject(i), "target");
        }

        String sig = new JSONArray(nextInbox).toString() + calls + myProfile
            + blockedContacts + reportsCount + network + osOnline
            + lastActiveTransfers + lastFailedTransfers + drafts;
        if (!sig.equals(contactsSignature)) {
            contactsSignature = sig;
            inbox.clear();
            inbox.addAll(nextInbox);
            homeController.updateSnapshot(
                deviceId, myProfile, inbox, calls, blockedContacts, reportsCount,
                network, osOnline, lastActiveTransfers, lastFailedTransfers, drafts);
        }

        if (!peer.isEmpty()) {
            JSONObject currentSummary = conversationSummary(peer);
            conversationView.updateSnapshot(
                lastNetworkMode, lastDirectOnly, lastRelayUrl,
                lastActiveTransfers, lastFailedTransfers,
                currentSummary, shareTyping, shareReceipts);
        }
    }

    private void pickPeer(String next) {
        if (next == null || next.isEmpty()) return;
        boolean wasOpenThread = !peer.isEmpty();
        if (!peer.isEmpty()) saveCurrentDraft();
        if (next.equals(peer) && conversationView.getVisibility() == View.VISIBLE) {
            refresh();
            return;
        }
        conversationView.getComposer().cancelVoice();
        audio.stop();
        peer = next;
        historyBefore = null;
        historyLimit = HISTORY_STEP;
        jumpTarget = "";
        draftId = "";
        draftText = "";
        draftReplyKey = "";
        currentThreadMessages = new JSONArray();

        JSONObject summary = conversationSummary(next);
        String label = summary != null ? summary.optString("label")
            : isSelf(next) ? "You" : next.length() > 12 ? "Contact " + next.substring(0, 6) : next;
        ReplyDraft existingReply = replies.get(next);

        conversationView.openThread(
            next, deviceId, isSelf(next), isGroup(next), label, summary,
            drafts.getOrDefault(next, ""),
            existingReply == null ? null : existingReply.text,
            shareTyping, shareReceipts);
        conversationView.updateSnapshot(
            lastNetworkMode, lastDirectOnly, lastRelayUrl,
            lastActiveTransfers, lastFailedTransfers, summary, shareTyping, shareReceipts);

        if (!wasOpenThread && !transitioningThread) {
            transitioningThread = true;
            conversationView.setVisibility(View.VISIBLE);
            int width = rootFrame.getWidth() > 0 ? rootFrame.getWidth()
                : getResources().getDisplayMetrics().widthPixels;
            ChatChrome.pushTransition(conversationView, homeController, false, width, () -> {
                transitioningThread = false;
                if (!peer.isEmpty()) homeController.setVisibility(View.GONE);
            });
        } else {
            conversationView.setVisibility(View.VISIBLE);
            homeController.setVisibility(View.GONE);
        }
        registerThreadBack();
        refresh();
    }

    private void backToChats() {
        if (peer.isEmpty()) return;
        saveCurrentDraft();
        peer = "";
        restorePeer = "";
        currentThreadMessages = new JSONArray();
        conversationView.closeThread();
        audio.stop();
        unregisterThreadBack();
        contactsSignature = "";
        homeController.refreshList();

        if (!transitioningThread) {
            transitioningThread = true;
            homeController.setVisibility(View.VISIBLE);
            int width = rootFrame.getWidth() > 0 ? rootFrame.getWidth()
                : getResources().getDisplayMetrics().widthPixels;
            ChatChrome.pushTransition(homeController, conversationView, true, width, () -> {
                transitioningThread = false;
                if (peer.isEmpty()) conversationView.setVisibility(View.GONE);
            });
        } else {
            homeController.setVisibility(View.VISIBLE);
            conversationView.setVisibility(View.GONE);
        }
        refresh();
    }

    private void saveCurrentDraft() {
        if (peer.isEmpty()) return;
        String text = conversationView.getComposer().getText();
        if (text == null || text.trim().isEmpty()) drafts.remove(peer);
        else drafts.put(peer, text);
    }

    private HomeController.Host createHomeHost() {
        return new HomeController.Host() {
            @Override public void onPickConversation(String id) { pickPeer(id); }
            @Override public void onLongPressConversation(JSONObject summary) { openConversationContextSheet(summary); }
            @Override public void onStartCallFromHistory(String target, boolean video) { startCall(target, video); }
            @Override public void onOpenMyProfile() { openMyProfilePage(); }
            @Override public void onOpenScanInvite() { scanInvite(); }
            @Override public void onOpenNewChatMenu(View anchor) { openNewChatMenu(); }
            @Override public void onShareInvite() { shareInvite(); }
            @Override public void onOpenPairDialog(String preset) { openPairDialog(preset); }
            @Override public void onOpenNetworkDetails() { openNetworkDetailsSheet(); }
            @Override public void onCancelTransfer(String transferId) { cancelTransfer(transferId); }
            @Override public void onRetryFailedTransfer(JSONObject failed) { retryFailedTransfer(failed); }
            @Override public void onOpenPrivacySettings() { openPrivacySettings(); }
            @Override public void onOpenNotificationSettings() { openNotificationSettings(); }
            @Override public void onOpenDeliverySettings() { SettingsSubScreens.openBackgroundDelivery(ChatActivity.this); }
            @Override public void onOpenSharedMediaHub() { openSharedMediaPicker(); }
            @Override public void onOpenBlockedContacts() { openBlockedContactsScreen(); }
            @Override public void onOpenMoveChats() { openMoveChatsSheet(); }
            @Override public void onOpenFileTools() { startActivity(new Intent(ChatActivity.this, SendFileActivity.class)); }
            @Override public void onCopyDeviceId() {
                copyText("Syzweft device ID", deviceId, "Device ID copied.");
            }
            @Override public void onLockSession() { lockSession(); }
        };
    }

    private ConversationView.Host createConversationHost() {
        return new ConversationView.Host() {
            @Override public void onBackToChats() { backToChats(); }
            @Override public void onOpenProfile() { openCurrentThreadProfile(); }
            @Override public void onStartCall(boolean video) { startCall(peer, video); }
            @Override public void onOpenChatMenu(View anchor) { openThreadMenu(); }
            @Override public void onOpenReply(JSONObject msg, String lbl) { setReplyDraft(msg, lbl); }
            @Override public void onClearReply() { clearReplyDraft(); }
            @Override public void onJumpToQuote(JSONObject quote) { jumpTo(quote); }
            @Override public void onLoadLatest() {
                historyBefore = null;
                historyLimit = HISTORY_STEP;
                jumpTarget = "";
                refresh();
            }
            @Override public void onLoadEarlier(int earlierEnd) {
                historyBefore = Math.max(0, earlierEnd);
                refresh();
            }
            @Override public void onMutateMessage(JSONObject msg, String type, String value) {
                mutateMessage(peer, msg, type, value);
            }
            @Override public void onResendQueued(JSONObject msg) { retryQueuedMessage(peer, msg); }
            @Override public void onCancelQueued(JSONObject msg) { cancelQueuedMessage(peer, msg); }
            @Override public void onDeleteLocalMessage(JSONObject msg) { deleteLocalMessage(peer, msg); }
            @Override public void onDeleteLocalBatch(List<JSONObject> msgs) { deleteLocalBatch(peer, msgs); }
            @Override public void onReportMessage(String target, String label) {
                ProfileGroupScreens.openReportSheet(ChatActivity.this, target, label, createProfileHost());
            }
            @Override public void onSaveAttachment(String p, String author, String id, String name) {
                saveAttachmentToDevice(p, author, id, name);
            }
            @Override public void onCancelTransfer(String id) { cancelTransfer(id); }
            @Override public void onRetryFailedTransfer(JSONObject failed) { retryFailedTransfer(failed); }
            @Override public void onRequestUnblock() {
                final String target = peer;
                if (target.isEmpty()) return;
                runWorker(null, () -> setBlockedAction(target, false), ignored -> {
                    showFeedback("Contact unblocked.");
                    refresh();
                }, ChatActivity.this::showError);
            }
            @Override public void onSend(String text, List<MessageComposerView.PendingAttachment> atts) {
                sendMessageAndAttachments(text, atts);
            }
            @Override public void onPickAttachment() { openAttachmentCategoryPicker(); }
            @Override public void onTyping(String text) {
                if (text != null && !text.trim().isEmpty()) publishTyping();
            }
            @Override public boolean onCheckMicPermission() { return checkAndPrepareMic(); }
            @Override public void onFeedback(String message) { showFeedback(message); }
            @Override public void onMarkVisibleRead(int end) { markVisibleRead(end); }
            @Override public void onOpenEditSheet(String initial, Consumer<String> onSave) {
                editTextSheet("Edit message", "Message", initial, "Save", onSave);
            }
            @Override public void onConfirmSheet(String title, String body, String confirmLabel,
                    boolean danger, Runnable onConfirm) {
                confirmSheet(title, body, confirmLabel, danger, onConfirm);
            }
            @Override public Dialog onCreateBottomSheet(String title, LinearLayout body) {
                return ChatChrome.bottomSheet(ChatActivity.this, title, body);
            }
        };
    }

    private SettingsSubScreens.Host createSettingsHost() {
        return new SettingsSubScreens.Host() {
            @Override public void onRunAsync(Runnable task) { WORKER.execute(task); }
            @Override public void onFeedback(String message) { showFeedback(message); }
            @Override public void onRefresh() { refresh(); }
            @Override public void onBiometricDisabled() { unlockScreen.configure(); }
        };
    }

    private ProfileGroupScreens.Host createProfileHost() {
        return new ProfileGroupScreens.Host() {
            @Override public void onPickAvatarImage(Consumer<String> cb) { launchAvatarPicker(cb); }
            @Override public void onShareInvite() { shareInvite(); }
            @Override public void onOpenConversation(String target) { pickPeer(target); }
            @Override public void onStartCall(String target, boolean video) { startCall(target, video); }
            @Override public void onFindInChat(String target) { openFindInChat(target); }
            @Override public void onOpenSharedMedia(String target) { openSharedMedia(target); }
            @Override public void onOpenContactProfile(String target) { openContactProfile(target); }
            @Override public void onRefresh() { refresh(); }
            @Override public void onFeedback(String message) { showFeedback(message); }
            @Override public void onBackToChats() { backToChats(); }
            @Override public void onEditTextSheet(String t, String h, String i, String s, Consumer<String> cb) {
                editTextSheet(t, h, i, s, cb);
            }
            @Override public void onConfirmSheet(String t, String b, String c, boolean d, Runnable r) {
                confirmSheet(t, b, c, d, r);
            }
            @Override public Dialog onBottomSheet(String title, LinearLayout body) {
                return ChatChrome.bottomSheet(ChatActivity.this, title, body);
            }
        };
    }

    private PairingMediaScreens.Host createPairingHost() {
        return new PairingMediaScreens.Host() {
            @Override public void onOpenConversation(String target) { pickPeer(target); }
            @Override public void onPickAttachmentFor(String target) {
                if (!target.equals(peer)) pickPeer(target);
                openAttachmentCategoryPicker();
            }
            @Override public void onSaveAttachment(String p, String a, String id, String name) {
                saveAttachmentToDevice(p, a, id, name);
            }
            @Override public void onJumpToQuote(JSONObject hit) { jumpTo(hit); }
            @Override public void onScanInvite() { scanInvite(); }
            @Override public void onScanMove() {
                startActivityForResult(
                    new Intent(ChatActivity.this, InviteScannerActivity.class)
                        .putExtra(InviteScannerActivity.SCAN_MOVE, true),
                    SCAN_MOVE);
            }
            @Override public void onResetChat() { lockSession(); }
            @Override public void onRefresh() { refresh(); }
            @Override public void onFeedback(String msg) { showFeedback(msg); }
            @Override public void onShowError(Exception error) { showError(error); }
            @Override public void onMoveReceiveDone(JSONObject net) {
                if (net != null) {
                    unlockScreen.setNetworkDefaults(net.optString("relay"), net.optBoolean("direct"));
                }
                unlockScreen.configure();
                showFeedback("Device migration complete. Unlock with your passphrase.");
            }
            @Override public Dialog onBottomSheet(String title, LinearLayout body) {
                return ChatChrome.bottomSheet(ChatActivity.this, title, body);
            }
            @Override public boolean isOpen() { return open; }
            @Override public String chatStatePath() { return chatState(); }
            @Override public boolean isDirectOnly() { return unlockScreen.isDirectOnly(); }
            @Override public String getRelayUrl() { return unlockScreen.getRelayUrl(); }
        };
    }

    private void sendMessageAndAttachments(String text, List<MessageComposerView.PendingAttachment> atts) {
        if (!open || peer.isEmpty()) return;
        final String selected = peer;
        final String trimmed = text == null ? "" : text.trim();
        final List<MessageComposerView.PendingAttachment> queuedAtts =
            atts == null ? java.util.Collections.emptyList() : new ArrayList<>(atts);
        if (trimmed.isEmpty() && queuedAtts.isEmpty()) return;

        final ReplyDraft reply = replies.get(selected);
        final String quoteKey = reply == null ? "" : referenceKey(reply.target);
        if (!trimmed.isEmpty()) {
            if (draftId.isEmpty() || !trimmed.equals(draftText) || !quoteKey.equals(draftReplyKey)) {
                draftId = UUID.randomUUID().toString().replace("-", "");
                draftText = trimmed;
                draftReplyKey = quoteKey;
            }
            final String msgId = draftId;
            conversationView.getComposer().setSendEnabled(false);
            runWorker(null, () -> {
                boolean group = isGroup(selected);
                JSONObject payload = new JSONObject()
                    .put("action", group ? "send_group" : "send")
                    .put(group ? "group" : "peer", selected)
                    .put("id", msgId)
                    .put("text", trimmed);
                if (reply != null) payload.put("reply_to", reply.target);
                return action(payload);
            }, ignored -> {
                draftId = "";
                draftText = "";
                draftReplyKey = "";
                drafts.remove(selected);
                replies.remove(selected);
                if (selected.equals(peer)) {
                    conversationView.getComposer().setText("");
                    conversationView.setReplyPreview(null);
                    conversationView.getComposer().setSendEnabled(true);
                }
                refresh();
            }, error -> {
                if (selected.equals(peer)) conversationView.getComposer().setSendEnabled(true);
                showError(error);
            });
        }

        if (!queuedAtts.isEmpty()) {
            conversationView.getComposer().clearAttachments();
            if (trimmed.isEmpty()) replies.remove(selected);
            conversationView.setReplyPreview(null);
            FILE_WORKER.execute(() -> {
                for (MessageComposerView.PendingAttachment item : queuedAtts) {
                    try (ParcelFileDescriptor src = DocumentFiles.openPayload(this, item.uri)) {
                        cache.attach(selected, item.name, item.length, src);
                    } catch (Exception failure) {
                        runOnUiThread(() -> showError(failure));
                    } finally {
                        if (item.thumb != null && !item.thumb.isRecycled()) {
                            runOnUiThread(item.thumb::recycle);
                        }
                    }
                }
                runOnUiThread(this::refresh);
            });
        }
    }

    private void openAttachmentCategoryPicker() {
        if (!open || peer.isEmpty() || attachmentBusy) return;
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(4), dp(4), dp(4), dp(8));
        JSONObject summary = conversationSummary(peer);
        String targetName = isSelf(peer) ? "Notes to self"
            : summary != null ? summary.optString("label") : "Chat";
        Dialog menu = ChatChrome.bottomSheet(this, "Send to " + targetName, body);
        final String recipient = peer;
        int[] icons = { R.drawable.chat_preview_photo, R.drawable.chat_video, R.drawable.chat_mic, R.drawable.chat_files };
        int[] tints = { SyzweftDesign.TEXT_PRIMARY, SyzweftDesign.CRIMSON_BRIGHT, SyzweftDesign.CRIMSON_BRIGHT, SyzweftDesign.TEXT_PRIMARY };
        String[] titles = { "Photo", "Video", "Audio", "Document" };
        String[] subtitles = { "Gallery image", "Clip or screen", "Audio track", "PDF & files" };
        String[] mimes = { "image/*", "video/*", "audio/*", "*/*" };
        for (int r = 0; r < 2; r++) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            if (r > 0) row.setPadding(0, dp(10), 0, 0);
            for (int c = 0; c < 2; c++) {
                final int idx = r * 2 + c;
                LinearLayout tile = new LinearLayout(this);
                tile.setOrientation(LinearLayout.VERTICAL);
                tile.setGravity(Gravity.CENTER_HORIZONTAL);
                tile.setPadding(dp(12), dp(16), dp(12), dp(14));
                tile.setBackground(SyzweftDesign.pressable(this, SyzweftDesign.SURFACE_ELEVATED, SyzweftDesign.RADIUS_MD, false));
                SpringEngine.attachPress(tile);

                ImageView ico = new ImageView(this);
                ico.setImageDrawable(SyzweftDesign.icon(this, icons[idx], tints[idx]));
                tile.addView(ico, new LinearLayout.LayoutParams(dp(26), dp(26)));

                TextView t = new TextView(this);
                SyzweftDesign.applyText(t, SyzweftDesign.BODY, SyzweftDesign.SEMIBOLD, SyzweftDesign.TEXT_PRIMARY, false);
                t.setText(titles[idx]);
                t.setPadding(0, dp(8), 0, 0);
                tile.addView(t);

                TextView s = new TextView(this);
                SyzweftDesign.applyText(s, SyzweftDesign.CAPTION, SyzweftDesign.REGULAR, SyzweftDesign.TEXT_SECONDARY, false);
                s.setText(subtitles[idx]);
                s.setPadding(0, dp(2), 0, 0);
                tile.addView(s);

                tile.setOnClickListener(v -> {
                    SpringEngine.Haptics.tick(v);
                    menu.dismiss();
                    attachPeer = recipient;
                    Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE)
                        .setType(mimes[idx]);
                    startActivityForResult(pick, PICK_ATTACHMENT);
                });

                LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, -2, 1f);
                if (c == 0) tlp.setMarginEnd(dp(10));
                row.addView(tile, tlp);
            }
            body.addView(row, new LinearLayout.LayoutParams(-1, -2));
        }
    }

    private void inspectFileForComposer(Uri uri, String recipient) {
        attachmentBusy = true;
        conversationView.getComposer().setAttachmentBusy(true);
        FILE_WORKER.execute(() -> {
            Bitmap thumb = null;
            try {
                String name = DocumentFiles.displayName(this, uri);
                long size = -1;
                try (Cursor cursor = getContentResolver().query(uri,
                        new String[] { OpenableColumns.SIZE }, null, null, null)) {
                    if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) {
                        size = cursor.getLong(0);
                    }
                } catch (RuntimeException ignored) {
                    // Size may be supplied by ParcelFileDescriptor below.
                }
                if (size < 0) {
                    try (ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(uri, "r")) {
                        if (pfd != null) size = pfd.getStatSize();
                    } catch (Exception ignored) {
                        // Keep -1 if stream size is unknown.
                    }
                }
                if (size == 0) throw new IllegalArgumentException("Selected file is empty.");
                if (size > MAX_ATTACHMENT_BYTES) throw new IllegalArgumentException("File exceeds 1 GB limit.");

                String mime = getContentResolver().getType(uri);
                if (mime == null) mime = "";
                String lower = name == null ? "" : name.toLowerCase(Locale.ROOT);
                boolean isImage = mime.startsWith("image/") || lower.endsWith(".jpg") || lower.endsWith(".jpeg")
                    || lower.endsWith(".png") || lower.endsWith(".webp") || lower.endsWith(".gif") || lower.endsWith(".heic");
                boolean isVideo = mime.startsWith("video/") || lower.endsWith(".mp4") || lower.endsWith(".webm")
                    || lower.endsWith(".mov") || lower.endsWith(".mkv");
                boolean isAudio = mime.startsWith("audio/") || lower.endsWith(".m4a") || lower.endsWith(".mp3")
                    || lower.endsWith(".ogg") || lower.endsWith(".opus") || lower.endsWith(".wav");
                if (isImage || isVideo) thumb = decodePreviewBitmap(uri, isImage, isVideo);

                final Bitmap stagedThumb = thumb;
                final long finalSize = size;
                final String finalMime = mime;
                final MessageComposerView.PendingAttachment att = new MessageComposerView.PendingAttachment(
                    uri, name, finalSize, finalMime, stagedThumb, isVideo, isAudio);
                runOnUiThread(() -> {
                    attachmentBusy = false;
                    conversationView.getComposer().setAttachmentBusy(false);
                    if (!open || !recipient.equals(peer)) {
                        if (stagedThumb != null && !stagedThumb.isRecycled()) stagedThumb.recycle();
                        return;
                    }
                    conversationView.getComposer().stageAttachment(att);
                });
            } catch (Exception failure) {
                if (thumb != null && !thumb.isRecycled()) thumb.recycle();
                runOnUiThread(() -> {
                    attachmentBusy = false;
                    conversationView.getComposer().setAttachmentBusy(false);
                    showError(failure);
                });
            }
        });
    }

    private Bitmap decodePreviewBitmap(Uri uri, boolean isImage, boolean isVideo) {
        try {
            if (isImage) {
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                try (InputStream s = getContentResolver().openInputStream(uri)) {
                    if (s != null) BitmapFactory.decodeStream(s, null, bounds);
                }
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
                int sample = 1;
                while (Math.max(bounds.outWidth, bounds.outHeight) / sample > 480) sample *= 2;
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
                    return mmr.getFrameAtTime();
                } finally {
                    try { mmr.release(); } catch (Exception ignored) {}
                }
            }
        } catch (Exception | OutOfMemoryError ignored) {
            // Optional preview fallback uses file icon badge.
        }
        return null;
    }

    private void saveAttachmentToDevice(String targetPeer, String author, String id, String name) {
        if (!open || attachmentBusy) return;
        selectedFile = new SavedAttachment(targetPeer, author, id, name);
        Intent save = new Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*")
            .putExtra(Intent.EXTRA_TITLE, name);
        startActivityForResult(save, SAVE_ATTACHMENT);
    }

    private void launchAvatarPicker(Consumer<String> callback) {
        if (!open) return;
        avatarPicked = callback;
        Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("image/*");
        startActivityForResult(pick, PICK_AVATAR);
    }

    private String encodeAvatarDataUri(Uri uri) throws Exception {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (InputStream s = getContentResolver().openInputStream(uri)) {
            if (s != null) BitmapFactory.decodeStream(s, null, bounds);
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            throw new IllegalArgumentException("Could not read image");
        }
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
        Bitmap cropped = Bitmap.createBitmap(
            decoded, (decoded.getWidth() - side) / 2, (decoded.getHeight() - side) / 2, side, side);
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
        if (encoded == null) throw new IllegalStateException("Failed to compress avatar");
        return "data:image/jpeg;base64," + android.util.Base64.encodeToString(encoded, android.util.Base64.NO_WRAP);
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == PICK_AVATAR) {
            Consumer<String> cb = avatarPicked;
            avatarPicked = null;
            Uri uri = data == null ? null : data.getData();
            if (result != RESULT_OK || uri == null || cb == null || !open) return;
            runWorker(FILE_WORKER, () -> new JSONObject().put("avatar", encodeAvatarDataUri(uri)), res -> {
                String dataUri = res.optString("avatar");
                if (open && !dataUri.isEmpty()) cb.accept(dataUri);
            }, this::showError);
            return;
        }
        if (request == SCAN_MOVE) {
            if (result == RESULT_OK && data != null) {
                String invite = data.getStringExtra(InviteScannerActivity.RESULT_LINK);
                if (invite != null) {
                    PairingMediaScreens.openMovePassword(this, "Send chats to the new phone",
                        "Confirm this phone’s passphrase to move your chats and identity.",
                        createPairingHost(), secret -> PairingMediaScreens.openMoveSend(
                            this, invite, secret, createPairingHost()));
                }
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
            attachmentBusy = false;
            conversationView.getComposer().setAttachmentBusy(false);
            return;
        }
        if (request == PICK_ATTACHMENT && attachPeer != null) {
            String recipient = attachPeer;
            attachPeer = null;
            inspectFileForComposer(uri, recipient);
        } else if (request == SAVE_ATTACHMENT && selectedFile != null) {
            SavedAttachment file = selectedFile;
            selectedFile = null;
            attachmentBusy = true;
            runWorker(FILE_WORKER, () -> {
                try (ParcelFileDescriptor output = getContentResolver().openFileDescriptor(uri, "rw")) {
                    if (output == null) throw new IllegalStateException("Could not open save destination");
                    NativeTransfer.chatExport(file.peer, file.author, file.id, output.getFd());
                }
                return null;
            }, ignored -> {
                attachmentBusy = false;
                savedAttachments.add(file.peer + ":" + file.author + ":" + file.id);
                showFeedback("Saved " + file.name + " to Downloads.");
                refresh();
            }, error -> {
                attachmentBusy = false;
                showError(error);
            });
        }
    }

    private boolean checkAndPrepareMic() {
        if (!open || peer.isEmpty()) return false;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            micPeer = peer;
            requestPermissions(new String[] { Manifest.permission.RECORD_AUDIO }, MIC_PERMISSION);
            return false;
        }
        audio.stop();
        return true;
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == MIC_PERMISSION && peer.equals(micPeer)) {
            micPeer = null;
            if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
                conversationView.getComposer().startVoiceFromPermission();
            } else {
                showFeedback("Allow microphone access in Settings to record voice notes.");
            }
        }
    }

    private void maybeRequestNotifications() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU
                || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
                || getPreferences(MODE_PRIVATE).getBoolean("asked_notifications", false)) {
            return;
        }
        getPreferences(MODE_PRIVATE).edit().putBoolean("asked_notifications", true).apply();
        requestPermissions(new String[] { Manifest.permission.POST_NOTIFICATIONS }, NOTIFICATION_PERMISSION);
    }

    private void openNotificationSettings() {
        Intent settings = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
        startActivity(settings);
    }

    private void scanInvite() {
        startActivityForResult(new Intent(this, InviteScannerActivity.class), SCAN_INVITE);
    }

    private void shareInvite() {
        if (!open) return;
        runWorker(null, () -> action("share_invite"),
            data -> PairingMediaScreens.openInviteQr(this, data, createPairingHost()),
            this::showError);
    }

    private void openPairDialog(String preset) {
        if (!open) return;
        if (pairing != null && pairing.isShowing()) pairing.dismiss();
        pairing = PairingMediaScreens.openPairSheet(
            this, preset, createPairingHost(), () -> pairing = null);
    }

    private void openNewChatMenu() {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        Dialog dialog = ChatChrome.bottomSheet(this, "New conversation", body);
        sheetRow(body, R.drawable.chat_qr, "Invite with QR code",
            "Let someone scan or paste your link", false, () -> {
                dialog.dismiss();
                shareInvite();
            });
        sheetRow(body, R.drawable.chat_person, "Add contact",
            "Scan QR or enter an invite code", false, () -> {
                dialog.dismiss();
                openPairDialog(null);
            });
        sheetRow(body, R.drawable.chat_group, "New group",
            "Start an end-to-end encrypted group", false, () -> {
                dialog.dismiss();
                ProfileGroupScreens.openCreateGroup(this, inbox, createProfileHost());
            });
        if (!deviceId.isEmpty()) {
            sheetRow(body, R.drawable.chat_bookmark, "Notes to self",
                "Private encrypted notes synced only on this vault", false, () -> {
                    dialog.dismiss();
                    pickPeer(deviceId);
                });
        }
    }

    private void openThreadMenu() {
        if (peer.isEmpty()) return;
        final String target = peer;
        final boolean group = isGroup(target);
        final boolean self = isSelf(target);
        final JSONObject summary = conversationSummary(target);
        final boolean blocked = summary != null && summary.optBoolean("blocked");
        final boolean muted = summary != null && summary.optBoolean("muted");
        final String labelText = summary != null ? summary.optString("label") : target;

        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        Dialog dialog = ChatChrome.bottomSheet(this, labelText, body);

        sheetRow(body, group ? R.drawable.chat_group : R.drawable.chat_person,
            group ? "Group info" : self ? "My profile" : "View profile",
            group ? "Members, group name & options"
                : self ? "Edit photo, name & bio" : "Safety controls, bio & device ID",
            false, () -> {
                dialog.dismiss();
                openCurrentThreadProfile();
            });
        sheetRow(body, R.drawable.chat_search, "Search in chat",
            "Find messages & replies", false, () -> {
                dialog.dismiss();
                openFindInChat(target);
            });
        sheetRow(body, R.drawable.chat_files, "Shared media",
            "Photos, videos, audio & documents", false, () -> {
                dialog.dismiss();
                openSharedMedia(target);
            });
        if (!self) {
            sheetRow(body, muted ? R.drawable.chat_bell : R.drawable.chat_mute,
                muted ? "Unmute notifications" : "Mute notifications",
                muted ? "Restore message alerts" : "Silence alerts for this chat", false, () -> {
                    dialog.dismiss();
                    runWorker(null, () -> setMutedAction(target, !muted), ignored -> {
                        showFeedback(muted ? "Notifications restored." : "Chat muted.");
                        refresh();
                    }, this::showError);
                });
        }
        if (!self && !group) {
            sheetRow(body, R.drawable.chat_block,
                blocked ? "Unblock contact" : "Block contact",
                blocked ? "Allow messages and calls again" : "Stop messages & calls from this contact",
                !blocked, () -> {
                    dialog.dismiss();
                    runWorker(null, () -> setBlockedAction(target, !blocked), ignored -> {
                        showFeedback(blocked ? "Contact unblocked." : "Contact blocked.");
                        refresh();
                    }, this::showError);
                });
            sheetRow(body, R.drawable.chat_flag, "Report contact",
                "Log abuse report locally and optionally block", true, () -> {
                    dialog.dismiss();
                    ProfileGroupScreens.openReportSheet(this, target, labelText, createProfileHost());
                });
        }
        sheetRow(body, R.drawable.chat_delete, "Clear chat history",
            "Remove local message history on this device", true, () -> {
                dialog.dismiss();
                confirmSheet("Clear chat history",
                    "Delete all messages in " + labelText + " on this device?",
                    "Clear", true, () -> runWorker(null, () -> action("clear_chat", "target", target),
                        ignored -> {
                            showFeedback("Chat cleared.");
                            refresh();
                        }, this::showError));
            });
        if (!self && !group) {
            sheetRow(body, R.drawable.chat_delete, "Delete contact",
                "Remove this contact and all messages on this device", true, () -> {
                    dialog.dismiss();
                    confirmSheet("Delete contact",
                        "Remove " + labelText + " from this device?",
                        "Delete", true, () -> runWorker(null, () -> action("delete_contact", "target", target),
                            ignored -> {
                                backToChats();
                                showFeedback("Contact deleted.");
                            }, this::showError));
                });
        }
    }

    private void openConversationContextSheet(JSONObject summary) {
        if (summary == null) return;
        final String id = summary.optString("id");
        final boolean self = summary.optBoolean("is_self");
        final boolean group = summary.has("members");
        final boolean muted = summary.optBoolean("muted");
        final boolean blocked = summary.optBoolean("blocked");
        final String labelText = summary.optString("label");

        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        Dialog dialog = ChatChrome.bottomSheet(this, labelText, body);

        sheetRow(body, R.drawable.chat_chats, "Open chat", null, false, () -> {
            dialog.dismiss();
            pickPeer(id);
        });
        sheetRow(body, group ? R.drawable.chat_group : R.drawable.chat_person,
            group ? "Group info" : self ? "My profile" : "View profile", null, false, () -> {
                dialog.dismiss();
                if (self) openMyProfilePage();
                else if (group) { pickPeer(id); openGroupDetails(id); }
                else openContactProfile(id);
            });
        if (!self) {
            sheetRow(body, muted ? R.drawable.chat_bell : R.drawable.chat_mute,
                muted ? "Unmute" : "Mute notifications", null, false, () -> {
                    dialog.dismiss();
                    runWorker(null, () -> setMutedAction(id, !muted), ignored -> refresh(), this::showError);
                });
        }
        if (!self && !group) {
            sheetRow(body, R.drawable.chat_block,
                blocked ? "Unblock contact" : "Block contact", null, !blocked, () -> {
                    dialog.dismiss();
                    runWorker(null, () -> setBlockedAction(id, !blocked), ignored -> refresh(), this::showError);
                });
        }
        sheetRow(body, R.drawable.chat_delete, "Clear history", null, true, () -> {
            dialog.dismiss();
            confirmSheet("Clear chat history",
                "Delete all messages in " + labelText + " on this device?",
                "Clear", true, () -> runWorker(null, () -> action("clear_chat", "target", id),
                    ignored -> refresh(), this::showError));
        });
        if (!self && !group) {
            sheetRow(body, R.drawable.chat_delete, "Delete contact", null, true, () -> {
                dialog.dismiss();
                confirmSheet("Delete contact", "Remove " + labelText + "?",
                    "Delete", true, () -> runWorker(null, () -> action("delete_contact", "target", id),
                        ignored -> refresh(), this::showError));
            });
        }
    }

    private void openCurrentThreadProfile() {
        if (peer.isEmpty()) return;
        if (isSelf(peer)) openMyProfilePage();
        else if (isGroup(peer)) openGroupDetails(peer);
        else openContactProfile(peer);
    }

    private void openMyProfilePage() {
        ProfileGroupScreens.openMyProfile(this, deviceId, myProfile, createProfileHost());
    }

    private void openContactProfile(String targetId) {
        ProfileGroupScreens.openContactProfile(
            this, targetId, conversationSummary(targetId), !peer.isEmpty(), peer, createProfileHost());
    }

    private void openGroupDetails(String groupId) {
        runWorker(null, () -> action("group_details", "group", groupId),
            details -> ProfileGroupScreens.openGroupDetails(this, groupId, details, createProfileHost()),
            this::showError);
    }

    private void openPrivacySettings() {
        SettingsSubScreens.openPrivacy(
            this, biometric, shareTyping, shareReceipts,
            blockedContacts.length(), reportsCount, createSettingsHost(), this::openBlockedContactsScreen);
    }

    private void openBlockedContactsScreen() {
        SettingsSubScreens.openBlockedContacts(this, blockedContacts, createSettingsHost());
    }

    private void openMoveChatsSheet() {
        PairingMediaScreens.openMoveOptions(this, hasLocalIdentity(), createPairingHost(), FILE_WORKER);
    }

    private void openSharedMediaPicker() {
        PairingMediaScreens.openSharedMediaPicker(this, inbox, createPairingHost());
    }

    private void openSharedMedia(String targetId) {
        PairingMediaScreens.openSharedMedia(
            this, targetId, conversationSummary(targetId), cache, savedAttachments,
            historyBefore, createPairingHost());
    }

    private void openFindInChat(String target) {
        PairingMediaScreens.openFindInChat(this, target, createPairingHost());
    }

    private void openNetworkDetailsSheet() {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        Dialog dialog = ChatChrome.bottomSheet(this, "Connection status", body);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(14), dp(14), dp(14));
        card.setBackground(SyzweftDesign.surface(this, SyzweftDesign.SURFACE_CARD, SyzweftDesign.RADIUS_MD));
        TextView state = new TextView(this);
        SyzweftDesign.applyText(state, SyzweftDesign.HEADING, SyzweftDesign.SEMIBOLD, SyzweftDesign.TEXT_PRIMARY, false);
        String headline = "offline".equals(lastNetworkMode) ? "Offline"
            : "direct".equals(lastNetworkMode) ? "Direct peer-to-peer"
            : "internet".equals(lastNetworkMode) ? "Connected · E2EE + relay" : "Connecting…";
        state.setText(headline);
        card.addView(state);

        TextView detail = new TextView(this);
        SyzweftDesign.applyText(detail, SyzweftDesign.SECONDARY, SyzweftDesign.REGULAR, SyzweftDesign.TEXT_SECONDARY, false);
        detail.setText(connectionDetail);
        detail.setPadding(0, dp(6), 0, 0);
        detail.setLineSpacing(dp(3), 1f);
        card.addView(detail);

        TextView tech = new TextView(this);
        SyzweftDesign.applyText(tech, SyzweftDesign.CAPTION, SyzweftDesign.MEDIUM, SyzweftDesign.TEXT_TERTIARY, true);
        tech.setText("Relay: " + (lastRelayUrl.isEmpty() ? "Default Syzweft relay" : lastRelayUrl)
            + " · Background key: " + (DeliveryKey.configured(this) ? "Active" : "Off"));
        tech.setPadding(0, dp(10), 0, 0);
        card.addView(tech);
        body.addView(card, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout spacer = new LinearLayout(this);
        spacer.setPadding(0, dp(10), 0, 0);
        body.addView(spacer);

        sheetRow(body, R.drawable.chat_clock, "Background delivery settings",
            "Manage battery optimization & background wakeups", false, () -> {
                dialog.dismiss();
                SettingsSubScreens.openBackgroundDelivery(this);
            });
    }

    private void startCall(String target, boolean video) {
        if (!open || mediaOpening || target == null || target.isEmpty() || isSelf(target)) return;
        JSONObject summary = conversationSummary(target);
        if (summary != null && summary.optBoolean("blocked")) {
            showFeedback("Unblock this contact before calling.");
            return;
        }
        conversationView.getComposer().cancelVoice();
        audio.stop();
        try {
            JSONObject options = new JSONObject()
                .put("mode", "call")
                .put("target", target)
                .put("video", video);
            if (summary != null) {
                options.put("label", summary.optString("label"));
                String av = summary.optString("avatar");
                if (!av.isEmpty()) options.put("avatar", av);
            }
            mediaOpening = true;
            startActivity(new Intent(this, MediaActivity.class).putExtra("options", options.toString()));
        } catch (Exception error) {
            mediaOpening = false;
            showError(error);
        }
    }

    private void setReplyDraft(JSONObject message, String preview) {
        if (peer.isEmpty() || message == null) return;
        replies.put(peer, new ReplyDraft(messageReference(message), preview));
        conversationView.setReplyPreview(preview);
        conversationView.getComposer().focusForInput();
    }

    private void clearReplyDraft() {
        if (peer.isEmpty()) return;
        replies.remove(peer);
        conversationView.setReplyPreview(null);
    }

    private void jumpTo(JSONObject hit) {
        if (hit == null) return;
        String target = hit.optString("target");
        if (!target.isEmpty() && !target.equals(peer)) {
            pickPeer(target);
        }
        historyBefore = hit.optInt("position") + 16;
        jumpTarget = referenceKey(hit.optJSONObject("target"));
        refresh();
    }

    private void mutateMessage(String conversation, JSONObject message, String type, String value) {
        if (conversation.isEmpty() || message == null) return;
        final JSONObject ref = messageReference(message);
        runWorker(null, () -> {
            JSONObject change = new JSONObject().put("type", type);
            if ("edit".equals(type)) change.put("text", value);
            if ("react".equals(type)) change.put("emoji", value == null ? JSONObject.NULL : value);
            return action(new JSONObject()
                .put("action", "mutate_message")
                .put("target", conversation)
                .put("message", ref)
                .put("change", change));
        }, ignored -> refresh(), this::showError);
    }

    private void retryQueuedMessage(String conversation, JSONObject message) {
        String msgId = message == null ? "" : message.optString("id");
        if (conversation.isEmpty() || msgId.isEmpty()) return;
        runWorker(null, () -> action("retry_message", "target", conversation, "id", msgId), ignored -> {
            showFeedback("Resend queued.");
            refresh();
        }, this::showError);
    }

    private void cancelQueuedMessage(String conversation, JSONObject message) {
        String msgId = message == null ? "" : message.optString("id");
        if (conversation.isEmpty() || msgId.isEmpty()) return;
        runWorker(null, () -> action("cancel_message", "target", conversation, "id", msgId), ignored -> {
            showFeedback("Cancelled pending message.");
            refresh();
        }, this::showError);
    }

    private void deleteLocalMessage(String conversation, JSONObject message) {
        String msgId = message == null ? "" : message.optString("id");
        if (conversation.isEmpty() || msgId.isEmpty()) return;
        String author = message.optString("author");
        runWorker(null, () -> {
            JSONObject req = new JSONObject()
                .put("action", "delete_local_message")
                .put("target", conversation)
                .put("id", msgId);
            if (!author.isEmpty()) req.put("author", author);
            return action(req);
        }, ignored -> {
            showFeedback("Message deleted on this device.");
            refresh();
        }, this::showError);
    }

    private void deleteLocalBatch(String conversation, List<JSONObject> msgs) {
        if (conversation.isEmpty() || msgs == null || msgs.isEmpty()) return;
        runWorker(null, () -> {
            for (JSONObject m : msgs) {
                String msgId = m.optString("id");
                if (msgId.isEmpty()) continue;
                String author = m.optString("author");
                JSONObject req = new JSONObject()
                    .put("action", "delete_local_message")
                    .put("target", conversation)
                    .put("id", msgId);
                if (!author.isEmpty()) req.put("author", author);
                NativeTransfer.chatAction(req.toString());
            }
            return new JSONObject();
        }, ignored -> {
            showFeedback("Removed " + msgs.size() + " message(s) on this device.");
            refresh();
        }, this::showError);
    }

    private void cancelTransfer(String transferId) {
        if (transferId == null || transferId.isEmpty()) return;
        runWorker(null, () -> action("cancel_transfer", "id", transferId),
            ignored -> refresh(), this::showError);
    }

    private void retryFailedTransfer(JSONObject failed) {
        if (failed == null) return;
        final String failedId = failed.optString("id");
        final String fileName = failed.optString("name");
        final String targetPeer = peer;
        JSONObject matchedMsg = null;
        for (int i = currentThreadMessages.length() - 1; i >= 0; i--) {
            JSONObject m = currentThreadMessages.optJSONObject(i);
            JSONObject att = m == null ? null : m.optJSONObject("attachment");
            if (att != null && fileName.equals(att.optString("name"))) {
                matchedMsg = m;
                break;
            }
        }
        final JSONObject candidate = matchedMsg;
        runWorker(null, () -> {
            if (!failedId.isEmpty()) {
                NativeTransfer.chatAction(new JSONObject().put("action", "cancel_transfer").put("id", failedId).toString());
            }
            if (candidate != null && !targetPeer.isEmpty()) {
                String msgId = candidate.optString("id");
                if (candidate.optBoolean("outgoing")) {
                    return action("retry_message", "target", targetPeer, "id", msgId);
                }
                if (isGroup(targetPeer)) {
                    return action("download_group", "group", targetPeer,
                        "author", candidate.optString("author"), "id", msgId);
                }
                return action("download", "peer", targetPeer, "id", msgId);
            }
            return new JSONObject();
        }, ignored -> {
            showFeedback(candidate != null ? "Retrying " + fileName + "…" : "Transfer dismissed.");
            refresh();
        }, this::showError);
    }

    private void publishTyping() {
        if (!open || peer.isEmpty() || !shareTyping || isSelf(peer) || isGroup(peer)) return;
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastTyping < 1800L) return;
        lastTyping = now;
        final String target = peer;
        WORKER.execute(() -> {
            try {
                NativeTransfer.chatAction(new JSONObject()
                    .put("action", "typing").put("target", target).toString());
            } catch (Exception ignored) {
                // Non-critical typing pulse.
            }
        });
    }

    private void markVisibleRead(int end) {
        JSONObject summary = conversationSummary(peer);
        if (!open || !foreground || !hasWindowFocus() || mediaOpening || historyBefore != null
                || !conversationView.isHistoryAtBottom() || markingRead
                || summary == null || summary.optInt("unread") == 0) {
            return;
        }
        final String target = peer;
        markingRead = true;
        WORKER.execute(() -> {
            try {
                NativeTransfer.chatAction(new JSONObject()
                    .put("action", "mark_read").put("target", target).put("through", end).toString());
            } catch (Exception ignored) {
                // Will retry on next visible refresh.
            } finally {
                runOnUiThread(() -> markingRead = false);
            }
        });
    }

    private void confirmSheet(String titleText, String bodyText, String confirmLabel,
            boolean danger, Runnable onConfirm) {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        Dialog dialog = ChatChrome.bottomSheet(this, titleText, body);

        TextView msg = new TextView(this);
        SyzweftDesign.applyText(msg, SyzweftDesign.SECONDARY, SyzweftDesign.REGULAR,
            SyzweftDesign.TEXT_SECONDARY, false);
        msg.setText(bodyText);
        msg.setLineSpacing(dp(3), 1f);
        msg.setPadding(0, 0, 0, dp(18));
        body.addView(msg);

        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        Button cancel = modalButton("Cancel", false, false, dialog::dismiss);
        btns.addView(cancel, new LinearLayout.LayoutParams(0, dp(SyzweftDesign.TOUCH_MIN), 1f));

        Button confirm = modalButton(confirmLabel, !danger, danger, () -> {
            dialog.dismiss();
            onConfirm.run();
        });
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, dp(SyzweftDesign.TOUCH_MIN), 1f);
        clp.setMarginStart(dp(10));
        btns.addView(confirm, clp);
        body.addView(btns);
    }

    private void editTextSheet(String titleText, String hint, String initial,
            String saveLabel, Consumer<String> onSave) {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        Dialog dialog = ChatChrome.bottomSheet(this, titleText, body);

        EditText input = new EditText(this);
        input.setHint(hint);
        input.setText(initial);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.setMaxLines(4);
        SyzweftDesign.applyText(input, SyzweftDesign.BODY, SyzweftDesign.REGULAR, SyzweftDesign.TEXT_PRIMARY, false);
        input.setHintTextColor(SyzweftDesign.TEXT_TERTIARY);
        input.setBackground(SyzweftDesign.surface(this, SyzweftDesign.SURFACE_ELEVATED, SyzweftDesign.RADIUS_SM));
        input.setPadding(dp(14), dp(12), dp(14), dp(12));
        body.addView(input, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setPadding(0, dp(16), 0, 0);
        Button cancel = modalButton("Cancel", false, false, dialog::dismiss);
        btns.addView(cancel, new LinearLayout.LayoutParams(0, dp(SyzweftDesign.TOUCH_MIN), 1f));

        Button save = modalButton(saveLabel, true, false, () -> {
            String value = input.getText().toString();
            dialog.dismiss();
            onSave.accept(value);
        });
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0, dp(SyzweftDesign.TOUCH_MIN), 1f);
        slp.setMarginStart(dp(10));
        btns.addView(save, slp);
        body.addView(btns);
        input.requestFocus();
    }

    private Button modalButton(String text, boolean primary, boolean danger, Runnable onClick) {
        Button btn = new Button(this);
        btn.setText(text);
        btn.setAllCaps(false);
        btn.setStateListAnimator(null);
        int fill = danger ? SyzweftDesign.STATE_ERROR
            : primary ? SyzweftDesign.CRIMSON : SyzweftDesign.SURFACE_ELEVATED;
        int txtColor = (primary || danger) ? SyzweftDesign.ON_CRIMSON : SyzweftDesign.TEXT_PRIMARY;
        SyzweftDesign.applyText(btn, SyzweftDesign.BODY, SyzweftDesign.SEMIBOLD, txtColor, false);
        btn.setBackground(SyzweftDesign.pressable(this, fill, SyzweftDesign.RADIUS_MD, primary || danger));
        SpringEngine.attachPress(btn);
        btn.setOnClickListener(v -> {
            SpringEngine.Haptics.tick(v);
            onClick.run();
        });
        return btn;
    }

    private void sheetRow(LinearLayout parent, int iconRes, String titleText,
            String subtitleText, boolean danger, Runnable action) {
        if (parent.getChildCount() > 0) {
            LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(-1, 1);
            hlp.setMarginStart(dp(52));
            parent.addView(SyzweftDesign.hairline(this), hlp);
        }
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(SyzweftDesign.TOUCH_MIN));
        row.setPadding(dp(4), dp(12), dp(4), dp(12));
        row.setBackground(SyzweftDesign.pressable(this, 0, SyzweftDesign.RADIUS_MD, false));
        SpringEngine.attachPress(row);

        ImageView ico = new ImageView(this);
        ico.setImageDrawable(SyzweftDesign.icon(this, iconRes,
            danger ? SyzweftDesign.STATE_ERROR : SyzweftDesign.TEXT_PRIMARY));
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(22), dp(22));
        ilp.setMarginStart(dp(8));
        ilp.setMarginEnd(dp(16));
        row.addView(ico, ilp);

        LinearLayout copy = new LinearLayout(this);
        copy.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(this);
        SyzweftDesign.applyText(title, SyzweftDesign.BODY, SyzweftDesign.SEMIBOLD,
            danger ? SyzweftDesign.STATE_ERROR : SyzweftDesign.TEXT_PRIMARY, false);
        title.setText(titleText);
        copy.addView(title);

        if (subtitleText != null && !subtitleText.isEmpty()) {
            TextView sub = new TextView(this);
            SyzweftDesign.applyText(sub, SyzweftDesign.CAPTION, SyzweftDesign.REGULAR,
                SyzweftDesign.TEXT_SECONDARY, false);
            sub.setText(subtitleText);
            sub.setPadding(0, dp(2), 0, 0);
            copy.addView(sub);
        }
        row.addView(copy, new LinearLayout.LayoutParams(0, -2, 1f));
        row.setOnClickListener(v -> {
            SpringEngine.Haptics.tick(v);
            action.run();
        });
        parent.addView(row, new LinearLayout.LayoutParams(-1, -2));
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (open && !peer.isEmpty()) {
            int width = rootFrame.getWidth() > 0 ? rootFrame.getWidth()
                : getResources().getDisplayMetrics().widthPixels;
            int action = ev.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                edgeArm = ev.getRawX() < dp(20);
                edgeDrag = false;
                edgeX = ev.getRawX();
                edgeY = ev.getRawY();
            } else if (action == MotionEvent.ACTION_MOVE && edgeArm) {
                float dx = ev.getRawX() - edgeX;
                float dy = ev.getRawY() - edgeY;
                if (!edgeDrag && dx > dp(14) && dx > Math.abs(dy) * 1.4f) {
                    edgeDrag = true;
                    homeController.setVisibility(View.VISIBLE);
                    SpringEngine.Haptics.gestureStart(conversationView);
                }
                if (edgeDrag) {
                    float tx = Math.max(0f, Math.min(width, dx));
                    conversationView.setTranslationX(tx);
                    float progress = tx / Math.max(1f, width);
                    homeController.setTranslationX(-(1f - progress) * width * 0.14f);
                    homeController.setAlpha(0.75f + 0.25f * progress);
                    return true;
                }
            } else if ((action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) && edgeArm) {
                boolean commit = edgeDrag && action == MotionEvent.ACTION_UP
                    && conversationView.getTranslationX() > width * 0.28f;
                edgeArm = false;
                edgeDrag = false;
                homeController.setAlpha(1f);
                homeController.setTranslationX(0f);
                if (commit) {
                    conversationView.setTranslationX(0f);
                    backToChats();
                    return true;
                } else if (conversationView.getTranslationX() > 0f) {
                    SpringEngine.animateTranslationX(conversationView, 0f, SpringEngine.SMOOTH, null);
                    if (!peer.isEmpty()) homeController.setVisibility(View.GONE);
                    return true;
                }
            }
        }
        return super.dispatchTouchEvent(ev);
    }

    private void registerThreadBack() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || threadBack != null) return;
        threadBack = this::backToChats;
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
            OnBackInvokedDispatcher.PRIORITY_DEFAULT, threadBack);
    }

    private void unregisterThreadBack() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || threadBack == null) return;
        getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(threadBack);
        threadBack = null;
    }

    @Override
    public void onBackPressed() {
        if (open && !peer.isEmpty()) {
            backToChats();
            return;
        }
        if (open && homeController.isOnSettingsTab()) {
            homeController.exitSettingsTab();
            return;
        }
        super.onBackPressed();
    }

    private JSONObject action(String type, String... values) throws Exception {
        JSONObject req = new JSONObject().put("action", type);
        for (int i = 0; i < values.length; i += 2) {
            req.put(values[i], values[i + 1]);
        }
        return action(req);
    }

    private JSONObject action(JSONObject req) throws Exception {
        String raw = NativeTransfer.chatAction(req.toString());
        if (raw == null || raw.isEmpty() || "null".equals(raw)) return new JSONObject();
        if (raw.startsWith("[")) return new JSONObject().put("items", new JSONArray(raw));
        return new JSONObject(raw);
    }

    private JSONObject setBlockedAction(String peerId, boolean block) throws Exception {
        return action(new JSONObject()
            .put("action", "set_blocked").put("peer", peerId).put("blocked", block));
    }

    private JSONObject setMutedAction(String target, boolean mute) throws Exception {
        return action(new JSONObject()
            .put("action", "set_muted").put("target", target).put("muted", mute));
    }

    private boolean isOsOnline() {
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        return cm != null && cm.getActiveNetwork() != null;
    }

    private String chatState() {
        return new File(getFilesDir(), "transfer-state").getAbsolutePath();
    }

    private boolean isSelf(String id) {
        return id != null && !id.isEmpty() && id.equals(deviceId);
    }

    private boolean isGroup(String id) {
        JSONObject summary = conversationSummary(id);
        return summary != null && summary.has("members");
    }

    private JSONObject conversationSummary(String target) {
        if (target == null) return null;
        for (JSONObject item : inbox) {
            if (target.equals(item.optString("id"))) return item;
        }
        return null;
    }

    private void displayContact(JSONObject item, String key) {
        if (item == null) return;
        String id = item.optString(key);
        if (id.length() != 64 || !item.optString("label").equals("Device " + id.substring(0, 8))) return;
        try {
            item.put("label", "Contact " + String.format(
                Locale.ROOT, "%06d", Long.parseLong(id.substring(0, 8), 16) % 1000000L));
        } catch (org.json.JSONException ignored) {
            // Preserve short ID fallback.
        }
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

    private static String referenceKey(JSONObject ref) {
        if (ref == null) return "";
        return ref.optString("author") + ":" + ref.optString("id");
    }

    private void copyText(String label, String text, String feedback) {
        ClipboardManager cm = getSystemService(ClipboardManager.class);
        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText(label, text));
        showFeedback(feedback);
    }

    private void showFeedback(String message) {
        if (message == null || message.trim().isEmpty()) return;
        if (!open) {
            unlockScreen.showError(message);
            return;
        }
        handler.removeCallbacks(hideToast);
        toastText.setTextColor(SyzweftDesign.TEXT_PRIMARY);
        toastText.setText(message);
        toastBanner.setAlpha(0f);
        toastBanner.setTranslationY(-dp(8));
        toastBanner.setVisibility(View.VISIBLE);
        toastBanner.animate().alpha(1f).translationY(0f).setDuration(180).start();
        handler.postDelayed(hideToast, 2600L);
    }

    private void showError(Throwable error) {
        String msg = error == null ? "Unexpected error"
            : (error.getMessage() == null || error.getMessage().trim().isEmpty()
                ? error.getClass().getSimpleName() : error.getMessage());
        if (!open) {
            unlockScreen.showError(msg);
            return;
        }
        handler.removeCallbacks(hideToast);
        toastText.setTextColor(SyzweftDesign.STATE_ERROR);
        toastText.setText(msg);
        toastBanner.setAlpha(0f);
        toastBanner.setTranslationY(-dp(8));
        toastBanner.setVisibility(View.VISIBLE);
        toastBanner.animate().alpha(1f).translationY(0f).setDuration(180).start();
        handler.postDelayed(hideToast, 3400L);
    }

    private void dismissToast() {
        if (toastBanner == null || toastBanner.getVisibility() != View.VISIBLE) return;
        toastBanner.animate().alpha(0f).translationY(-dp(6)).setDuration(150)
            .withEndAction(() -> toastBanner.setVisibility(View.GONE)).start();
    }

    private interface Task {
        JSONObject run() throws Exception;
    }

    private void runWorker(ExecutorService exec, Task task,
            Consumer<JSONObject> onSuccess, Consumer<Exception> onError) {
        ExecutorService pool = exec == null ? WORKER : exec;
        pool.execute(() -> {
            try {
                JSONObject res = task.run();
                runOnUiThread(() -> {
                    if (!isDestroyed()) onSuccess.accept(res == null ? new JSONObject() : res);
                });
            } catch (Exception | LinkageError err) {
                Exception wrapped = err instanceof Exception
                    ? (Exception) err : new IllegalStateException(err);
                runOnUiThread(() -> {
                    if (!isDestroyed()) onError.accept(wrapped);
                });
            }
        });
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
