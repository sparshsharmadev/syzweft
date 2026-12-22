package dev.syzweft.signingtest;

import android.app.Activity;
import android.content.Context;
import android.content.res.Configuration;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Rebuilt Android Home screen: strong header typography, borderless 48dp squircle avatars,
 * compact conversation rows without full-width separators, underlined conversation tabs,
 * dedicated Call History tab, navigable flat-grouped Settings screen, and understated 3-tab
 * bottom navigation bar without Material pill bloat.
 */
final class HomeController extends LinearLayout {
    static final int TAB_CHATS = 0;
    static final int TAB_CALLS = 1;
    static final int TAB_SETTINGS = 2;

    interface Host {
        void onPickConversation(String id);
        void onLongPressConversation(JSONObject summary);
        void onStartCallFromHistory(String target, boolean video);
        void onOpenMyProfile();
        void onOpenNewChatMenu(View anchor);
        void onShareInvite();
        void onOpenPairDialog(String preset);
        void onOpenNetworkDetails();
        void onCancelTransfer(String transferId);
        void onRetryFailedTransfer(JSONObject failed);
        void onOpenPrivacySettings();
        void onOpenNotificationSettings();
        void onOpenDeliverySettings();
        void onOpenSharedMediaHub();
        void onOpenBlockedContacts();
        void onOpenMoveChats();
        void onBackupChats();
        void onAccount();
        void onDesktop();
        void onOpenFileTools();
        void onCopyDeviceId();
        void onLockSession();
    }

    private final Activity activity;
    private final Host host;

    private final FrameLayout myAvatarWrap;
    private final TextView titleView;
    private final LinearLayout netChip;
    private final View netDot;
    private final TextView netLabel;
    private final ImageButton newChatBtn;

    private final LinearLayout transferStrip;
    private final LinearLayout searchFilterHost;
    private final EditText searchInput;
    private final LinearLayout directory;
    private final TextView directoryName, directoryDetail, directoryAction;
    private int lookupVersion;
    private Runnable scheduledLookup;
    private final LinearLayout filterBar;
    private final View filterIndicator;
    private final TextView[] filterChips = new TextView[3];

    private final FrameLayout stage;
    private final ListView listView;
    private final HomeListAdapter listAdapter;
    private final ScrollView onboardingScroll;
    private final LinearLayout emptyFilterBox;
    private final ImageView emptyFilterIcon;
    private final TextView emptyFilterTitle;
    private final TextView emptyFilterBody;
    private final ScrollView settingsScroll;
    private final LinearLayout settingsBody;

    private final View navIndicator;
    private float downX, downY;
    private boolean swipeCandidate, swiping;
    private final LinearLayout navChats;
    private final ImageView navChatsIco;
    private final View navChatsDot;
    private final LinearLayout navCalls;
    private final ImageView navCallsIco;
    private final LinearLayout navSettings;
    private final ImageView navSettingsIco;

    private int activeTab = TAB_CHATS;
    private int callFilter; // 0 = All, 1 = Missed, 2 = Video
    private int chatFilter; // 0 = All, 1 = Unread, 2 = Groups
    private int previousNonSettingsTab = TAB_CHATS;

    private String deviceId = "";
    private JSONObject myProfile = new JSONObject();
    private List<JSONObject> inbox = new ArrayList<>();
    private JSONArray calls = new JSONArray();
    private JSONArray blockedContacts = new JSONArray();
    private int reportsCount;
    private java.util.Map<String, String> drafts = java.util.Collections.emptyMap();

    HomeController(Activity activity, Host host) {
        super(activity);
        this.activity = activity;
        this.host = host;

        setOrientation(VERTICAL);
        setBackgroundColor(SyzweftDesign.BG_AMOLED);

        // Top Bar
        LinearLayout topBar = new LinearLayout(activity);
        topBar.setOrientation(HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setBackgroundColor(SyzweftDesign.BG_AMOLED);
        int topInset = dp(activity.getResources().getConfiguration().screenHeightDp < 580 ? 8 : 12);
        topBar.setPadding(dp(10), topInset, dp(16), topInset);

        myAvatarWrap = new FrameLayout(activity);
        myAvatarWrap.setContentDescription("My profile");
        SpringEngine.attachPress(myAvatarWrap);
        myAvatarWrap.setOnClickListener(v -> {
            SpringEngine.Haptics.tick(v);
            host.onOpenMyProfile();
        });
        myAvatarWrap.addView(SyzweftDesign.avatar(activity, "Me", "", null, 40, 14, true));
        myAvatarWrap.setPadding(dp(4), dp(4), dp(4), dp(4));
        LayoutParams myLp = new LayoutParams(dp(48), dp(48));
        myLp.setMarginEnd(dp(6));
        topBar.addView(myAvatarWrap, myLp);

        titleView = new TextView(activity);
        SyzweftDesign.applyText(titleView, 25, SyzweftDesign.BOLD, SyzweftDesign.TEXT_PRIMARY, false);
        titleView.setLetterSpacing(-0.025f);
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        topBar.addView(titleView, new LayoutParams(0, -2, 1));

        netChip = new LinearLayout(activity);
        netChip.setId(R.id.szw_net_status);
        netChip.setOrientation(HORIZONTAL);
        netChip.setGravity(Gravity.CENTER_VERTICAL);
        netChip.setMinimumHeight(dp(48));
        netChip.setPadding(dp(8), 0, dp(8), 0);
        netChip.setBackground(SyzweftDesign.pressable(activity, Color.TRANSPARENT, SyzweftDesign.RADIUS_SM, false));
        SpringEngine.attachPress(netChip);
        netDot = new View(activity);
        LayoutParams ndLp = new LayoutParams(dp(7), dp(7));
        ndLp.setMarginEnd(dp(6));
        netChip.addView(netDot, ndLp);
        netLabel = new TextView(activity);
        SyzweftDesign.applyText(netLabel, SyzweftDesign.CAPTION, SyzweftDesign.SEMIBOLD, SyzweftDesign.TEXT_SECONDARY, false);
        netLabel.setSingleLine(true);
        netLabel.setMaxWidth(dp(88));
        netLabel.setEllipsize(TextUtils.TruncateAt.END);
        netChip.setMinimumWidth(dp(48));
        netChip.setGravity(Gravity.CENTER);
        netChip.addView(netLabel);
        netChip.setOnClickListener(v -> {
            SpringEngine.Haptics.tick(v);
            if (myProfile.optBoolean("waiting")) host.onAccount();
            else host.onOpenNetworkDetails();
        });
        LayoutParams ncLp = new LayoutParams(-2, -2);
        ncLp.setMarginEnd(dp(6));
        topBar.addView(netChip, ncLp);

        newChatBtn = topActionBtn(R.drawable.chat_compose, "New chat", host::onOpenNewChatMenu);
        newChatBtn.setId(R.id.szw_new_chat_btn);
        newChatBtn.setColorFilter(SyzweftDesign.ACTION_INK);
        newChatBtn.setBackground(SyzweftDesign.pressable(activity, SyzweftDesign.ACCENT, SyzweftDesign.RADIUS_FULL, true));
        topBar.addView(newChatBtn);
        addView(topBar, new LayoutParams(-1, -2));

        // Transfer strip on Home
        transferStrip = new LinearLayout(activity);
        transferStrip.setOrientation(VERTICAL);
        transferStrip.setVisibility(GONE);
        addView(transferStrip, new LayoutParams(-1, -2));

        // Search and conversation filters
        searchFilterHost = new LinearLayout(activity);
        searchFilterHost.setOrientation(VERTICAL);
        searchFilterHost.setPadding(dp(16), 0, dp(16), 0);
        addView(searchFilterHost, new LayoutParams(-1, -2));

        LinearLayout searchWrap = new LinearLayout(activity);
        searchWrap.setOrientation(HORIZONTAL);
        searchWrap.setGravity(Gravity.CENTER_VERTICAL);
        searchWrap.setBackground(SyzweftDesign.field(activity, false, 24));
        searchWrap.setPadding(dp(12), 0, dp(12), 0);
        ImageView searchIco = new ImageView(activity);
        searchIco.setImageDrawable(SyzweftDesign.icon(activity, R.drawable.chat_search, SyzweftDesign.TEXT_TERTIARY));
        LayoutParams siLp = new LayoutParams(dp(18), dp(18));
        siLp.setMarginEnd(dp(8));
        searchWrap.addView(searchIco, siLp);
        searchInput = new EditText(activity);
        searchInput.setId(R.id.szw_home_search);
        searchInput.setHint("Search chats or username");
        searchInput.setHintTextColor(SyzweftDesign.TEXT_TERTIARY);
        SyzweftDesign.applyText(searchInput, SyzweftDesign.BODY, SyzweftDesign.REGULAR, SyzweftDesign.TEXT_PRIMARY, false);
        searchInput.setSingleLine(true);
        searchInput.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        searchInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        searchInput.setBackground(null);
        searchInput.setOnFocusChangeListener((v, focused) ->
            searchWrap.setBackground(SyzweftDesign.field(activity, focused, 24)));
        searchInput.setMinHeight(dp(48));
        searchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { updateDirectory(); refreshList(); }
            @Override public void afterTextChanged(Editable s) {}
        });
        searchWrap.addView(searchInput, new LayoutParams(0, -2, 1));
        searchFilterHost.addView(searchWrap, new LayoutParams(-1, -2));

