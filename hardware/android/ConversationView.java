package dev.syzweft.signingtest;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.res.Configuration;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.text.TextUtils;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;

/**
 * Modular AMOLED conversation screen hosting header, progressive-disclosure security/connection
 * drawer, multi-select action bar, edge-state banners, R4 transfer telemetry strip, recycled
 * ListView thread stream, scroll-to-latest pill, contextual action sheet, and MessageComposerView.
 */
final class ConversationView extends LinearLayout implements ThreadAdapter.Host {
    private static final String[] REACTIONS = { "👍", "❤️", "😂", "😮", "😢", "🙏" };

    interface Host {
        void onBackToChats();
        void onOpenProfile();
        void onStartCall(boolean video);
        void onOpenChatMenu(View anchor);
        void onOpenReply(JSONObject message, String messageLabel);
        void onClearReply();
        void onJumpToQuote(JSONObject quote);
        void onLoadLatest();
        void onLoadEarlier(int earlierEnd);
        void onMutateMessage(JSONObject message, String type, String value);
        void onResendQueued(JSONObject message);
        void onCancelQueued(JSONObject message);
        void onDeleteLocalMessage(JSONObject message);
        void onDeleteLocalBatch(List<JSONObject> messages);
        void onReportMessage(String target, String label);
        void onSaveAttachment(String peer, String author, String msgId, String fileName);
        void onCancelTransfer(String transferId);
        void onRetryFailedTransfer(JSONObject failedTransfer);
        void onRequestUnblock();
        void onSend(String text, List<MessageComposerView.PendingAttachment> attachments);
        void onPickAttachment();
        void onTyping(String text);
        boolean onCheckMicPermission();
        void onFeedback(String message);
        void onMarkVisibleRead(int end);
        void onOpenEditSheet(String initialText, java.util.function.Consumer<String> onSave);
        void onConfirmSheet(String title, String body, String confirmLabel, boolean danger, Runnable onConfirm);
        Dialog onCreateBottomSheet(String title, LinearLayout body);
    }

    private final Activity activity;
    private final Host host;
    private final ThreadAdapter adapter;
    private final MessageComposerView composerView;

    private final FrameLayout headerSlot;
    private final LinearLayout normalHeader;
    private final LinearLayout profileCluster;
    private final FrameLayout avatarWrap;
    private final TextView titleView;
    private final TextView subtitleView;
    private final TextView typingView;
    private final LinearLayout mediaRow;

    private final LinearLayout multiSelectBar;
    private final TextView selectCountView;
    private final ImageButton selectReplyBtn;
    private final ImageButton selectCopyBtn;

    private final LinearLayout networkBanner;
    private final View networkBannerDot;
    private final TextView networkBannerText;
    private final LinearLayout transferList;

    private final FrameLayout threadStage;
    private final ThreadListView history;
    private final ImageButton scrollLatest;
    private final android.widget.ScrollView emptyScroll;
    private final ImageView emptyIcon;
    private final TextView emptyTitle;
    private final TextView emptyBody;
    private final LinearLayout noteActions;
    private final LinearLayout loadingState;

    private final Map<String, JSONObject> selectedMessages = new LinkedHashMap<>();
    private final Map<String, String> selectedLabels = new LinkedHashMap<>();

    private ObjectAnimator typingPulse;
    private String peer = "";
    private String deviceId = "";
    private String networkMode = "connecting";
    private boolean directOnly;
    private String relayUrl = "";
    private boolean shareTyping = true;
    private boolean shareReceipts = true;
    private boolean isSelf;
    private boolean isGroup;
    private boolean active = true;
    private boolean blocked;
    private String displayedSignature = "";
    private boolean viewingOlderPage;
    private String highlightedRef = "";
    private long highlightUntil;
    private boolean loadingEarlier;
    private boolean initialLoading;
    private int lastConversationEnd;
    private int scrollToLatestShown = -1;
    private final Map<String, ReadingPosition> readingPositions = new LinkedHashMap<>();

    private static final class ReadingPosition {
        final String key;
        final int offset;
        final Integer before;
        ReadingPosition(String key, int offset, Integer before) {
            this.key = key;
            this.offset = offset;
            this.before = before;
        }
    }

    private ReadingPosition visibleAnchor(Integer before) {
        int index = history.getFirstVisiblePosition();
        if (history.getChildCount() == 0 || index < 0 || index >= adapter.getCount()) return null;
        return new ReadingPosition(adapter.getItem(index).stableKey, history.getChildAt(0).getTop() - history.getPaddingTop(), before);
    }

    void rememberPosition(Integer before) {
        if (peer.isEmpty()) return;
        ReadingPosition anchor = visibleAnchor(before);
        if (anchor != null && (before != null || history.canScrollVertically(1))) readingPositions.put(peer, anchor);
        else readingPositions.remove(peer);
    }

    Integer savedPage(String target) {
        ReadingPosition saved = readingPositions.get(target);
        return saved == null ? null : saved.before;
    }

    void forgetPositions() {
        readingPositions.clear();
    }

    ConversationView(Activity activity, Host host, MediaCache cache, InlineAudioPlayer audio, Executor worker) {
        super(activity);
        this.activity = activity;
        this.host = host;

        setOrientation(VERTICAL);
        setBackgroundColor(SyzweftDesign.BG_AMOLED);

        // Header slot (normal header + multi-select bar)
        headerSlot = new FrameLayout(activity);
        headerSlot.setBackgroundColor(SyzweftDesign.BG_AMOLED);
        addView(headerSlot, new LayoutParams(-1, -2));

        normalHeader = new LinearLayout(activity);
        normalHeader.setId(R.id.szw_thread_header);
        normalHeader.setOrientation(HORIZONTAL);
        normalHeader.setGravity(Gravity.CENTER_VERTICAL);
        normalHeader.setPadding(dp(4), dp(4), dp(4), dp(4));
        normalHeader.setMinimumHeight(dp(56));
        headerSlot.addView(normalHeader, new FrameLayout.LayoutParams(-1, -2));

        ImageButton backBtn = headerIconButton(R.drawable.chat_back, "Back to chats", SyzweftDesign.TEXT_PRIMARY, v -> host.onBackToChats());
        normalHeader.addView(backBtn);

        profileCluster = new LinearLayout(activity);
        profileCluster.setOrientation(HORIZONTAL);
        profileCluster.setGravity(Gravity.CENTER_VERTICAL);
        profileCluster.setBackground(SyzweftDesign.pressable(activity, Color.TRANSPARENT, SyzweftDesign.RADIUS_AVATAR, false));
        profileCluster.setPadding(dp(4), dp(4), dp(6), dp(4));
        profileCluster.setContentDescription("View profile");
        SpringEngine.attachPress(profileCluster);
        profileCluster.setOnClickListener(v -> {
            SpringEngine.Haptics.tick(v);
            host.onOpenProfile();
        });

        avatarWrap = new FrameLayout(activity);
        profileCluster.addView(avatarWrap, new LayoutParams(dp(40), dp(40)));

        LinearLayout titleCol = new LinearLayout(activity);
        titleCol.setOrientation(VERTICAL);
        titleCol.setGravity(Gravity.CENTER_VERTICAL);
        titleCol.setPadding(dp(10), 0, dp(4), 0);

        titleView = new TextView(activity);
        titleView.setId(R.id.szw_thread_title);
        SyzweftDesign.applyText(titleView, SyzweftDesign.HEADING, SyzweftDesign.BOLD, SyzweftDesign.TEXT_PRIMARY, false);
        titleView.setLetterSpacing(-0.015f);
        titleView.setMaxLines(2);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        titleCol.addView(titleView);

        subtitleView = new TextView(activity);
        SyzweftDesign.applyText(subtitleView, SyzweftDesign.CAPTION, SyzweftDesign.REGULAR, SyzweftDesign.TEXT_SECONDARY, false);
        subtitleView.setSingleLine(true);
        subtitleView.setEllipsize(TextUtils.TruncateAt.END);
        subtitleView.setPadding(0, dp(2), 0, 0);
        titleCol.addView(subtitleView);

        typingView = new TextView(activity);
        SyzweftDesign.applyText(typingView, SyzweftDesign.CAPTION, SyzweftDesign.SEMIBOLD, SyzweftDesign.ACCENT_BRIGHT, false);
        typingView.setSingleLine(true);
        typingView.setEllipsize(TextUtils.TruncateAt.END);
        typingView.setPadding(0, dp(2), 0, 0);
        typingView.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
        typingView.setVisibility(GONE);
        titleCol.addView(typingView);

        profileCluster.addView(titleCol, new LayoutParams(0, -2, 1));
        normalHeader.addView(profileCluster, new LayoutParams(0, -2, 1));

        mediaRow = new LinearLayout(activity);
        mediaRow.setOrientation(HORIZONTAL);
        mediaRow.setGravity(Gravity.CENTER_VERTICAL);
        layoutCallButtons(getResources().getConfiguration());
        normalHeader.addView(mediaRow, new LayoutParams(-2, -2));

        normalHeader.addView(headerIconButton(R.drawable.chat_more, "Chat options", SyzweftDesign.TEXT_PRIMARY, host::onOpenChatMenu));

        // Multi-select bar
        multiSelectBar = new LinearLayout(activity);
        multiSelectBar.setOrientation(HORIZONTAL);
        multiSelectBar.setGravity(Gravity.CENTER_VERTICAL);
        multiSelectBar.setBackgroundColor(SyzweftDesign.SURFACE_SUBTLE);
        multiSelectBar.setPadding(dp(4), dp(4), dp(4), dp(4));
        multiSelectBar.setMinimumHeight(dp(56));
        multiSelectBar.setVisibility(GONE);
        headerSlot.addView(multiSelectBar, new FrameLayout.LayoutParams(-1, -2));

        multiSelectBar.addView(headerIconButton(R.drawable.chat_close, "Clear selection", SyzweftDesign.TEXT_PRIMARY, v -> clearSelection()));
        selectCountView = new TextView(activity);
        SyzweftDesign.applyText(selectCountView, SyzweftDesign.HEADING, SyzweftDesign.SEMIBOLD, SyzweftDesign.TEXT_PRIMARY, true);
        selectCountView.setPadding(dp(8), 0, dp(8), 0);
        multiSelectBar.addView(selectCountView, new LayoutParams(0, -2, 1));
        selectReplyBtn = headerIconButton(R.drawable.chat_reply, "Reply", SyzweftDesign.TEXT_PRIMARY, v -> {
            if (selectedMessages.size() == 1) {
                String k = selectedMessages.keySet().iterator().next();
                JSONObject m = selectedMessages.get(k);
                String lbl = selectedLabels.get(k);
                clearSelection();
                host.onOpenReply(m, lbl);
            }
        });
        multiSelectBar.addView(selectReplyBtn);
        selectCopyBtn = headerIconButton(R.drawable.chat_copy, "Copy", SyzweftDesign.TEXT_PRIMARY, v -> copySelectedMessages());
        multiSelectBar.addView(selectCopyBtn);
        multiSelectBar.addView(headerIconButton(R.drawable.chat_delete, "Delete", SyzweftDesign.STATE_ERROR, v -> deleteSelectedMessages()));

        addView(SyzweftDesign.hairline(activity));

        // Offline / queued banner
        networkBanner = new LinearLayout(activity);
        networkBanner.setOrientation(HORIZONTAL);
        networkBanner.setGravity(Gravity.CENTER_VERTICAL);
        networkBanner.setBackgroundColor(SyzweftDesign.SURFACE_SUBTLE);
        networkBanner.setPadding(dp(16), dp(8), dp(16), dp(8));
        networkBanner.setVisibility(GONE);
        networkBannerDot = new View(activity);
        LayoutParams ndLp = new LayoutParams(dp(7), dp(7));
        ndLp.setMarginEnd(dp(8));
        networkBanner.addView(networkBannerDot, ndLp);
        networkBannerText = new TextView(activity);
        SyzweftDesign.applyText(networkBannerText, SyzweftDesign.CAPTION, SyzweftDesign.MEDIUM, SyzweftDesign.TEXT_SECONDARY, false);
        networkBanner.addView(networkBannerText, new LayoutParams(0, -2, 1));
        networkBanner.setOnClickListener(v -> {
            SpringEngine.Haptics.tick(v);
            openSecurityDisclosureSheet();
        });
        addView(networkBanner, new LayoutParams(-1, -2));

        // Transfer telemetry strip
        transferList = new LinearLayout(activity);
        transferList.setId(R.id.szw_transfer_bar);
        transferList.setOrientation(VERTICAL);
        transferList.setVisibility(GONE);
        addView(transferList, new LayoutParams(-1, -2));

        // Thread stage
        threadStage = new FrameLayout(activity);
        threadStage.setBackgroundColor(SyzweftDesign.BG_AMOLED);
        threadStage.setClipChildren(true);
        addView(threadStage, new LayoutParams(-1, 0, 1));

        adapter = new ThreadAdapter(activity, this, cache, audio);
        history = new ThreadListView(activity);
        SpringEngine.animateList(history);
        history.setId(R.id.szw_thread_list);
        history.setContentDescription("Message history");
        history.setDivider(null);
        history.setStackFromBottom(true);
        history.setClipToPadding(false);
        history.setBackgroundColor(SyzweftDesign.BG_AMOLED);
        history.setPadding(0, dp(8), 0, dp(12));
        history.setAdapter(adapter);
        threadStage.addView(history, new FrameLayout.LayoutParams(-1, -1));

        // Empty chat state
        LinearLayout emptyState = new LinearLayout(activity);
        emptyState.setOrientation(VERTICAL);
        emptyState.setGravity(Gravity.CENTER);
        emptyState.setPadding(dp(22), dp(10), dp(22), dp(10));
        FrameLayout emptyBadge = new FrameLayout(activity);
        emptyBadge.setBackground(SyzweftDesign.surface(activity, SyzweftDesign.SURFACE_CARD, SyzweftDesign.RADIUS_LG));
        emptyIcon = new ImageView(activity);
        emptyIcon.setImageDrawable(SyzweftDesign.icon(activity, R.drawable.chat_lock, SyzweftDesign.ACCENT_BRIGHT));
        emptyBadge.addView(emptyIcon, new FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER));
        emptyState.addView(emptyBadge, new LayoutParams(dp(56), dp(56)));
        emptyTitle = new TextView(activity);
        SyzweftDesign.applyText(emptyTitle, SyzweftDesign.HEADING, SyzweftDesign.BOLD, SyzweftDesign.TEXT_PRIMARY, false);
        emptyTitle.setGravity(Gravity.CENTER);
        emptyTitle.setPadding(0, dp(14), 0, dp(6));
        emptyState.addView(emptyTitle);
        emptyBody = new TextView(activity);
        SyzweftDesign.applyText(emptyBody, SyzweftDesign.SECONDARY, SyzweftDesign.REGULAR, SyzweftDesign.TEXT_SECONDARY, false);
        emptyBody.setGravity(Gravity.CENTER);
        emptyState.addView(emptyBody);
        noteActions = new LinearLayout(activity);
        noteActions.setPadding(0, dp(12), 0, 0);
        noteActions.addView(ChatChrome.quickAction(activity, R.drawable.chat_edit, "Write a note",
            () -> getComposer().focusForInput()), new LayoutParams(dp(108), -2));
        noteActions.addView(ChatChrome.quickAction(activity, R.drawable.chat_attach, "Add a file",
            host::onPickAttachment), new LayoutParams(dp(108), -2));
        emptyState.addView(noteActions, new LayoutParams(-2, -2));
        emptyScroll = new android.widget.ScrollView(activity);
        emptyScroll.setFillViewport(true);
        emptyScroll.setVisibility(GONE);
        emptyScroll.addView(emptyState, new FrameLayout.LayoutParams(-1, -2));
        threadStage.addView(emptyScroll, new FrameLayout.LayoutParams(-1, -1));
        // Give the composer room when a keyboard or file preview is visible.
        emptyScroll.addOnLayoutChangeListener((v, l, t, r, b, oldL, oldT, oldR, oldB) -> {
            emptyBadge.setVisibility(b - t < dp(264) ? GONE : VISIBLE);
            noteActions.setVisibility(isSelf && b - t >= dp(202) ? VISIBLE : GONE);
        });