        FrameLayout filterTrack = new FrameLayout(activity);
        filterTrack.setBackground(SyzweftDesign.surface(activity, SyzweftDesign.SURFACE_SUBTLE, 28));
        filterIndicator = new View(activity);
        filterIndicator.setBackground(SyzweftDesign.surface(activity, SyzweftDesign.SURFACE_ELEVATED, 24));
        // Only the labels measure the track. A match-parent indicator would consume the inbox.
        FrameLayout.LayoutParams indicator = new FrameLayout.LayoutParams(0, 0);
        indicator.gravity = Gravity.LEFT;
        indicator.setMargins(0, dp(3), 0, dp(3));
        filterTrack.addView(filterIndicator, indicator);
        stage = new FrameLayout(activity);
        filterBar = new LinearLayout(activity);
        filterBar.setOrientation(HORIZONTAL);
        filterBar.setPadding(dp(3), 0, dp(3), 0);
        String[] chipLabels = { "All", "Unread", "Groups" };
        for (int i = 0; i < chipLabels.length; i++) {
            final int idx = i;
            TextView chip = new TextView(activity);
            chip.setText(chipLabels[i]);
            chip.setGravity(Gravity.CENTER);
            chip.setMinHeight(dp(48));
            chip.setPadding(dp(6), dp(6), dp(6), dp(6));
            SpringEngine.attachPress(chip);
            chip.setOnClickListener(v -> {
                SpringEngine.Haptics.tick(v);
                int current = activeTab == TAB_CALLS ? callFilter : chatFilter;
                if (idx == current) return;
                int direction = Integer.compare(idx, current);
                if (activeTab == TAB_CALLS) callFilter = idx;
                else chatFilter = idx;
                moveFilter(true);
                syncFilterChips();
                updateDirectory();
                refreshList();
                ChatChrome.slide(stage, direction);
            });
            LayoutParams clp = new LayoutParams(0, -2, 1);
            filterBar.addView(chip, clp);
            filterChips[i] = chip;
        }
        filterTrack.addView(filterBar, new FrameLayout.LayoutParams(-1, -2));
        filterBar.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob) -> moveFilter(false));
        LayoutParams track = new LayoutParams(-1, -2);
        track.setMargins(0, dp(8), 0, dp(8));
        searchFilterHost.addView(filterTrack, track);

        directory = new LinearLayout(activity);
        directory.setGravity(Gravity.CENTER_VERTICAL);
        directory.setMinimumHeight(dp(62));
        directory.setBackground(SyzweftDesign.pressable(activity, SyzweftDesign.SURFACE_CARD, SyzweftDesign.RADIUS_MD, false));
        directory.setPadding(dp(14),dp(10),dp(14),dp(10));
        LinearLayout copy = new LinearLayout(activity);
        copy.setOrientation(VERTICAL);
        directoryName = new TextView(activity);
        SyzweftDesign.applyText(directoryName, SyzweftDesign.BODY, SyzweftDesign.BOLD, SyzweftDesign.TEXT_PRIMARY, false);
        directoryName.setSingleLine(true);
        directoryName.setEllipsize(TextUtils.TruncateAt.END);
        copy.addView(directoryName);
        directoryDetail = new TextView(activity);
        SyzweftDesign.applyText(directoryDetail, SyzweftDesign.CAPTION, SyzweftDesign.MEDIUM, SyzweftDesign.TEXT_SECONDARY, false);
        copy.addView(directoryDetail);
        directory.addView(copy,new LayoutParams(0,-2,1));
        directoryAction = new TextView(activity);
        SyzweftDesign.applyText(directoryAction, SyzweftDesign.SECONDARY, SyzweftDesign.SEMIBOLD, SyzweftDesign.ACCENT_BRIGHT, false);
        directoryAction.setPadding(dp(10),0,0,0);
        directory.addView(directoryAction);
        directory.setVisibility(GONE);
        searchFilterHost.addView(directory,new LayoutParams(-1,-2));
        searchInput.setOnEditorActionListener((v,action,event) -> {
            if (action != android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH || directory.getVisibility()!=VISIBLE) return false;
            if (directory.isEnabled()) directory.performClick();
            return true;
        });

        // Main stage
        // Give blank areas (including an empty call history) a touch target so
        // the parent can intercept horizontal movement after ACTION_DOWN.
        stage.setClickable(true);
        stage.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        stage.setBackgroundColor(SyzweftDesign.BG_AMOLED);
        addView(stage, new LayoutParams(-1, 0, 1));

        listAdapter = new HomeListAdapter();
        listView = new ListView(activity);
        SpringEngine.animateList(listView);
        listView.setId(R.id.szw_chat_list);
        listView.setContentDescription("Conversations");
        listView.setDivider(new android.graphics.drawable.InsetDrawable(
            new android.graphics.drawable.ColorDrawable(SyzweftDesign.HAIRLINE), dp(76), 0, dp(14), 0));
        listView.setDividerHeight(Math.max(1, dp(1) / 2));
        TextView privacy = new TextView(activity);
        SyzweftDesign.applyText(privacy, SyzweftDesign.CAPTION, SyzweftDesign.MEDIUM,
            SyzweftDesign.TEXT_SECONDARY, false);
        privacy.setGravity(Gravity.CENTER);
        privacy.setPadding(dp(22), dp(20), dp(22), dp(20));
        privacy.setText("Messages and calls are end-to-end encrypted");
        privacy.setCompoundDrawablesRelativeWithIntrinsicBounds(
            SyzweftDesign.icon(activity, R.drawable.chat_lock, SyzweftDesign.TEXT_SECONDARY), null, null, null);
        privacy.setCompoundDrawablePadding(dp(8));
        listView.addFooterView(privacy, null, false);
        listView.setSelector(android.R.color.transparent);
        listView.setClipToPadding(false);
        listView.setPadding(0, dp(2), 0, dp(16));
        listView.setBackgroundColor(SyzweftDesign.BG_AMOLED);
        listView.setAdapter(listAdapter);
        stage.addView(listView, new FrameLayout.LayoutParams(-1, -1));

        // Empty / Onboarding view (shown when no external chats exist)
        onboardingScroll = new ScrollView(activity);
        onboardingScroll.setDefaultFocusHighlightEnabled(false);
        onboardingScroll.setVisibility(GONE);
        LinearLayout onboardingWrap = new LinearLayout(activity);
        onboardingWrap.setOrientation(VERTICAL);
        onboardingWrap.setPadding(dp(16), dp(16), dp(16), dp(24));
        LinearLayout onboardingCard = buildOnboardingCard();
        onboardingWrap.addView(onboardingCard, new LayoutParams(-1, -2));
        onboardingScroll.addView(onboardingWrap);
        stage.addView(onboardingScroll, new FrameLayout.LayoutParams(-1, -1));

        // Filtered / Calls empty state
        emptyFilterBox = new LinearLayout(activity);
        emptyFilterBox.setOrientation(VERTICAL);
        emptyFilterBox.setGravity(Gravity.CENTER);
        emptyFilterBox.setPadding(dp(32), dp(32), dp(32), dp(32));
        emptyFilterBox.setVisibility(GONE);
        FrameLayout eIconWrap = new FrameLayout(activity);
        eIconWrap.setBackground(SyzweftDesign.surface(activity, SyzweftDesign.SURFACE_CARD, SyzweftDesign.RADIUS_LG));
        emptyFilterIcon = new ImageView(activity);
        eIconWrap.addView(emptyFilterIcon, new FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER));
        emptyFilterBox.addView(eIconWrap, new LayoutParams(dp(54), dp(54)));
        emptyFilterTitle = new TextView(activity);
        SyzweftDesign.applyText(emptyFilterTitle, SyzweftDesign.HEADING, SyzweftDesign.SEMIBOLD, SyzweftDesign.TEXT_PRIMARY, false);
        emptyFilterTitle.setGravity(Gravity.CENTER);
        emptyFilterTitle.setPadding(0, dp(14), 0, dp(4));
        emptyFilterBox.addView(emptyFilterTitle);
        emptyFilterBody = new TextView(activity);
        SyzweftDesign.applyText(emptyFilterBody, SyzweftDesign.SECONDARY, SyzweftDesign.REGULAR, SyzweftDesign.TEXT_SECONDARY, false);
        emptyFilterBody.setGravity(Gravity.CENTER);
        emptyFilterBox.addView(emptyFilterBody);
        stage.addView(emptyFilterBox, new FrameLayout.LayoutParams(-1, -1));

        // Navigable Settings ScrollView
        settingsScroll = new ScrollView(activity);
        settingsScroll.setDefaultFocusHighlightEnabled(false);
        settingsScroll.setId(R.id.szw_settings_list);
        settingsScroll.setVisibility(GONE);
        settingsScroll.setBackgroundColor(SyzweftDesign.BG_AMOLED);
        settingsBody = new LinearLayout(activity);
        settingsBody.setOrientation(VERTICAL);
        settingsBody.setPadding(dp(16), dp(8), dp(16), dp(28));
        settingsScroll.addView(settingsBody);
        stage.addView(settingsScroll, new FrameLayout.LayoutParams(-1, -1));

        // Understated Substantial Bottom Navigation Bar
        addView(SyzweftDesign.hairline(activity));
        LinearLayout bottomNav = new LinearLayout(activity);
        bottomNav.setOrientation(HORIZONTAL);
        FrameLayout navHost = new FrameLayout(activity);
        navHost.setBackgroundColor(SyzweftDesign.BG_AMOLED);
        navIndicator = new View(activity);
        navIndicator.setBackground(SyzweftDesign.surface(activity, SyzweftDesign.SURFACE_ELEVATED, 24));
        navHost.addView(navIndicator, new FrameLayout.LayoutParams(dp(54), dp(44), Gravity.LEFT | Gravity.CENTER_VERTICAL));
        bottomNav.setPadding(dp(8), dp(4), dp(8), dp(4));
        bottomNav.setMinimumHeight(dp(60));

        navChatsIco = new ImageView(activity);
        navChatsDot = new View(activity);
        navChats = buildNavTab(R.id.szw_nav_chats, R.drawable.chat_chats, "Chats", navChatsIco, navChatsDot,
            () -> switchTab(TAB_CHATS));
        bottomNav.addView(navChats, new LayoutParams(0, dp(56), 1));

        navCallsIco = new ImageView(activity);
        navCalls = buildNavTab(R.id.szw_nav_calls, R.drawable.chat_phone, "Calls", navCallsIco, null,
            () -> switchTab(TAB_CALLS));
        bottomNav.addView(navCalls, new LayoutParams(0, dp(56), 1));

        navSettingsIco = new ImageView(activity);
        navSettings = buildNavTab(R.id.szw_nav_settings, R.drawable.chat_settings, "Settings", navSettingsIco, null,
            () -> switchTab(TAB_SETTINGS));
        bottomNav.addView(navSettings, new LayoutParams(0, dp(56), 1));

        navHost.addView(bottomNav, new FrameLayout.LayoutParams(-1, -2));
        bottomNav.addOnLayoutChangeListener((v, left, top, right, bottom, oldL, oldT, oldR, oldB) -> {
            if (right - left != oldR - oldL) moveNavIndicator(false);
        });
        addView(navHost, new LayoutParams(-1, -2));

        syncFilterChips();
        switchTab(TAB_CHATS);
    }

    private ImageButton topActionBtn(int iconRes, String desc, OnClickListener onClick) {
        ImageButton btn = new ImageButton(activity);
        btn.setImageDrawable(SyzweftDesign.icon(activity, iconRes, SyzweftDesign.TEXT_PRIMARY));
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

    private LinearLayout buildNavTab(int id, int iconRes, String label,
            ImageView iconOut, View dotOut, Runnable onClick) {
        LinearLayout tab = new LinearLayout(activity);
        tab.setId(id);
        tab.setOrientation(VERTICAL);
        tab.setGravity(Gravity.CENTER);
        tab.setContentDescription(label);

        FrameLayout iconHost = new FrameLayout(activity);
        iconOut.setImageResource(iconRes);
        iconHost.addView(iconOut, new FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER));
        if (dotOut != null) {
            dotOut.setBackground(SyzweftDesign.surface(activity, SyzweftDesign.ACCENT_BRIGHT, SyzweftDesign.RADIUS_FULL));
            dotOut.setVisibility(GONE);
            FrameLayout.LayoutParams dlp = new FrameLayout.LayoutParams(dp(7), dp(7), Gravity.TOP | Gravity.END);
            iconHost.addView(dotOut, dlp);
        }
        tab.addView(iconHost, new LayoutParams(dp(54), dp(44)));
        tab.setTooltipText(label);

        tab.setOnClickListener(v -> {
            SpringEngine.Haptics.tick(v);
            onClick.run();
        });
        return tab;
    }

    private LinearLayout buildOnboardingCard() {
        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setPadding(0, dp(4), 0, dp(4));

        Button invite = new Button(activity);
        invite.setText("Invite someone");
        invite.setCompoundDrawablesRelativeWithIntrinsicBounds(
            SyzweftDesign.icon(activity, R.drawable.chat_qr, SyzweftDesign.ACTION_INK), null, null, null);
        invite.setPadding(dp(14), 0, dp(14), 0);
        invite.setAllCaps(false);
        invite.setStateListAnimator(null);
        SyzweftDesign.applyText(invite, SyzweftDesign.BODY, SyzweftDesign.SEMIBOLD, SyzweftDesign.ACTION_INK, false);
        invite.setMinHeight(dp(SyzweftDesign.TOUCH_MIN));
        invite.setMinimumHeight(dp(SyzweftDesign.TOUCH_MIN));
        invite.setBackground(SyzweftDesign.pressable(activity, SyzweftDesign.ACCENT, SyzweftDesign.RADIUS_FULL, true));
        SpringEngine.attachPress(invite);
        invite.setOnClickListener(v -> {
            SpringEngine.Haptics.click(v);
            host.onShareInvite();
        });
        card.addView(invite, new LayoutParams(-1, -2));

        Button pair = new Button(activity);
        pair.setText("Use a link or QR");
        pair.setCompoundDrawablesRelativeWithIntrinsicBounds(
            SyzweftDesign.icon(activity, R.drawable.chat_move, SyzweftDesign.ACCENT_BRIGHT), null, null, null);
        pair.setPadding(dp(14), 0, dp(14), 0);
        pair.setAllCaps(false);
        pair.setStateListAnimator(null);
        SyzweftDesign.applyText(pair, SyzweftDesign.SECONDARY, SyzweftDesign.SEMIBOLD, SyzweftDesign.TEXT_PRIMARY, false);
        pair.setMinHeight(dp(SyzweftDesign.TOUCH_MIN));
        pair.setMinimumHeight(dp(SyzweftDesign.TOUCH_MIN));
        pair.setBackground(SyzweftDesign.pressable(activity, SyzweftDesign.SURFACE_ELEVATED, SyzweftDesign.RADIUS_FULL, false));
        SpringEngine.attachPress(pair);
        pair.setOnClickListener(v -> {
            SpringEngine.Haptics.click(v);
            host.onOpenPairDialog(null);
        });
        LayoutParams pLp = new LayoutParams(-1, -2);
        pLp.topMargin = dp(10);
        card.addView(pair, pLp);
        return card;
    }

    // Only track gestures inside the page, leaving system back, search and the nav bar alone.
    @Override public boolean onInterceptTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = event.getX();
                downY = event.getY();
                swipeCandidate = downX > dp(20) && downX < getWidth() - dp(20)
                    && downY >= stage.getTop() && downY < stage.getBottom();
                swiping = false;
                break;
            case MotionEvent.ACTION_MOVE:
                if (!swipeCandidate) break;
                float dx = event.getX() - downX, dy = Math.abs(event.getY() - downY);
                if (dy > dp(12) && dy > Math.abs(dx)) swipeCandidate = false;
                if (Math.abs(dx) > dp(20) && Math.abs(dx) > dy * 1.6f) {
                    int next = swipeTarget(dx);
                    swipeCandidate = false;
                    swiping = next >= TAB_CHATS && next <= TAB_SETTINGS;
                    return swiping;
                }
                break;
            default:
                swipeCandidate = false;
        }
        return super.onInterceptTouchEvent(event);
    }

    private int swipeTarget(float dx) {
        int direction = dx < 0 ? 1 : -1;
        return activeTab + (getLayoutDirection() == LAYOUT_DIRECTION_RTL ? -direction : direction);
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        if (!swiping) return super.onTouchEvent(event);
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_UP) {
            float dx = event.getX() - downX;
            int next = swipeTarget(dx);
            if (Math.abs(dx) >= Math.min(dp(72), getWidth() * .18f)
                    && Math.abs(dx) > Math.abs(event.getY() - downY)
                    && next >= TAB_CHATS && next <= TAB_SETTINGS) {
                SpringEngine.Haptics.tick(this);
                switchTab(next);
            }
        }
        if (action != MotionEvent.ACTION_MOVE) swiping = false;
        return true;
    }

    private void moveNavIndicator(boolean animate) {
        View target = activeTab == TAB_CHATS ? navChats : activeTab == TAB_CALLS ? navCalls : navSettings;
        if (target.getWidth() == 0) return;
        float x = target.getLeft() + (target.getWidth() - navIndicator.getWidth()) / 2f;
        navIndicator.animate().cancel();
        if (animate && android.animation.ValueAnimator.areAnimatorsEnabled()) {
            navIndicator.animate().translationX(x).setDuration(240).setInterpolator(ChatChrome.IOS_EASE).start();
        } else {
            navIndicator.setTranslationX(x);
        }
    }

    void switchTab(int tab) {
        boolean changing = activeTab != tab && isAttachedToWindow();
        if (activeTab == tab && isAttachedToWindow()) return;
        if (tab != TAB_SETTINGS) previousNonSettingsTab = tab;
        if (changing) ChatChrome.slide(stage, Integer.compare(tab, activeTab)
            * (getLayoutDirection() == LAYOUT_DIRECTION_RTL ? -1 : 1));
        activeTab = tab;
        updateDirectory();
        moveNavIndicator(changing);
        boolean settings = tab == TAB_SETTINGS;
        boolean callsTab = tab == TAB_CALLS;

        titleView.setText(settings ? "Settings" : callsTab ? "Calls" : "Chats");
        searchInput.setHint(callsTab ? "Search calls" : "Search chats or username");
        searchFilterHost.setVisibility(settings ? GONE : VISIBLE);
        listView.setContentDescription(callsTab ? "Call history" : "Conversations");
        filterChips[1].setText(callsTab ? "Missed" : "Unread");
        filterChips[2].setText(callsTab ? "Video" : "Groups");
        syncFilterChips();
        moveFilter(false);
        newChatBtn.setVisibility(tab == TAB_CHATS ? VISIBLE : GONE);
        myAvatarWrap.setVisibility(settings ? GONE : VISIBLE);
        netChip.setVisibility(settings ? GONE : VISIBLE);

        styleNavTab(navChatsIco, R.drawable.chat_chats, tab == TAB_CHATS);
        styleNavTab(navCallsIco, R.drawable.chat_phone, tab == TAB_CALLS);
        styleNavTab(navSettingsIco, R.drawable.chat_settings, tab == TAB_SETTINGS);

        if (settings) {
            listView.setVisibility(GONE);
            onboardingScroll.setVisibility(GONE);
            emptyFilterBox.setVisibility(GONE);
            settingsScroll.setVisibility(VISIBLE);
            rebuildSettings();
        } else {
            settingsScroll.setVisibility(GONE);
            refreshList();
        }
    }

    boolean isOnSettingsTab() {
        return activeTab == TAB_SETTINGS;
    }

    void exitSettingsTab() {
        switchTab(previousNonSettingsTab);
    }

    private void directoryRow(String detail, String action, Runnable onTap) {
        directoryDetail.setText(detail);
        directoryAction.setText(action);
        directory.setEnabled(onTap != null);
        directory.setOnClickListener(onTap == null ? null : v -> {
            SpringEngine.Haptics.tick(v);
            onTap.run();
        });
    }

    private void updateDirectory() {
        if (scheduledLookup != null) removeCallbacks(scheduledLookup);
        final int version = ++lookupVersion;
        String query = searchInput.getText().toString().trim().toLowerCase(Locale.ROOT);
        if (activeTab != TAB_CHATS || chatFilter != 0 || !query.matches("@?[a-z0-9_]{3,40}")) {
            directory.setVisibility(GONE);
            return;
        }
        String handle = query.startsWith("@") ? query : "@" + query;
        directory.setVisibility(VISIBLE);
        directoryName.setText(handle);
        scheduledLookup = () -> lookup(version, handle, null);
        directoryRow("Find this username on Syzweft", "Search", scheduledLookup);
        // A matching local name stays local. An explicit @ always searches.
        boolean localMatch = false;
        for (JSONObject item : inbox) {
            if (item.optString("label").toLowerCase(Locale.ROOT).contains(query)
                    || item.optString("handle").toLowerCase(Locale.ROOT).contains(query)) {
                localMatch = true;
                break;
            }
        }
        if (query.startsWith("@") || !localMatch)
            postDelayed(scheduledLookup, query.startsWith("@") ? 450 : 700);
    }

    private void lookup(int version, String handle, String peer) {
        if (version != lookupVersion || !isShown()) return;
        removeCallbacks(scheduledLookup);
        directoryRow(peer == null ? "Searching Syzweft…" : "Opening chat…", "", null);
        new Thread(() -> {
            try {
                JSONObject request = new JSONObject().put("username",handle)
                    .put("action",peer == null ? "lookup_username" : "start_username_chat");
                if (peer != null) request.put("peer",peer);
                String id = new JSONObject(NativeTransfer.chatAction(request.toString())).getString("peer");
                activity.runOnUiThread(() -> {
                    if (version != lookupVersion || !isShown() || activity.isDestroyed()) return;
                    if (peer != null) {
                        clearSearch();
                        host.onPickConversation(id);
                        return;
                    }
                    boolean existing = false;
                    for (JSONObject item:inbox) if (id.equals(item.optString("id"))) existing = true;
                    directoryRow(existing ? "In your chats" : "Syzweft account", existing ? "Open" : "Message",
                        () -> lookup(version,handle,id));
                });
            } catch (Exception e) {
                activity.runOnUiThread(() -> {
                    if (version == lookupVersion && !activity.isDestroyed())
                        directoryRow(e.getMessage(), "Retry", () -> lookup(version,handle,null));
                });
            }
        }, "username-search").start();
    }

    void clearSearch() {
        searchInput.setText("");
    }

    @Override protected void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        layoutConnection(config);
    }

    private void layoutConnection(Configuration config) {
        boolean compact = config.screenWidthDp / config.fontScale < 360;
        netLabel.setVisibility(compact ? GONE : VISIBLE);
        LayoutParams dot = (LayoutParams) netDot.getLayoutParams();
        dot.setMarginEnd(compact ? 0 : dp(6));
        netDot.setLayoutParams(dot);
    }

    private void styleNavTab(ImageView ico, int res, boolean active) {
        View pill = (View) ico.getParent();
        View tab = (View) pill.getParent();
        tab.setSelected(active);
        ico.setImageDrawable(SyzweftDesign.icon(activity, res,
            active ? SyzweftDesign.ACCENT_BRIGHT : SyzweftDesign.TEXT_SECONDARY));
    }

    private void moveFilter(boolean animate) {
        TextView target = filterChips[activeTab == TAB_CALLS ? callFilter : chatFilter];
        if (target.getWidth() == 0) return;
        ViewGroup.LayoutParams lp = filterIndicator.getLayoutParams();
        int height = Math.max(0, filterBar.getHeight() - 2 * dp(3));
        if (lp.width != target.getWidth() || lp.height != height) {
            lp.width = target.getWidth();
            lp.height = height;
            filterIndicator.setLayoutParams(lp);
        }
        filterIndicator.animate().cancel();
        if (animate && android.animation.ValueAnimator.areAnimatorsEnabled()) {
            filterIndicator.animate().translationX(target.getLeft()).setDuration(240)
                .setInterpolator(ChatChrome.IOS_EASE).start();
        } else {
            filterIndicator.setTranslationX(target.getLeft());
        }
    }

    private void syncFilterChips() {
        for (int i = 0; i < filterChips.length; i++) {
            boolean active = i == (activeTab == TAB_CALLS ? callFilter : chatFilter);
            SyzweftDesign.applyText(filterChips[i], SyzweftDesign.SECONDARY,
                active ? SyzweftDesign.SEMIBOLD : SyzweftDesign.MEDIUM,
                active ? SyzweftDesign.TEXT_PRIMARY : SyzweftDesign.TEXT_SECONDARY, false);
            TextView tab = filterChips[i];
            tab.setSelected(active);
            tab.setBackground(SyzweftDesign.pressable(activity, Color.TRANSPARENT, 24, false));
        }
    }

    void updateSnapshot(
            String deviceId,
            JSONObject myProfile,
            List<JSONObject> inbox,
            JSONArray calls,
            JSONArray blockedContacts,
            int reportsCount,
            String networkMode,
            boolean osOnline,
            JSONArray activeTransfers,
            JSONArray failedTransfers,
            java.util.Map<String, String> drafts) {
        this.deviceId = deviceId == null ? "" : deviceId;
        this.myProfile = myProfile == null ? new JSONObject() : myProfile;
        this.inbox = inbox != null ? inbox : new ArrayList<>();
        this.calls = calls != null ? calls : new JSONArray();
        this.blockedContacts = blockedContacts != null ? blockedContacts : new JSONArray();
        this.reportsCount = reportsCount;
        this.drafts = drafts != null ? drafts : java.util.Collections.emptyMap();

        myAvatarWrap.removeAllViews();
        String myName = this.myProfile.optString("name").trim();
        myAvatarWrap.addView(SyzweftDesign.avatar(activity, myName.isEmpty() ? "Me" : myName,
            this.deviceId, this.myProfile.optString("avatar"), 40, 14, true));

        // Network chip
        boolean direct = "direct".equals(networkMode);
        boolean internet = "internet".equals(networkMode);
        String label = !osOnline ? "Offline" : direct ? "Direct only" : internet ? "Connected" : "Connecting…";
        int dotColor = !osOnline ? SyzweftDesign.STATE_INFO
            : direct ? SyzweftDesign.STATE_INFO : internet ? SyzweftDesign.STATE_SUCCESS
            : SyzweftDesign.STATE_WARNING;
        if (this.myProfile.optBoolean("waiting")) {
            label = "Sync options";
            dotColor = SyzweftDesign.STATE_WARNING;
        }
        netDot.setBackground(SyzweftDesign.surface(activity, dotColor, SyzweftDesign.RADIUS_FULL));
        netLabel.setText(label);
        netLabel.setTextColor(!osOnline || (!direct && !internet) ? SyzweftDesign.TEXT_SECONDARY : SyzweftDesign.TEXT_PRIMARY);
        netChip.setContentDescription("Connection details, " + label);
        layoutConnection(getResources().getConfiguration());

        int totalUnread = 0;
        for (JSONObject item : this.inbox) {
            totalUnread += Math.max(0, item.optInt("unread"));
        }
        navChatsDot.setVisibility(totalUnread > 0 ? VISIBLE : GONE);

        renderHomeTransfers(activeTransfers, failedTransfers);
        if (activeTab == TAB_SETTINGS) rebuildSettings();
        else refreshList();
    }

    private void renderHomeTransfers(JSONArray activeTransfers, JSONArray failedTransfers) {
        transferStrip.removeAllViews();
        int al = activeTransfers == null ? 0 : activeTransfers.length();
        int fl = failedTransfers == null ? 0 : failedTransfers.length();
        if (al == 0 && fl == 0) {
            transferStrip.setVisibility(GONE);
            return;
        }
        transferStrip.setVisibility(VISIBLE);
        for (int i = 0; i < al; i++) {
            JSONObject job = activeTransfers.optJSONObject(i);
            if (job == null) continue;
            LinearLayout row = new LinearLayout(activity);
            row.setOrientation(HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackground(SyzweftDesign.surface(activity, SyzweftDesign.SURFACE_CARD, SyzweftDesign.RADIUS_AVATAR));
            row.setPadding(dp(12), dp(8), dp(10), dp(8));
            LayoutParams lp = new LayoutParams(-1, -2);
            lp.setMargins(dp(16), dp(4), dp(16), dp(4));
            row.setLayoutParams(lp);

            long bytes = job.optLong("bytes");
            long total = job.optLong("total");
            int pct = total > 0 ? (int) Math.min(100, Math.round(bytes * 100.0 / total)) : 0;
            String info = job.optString("phase", "Transferring") + " · " + pct + "% · " + job.optString("name");
            if (job.has("bytes_per_sec") && !job.isNull("bytes_per_sec")) {
                long bps = job.optLong("bytes_per_sec");
                info += bps == 0 ? " · Stalled" : " · " + Formatter.formatFileSize(activity, bps) + "/s";
            }
            TextView tv = new TextView(activity);
            SyzweftDesign.applyText(tv, SyzweftDesign.CAPTION, SyzweftDesign.MEDIUM, SyzweftDesign.TEXT_PRIMARY, true);
            tv.setText(info);
            tv.setMaxLines(2);
            tv.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            row.addView(tv, new LayoutParams(0, -2, 1));

            TextView cancel = new TextView(activity);
            cancel.setId(R.id.szw_transfer_cancel);
            cancel.setText("Cancel");
            SyzweftDesign.applyText(cancel, SyzweftDesign.CAPTION, SyzweftDesign.SEMIBOLD, SyzweftDesign.STATE_ERROR, false);
            cancel.setPadding(dp(10), dp(6), dp(10), dp(6));
            cancel.setBackground(SyzweftDesign.pressable(activity, SyzweftDesign.SURFACE_ELEVATED, SyzweftDesign.RADIUS_SM, false));
            SpringEngine.attachPress(cancel);
            String id = job.optString("id");
            cancel.setOnClickListener(v -> host.onCancelTransfer(id));
            row.addView(cancel);
            transferStrip.addView(row);
        }
    }

    void refreshList() {
        if (activeTab == TAB_SETTINGS) return;
        String query = searchInput.getText().toString().trim().toLowerCase(Locale.ROOT);
        List<HomeRow> rows = new ArrayList<>();

        if (activeTab == TAB_CALLS) {
            for (int i = 0; i < calls.length(); i++) {
                JSONObject call = calls.optJSONObject(i);
                if (call == null) continue;
                if (!call.optString("label").toLowerCase(Locale.ROOT).contains(query)) continue;
                if (callFilter == 1 && (call.optBoolean("outgoing") || call.optBoolean("answered")
                    || call.optBoolean("declined"))) continue;
                if (callFilter == 2 && !call.optBoolean("video")) continue;
                rows.add(HomeRow.call(call));
            }
            onboardingScroll.setVisibility(GONE);
            if (rows.isEmpty()) {
                listView.setVisibility(GONE);
                emptyFilterBox.setVisibility(VISIBLE);
                emptyFilterIcon.setImageDrawable(SyzweftDesign.icon(activity, R.drawable.chat_phone, SyzweftDesign.TEXT_TERTIARY));
                emptyFilterTitle.setText(!query.isEmpty() ? "No matching calls" : callFilter == 1 ?
                    "No missed calls" : callFilter == 2 ? "No video calls" : "No recent calls");
                emptyFilterBody.setText("Start an encrypted voice or video call from any conversation.");
            } else {
                emptyFilterBox.setVisibility(GONE);
                listView.setVisibility(VISIBLE);
            }
            listAdapter.setRows(rows);
            return;
        }

        int externalCount = 0;
        for (JSONObject item : inbox) {
            boolean isSelf = item.optBoolean("is_self");
            if (!isSelf) externalCount++;
            String name = item.optString("label");
            if (chatFilter == 1 && item.optInt("unread") == 0) continue;
            if (chatFilter == 2 && !item.has("members")) continue;
            if (!name.toLowerCase(Locale.ROOT).contains(query)
                    && !item.optString("handle").toLowerCase(Locale.ROOT).contains(query)) continue;
            rows.add(HomeRow.chat(item));
        }

        if (externalCount == 0 && query.isEmpty() && chatFilter == 0) {
            if (rows.isEmpty()) {
                listView.setVisibility(GONE);
                emptyFilterBox.setVisibility(GONE);
                onboardingScroll.setVisibility(VISIBLE);
            } else {
                onboardingScroll.setVisibility(GONE);
                emptyFilterBox.setVisibility(GONE);
                listView.setVisibility(VISIBLE);
                rows.add(HomeRow.onboarding());
                listAdapter.setRows(rows);
            }
            return;
        }

        onboardingScroll.setVisibility(GONE);
        if (rows.isEmpty()) {
            listView.setVisibility(GONE);
            emptyFilterBox.setVisibility(VISIBLE);
            if (directory.getVisibility() == VISIBLE) emptyFilterBox.setVisibility(GONE);
            emptyFilterIcon.setImageDrawable(SyzweftDesign.icon(activity, R.drawable.chat_chats, SyzweftDesign.TEXT_TERTIARY));
            emptyFilterTitle.setText(!query.isEmpty() ? "No matching chats"
                : chatFilter == 1 ? "You’re all caught up" : "No groups yet.");
            emptyFilterBody.setText(!query.isEmpty() ? "Try another name or clear your search."
                : chatFilter == 1 ? "All conversations are read." : "Create an encrypted group from New chat.");
        } else {
            emptyFilterBox.setVisibility(GONE);
            listView.setVisibility(VISIBLE);
        }
        listAdapter.setRows(rows);
    }

    private void rebuildSettings() {
        settingsBody.removeAllViews();

        if (myProfile.optBoolean("waiting")) {
            LinearLayout recovery = buildFlatGroup();
            addSettingsRow(recovery, 0, R.drawable.chat_lock, "Restore this phone",
                "Reinstalled or cleared data? Recover your account here.", false, host::onAccount);
            settingsBody.addView(recovery);
        }
        // Profile row
        String myName = myProfile.optString("name").trim();
        String handle = myProfile.optString("handle").trim();
        String bio = myProfile.optString("bio").trim();
        LinearLayout profileGroup = buildFlatGroup();
        LinearLayout pRow = new LinearLayout(activity);
        pRow.setOrientation(HORIZONTAL);
        pRow.setGravity(Gravity.CENTER_VERTICAL);
        pRow.setPadding(dp(14), dp(14), dp(14), dp(14));
        pRow.setBackground(SyzweftDesign.pressable(activity, Color.TRANSPARENT, SyzweftDesign.RADIUS_MD, false));
        SpringEngine.attachPress(pRow);
        pRow.addView(SyzweftDesign.avatar(activity, myName.isEmpty() ? "Me" : myName, deviceId,
            myProfile.optString("avatar"), 52, SyzweftDesign.RADIUS_AVATAR + 2, true));
        LinearLayout pCol = new LinearLayout(activity);
        pCol.setOrientation(VERTICAL);
        pCol.setPadding(dp(14), 0, dp(8), 0);
        TextView pTitle = new TextView(activity);
        SyzweftDesign.applyText(pTitle, SyzweftDesign.HEADING, SyzweftDesign.BOLD, SyzweftDesign.TEXT_PRIMARY, false);
        pTitle.setText(myName.isEmpty() ? myProfile.optString("account_name").isEmpty() ? "My profile" : myProfile.optString("account_name") : myName);
        pCol.addView(pTitle);
        TextView pSub = new TextView(activity);
        SyzweftDesign.applyText(pSub, SyzweftDesign.SECONDARY, SyzweftDesign.REGULAR, SyzweftDesign.TEXT_SECONDARY, false);
        pSub.setText(!handle.isEmpty() ? handle + (bio.isEmpty() ? "" : " · " + bio)
            : !bio.isEmpty() ? bio : "Add a name & photo");
        pSub.setMaxLines(2);
        pSub.setEllipsize(TextUtils.TruncateAt.END);
        pSub.setPadding(0, dp(2), 0, 0);
        pCol.addView(pSub);
        pRow.addView(pCol, new LayoutParams(0, -2, 1));
        ImageView pChev = new ImageView(activity);
        pChev.setImageDrawable(SyzweftDesign.icon(activity, R.drawable.chat_chevron_right, SyzweftDesign.TEXT_TERTIARY));
        pRow.addView(pChev, new LayoutParams(dp(18), dp(18)));
        pRow.setOnClickListener(v -> {
            SpringEngine.Haptics.tick(v);
            host.onOpenMyProfile();
        });
        profileGroup.addView(pRow);
        addInsetDivider(profileGroup);
        addSettingsRow(profileGroup, 0, R.drawable.chat_qr, "My invite", "Share a single-use link or QR code", false, host::onShareInvite);
        settingsBody.addView(profileGroup);

        // Group 1: Privacy & Security
        addSettingsHeading("Privacy & Security");
        LinearLayout privGroup = buildFlatGroup();
        addSettingsRow(privGroup, R.id.szw_settings_privacy, R.drawable.chat_shield,
            "Privacy", "Username discovery, read receipts & typing", false, host::onOpenPrivacySettings);
        addInsetDivider(privGroup);
        int bCount = blockedContacts.length();
        addSettingsRow(privGroup, R.id.szw_settings_blocked, R.drawable.chat_block,
            "Blocked contacts", bCount == 0 ? "No blocked senders" : bCount + " blocked", false, host::onOpenBlockedContacts);
        addInsetDivider(privGroup);
        addSettingsRow(privGroup, 0, R.drawable.chat_bell,
            "Notifications", "Message and incoming call alerts", false, host::onOpenNotificationSettings);
        addInsetDivider(privGroup);
        addSettingsRow(privGroup, R.id.szw_settings_delivery, R.drawable.chat_clock,
            "Background delivery", "Keep alerts arriving while locked", false, host::onOpenDeliverySettings);
        settingsBody.addView(privGroup);

        // Group 2: Media & Storage
        addSettingsHeading("Media & backups");
        LinearLayout mediaGroup = buildFlatGroup();
        addSettingsRow(mediaGroup, R.id.szw_settings_media, R.drawable.chat_files,
            "Shared media", "Photos, videos and documents by chat", false, host::onOpenSharedMediaHub);
        addInsetDivider(mediaGroup);
        addSettingsRow(mediaGroup, 0, R.drawable.chat_download, "Saved files",
            "Documents in Downloads/Syzweft", false, () -> {
                try { activity.startActivity(new android.content.Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS)); }
                catch (android.content.ActivityNotFoundException e) {
                    android.widget.Toast.makeText(activity, "Open Files → Downloads → Syzweft", android.widget.Toast.LENGTH_LONG).show();
                }
            });
        addInsetDivider(mediaGroup);
        addSettingsRow(mediaGroup, 0, R.drawable.chat_lock,
            "Account & backups", "Sign-in and recovery options", false, host::onAccount);
        addInsetDivider(mediaGroup);
        addSettingsRow(mediaGroup, 0, R.drawable.chat_qr,
            "Linked desktop", "Automatic sync and QR linking", false, host::onDesktop);
        addInsetDivider(mediaGroup);
        long lastCopy = activity.getSharedPreferences("backups", android.content.Context.MODE_PRIVATE).getLong("lastExport", 0);
        String copyDetail = lastCopy == 0 ? "Save an encrypted copy before uninstalling"
            : "Last saved " + android.text.format.DateUtils.getRelativeTimeSpanString(lastCopy);
        addSettingsRow(mediaGroup, 0, R.drawable.chat_download,
            "Back up chats", copyDetail, false, host::onBackupChats);
        addInsetDivider(mediaGroup);
        addSettingsRow(mediaGroup, 0, R.drawable.chat_move,
            "Move chats", "Transfer identity & history to another phone", false, host::onOpenMoveChats);
        settingsBody.addView(mediaGroup);

        // Group 3: Device & Tools
        addSettingsHeading("Device & Tools");
        LinearLayout devGroup = buildFlatGroup();
        addSettingsRow(devGroup, 0, R.drawable.chat_send,
            "Direct file transfers", "Standalone send, receive & outbox queue", false, host::onOpenFileTools);
        if (!deviceId.isEmpty()) {
            addInsetDivider(devGroup);
            String shortId = deviceId.length() > 16
                ? deviceId.substring(0, 12) + "…" + deviceId.substring(deviceId.length() - 8) : deviceId;
            addSettingsRow(devGroup, 0, R.drawable.chat_copy,
                "My Device ID", shortId + " · Tap to copy", false, host::onCopyDeviceId);
        }
        addInsetDivider(devGroup);
        addSettingsRow(devGroup, R.id.szw_settings_lock, R.drawable.chat_lock,
            "Lock Syzweft", "Lock vault while continuing background alerts", true, host::onLockSession);
        settingsBody.addView(devGroup);
    }

    private void addSettingsHeading(String title) {
        TextView h = new TextView(activity);
        SyzweftDesign.applyText(h, SyzweftDesign.CAPTION, SyzweftDesign.SEMIBOLD, SyzweftDesign.TEXT_TERTIARY, false);
        h.setText(title);
        h.setAccessibilityHeading(true);
        h.setPadding(dp(4), dp(20), dp(4), dp(8));
        settingsBody.addView(h);
    }

    private LinearLayout buildFlatGroup() {
        LinearLayout group = new LinearLayout(activity);
        group.setOrientation(VERTICAL);
        group.setBackground(SyzweftDesign.surface(activity, SyzweftDesign.SURFACE_CARD, SyzweftDesign.RADIUS_MD));
        return group;
    }

    private void addInsetDivider(LinearLayout group) {
        View div = new View(activity);
        div.setBackgroundColor(SyzweftDesign.HAIRLINE);
        LayoutParams lp = new LayoutParams(-1, 1);
        lp.setMarginStart(dp(50));
        group.addView(div, lp);
    }

    private void addSettingsRow(LinearLayout group, int id, int iconRes, String title, String subtitle,
            boolean danger, Runnable onClick) {
        LinearLayout row = new LinearLayout(activity);
        if (id != 0) row.setId(id);
        row.setOrientation(HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), dp(12), dp(14), dp(12));
        row.setMinimumHeight(dp(56));
        row.setBackground(SyzweftDesign.pressable(activity, Color.TRANSPARENT, SyzweftDesign.RADIUS_MD, false));
        SpringEngine.attachPress(row);

        int tint = danger ? SyzweftDesign.STATE_ERROR : SyzweftDesign.TEXT_PRIMARY;
        ImageView ico = new ImageView(activity);
        ico.setImageDrawable(SyzweftDesign.icon(activity, iconRes, danger ? SyzweftDesign.STATE_ERROR : SyzweftDesign.ACCENT_BRIGHT));
        LayoutParams ilp = new LayoutParams(dp(20), dp(20));
        ilp.setMarginEnd(dp(16));
        row.addView(ico, ilp);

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

        if (!danger) {
            ImageView chev = new ImageView(activity);
            chev.setImageDrawable(SyzweftDesign.icon(activity, R.drawable.chat_chevron_right, SyzweftDesign.TEXT_TERTIARY));
            row.addView(chev, new LayoutParams(dp(16), dp(16)));
        }
        row.setOnClickListener(v -> {
            SpringEngine.Haptics.click(v);
            onClick.run();
        });
        group.addView(row);
    }

    private void callDetails(JSONObject event) {
        boolean video = event.optBoolean("video");
        String target = event.optString("target");
        String direction = event.optBoolean("outgoing") ? "Outgoing" : "Incoming";
        String outcome = event.optBoolean("answered") ? "Answered" : event.optBoolean("declined")
            ? "Declined" : event.optBoolean("outgoing") ? "No answer" : "Missed";
        String date = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM,
            java.text.DateFormat.SHORT).format(new Date(event.optLong("time") * 1000L));
        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(VERTICAL);
        LinearLayout card = buildFlatGroup();
        TextView title = new TextView(activity);
        SyzweftDesign.applyText(title, SyzweftDesign.HEADING, SyzweftDesign.BOLD, SyzweftDesign.TEXT_PRIMARY, false);
        title.setText(event.optString("label"));
        title.setPadding(dp(16), dp(16), dp(16), 0);
        card.addView(title);
        TextView detail = new TextView(activity);
        SyzweftDesign.applyText(detail, SyzweftDesign.SECONDARY, SyzweftDesign.REGULAR, SyzweftDesign.TEXT_SECONDARY, false);
        detail.setLineSpacing(dp(5), 1);
        detail.setText(direction + (video ? " video" : " voice") + " call · " + outcome + "\n" + date);
        detail.setPadding(dp(16), dp(6), dp(16), dp(16));
        card.addView(detail);
        body.addView(card);
        android.app.Dialog dialog = ChatChrome.bottomSheet(activity, "Call details", body);
        addSettingsRow(body, 0, video ? R.drawable.chat_video : R.drawable.chat_phone,
            "Call back", video ? "Video call" : "Voice call", false, () -> {
                dialog.dismiss();
                host.onStartCallFromHistory(target, video);
            });
        addSettingsRow(body, 0, R.drawable.chat_chats, "Message", "Open conversation", false, () -> {
            dialog.dismiss();
            host.onPickConversation(target);
        });
    }

    private int dp(int n) {
        return SyzweftDesign.dp(activity, n);
    }

    private static final class HomeRow {
        final int kind; // 0 = chat, 1 = call, 2 = onboarding footer
        final JSONObject data;

        HomeRow(int kind, JSONObject data) {
            this.kind = kind;
            this.data = data;
        }

        static HomeRow chat(JSONObject item) { return new HomeRow(0, item); }
        static HomeRow call(JSONObject item) { return new HomeRow(1, item); }
        static HomeRow onboarding() { return new HomeRow(2, null); }
    }

    private final class HomeListAdapter extends BaseAdapter {
        private final List<HomeRow> rows = new ArrayList<>();
        private final DateFormat shortDate = DateFormat.getDateInstance(DateFormat.SHORT);
        private final DateFormat shortTime = DateFormat.getTimeInstance(DateFormat.SHORT);

        void setRows(List<HomeRow> next) {
            rows.clear();
            rows.addAll(next);
            notifyDataSetChanged();
        }

        @Override public int getViewTypeCount() { return 3; }
        @Override public int getItemViewType(int position) { return rows.get(position).kind; }
        @Override public int getCount() { return rows.size(); }
        @Override public HomeRow getItem(int position) { return rows.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override public View getView(int position, View convertView, ViewGroup parent) {
            HomeRow row = rows.get(position);
            if (row.kind == 2) {
                LinearLayout wrap = new LinearLayout(activity);
                wrap.setPadding(dp(16), dp(6), dp(16), dp(16));
                wrap.addView(buildOnboardingCard(), new LayoutParams(-1, -2));
                return wrap;
            }
            if (row.kind == 1) {
                return bindCallRow(row, convertView);
            }
            return bindChatRow(row.data, convertView);
        }

        private View bindChatRow(JSONObject item, View convertView) {
            LinearLayout row;
            FrameLayout avatarHost;
            TextView nameView;
            TextView tagView;
            ImageView muteView;
            TextView timeView;
            ImageView statusIco;
            TextView snippetView;
            TextView unreadBadge;

            if (convertView instanceof LinearLayout && convertView.getTag() instanceof View[]) {
                row = (LinearLayout) convertView;
                View[] refs = (View[]) row.getTag();
                avatarHost = (FrameLayout) refs[0];
                nameView = (TextView) refs[1];
                tagView = (TextView) refs[2];
                muteView = (ImageView) refs[3];
                timeView = (TextView) refs[4];
                statusIco = (ImageView) refs[5];
                snippetView = (TextView) refs[6];
                unreadBadge = (TextView) refs[7];
            } else {
                row = new LinearLayout(activity);
                row.setOrientation(HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setMinimumHeight(dp(72));
                row.setPadding(dp(20), dp(14), dp(20), dp(14));
                row.setBackground(SyzweftDesign.pressable(activity, Color.TRANSPARENT, 0, false));
                SpringEngine.attachPress(row);

                avatarHost = new FrameLayout(activity);
                row.addView(avatarHost, new LayoutParams(dp(48), dp(48)));

                LinearLayout col = new LinearLayout(activity);
                col.setOrientation(VERTICAL);
                col.setPadding(dp(12), 0, 0, 0);

                LinearLayout top = new LinearLayout(activity);
                top.setOrientation(HORIZONTAL);
                top.setGravity(Gravity.CENTER_VERTICAL);
                nameView = new TextView(activity);
                nameView.setSingleLine(true);
                nameView.setEllipsize(TextUtils.TruncateAt.END);
                top.addView(nameView, new LayoutParams(0, -2, 1));

                tagView = new TextView(activity);
                tagView.setPadding(dp(6), dp(2), dp(6), dp(2));
                LayoutParams tlp = new LayoutParams(-2, -2);
                tlp.setMarginStart(dp(6));
                top.addView(tagView, tlp);

                muteView = new ImageView(activity);
                muteView.setImageDrawable(SyzweftDesign.icon(activity, R.drawable.chat_mute, SyzweftDesign.TEXT_TERTIARY));
                LayoutParams mlp = new LayoutParams(dp(14), dp(14));
                mlp.setMarginStart(dp(6));
                top.addView(muteView, mlp);


                timeView = new TextView(activity);
                timeView.setPadding(dp(8), 0, 0, 0);
                top.addView(timeView);
                col.addView(top);

                LinearLayout bot = new LinearLayout(activity);
                bot.setOrientation(HORIZONTAL);
                bot.setGravity(Gravity.CENTER_VERTICAL);
                bot.setPadding(0, dp(5), 0, 0);

                statusIco = new ImageView(activity);
                LayoutParams silp = new LayoutParams(dp(14), dp(14));
                silp.setMarginEnd(dp(5));
                bot.addView(statusIco, silp);

                snippetView = new TextView(activity);
                snippetView.setSingleLine(true);
                snippetView.setEllipsize(TextUtils.TruncateAt.END);
                bot.addView(snippetView, new LayoutParams(0, -2, 1));

                unreadBadge = new TextView(activity);
                unreadBadge.setGravity(Gravity.CENTER);
                unreadBadge.setMinWidth(dp(20));
                unreadBadge.setMinHeight(dp(20));
                unreadBadge.setPadding(dp(6), dp(2), dp(6), dp(2));
                unreadBadge.setBackground(SyzweftDesign.surface(activity, SyzweftDesign.ACCENT, SyzweftDesign.RADIUS_FULL));
                LayoutParams ublp = new LayoutParams(-2, -2);
                ublp.setMarginStart(dp(8));
                bot.addView(unreadBadge, ublp);

                col.addView(bot);
                row.addView(col, new LayoutParams(0, -2, 1));
                row.setTag(new View[] { avatarHost, nameView, tagView, muteView, timeView, statusIco, snippetView, unreadBadge });
            }

            String id = item.optString("id");
            String name = item.optString("label");
            boolean isSelf = item.optBoolean("is_self");
            boolean isBlocked = item.optBoolean("blocked");
            boolean isMuted = item.optBoolean("muted");
            int unread = item.optInt("unread");
            JSONObject last = item.optJSONObject("last");

            avatarHost.removeAllViews();
            avatarHost.addView(SyzweftDesign.avatar(activity, name, id, item.optString("avatar"),
                48, SyzweftDesign.RADIUS_AVATAR, isSelf));

            SyzweftDesign.applyText(nameView, 16, SyzweftDesign.BOLD,
                isBlocked ? SyzweftDesign.TEXT_SECONDARY : SyzweftDesign.TEXT_PRIMARY, false);
            nameView.setText(name);

            if (isBlocked) {
                tagView.setVisibility(VISIBLE);
                SyzweftDesign.applyText(tagView, SyzweftDesign.MICRO, SyzweftDesign.BOLD, SyzweftDesign.STATE_ERROR, false);
                tagView.setBackground(SyzweftDesign.surface(activity, SyzweftDesign.ACCENT_WASH, SyzweftDesign.RADIUS_XS));
                tagView.setText("Blocked");
            } else {
                tagView.setVisibility(GONE);
            }
            muteView.setVisibility(isMuted ? VISIBLE : GONE);

            if (last != null && last.optLong("time") > 0) {
                Date d = new Date(last.optLong("time") * 1000L);
                DateFormat fmt = shortDate.format(d).equals(shortDate.format(new Date())) ? shortTime : shortDate;
                SyzweftDesign.applyText(timeView, SyzweftDesign.CAPTION, SyzweftDesign.REGULAR,
                    unread > 0 ? SyzweftDesign.ACCENT_BRIGHT : SyzweftDesign.TEXT_SECONDARY, true);
                timeView.setText(fmt.format(d));
            } else {
                timeView.setText("");
            }

            String draft = drafts.getOrDefault(id, "").trim();
            String preview = item.has("members") ? item.optInt("members") + " members"
                : isSelf ? "Notes to self" : "Encrypted chat";
            boolean showStatus = false;
            if (!draft.isEmpty()) {
                preview = "Draft · " + draft;
            } else if (last != null) {
                JSONObject file = last.optJSONObject("attachment");
                if (file == null) {
                    preview = last.optString("text");
                } else if (file.optJSONObject("voice") != null) {
                    int ms = file.optJSONObject("voice").optInt("duration_ms");
                    preview = "Voice note · " + InlineVoiceRecorder.duration(ms + 500);
                } else {
                    int k = MediaCache.kind(file);
                    preview = k == 0 ? "Photo" : k == 1 ? "Video" : file.optString("name");
                }
                if (last.optBoolean("outgoing") && !isSelf) {
                    showStatus = true;
                    boolean delivered = last.optBoolean("delivered");
                    statusIco.setImageDrawable(SyzweftDesign.icon(activity,
                        delivered ? R.drawable.chat_checks : "queued".equals(last.optString("relay_status")) ? R.drawable.chat_check : R.drawable.chat_clock,
                        SyzweftDesign.TEXT_SECONDARY));
                }
            }
            statusIco.setVisibility(showStatus ? VISIBLE : GONE);
            SyzweftDesign.applyText(snippetView, 14,
                unread > 0 ? SyzweftDesign.MEDIUM : SyzweftDesign.REGULAR,
                !draft.isEmpty() ? SyzweftDesign.ACCENT_BRIGHT : unread > 0 ? SyzweftDesign.TEXT_PRIMARY : SyzweftDesign.TEXT_SECONDARY,
                false);
            snippetView.setText(preview);

            if (unread > 0) {
                unreadBadge.setVisibility(VISIBLE);
                SyzweftDesign.applyText(unreadBadge, SyzweftDesign.MICRO, SyzweftDesign.BOLD, SyzweftDesign.ACTION_INK, true);
                unreadBadge.setText(unread > 99 ? "99+" : Integer.toString(unread));
                unreadBadge.setContentDescription("Unread: " + unread);
            } else {
                unreadBadge.setVisibility(GONE);
            }

            row.setOnClickListener(v -> {
                SpringEngine.Haptics.tick(v);
                host.onPickConversation(id);
            });
            row.setOnLongClickListener(v -> {
                SpringEngine.Haptics.click(v);
                host.onLongPressConversation(item);
                return true;
            });
            return row;
        }

        private View bindCallRow(HomeRow homeRow, View convertView) {
            JSONObject ev = homeRow.data;
            LinearLayout row;
            FrameLayout avatarHost;
            TextView title;
            TextView meta;
            ImageButton callBtn;

            if (convertView instanceof LinearLayout && convertView.getTag() instanceof View[]) {
                row = (LinearLayout) convertView;
                View[] refs = (View[]) row.getTag();
                avatarHost = (FrameLayout) refs[0];
                title = (TextView) refs[1];
                meta = (TextView) refs[2];
                callBtn = (ImageButton) refs[3];
            } else {
                row = new LinearLayout(activity);
                row.setOrientation(HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setMinimumHeight(dp(72));
                row.setPadding(dp(16), dp(10), dp(12), dp(10));
                row.setBackground(SyzweftDesign.pressable(activity, Color.TRANSPARENT, 0, false));
                SpringEngine.attachPress(row);

                avatarHost = new FrameLayout(activity);
                row.addView(avatarHost, new LayoutParams(dp(48), dp(48)));

                LinearLayout col = new LinearLayout(activity);
                col.setOrientation(VERTICAL);
                col.setPadding(dp(12), 0, dp(8), 0);
                title = new TextView(activity);
                title.setSingleLine(true);
                title.setEllipsize(TextUtils.TruncateAt.END);
                col.addView(title);
                meta = new TextView(activity);
                meta.setPadding(0, dp(3), 0, 0);
                col.addView(meta);
                row.addView(col, new LayoutParams(0, -2, 1));

                callBtn = new ImageButton(activity);
                callBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
                callBtn.setBackground(SyzweftDesign.pressable(activity, SyzweftDesign.SURFACE_CARD, SyzweftDesign.RADIUS_AVATAR, false));
                SpringEngine.attachPress(callBtn);
                row.addView(callBtn, new LayoutParams(dp(48), dp(48)));
                row.setTag(new View[] { avatarHost, title, meta, callBtn });
            }

            String target = ev.optString("target");
            String label = ev.optString("label");
            boolean video = ev.optBoolean("video");
            String state = ev.optBoolean("declined") ? "Declined"
                : ev.optBoolean("outgoing") ? "Outgoing"
                : ev.optBoolean("answered") ? "Incoming" : "Missed";
            boolean missed = "Missed".equals(state);

            avatarHost.removeAllViews();
            avatarHost.addView(SyzweftDesign.avatar(activity, label, target, ev.optString("avatar"),
                48, SyzweftDesign.RADIUS_AVATAR, false));

            SyzweftDesign.applyText(title, SyzweftDesign.BODY, SyzweftDesign.BOLD,
                missed ? SyzweftDesign.STATE_ERROR : SyzweftDesign.TEXT_PRIMARY, false);
            title.setText(label);

            Date stamp = new Date(ev.optLong("time") * 1000L);
            String when = shortTime.format(stamp);
            if (!shortDate.format(stamp).equals(shortDate.format(new Date()))) {
                when = new java.text.SimpleDateFormat("MMM d", Locale.getDefault()).format(stamp) + ", " + when;
            }
            SyzweftDesign.applyText(meta, SyzweftDesign.SECONDARY, SyzweftDesign.REGULAR,
                SyzweftDesign.TEXT_SECONDARY, true);
            meta.setText(state + (video ? " video call · " : " voice call · ") + when);

            callBtn.setImageDrawable(SyzweftDesign.icon(activity, R.drawable.chat_info,
                SyzweftDesign.ACCENT_BRIGHT));
            callBtn.setContentDescription("Call details for " + label);
            callBtn.setOnClickListener(v -> {
                SpringEngine.Haptics.click(v);
                callDetails(ev);
            });
            row.setOnClickListener(v -> {
                SpringEngine.Haptics.tick(v);
                host.onPickConversation(target);
            });
            return row;
        }
    }
}