        // Initial loading state
        loadingState = new LinearLayout(activity);
        loadingState.setOrientation(VERTICAL);
        loadingState.setGravity(Gravity.CENTER);
        loadingState.setVisibility(GONE);
        ProgressBar spinner = new ProgressBar(activity);
        spinner.setIndeterminateTintList(ColorStateList.valueOf(SyzweftDesign.ACCENT_BRIGHT));
        loadingState.addView(spinner, new LayoutParams(dp(28), dp(28)));
        TextView loadingLbl = new TextView(activity);
        SyzweftDesign.applyText(loadingLbl, SyzweftDesign.CAPTION, SyzweftDesign.MEDIUM, SyzweftDesign.TEXT_SECONDARY, false);
        loadingLbl.setText("Opening encrypted conversation…");
        loadingLbl.setPadding(0, dp(10), 0, 0);
        loadingState.addView(loadingLbl);
        threadStage.addView(loadingState, new FrameLayout.LayoutParams(-1, -1));

        // Scroll to latest pill
        scrollLatest = new ImageButton(activity);
        scrollLatest.setId(R.id.szw_scroll_latest);
        scrollLatest.setImageDrawable(SyzweftDesign.icon(activity, R.drawable.chat_arrow_down, SyzweftDesign.TEXT_PRIMARY));
        scrollLatest.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        scrollLatest.setContentDescription("Scroll to latest messages");
        scrollLatest.setBackground(SyzweftDesign.pressable(activity, SyzweftDesign.SURFACE_ELEVATED, SyzweftDesign.RADIUS_FULL, false));
        scrollLatest.setVisibility(GONE);
        SpringEngine.attachPress(scrollLatest);
        scrollLatest.setOnClickListener(v -> {
            SpringEngine.Haptics.tick(v);
            if (viewingOlderPage) {
                host.onLoadLatest();
            } else if (adapter.getCount() > 0) {
                history.smoothScrollToPosition(adapter.getCount() - 1);
            }
            hideScrollLatest();
        });
        FrameLayout.LayoutParams slLp = new FrameLayout.LayoutParams(dp(44), dp(44), Gravity.BOTTOM | Gravity.END);
        slLp.setMargins(dp(16), dp(16), dp(16), dp(16));
        threadStage.addView(scrollLatest, slLp);

        // Register scroll tracking only after the scroll-to-latest pill exists so the immediate
        // onScroll callback fired by setOnScrollListener cannot dereference a null pill.
        history.setOnScrollListener(new AbsListView.OnScrollListener() {
            @Override public void onScrollStateChanged(AbsListView view, int scrollState) {}
            @Override public void onScroll(AbsListView view, int first, int visible, int total) {
                syncScrollLatest();
            }
        });

        // Composer
        composerView = new MessageComposerView(activity, new MessageComposerView.Host() {
            @Override public void onSend(String text, List<MessageComposerView.PendingAttachment> attachments) {
                host.onSend(text, attachments);
            }
            @Override public void onPickAttachment() { host.onPickAttachment(); }
            @Override public void onTyping(String text) { host.onTyping(text); }
            @Override public void onCancelReply() { host.onClearReply(); }
            @Override public void onRequestUnblock() { host.onRequestUnblock(); }
            @Override public boolean onCheckMicPermission() { return host.onCheckMicPermission(); }
            @Override public void onFeedback(String message) { host.onFeedback(message); }
            @Override public String activePeer() { return peer; }
        }, worker);
        addView(composerView, new LayoutParams(-1, -2));
    }

    private ImageButton headerIconButton(int iconRes, String desc, int tint, OnClickListener onClick) {
        ImageButton btn = new ImageButton(activity);
        btn.setImageDrawable(SyzweftDesign.icon(activity, iconRes, tint));
        btn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        btn.setContentDescription(desc);
        btn.setBackground(SyzweftDesign.pressable(activity, Color.TRANSPARENT, SyzweftDesign.RADIUS_FULL, false));
        SpringEngine.attachPress(btn);
        btn.setOnClickListener(v -> {
            SpringEngine.Haptics.tick(v);
            onClick.onClick(v);
        });
        btn.setLayoutParams(new LayoutParams(dp(SyzweftDesign.TOUCH_MIN), dp(SyzweftDesign.TOUCH_MIN)));
        return btn;
    }

    void openThread(String nextPeer, String deviceId, boolean isSelf, boolean isGroup,
            String displayName, JSONObject summary, String draftText, String replyPreview,
            boolean shareTyping, boolean shareReceipts) {
        this.peer = nextPeer == null ? "" : nextPeer;
        this.deviceId = deviceId == null ? "" : deviceId;
        this.isSelf = isSelf;
        this.isGroup = isGroup;
        this.shareTyping = shareTyping;
        this.shareReceipts = shareReceipts;
        this.active = true;
        this.displayedSignature = "";
        this.viewingOlderPage = false;
        this.highlightedRef = "";
        this.loadingEarlier = false;
        this.initialLoading = true;
        clearSelection();
        composerView.clearAttachments();
        composerView.setText(draftText);
        composerView.setSendEnabled(true);
        composerView.setReplyPreview(replyPreview);
        adapter.clear();
        emptyScroll.setVisibility(GONE);
        loadingState.setVisibility(VISIBLE);
        hideScrollLatest();
        updateHeader(displayName, summary);
        updateTyping(null);
        updateAccess(summary);
    }

    void closeThread() {
        composerView.cancelVoice();
        composerView.hideKeyboard();
        composerView.clearAttachments();
        clearSelection();
        updateTyping(null);
        peer = "";
        displayedSignature = "";
        adapter.clear();
        hideScrollLatest();
    }

    void updateSnapshot(String network, boolean directOnly, String relayUrl,
            JSONArray activeTransfers, JSONArray failedTransfers, JSONObject summary,
            boolean shareTyping, boolean shareReceipts) {
        this.networkMode = network == null ? "connecting" : network;
        this.directOnly = directOnly;
        this.relayUrl = relayUrl == null ? "" : relayUrl;
        this.shareTyping = shareTyping;
        this.shareReceipts = shareReceipts;
        String current = titleView.getText().toString();
        updateHeader(summary == null || isSelf ? current : summary.optString("label", current), summary);
        updateAccess(summary);
        updateNetworkState();
        renderTransfers(activeTransfers, failedTransfers);
    }

    void updateHeader(String displayName, JSONObject summary) {
        this.blocked = summary != null && summary.optBoolean("blocked");
        String display = displayName == null || displayName.isEmpty() ? (isSelf ? "You" : peer) : displayName;
        titleView.setText(display);
        profileCluster.setContentDescription(display + (isGroup ? ", group info" : ", view profile"));

        avatarWrap.removeAllViews();
        String avatarUri = summary != null ? summary.optString("avatar") : "";
        avatarWrap.addView(SyzweftDesign.avatar(activity, display, peer, avatarUri, 40, SyzweftDesign.RADIUS_AVATAR, isSelf));

        String sub;
        int subColor = SyzweftDesign.TEXT_SECONDARY;
        if (blocked) {
            sub = "Blocked contact";
            subColor = SyzweftDesign.STATE_ERROR;
        } else if (isSelf) {
            sub = "Saved locally";
        } else if (isGroup) {
            int members = summary == null ? 0 : summary.optInt("members");
            sub = members > 0 ? members + " members" : "Encrypted group";
        } else {
            String handle = summary == null ? "" : summary.optString("handle").trim();
            String bio = summary == null ? "" : summary.optString("bio").trim();
            sub = !handle.isEmpty() ? handle : !bio.isEmpty() ? bio : "End-to-end encrypted";
        }
        subtitleView.setTextColor(subColor);
        subtitleView.setText(sub);
        mediaRow.setVisibility(active && !blocked && !isSelf ? VISIBLE : GONE);
    }

    private void updateAccess(JSONObject summary) {
        if (summary != null) {
            this.blocked = summary.optBoolean("blocked");
        }
        String name = summary == null ? titleView.getText().toString() : summary.optString("label", "this contact");
        composerView.setAccessState(active, blocked, name);
        mediaRow.setVisibility(active && !blocked && !isSelf ? VISIBLE : GONE);
    }

    private void updateNetworkState() {
        boolean online = isOsOnline();
        int dotColor;
        String detailBanner = null;
        if (!online) {
            dotColor = SyzweftDesign.STATE_INFO;
            detailBanner = "Offline · Messages are queued on this device.";
        } else if ("direct".equals(networkMode)) {
            dotColor = SyzweftDesign.STATE_SUCCESS;
        } else if ("internet".equals(networkMode)) {
            dotColor = SyzweftDesign.STATE_SUCCESS;
        } else {
            dotColor = SyzweftDesign.STATE_WARNING;
            detailBanner = "Connecting… Messages will send automatically.";
        }
        if (!isSelf && detailBanner != null) {
            networkBannerDot.setBackground(SyzweftDesign.surface(activity, dotColor, SyzweftDesign.RADIUS_FULL));
            networkBannerText.setText(detailBanner);
            networkBanner.setVisibility(VISIBLE);
        } else {
            networkBanner.setVisibility(GONE);
        }
    }

    private boolean isOsOnline() {
        try {
            ConnectivityManager cm = activity.getSystemService(ConnectivityManager.class);
            if (cm == null) return true;
            Network net = cm.getActiveNetwork();
            if (net == null) return false;
            NetworkCapabilities caps = cm.getNetworkCapabilities(net);
            return caps != null && (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                || caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                || caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET));
        } catch (RuntimeException e) {
            return true;
        }
    }

    void updateTyping(JSONArray names) {
        int count = shareTyping && names != null ? names.length() : 0;
        String text = "";
        if (count == 1) text = names.optString(0) + " is typing…";
        else if (count == 2) text = names.optString(0) + " and " + names.optString(1) + " are typing…";
        else if (count > 2) text = count + " people are typing…";
        subtitleView.setVisibility(count == 0 ? VISIBLE : GONE);
        if (!text.contentEquals(typingView.getText())) typingView.setText(text);
        if (count == 0) {
            if (typingPulse != null) {
                typingPulse.cancel();
                typingPulse = null;
            }
            typingView.setAlpha(1f);
            typingView.setVisibility(GONE);
        } else if (typingView.getVisibility() != VISIBLE) {
            typingView.setVisibility(VISIBLE);
            if (ValueAnimator.areAnimatorsEnabled()) {
                typingPulse = ObjectAnimator.ofFloat(typingView, View.ALPHA, 1f, 0.45f);
                typingPulse.setDuration(680);
                typingPulse.setRepeatMode(ValueAnimator.REVERSE);
                typingPulse.setRepeatCount(ValueAnimator.INFINITE);
                typingPulse.start();
            }
        }
    }

    boolean hasMessage(String ref) {
        return adapter.findPositionByRef(ref) >= 0;
    }

    void renderConversation(
            JSONObject response,
            JSONArray calls,
            Set<String> savedAttachments,
            Integer historyBefore,
            int historyLimit,
            String jumpTarget,
            boolean forceScroll) {
        initialLoading = false;
        loadingState.setVisibility(GONE);
        loadingEarlier = false;

        active = response.optBoolean("active", true);
        if (response.has("blocked")) blocked = response.optBoolean("blocked");
        updateTyping(response.optJSONArray("typing"));
        updateAccess(null);

        JSONArray items = response.optJSONArray("messages");
        if (items == null) return;
        int end = response.optInt("end", response.optInt("total"));
        boolean appended = end > lastConversationEnd;
        lastConversationEnd = end;

        // A refresh may arrive immediately after a tap. Keep the highlight across
        // polls without replaying the scroll, even if delivery receipts change.
        long now = android.os.SystemClock.uptimeMillis();
        if (!jumpTarget.isEmpty()) {
            highlightedRef = jumpTarget;
            highlightUntil = now + 1100;
        } else if (now >= highlightUntil || viewingOlderPage != (historyBefore != null)) {
            highlightedRef = "";
        }
        JSONObject quotes = response.optJSONObject("quotes");
        String sig = items.toString() + quotes + shareReceipts
            + (calls == null ? "" : calls.toString()) + active + savedAttachments.size()
            + selectedMessages.keySet().toString() + highlightedRef + (historyBefore != null);

        if (jumpTarget.isEmpty() && sig.equals(displayedSignature)) {
            host.onMarkVisibleRead(end);
            return;
        }
        boolean firstRender = displayedSignature.isEmpty();
        boolean returningToLatest = viewingOlderPage && historyBefore == null;
        boolean scrollToEnd = firstRender || forceScroll || returningToLatest || !history.canScrollVertically(1);
        ReadingPosition anchor = firstRender ? readingPositions.remove(peer) : scrollToEnd ? null : visibleAnchor(historyBefore);
        displayedSignature = sig;

        List<JSONObject> merged = new ArrayList<>(items.length() + 4);
        for (int i = 0; i < items.length(); i++) {
            JSONObject m = items.optJSONObject(i);
            if (m != null) merged.add(m);
        }

        boolean hasEarlier = end > items.length();
        viewingOlderPage = historyBefore != null;
        long minT = hasEarlier && items.length() > 0 ? items.optJSONObject(0).optLong("time") : 0L;
        long maxT = viewingOlderPage && items.length() > 0 ? items.optJSONObject(items.length() - 1).optLong("time") : Long.MAX_VALUE;
        if (calls != null) {
            for (int i = calls.length() - 1; i >= 0; i--) {
                JSONObject ev = calls.optJSONObject(i);
                if (ev == null) continue;
                long at = ev.optLong("time");
                if (!peer.equals(ev.optString("target")) || at < minT || at > maxT) continue;
                int idx = merged.size();
                while (idx > 0 && merged.get(idx - 1).optLong("time") > at) idx--;
                merged.add(idx, ev);
            }
        }

        adapter.setItems(peer, deviceId, isSelf, isGroup, active, shareReceipts,
            highlightedRef, quotes, savedAttachments, merged,
            viewingOlderPage, hasEarlier, false, end - items.length());

        if (merged.isEmpty()) {
            noteActions.setVisibility(isSelf && threadStage.getHeight() >= dp(202) ? VISIBLE : GONE);
            emptyIcon.setImageDrawable(SyzweftDesign.icon(activity,
                isSelf ? R.drawable.chat_bookmark : R.drawable.chat_lock, SyzweftDesign.ACCENT_BRIGHT));
            emptyTitle.setText(isSelf ? "Notes to self" : "No messages yet");
            emptyBody.setText(isSelf
                ? "Encrypted notes, photos, and files saved only on this device."
                : "End-to-end encrypted between your devices. Say hello or attach a file.");
            emptyScroll.setVisibility(VISIBLE);
        } else {
            emptyScroll.setVisibility(GONE);
        }

        int focusPos = adapter.findPositionByRef(jumpTarget);
        if (!jumpTarget.isEmpty() && focusPos < 0) host.onFeedback("Original message unavailable.");
        int savedPos = anchor == null ? -1 : adapter.findPositionByKey(anchor.key);
        if (focusPos >= 0) {
            history.setSelectionFromTop(focusPos, history.getHeight() / 3);
        } else if (savedPos >= 0) {
            history.setSelectionFromTop(savedPos, anchor.offset);
        } else if (adapter.getCount() > 0) {
            history.setSelection(adapter.getCount() - 1);
        }

        final String viewedPeer = peer;
        history.post(() -> {
            if (viewedPeer.equals(peer)) {
                if (appended && !firstRender && scrollToEnd && !viewingOlderPage && displayedSignature.equals(sig)) {
                    int last = adapter.getCount() - 1;
                    View row = history.getChildAt(last - history.getFirstVisiblePosition());
                    if (row != null && last >= 0 && adapter.getItem(last).stableKey.startsWith("msg:")) {
                        ChatChrome.reveal(row, 9);
                    }
                }
                host.onMarkVisibleRead(end);
                syncScrollLatest();
            }
        });
    }

    private void renderTransfers(JSONArray activeTransfers, JSONArray failedTransfers) {
        transferList.removeAllViews();
        int activeLen = activeTransfers == null ? 0 : activeTransfers.length();
        int failedLen = failedTransfers == null ? 0 : failedTransfers.length();
        if (activeLen == 0 && failedLen == 0) {
            transferList.setVisibility(GONE);
            return;
        }
        transferList.setVisibility(VISIBLE);

        for (int i = 0; i < activeLen; i++) {
            JSONObject job = activeTransfers.optJSONObject(i);
            if (job == null) continue;
            transferList.addView(buildActiveTransferCard(job));
        }
        for (int i = 0; i < failedLen; i++) {
            JSONObject job = failedTransfers.optJSONObject(i);
            if (job == null) continue;
            transferList.addView(buildFailedTransferCard(job));
        }
    }

    private LinearLayout buildActiveTransferCard(JSONObject job) {
        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(VERTICAL);
        card.setBackground(SyzweftDesign.surface(activity, SyzweftDesign.SURFACE_CARD, SyzweftDesign.RADIUS_AVATAR));
        card.setPadding(dp(12), dp(10), dp(12), dp(10));
        LayoutParams clp = new LayoutParams(-1, -2);
        clp.setMargins(dp(16), dp(6), dp(16), dp(2));
        card.setLayoutParams(clp);

        LinearLayout top = new LinearLayout(activity);
        top.setOrientation(HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout info = new LinearLayout(activity);
        info.setOrientation(VERTICAL);
        String phase = job.optString("phase", "Transferring");
        String name = job.optString("name", "File");
        long bytes = job.optLong("bytes");
        long total = job.optLong("total");
        int pct = total > 0 ? (int) Math.min(100, Math.round((bytes * 100.0) / total)) : 0;

        TextView head = new TextView(activity);
        SyzweftDesign.applyText(head, SyzweftDesign.SECONDARY, SyzweftDesign.SEMIBOLD, SyzweftDesign.TEXT_PRIMARY, false);
        head.setSingleLine(true);
        head.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        head.setText(phase + " · " + name);
        info.addView(head);

        StringBuilder sub = new StringBuilder();
        if (total > 0) {
            sub.append(Formatter.formatFileSize(activity, bytes))
                .append(" / ")
                .append(Formatter.formatFileSize(activity, total))
                .append(" · ")
                .append(pct).append("%");
        } else {
            sub.append(Formatter.formatFileSize(activity, bytes));
        }
        boolean hasBps = job.has("bytes_per_sec") && !job.isNull("bytes_per_sec");
        long bps = hasBps ? job.optLong("bytes_per_sec", -1) : -1;
        if (bps == 0) {
            sub.append(" · Stalled · waiting for peer");
        } else if (bps > 0) {
            sub.append(" · ").append(Formatter.formatFileSize(activity, bps)).append("/s");
            if (job.has("eta_secs") && !job.isNull("eta_secs")) {
                long eta = job.optLong("eta_secs");
                sub.append(" · ~").append(formatEta(eta)).append(" left");
            }
        }
        long resumed = job.optLong("resumed_bytes", 0);
        if (resumed > 0) {
            sub.append(" · Resumed from ").append(Formatter.formatFileSize(activity, resumed));
        }

        TextView detail = new TextView(activity);
        SyzweftDesign.applyText(detail, SyzweftDesign.MICRO, SyzweftDesign.MEDIUM,
            bps == 0 ? SyzweftDesign.STATE_WARNING : SyzweftDesign.TEXT_SECONDARY, true);
        detail.setText(sub.toString());
        detail.setPadding(0, dp(2), 0, 0);
        info.addView(detail);
        top.addView(info, new LayoutParams(0, -2, 1));

        String id = job.optString("id");
        TextView cancel = new TextView(activity);
        cancel.setId(R.id.szw_transfer_cancel);
        cancel.setText("Cancel");
        cancel.setContentDescription("Cancel transfer");
        cancel.setGravity(Gravity.CENTER);
        cancel.setMinHeight(dp(34));
        cancel.setPadding(dp(12), dp(6), dp(12), dp(6));
        SyzweftDesign.applyText(cancel, SyzweftDesign.CAPTION, SyzweftDesign.SEMIBOLD,
            SyzweftDesign.TEXT_PRIMARY, false);
        cancel.setBackground(SyzweftDesign.pressable(activity, SyzweftDesign.SURFACE_ELEVATED, SyzweftDesign.RADIUS_SM, false));
        SpringEngine.attachPress(cancel);
        cancel.setOnClickListener(v -> {
            SpringEngine.Haptics.click(v);
            host.onCancelTransfer(id);
        });
        LayoutParams cancelLp = new LayoutParams(-2, -2);
        cancelLp.setMarginStart(dp(8));
        top.addView(cancel, cancelLp);
        card.addView(top);

        ProgressBar bar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        bar.setProgress(pct);
        bar.setIndeterminate(total <= 0);
        bar.setProgressTintList(ColorStateList.valueOf(SyzweftDesign.ACCENT_BRIGHT));
        bar.setProgressBackgroundTintList(ColorStateList.valueOf(SyzweftDesign.SURFACE_HIGH));
        LayoutParams barLp = new LayoutParams(-1, dp(3));
        barLp.topMargin = dp(8);
        card.addView(bar, barLp);
        return card;
    }

    private LinearLayout buildFailedTransferCard(JSONObject job) {
        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setBackground(SyzweftDesign.surface(activity, SyzweftDesign.ACCENT_WASH, SyzweftDesign.RADIUS_AVATAR));
        card.setPadding(dp(12), dp(10), dp(10), dp(10));
        LayoutParams clp = new LayoutParams(-1, -2);
        clp.setMargins(dp(16), dp(6), dp(16), dp(2));
        card.setLayoutParams(clp);

        ImageView errIcon = new ImageView(activity);
        errIcon.setImageDrawable(SyzweftDesign.icon(activity, R.drawable.chat_error, SyzweftDesign.STATE_ERROR));
        LayoutParams eiLp = new LayoutParams(dp(18), dp(18));
        eiLp.setMarginEnd(dp(10));
        card.addView(errIcon, eiLp);

        LinearLayout info = new LinearLayout(activity);
        info.setOrientation(VERTICAL);
        TextView head = new TextView(activity);
        SyzweftDesign.applyText(head, SyzweftDesign.SECONDARY, SyzweftDesign.SEMIBOLD, SyzweftDesign.ON_BUBBLE, false);
        head.setSingleLine(true);
        head.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        head.setText(job.optString("name", "Transfer failed"));
        info.addView(head);
        TextView errText = new TextView(activity);
        SyzweftDesign.applyText(errText, SyzweftDesign.MICRO, SyzweftDesign.REGULAR, SyzweftDesign.ON_BUBBLE_MUTED, true);
        String msg = job.optString("error", "Sender unavailable");
        if (job.optBoolean("resumable") && job.optLong("resumed_bytes") > 0) {
            msg += " · Resumable";
        }
        errText.setText(msg);
        info.addView(errText);
        card.addView(info, new LayoutParams(0, -2, 1));

        TextView retryBtn = new TextView(activity);
        retryBtn.setText(job.optBoolean("resumable") ? "Resume" : "Retry");
        retryBtn.setGravity(Gravity.CENTER);
        retryBtn.setMinHeight(dp(34));
        retryBtn.setPadding(dp(10), dp(4), dp(10), dp(4));
        SyzweftDesign.applyText(retryBtn, SyzweftDesign.CAPTION, SyzweftDesign.SEMIBOLD, SyzweftDesign.ACTION_INK, false);
        retryBtn.setBackground(SyzweftDesign.pressable(activity, SyzweftDesign.ACCENT, SyzweftDesign.RADIUS_SM, true));
        SpringEngine.attachPress(retryBtn);
        retryBtn.setOnClickListener(v -> {
            SpringEngine.Haptics.tick(v);
            host.onRetryFailedTransfer(job);
        });
        card.addView(retryBtn);

        ImageButton dismiss = new ImageButton(activity);
        dismiss.setImageDrawable(SyzweftDesign.icon(activity, R.drawable.chat_close, SyzweftDesign.ON_BUBBLE_MUTED));
        dismiss.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        dismiss.setContentDescription("Dismiss failed transfer");
        dismiss.setBackground(SyzweftDesign.pressable(activity, 0, SyzweftDesign.RADIUS_FULL, false));
        SpringEngine.attachPress(dismiss);
        dismiss.setOnClickListener(v -> {
            SpringEngine.Haptics.tick(v);
            host.onCancelTransfer(job.optString("id"));
        });
        LayoutParams dlp = new LayoutParams(dp(36), dp(36));
        dlp.setMarginStart(dp(4));
        card.addView(dismiss, dlp);
        return card;
    }

    @Override protected void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        layoutCallButtons(config);
    }

    private void layoutCallButtons(Configuration config) {
        mediaRow.removeAllViews();
        if (config.screenWidthDp / config.fontScale < 480) {
            mediaRow.addView(headerIconButton(R.drawable.chat_phone, "Call", SyzweftDesign.TEXT_PRIMARY, v -> openCallChoices()));
        } else {
            mediaRow.addView(headerIconButton(R.drawable.chat_phone, "Voice call", SyzweftDesign.TEXT_PRIMARY, v -> host.onStartCall(false)));
            mediaRow.addView(headerIconButton(R.drawable.chat_video, "Video call", SyzweftDesign.TEXT_PRIMARY, v -> host.onStartCall(true)));
        }
    }

    private void openCallChoices() {
        final String target = peer;
        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(VERTICAL);
        Dialog dialog = host.onCreateBottomSheet("Call " + titleView.getText(), body);
        for (boolean video : new boolean[]{false, true}) {
            addSheetAction(body, video ? R.drawable.chat_video : R.drawable.chat_phone,
                video ? "Video call" : "Voice call", null, false, () -> {
                    dialog.dismiss();
                    if (target.equals(peer) && active && !blocked && !isSelf) host.onStartCall(video);
                });
        }
    }

    void openSecurityDisclosureSheet() {
        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(VERTICAL);
        host.onCreateBottomSheet("Security & connection", body);

        String summaryHeadline;
        String summaryBody;
        if (!isOsOnline()) {
            summaryHeadline = "Offline — messages queued safely";
            summaryBody = "Your device has no active network connection. Messages and files are sealed on your device and delivered automatically once online.";
        } else if ("direct".equals(networkMode)) {
            summaryHeadline = "Direct local connections only";
            summaryBody = "Relay is disabled. Syzweft connects directly to peers on reachable local addresses.";
        } else if ("internet".equals(networkMode)) {
            summaryHeadline = "Connected via encrypted tunnel";
            summaryBody = "Messages are end-to-end encrypted before leaving your device. Relays only route sealed packets when peers cannot connect directly.";
        } else {
            summaryHeadline = "Connecting to network…";
            summaryBody = "Establishing an encrypted peer or relay route. Pending messages stay queued on this device until delivered.";
        }

        LinearLayout summaryCard = new LinearLayout(activity);
        summaryCard.setOrientation(VERTICAL);
        summaryCard.setBackground(SyzweftDesign.surface(activity, SyzweftDesign.SURFACE_ELEVATED, SyzweftDesign.RADIUS_MD));
        summaryCard.setPadding(dp(14), dp(12), dp(14), dp(12));
        TextView h = new TextView(activity);
        SyzweftDesign.applyText(h, SyzweftDesign.BODY, SyzweftDesign.SEMIBOLD, SyzweftDesign.TEXT_PRIMARY, false);
        h.setText(summaryHeadline);
        summaryCard.addView(h);
        TextView b = new TextView(activity);
        SyzweftDesign.applyText(b, SyzweftDesign.SECONDARY, SyzweftDesign.REGULAR, SyzweftDesign.TEXT_SECONDARY, false);
        b.setText(summaryBody);
        b.setPadding(0, dp(4), 0, 0);
        summaryCard.addView(b);
        body.addView(summaryCard);

        // Progressive disclosure toggle for technical cryptography & device identifiers
        LinearLayout techBlock = new LinearLayout(activity);
        techBlock.setOrientation(VERTICAL);
        techBlock.setVisibility(GONE);
        techBlock.setBackground(SyzweftDesign.surface(activity, SyzweftDesign.BG_AMOLED, SyzweftDesign.RADIUS_MD));
        techBlock.setPadding(dp(14), dp(12), dp(14), dp(12));
        LayoutParams tbLp = new LayoutParams(-1, -2);
        tbLp.topMargin = dp(10);
        techBlock.setLayoutParams(tbLp);

        addTechRow(techBlock, "Key exchange", "Hybrid X25519 + ML-KEM post-quantum");
        addTechRow(techBlock, "Local vault", "XChaCha20-Poly1305 encrypted storage");
        addTechRow(techBlock, "Transport", directOnly ? "Direct P2P only" : ("QUIC + Relay (" + (relayUrl.isEmpty() ? "default" : relayUrl) + ")"));
        addTechRow(techBlock, "Read receipts", shareReceipts ? "Enabled" : "Disabled");
        addTechRow(techBlock, "Typing indicators", shareTyping ? "Enabled" : "Disabled");
        addTechRow(techBlock, isGroup ? "Group ID" : "Peer Device ID", peer);

        TextView toggleBtn = new TextView(activity);
        SyzweftDesign.applyText(toggleBtn, SyzweftDesign.SECONDARY, SyzweftDesign.SEMIBOLD, SyzweftDesign.ACCENT_BRIGHT, false);
        toggleBtn.setText("Show technical details");
        toggleBtn.setGravity(Gravity.CENTER_VERTICAL);
        toggleBtn.setMinHeight(dp(48));
        toggleBtn.setPadding(dp(4), dp(10), dp(4), dp(4));
        SpringEngine.attachPress(toggleBtn);
        toggleBtn.setOnClickListener(v -> {
            SpringEngine.Haptics.tick(v);
            boolean show = techBlock.getVisibility() != VISIBLE;
            techBlock.setVisibility(show ? VISIBLE : GONE);
            toggleBtn.setText(show ? "Hide technical details" : "Show technical details");
        });
        body.addView(toggleBtn);
        body.addView(techBlock);
    }

    private void addTechRow(LinearLayout parent, String label, String value) {
        TextView k = new TextView(activity);
        SyzweftDesign.applyText(k, SyzweftDesign.CAPTION, SyzweftDesign.SEMIBOLD, SyzweftDesign.TEXT_TERTIARY, false);
        k.setText(label);
        k.setPadding(0, dp(6), 0, dp(2));
        parent.addView(k);

        TextView v = new TextView(activity);
        SyzweftDesign.applyText(v, SyzweftDesign.CAPTION, SyzweftDesign.REGULAR, SyzweftDesign.TEXT_PRIMARY, true);
        v.setTypeface(SyzweftDesign.MONO);
        v.setTextIsSelectable(true);
        v.setText(value);
        parent.addView(v);
    }

    private void openMessageSheetInternal(JSONObject message, String messageLabel) {
        final String selectedPeer = peer;
        boolean outgoing = message.optBoolean("outgoing");
        int delivered = message.optInt("delivered_count");
        boolean pending = !isSelf && outgoing && (isGroup ? delivered == 0 : !message.optBoolean("delivered"));

        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(VERTICAL);
        Dialog dialog = host.onCreateBottomSheet("Message options", body);

        if (pending) {
            TextView info = new TextView(activity);
            SyzweftDesign.applyText(info, SyzweftDesign.SECONDARY, SyzweftDesign.REGULAR, SyzweftDesign.TEXT_SECONDARY, false);
            String relay = message.optString("relay_status");
            info.setText("paused".equals(relay) ? "Upload paused. Retry to resume."
                : "queued".equals(relay) && message.optJSONObject("attachment") != null ? "File uploaded and queued. You can go offline."
                : "queued".equals(relay) ? "Encrypted and queued on the server for up to 7 days. You can go offline."
                : relay.isEmpty() ? "Queued on this device. Syzweft will retry automatically."
                : "Not delivered. Try sending again.");
            info.setPadding(dp(10), 0, dp(10), dp(12));
            body.addView(info);
        }

        // Quick reaction bar (preserving wire allowlist)
        LinearLayout reactBar = new LinearLayout(activity);
        reactBar.setOrientation(HORIZONTAL);
        reactBar.setPadding(0, dp(2), 0, dp(12));
        String currentReaction = myReaction(message);
        for (int i = 0; i < REACTIONS.length; i++) {
            String emoji = REACTIONS[i];
            boolean mine = emoji.equals(currentReaction);
            TextView chip = new TextView(activity);
            chip.setText(emoji);
            chip.setTextSize(20);
            chip.setGravity(Gravity.CENTER);
            chip.setMinHeight(dp(48));
            chip.setBackground(SyzweftDesign.pressable(activity,
                mine ? SyzweftDesign.ACCENT_WASH : SyzweftDesign.SURFACE_ELEVATED,
                SyzweftDesign.RADIUS_MD, false));
            SpringEngine.attachPress(chip);
            chip.setOnClickListener(v -> {
                SpringEngine.Haptics.click(v);
                dialog.dismiss();
                if (selectedPeer.equals(peer)) {
                    host.onMutateMessage(message, "react", mine ? null : emoji);
                }
            });
            LayoutParams lp = new LayoutParams(0, dp(48), 1);
            if (i > 0) lp.setMarginStart(dp(6));
            reactBar.addView(chip, lp);
        }
        body.addView(reactBar);

        addSheetAction(body, R.drawable.chat_reply, "Reply", "Quote this message", false, () -> {
            dialog.dismiss();
            if (selectedPeer.equals(peer)) host.onOpenReply(message, messageLabel);
        });
        if (!messageLabel.trim().isEmpty()) {
            addSheetAction(body, R.drawable.chat_copy, "Copy text", null, false, () -> {
                dialog.dismiss();
                ClipboardManager cm = activity.getSystemService(ClipboardManager.class);
                if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Message", messageLabel));
                host.onFeedback("Message copied.");
            });
        }
        addSheetAction(body, R.drawable.chat_check, "Select", "Select one or more messages", false, () -> {
            dialog.dismiss();
            String key = "msg:" + messageAuthor(message) + ":" + message.optString("id");
            toggleSelectionInternal(key, message, messageLabel);
        });
        if (outgoing && pending && !isSelf && !"queued".equals(message.optString("relay_status"))) {
            addSheetAction(body, R.drawable.chat_retry, "Resend now", "Retry delivery right away", false, () -> {
                dialog.dismiss();
                host.onResendQueued(message);
            });
            addSheetAction(body, R.drawable.chat_close, "Cancel sending", "Remove queued message before delivery", true, () -> {
                dialog.dismiss();
                host.onCancelQueued(message);
            });
        }
        if (outgoing && message.optJSONObject("attachment") == null) {
            addSheetAction(body, R.drawable.chat_edit, "Edit message", "Update text", false, () -> {
                dialog.dismiss();
                if (!selectedPeer.equals(peer)) return;
                host.onOpenEditSheet(messageLabel, revised -> {
                    if (!revised.trim().isEmpty() && !revised.equals(messageLabel)) {
                        host.onMutateMessage(message, "edit", revised);
                    }
                });
            });
        }
        addSheetAction(body, R.drawable.chat_delete, "Delete for me", "Remove from this device only", true, () -> {
            dialog.dismiss();
            if (selectedPeer.equals(peer)) host.onDeleteLocalMessage(message);
        });
        if (outgoing && !isSelf) {
            addSheetAction(body, R.drawable.chat_delete, "Delete for everyone", "Withdraw for all participants", true, () -> {
                dialog.dismiss();
                if (!selectedPeer.equals(peer)) return;
                host.onConfirmSheet("Delete for everyone?",
                    "This message will be replaced with a deleted notice for participants.",
                    "Delete", true, () -> host.onMutateMessage(message, "delete", null));
            });
        }
        if (!outgoing && !isSelf) {
            String authorLabel = message.optString("author_label");
            if (authorLabel.isEmpty()) authorLabel = titleView.getText().toString();
            String reportTarget = isGroup ? message.optString("author") : selectedPeer;
            String lbl = authorLabel;
            if (!reportTarget.isEmpty()) {
                addSheetAction(body, R.drawable.chat_flag, "Report message", "Flag abuse and optionally block", true, () -> {
                    dialog.dismiss();
                    host.onReportMessage(reportTarget, lbl);
                });
            }
        }
    }

    private void addSheetAction(LinearLayout body, int iconRes, String title, String subtitle, boolean danger, Runnable onClick) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(10), dp(12), dp(10), dp(12));
        row.setMinimumHeight(dp(SyzweftDesign.TOUCH_MIN));
        row.setBackground(SyzweftDesign.pressable(activity, Color.TRANSPARENT, SyzweftDesign.RADIUS_SM, false));
        SpringEngine.attachPress(row);

        int tint = danger ? SyzweftDesign.STATE_ERROR : SyzweftDesign.TEXT_PRIMARY;
        ImageView icon = new ImageView(activity);
        icon.setImageDrawable(SyzweftDesign.icon(activity, iconRes, tint));
        LayoutParams ilp = new LayoutParams(dp(20), dp(20));
        ilp.setMarginEnd(dp(14));
        row.addView(icon, ilp);

        LinearLayout copy = new LinearLayout(activity);
        copy.setOrientation(VERTICAL);
        TextView t = new TextView(activity);
        SyzweftDesign.applyText(t, SyzweftDesign.BODY, SyzweftDesign.MEDIUM, tint, false);
        t.setText(title);
        copy.addView(t);
        if (subtitle != null && !subtitle.isEmpty()) {
            TextView s = new TextView(activity);
            SyzweftDesign.applyText(s, SyzweftDesign.CAPTION, SyzweftDesign.REGULAR, SyzweftDesign.TEXT_SECONDARY, false);
            s.setText(subtitle);
            s.setPadding(0, dp(2), 0, 0);
            copy.addView(s);
        }
        row.addView(copy, new LayoutParams(0, -2, 1));
        row.setOnClickListener(v -> {
            SpringEngine.Haptics.click(v);
            onClick.run();
        });
        body.addView(row, new LayoutParams(-1, -2));
    }

    private void toggleSelectionInternal(String key, JSONObject message, String label) {
        if (selectedMessages.containsKey(key)) {
            selectedMessages.remove(key);
            selectedLabels.remove(key);
        } else {
            selectedMessages.put(key, message);
            selectedLabels.put(key, label == null ? "" : label);
        }
        syncMultiSelectBar();
        displayedSignature = ""; // Trigger rebind of selection tint
    }

    void clearSelection() {
        if (selectedMessages.isEmpty()) return;
        selectedMessages.clear();
        selectedLabels.clear();
        syncMultiSelectBar();
        displayedSignature = "";
    }

    private void syncMultiSelectBar() {
        int count = selectedMessages.size();
        if (count == 0) {
            multiSelectBar.setVisibility(GONE);
            normalHeader.setVisibility(VISIBLE);
        } else {
            normalHeader.setVisibility(GONE);
            multiSelectBar.setVisibility(VISIBLE);
            selectCountView.setText(count + " selected");
            selectReplyBtn.setVisibility(count == 1 && active && !blocked ? VISIBLE : GONE);
            boolean hasText = false;
            for (String l : selectedLabels.values()) {
                if (l != null && !l.trim().isEmpty()) { hasText = true; break; }
            }
            selectCopyBtn.setVisibility(hasText ? VISIBLE : GONE);
        }
    }

    private void copySelectedMessages() {
        StringBuilder sb = new StringBuilder();
        for (String l : selectedLabels.values()) {
            if (l != null && !l.trim().isEmpty()) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(l);
            }
        }
        if (sb.length() > 0) {
            ClipboardManager cm = activity.getSystemService(ClipboardManager.class);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Messages", sb.toString()));
            host.onFeedback(selectedMessages.size() == 1 ? "Message copied." : "Messages copied.");
        }
        clearSelection();
    }

    private void deleteSelectedMessages() {
        List<JSONObject> targets = new ArrayList<>(selectedMessages.values());
        clearSelection();
        if (!targets.isEmpty()) {
            host.onDeleteLocalBatch(targets);
        }
    }

    private void syncScrollLatest() {
        boolean show = !peer.isEmpty() && adapter.getCount() > 0 && (viewingOlderPage || history.canScrollVertically(1));
        int state = show ? 1 : 0;
        if (state == scrollToLatestShown) return;
        scrollToLatestShown = state;
        if (show) {
            scrollLatest.setVisibility(VISIBLE);
            if (ValueAnimator.areAnimatorsEnabled()) {
                scrollLatest.setScaleX(0.8f);
                scrollLatest.setScaleY(0.8f);
                scrollLatest.setAlpha(0f);
                SpringEngine.animateScale(scrollLatest, 1f, SpringEngine.GENTLE, null);
                scrollLatest.animate().alpha(1f).setDuration(150).start();
            }
        } else {
            hideScrollLatest();
        }
    }

    private void hideScrollLatest() {
        scrollToLatestShown = 0;
        scrollLatest.animate().cancel();
        scrollLatest.setVisibility(GONE);
    }

    // Finger-tracked IME animation delegation
    boolean isAtBottomBeforeIme() {
        return adapter.getCount() == 0 || !history.canScrollVertically(1);
    }

    void applyImeProgressTranslation(float translationY, boolean wasAtBottom) {
        composerView.setTranslationY(translationY);
        scrollLatest.setTranslationY(translationY);
        history.setTranslationY(wasAtBottom ? translationY : 0f);
    }

    void resetImeTransforms(boolean wasAtBottom) {
        composerView.setTranslationY(0f);
        scrollLatest.setTranslationY(0f);
        history.setTranslationY(0f);
        if (wasAtBottom && adapter.getCount() > 0) {
            history.setSelection(adapter.getCount() - 1);
        }
    }

    MessageComposerView getComposer() {
        return composerView;
    }

    void setReplyPreview(String text) {
        composerView.setReplyPreview(text);
    }

    void cleanup() {
        composerView.cancelVoice();
        if (typingPulse != null) {
            typingPulse.cancel();
            typingPulse = null;
        }
    }

    boolean isHistoryAtBottom() {
        return !history.canScrollVertically(1);
    }

    int getHistoryCount() {
        return adapter.getCount();
    }

    void scrollToBottomNow() {
        if (adapter.getCount() > 0) history.setSelection(adapter.getCount() - 1);
    }

    // ThreadAdapter.Host implementation
    @Override public void onLoadLatest() { host.onLoadLatest(); }
    @Override public void onLoadEarlier(int earlierEnd) {
        loadingEarlier = true;
        host.onLoadEarlier(earlierEnd);
    }
    @Override public void onCallEventTap(boolean video) { host.onStartCall(video); }
    @Override public void onJumpToQuote(JSONObject quote) { host.onJumpToQuote(quote); }
    @Override public void onOpenMessageSheet(JSONObject message, String messageLabel) {
        openMessageSheetInternal(message, messageLabel);
    }
    @Override public void onConfirmDeleteLocal(JSONObject message) {
        host.onConfirmSheet("Delete message?", "Remove this deleted placeholder from your device.",
            "Delete", true, () -> host.onDeleteLocalMessage(message));
    }
    @Override public void onSwipeReply(JSONObject message, String messageLabel) {
        host.onOpenReply(message, messageLabel);
    }
    @Override public void onReact(JSONObject message, String emoji) {
        host.onMutateMessage(message, "react", emoji);
    }
    @Override public void onSaveAttachment(String p, String a, String id, String name) {
        host.onSaveAttachment(p, a, id, name);
    }
    @Override public void onToggleSelect(String key, JSONObject msg, String label) {
        toggleSelectionInternal(key, msg, label);
    }
    @Override public boolean isMultiSelectActive() { return !selectedMessages.isEmpty(); }
    @Override public boolean isSelected(String key) { return selectedMessages.containsKey(key); }

    private String messageAuthor(JSONObject message) {
        if (message.has("author") && !message.isNull("author")) return message.optString("author");
        return message.optBoolean("outgoing") ? deviceId : peer;
    }

    private String myReaction(JSONObject message) {
        JSONObject marks = message.optJSONObject("marks");
        JSONObject reactions = marks == null ? null : marks.optJSONObject("reactions");
        JSONObject mine = reactions == null ? null : reactions.optJSONObject(deviceId);
        return mine == null || mine.isNull("emoji") ? "" : mine.optString("emoji");
    }

    private static String formatEta(long secs) {
        if (secs < 60) return secs + "s";
        long mins = secs / 60;
        long rem = secs % 60;
        return mins + "m " + rem + "s";
    }

    private int dp(int n) {
        return SyzweftDesign.dp(activity, n);
    }

    /** Bottom-pinned ListView preserving scroll position during IME/multiline resize. */
    private final class ThreadListView extends ListView {
        private boolean pin;

        ThreadListView(Context context) {
            super(context);
        }

        @Override protected void onSizeChanged(int w, int h, int oldW, int oldH) {
            if (oldH > 0 && h != oldH && getCount() > 0 && getLastVisiblePosition() == getCount() - 1) {
                View last = getChildAt(getChildCount() - 1);
                pin = last != null && last.getBottom() <= oldH + dp(6);
            }
            super.onSizeChanged(w, h, oldW, oldH);
        }

        @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
            super.onLayout(changed, l, t, r, b);
            if (pin) {
                pin = false;
                if (getCount() > 0) setSelection(getCount() - 1);
            }
        }
    }
}
