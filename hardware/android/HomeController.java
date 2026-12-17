package dev.syzweft.signingtest;

import android.app.Activity;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.format.Formatter;
import android.view.Gravity;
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
 * Rebuilt Android Home screen: strong header typography, borderless 44dp squircle avatars,
 * compact conversation rows without full-width separators, compact inline filter chips,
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
        void onOpenScanInvite();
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
    private final ImageButton scanBtn;
    private final ImageButton newChatBtn;

    private final LinearLayout transferStrip;
    private final LinearLayout searchFilterHost;
    private final EditText searchInput;
    private final LinearLayout filterBar;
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

    private final LinearLayout navChats;
    private final ImageView navChatsIco;
    private final TextView navChatsLbl;
    private final View navChatsDot;
    private final LinearLayout navCalls;
    private final ImageView navCallsIco;
    private final TextView navCallsLbl;
    private final LinearLayout navSettings;
    private final ImageView navSettingsIco;
    private final TextView navSettingsLbl;

    private int activeTab = TAB_CHATS;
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
        topBar.setPadding(dp(16), dp(8), dp(10), dp(8));

        myAvatarWrap = new FrameLayout(activity);
        myAvatarWrap.setContentDescription("My profile");
        SpringEngine.attachPress(myAvatarWrap);
        myAvatarWrap.setOnClickListener(v -> {
            SpringEngine.Haptics.tick(v);
            host.onOpenMyProfile();
        });
        myAvatarWrap.addView(SyzweftDesign.avatar(activity, "Me", "", null, 36, 11, true));
        LayoutParams myLp = new LayoutParams(dp(36), dp(36));
        myLp.setMarginEnd(dp(12));
        topBar.addView(myAvatarWrap, myLp);

        titleView = new TextView(activity);
        SyzweftDesign.applyText(titleView, SyzweftDesign.TITLE, SyzweftDesign.BOLD, SyzweftDesign.TEXT_PRIMARY, false);
        titleView.setLetterSpacing(-0.025f);
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        topBar.addView(titleView, new LayoutParams(0, -2, 1));

        netChip = new LinearLayout(activity);
        netChip.setId(R.id.szw_net_status);
        netChip.setOrientation(HORIZONTAL);
        netChip.setGravity(Gravity.CENTER_VERTICAL);
        netChip.setPadding(dp(10), dp(6), dp(10), dp(6));
        netChip.setBackground(SyzweftDesign.pressable(activity, SyzweftDesign.SURFACE_CARD, SyzweftDesign.RADIUS_SM, false));
        SpringEngine.attachPress(netChip);
        netDot = new View(activity);
        LayoutParams ndLp = new LayoutParams(dp(7), dp(7));
        ndLp.setMarginEnd(dp(6));
        netChip.addView(netDot, ndLp);
        netLabel = new TextView(activity);
        SyzweftDesign.applyText(netLabel, SyzweftDesign.CAPTION, SyzweftDesign.SEMIBOLD, SyzweftDesign.TEXT_SECONDARY, false);
        netChip.addView(netLabel);
        netChip.setOnClickListener(v -> {
            SpringEngine.Haptics.tick(v);
            host.onOpenNetworkDetails();
        });
        LayoutParams ncLp = new LayoutParams(-2, -2);
        ncLp.setMarginEnd(dp(6));
        topBar.addView(netChip, ncLp);

        scanBtn = topActionBtn(R.drawable.chat_qr, "Scan invite", v -> host.onOpenScanInvite());
        topBar.addView(scanBtn);

        newChatBtn = topActionBtn(R.drawable.chat_compose, "New chat", host::onOpenNewChatMenu);
        newChatBtn.setId(R.id.szw_new_chat_btn);
        topBar.addView(newChatBtn);
        addView(topBar, new LayoutParams(-1, -2));

        // Transfer strip on Home
        transferStrip = new LinearLayout(activity);
        transferStrip.setOrientation(VERTICAL);
        transferStrip.setVisibility(GONE);
        addView(transferStrip, new LayoutParams(-1, -2));

        // Search + Compact inline filter chips (NO oversized segmented track)
        searchFilterHost = new LinearLayout(activity);
        searchFilterHost.setOrientation(VERTICAL);
        searchFilterHost.setPadding(dp(16), dp(2), dp(16), dp(8));
        addView(searchFilterHost, new LayoutParams(-1, -2));

        LinearLayout searchWrap = new LinearLayout(activity);
        searchWrap.setOrientation(HORIZONTAL);
        searchWrap.setGravity(Gravity.CENTER_VERTICAL);
        searchWrap.setBackground(SyzweftDesign.surface(activity, SyzweftDesign.SURFACE_ELEVATED, SyzweftDesign.RADIUS_AVATAR));
        searchWrap.setPadding(dp(12), 0, dp(12), 0);
        ImageView searchIco = new ImageView(activity);
        searchIco.setImageDrawable(SyzweftDesign.icon(activity, R.drawable.chat_search, SyzweftDesign.TEXT_TERTIARY));
        LayoutParams siLp = new LayoutParams(dp(18), dp(18));
        siLp.setMarginEnd(dp(8));
        searchWrap.addView(searchIco, siLp);
        searchInput = new EditText(activity);
        searchInput.setId(R.id.szw_home_search);
        searchInput.setHint("Search chats");
        searchInput.setHintTextColor(SyzweftDesign.TEXT_TERTIARY);
        SyzweftDesign.applyText(searchInput, SyzweftDesign.BODY, SyzweftDesign.REGULAR, SyzweftDesign.TEXT_PRIMARY, false);
        searchInput.setSingleLine(true);
        searchInput.setBackground(null);
        searchInput.setMinHeight(dp(42));
        searchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { refreshList(); }
            @Override public void afterTextChanged(Editable s) {}
        });
        searchWrap.addView(searchInput, new LayoutParams(0, -2, 1));
        searchFilterHost.addView(searchWrap, new LayoutParams(-1, -2));

        filterBar = new LinearLayout(activity);
        filterBar.setOrientation(HORIZONTAL);
        filterBar.setPadding(0, dp(10), 0, 0);
        String[] chipLabels = { "All", "Unread", "Groups" };
        for (int i = 0; i < chipLabels.length; i++) {
            final int idx = i;
            TextView chip = new TextView(activity);
            chip.setText(chipLabels[i]);
            chip.setGravity(Gravity.CENTER);
            chip.setMinHeight(dp(34));
            chip.setPadding(dp(14), dp(6), dp(14), dp(6));
            SpringEngine.attachPress(chip);
            chip.setOnClickListener(v -> {
                SpringEngine.Haptics.tick(v);
                chatFilter = idx;
                syncFilterChips();
                refreshList();
            });
            LayoutParams clp = new LayoutParams(-2, -2);
            if (i > 0) clp.setMarginStart(dp(8));
            filterBar.addView(chip, clp);
            filterChips[i] = chip;
        }
        searchFilterHost.addView(filterBar, new LayoutParams(-1, -2));

        // Main stage
        stage = new FrameLayout(activity);
        stage.setBackgroundColor(SyzweftDesign.BG_AMOLED);
        addView(stage, new LayoutParams(-1, 0, 1));

        listAdapter = new HomeListAdapter();
        listView = new ListView(activity);
        listView.setId(R.id.szw_chat_list);
        listView.setContentDescription("Conversations");
        listView.setDivider(null);
        listView.setClipToPadding(false);
        listView.setPadding(0, dp(2), 0, dp(16));
        listView.setBackgroundColor(SyzweftDesign.BG_AMOLED);
        listView.setAdapter(listAdapter);
        stage.addView(listView, new FrameLayout.LayoutParams(-1, -1));

        // Empty / Onboarding view (shown when no external chats exist)
        onboardingScroll = new ScrollView(activity);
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
        bottomNav.setBackgroundColor(SyzweftDesign.SURFACE_SUBTLE);
        bottomNav.setPadding(dp(8), dp(4), dp(8), dp(4));
        bottomNav.setMinimumHeight(dp(60));

        navChatsIco = new ImageView(activity);
        navChatsLbl = new TextView(activity);
        navChatsDot = new View(activity);
        navChats = buildNavTab(R.id.szw_nav_chats, R.drawable.chat_chats, "Chats", navChatsIco, navChatsLbl, navChatsDot,
            () -> switchTab(TAB_CHATS));
        bottomNav.addView(navChats, new LayoutParams(0, dp(56), 1));

        navCallsIco = new ImageView(activity);
        navCallsLbl = new TextView(activity);
        navCalls = buildNavTab(R.id.szw_nav_calls, R.drawable.chat_phone, "Calls", navCallsIco, navCallsLbl, null,
            () -> switchTab(TAB_CALLS));
        bottomNav.addView(navCalls, new LayoutParams(0, dp(56), 1));

        navSettingsIco = new ImageView(activity);
        navSettingsLbl = new TextView(activity);
        navSettings = buildNavTab(R.id.szw_nav_settings, R.drawable.chat_settings, "Settings", navSettingsIco, navSettingsLbl, null,
            () -> switchTab(TAB_SETTINGS));
        bottomNav.addView(navSettings, new LayoutParams(0, dp(56), 1));

        addView(bottomNav, new LayoutParams(-1, -2));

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
            ImageView iconOut, TextView lblOut, View dotOut, Runnable onClick) {
        LinearLayout tab = new LinearLayout(activity);
        tab.setId(id);
        tab.setOrientation(VERTICAL);
        tab.setGravity(Gravity.CENTER);
        tab.setContentDescription(label);
        tab.setBackground(SyzweftDesign.pressable(activity, Color.TRANSPARENT, SyzweftDesign.RADIUS_SM, false));
        SpringEngine.attachPress(tab);

        FrameLayout iconHost = new FrameLayout(activity);
        iconOut.setImageResource(iconRes);
        iconHost.addView(iconOut, new FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER));
        if (dotOut != null) {
            dotOut.setBackground(SyzweftDesign.surface(activity, SyzweftDesign.CRIMSON_BRIGHT, SyzweftDesign.RADIUS_FULL));
            dotOut.setVisibility(GONE);
            FrameLayout.LayoutParams dlp = new FrameLayout.LayoutParams(dp(7), dp(7), Gravity.TOP | Gravity.END);
            iconHost.addView(dotOut, dlp);
        }
        tab.addView(iconHost, new LayoutParams(dp(28), dp(24)));

        lblOut.setText(label);
        lblOut.setGravity(Gravity.CENTER);
        lblOut.setPadding(0, dp(3), 0, 0);
        tab.addView(lblOut);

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
        card.setBackground(SyzweftDesign.surface(activity, SyzweftDesign.SURFACE_CARD, SyzweftDesign.RADIUS_LG));
        card.setPadding(dp(22), dp(24), dp(22), dp(22));

        ImageView emblem = new ImageView(activity);
        emblem.setImageDrawable(SyzweftDesign.icon(activity, R.drawable.chat_brand, SyzweftDesign.CRIMSON_BRIGHT));
        card.addView(emblem, new LayoutParams(dp(38), dp(38)));

        TextView h = new TextView(activity);
        SyzweftDesign.applyText(h, SyzweftDesign.HEADING, SyzweftDesign.BOLD, SyzweftDesign.TEXT_PRIMARY, false);
        h.setText("End-to-end encrypted chats");
        h.setGravity(Gravity.CENTER);
        h.setPadding(0, dp(12), 0, 0);
        card.addView(h);

        TextView sub = new TextView(activity);
        SyzweftDesign.applyText(sub, SyzweftDesign.SECONDARY, SyzweftDesign.REGULAR, SyzweftDesign.TEXT_SECONDARY, false);
        sub.setText("Share a single-use link or scan a QR code. Stay open until connected.");
        sub.setGravity(Gravity.CENTER);
        sub.setLineSpacing(dp(3), 1f);
        sub.setPadding(0, dp(6), 0, dp(18));
        card.addView(sub);

        Button invite = new Button(activity);
        invite.setText("Invite someone");
        invite.setAllCaps(false);
        invite.setStateListAnimator(null);
        SyzweftDesign.applyText(invite, SyzweftDesign.BODY, SyzweftDesign.SEMIBOLD, SyzweftDesign.ON_CRIMSON, false);
        invite.setMinHeight(dp(SyzweftDesign.TOUCH_MIN));
        invite.setMinimumHeight(dp(SyzweftDesign.TOUCH_MIN));
        invite.setBackground(SyzweftDesign.pressable(activity, SyzweftDesign.CRIMSON, SyzweftDesign.RADIUS_SM + 2, true));
        SpringEngine.attachPress(invite);
        invite.setOnClickListener(v -> {
            SpringEngine.Haptics.click(v);
            host.onShareInvite();
        });
        card.addView(invite, new LayoutParams(-1, -2));

        Button pair = new Button(activity);
        pair.setText("I have a link or QR");
        pair.setAllCaps(false);
        pair.setStateListAnimator(null);
        SyzweftDesign.applyText(pair, SyzweftDesign.SECONDARY, SyzweftDesign.SEMIBOLD, SyzweftDesign.TEXT_PRIMARY, false);
        pair.setMinHeight(dp(SyzweftDesign.TOUCH_MIN));
        pair.setMinimumHeight(dp(SyzweftDesign.TOUCH_MIN));
        pair.setBackground(SyzweftDesign.pressable(activity, SyzweftDesign.SURFACE_ELEVATED, SyzweftDesign.RADIUS_SM + 2, false));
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

    void switchTab(int tab) {
        if (tab != TAB_SETTINGS) previousNonSettingsTab = tab;
        activeTab = tab;
        boolean settings = tab == TAB_SETTINGS;
        boolean callsTab = tab == TAB_CALLS;

        titleView.setText(settings ? "Settings" : callsTab ? "Calls" : "Chats");
        searchInput.setHint(callsTab ? "Search calls" : "Search chats");
        searchFilterHost.setVisibility(settings ? GONE : VISIBLE);
        filterBar.setVisibility(callsTab || settings ? GONE : VISIBLE);
        scanBtn.setVisibility(tab == TAB_CHATS ? VISIBLE : GONE);
        newChatBtn.setVisibility(tab == TAB_CHATS ? VISIBLE : GONE);
        myAvatarWrap.setVisibility(settings ? GONE : VISIBLE);
        netChip.setVisibility(settings ? GONE : VISIBLE);

        styleNavTab(navChatsIco, navChatsLbl, R.drawable.chat_chats, tab == TAB_CHATS);
        styleNavTab(navCallsIco, navCallsLbl, R.drawable.chat_phone, tab == TAB_CALLS);
        styleNavTab(navSettingsIco, navSettingsLbl, R.drawable.chat_settings, tab == TAB_SETTINGS);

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

    void clearSearch() {
        searchInput.setText("");
    }

    private void styleNavTab(ImageView ico, TextView lbl, int res, boolean active) {
        int icoColor = active ? SyzweftDesign.CRIMSON_BRIGHT : SyzweftDesign.TEXT_SECONDARY;
        int lblColor = active ? SyzweftDesign.TEXT_PRIMARY : SyzweftDesign.TEXT_SECONDARY;
        ico.setImageDrawable(SyzweftDesign.icon(activity, res, icoColor));
        SyzweftDesign.applyText(lbl, SyzweftDesign.MICRO,
            active ? SyzweftDesign.SEMIBOLD : SyzweftDesign.REGULAR, lblColor, false);
    }

    private void syncFilterChips() {
        for (int i = 0; i < filterChips.length; i++) {
            boolean active = i == chatFilter;
            SyzweftDesign.applyText(filterChips[i], SyzweftDesign.CAPTION,
                active ? SyzweftDesign.SEMIBOLD : SyzweftDesign.MEDIUM,
                active ? SyzweftDesign.ON_CRIMSON : SyzweftDesign.TEXT_SECONDARY, false);
            filterChips[i].setBackground(SyzweftDesign.pressable(activity,
                active ? SyzweftDesign.CRIMSON_WASH : SyzweftDesign.SURFACE_CARD,
                SyzweftDesign.RADIUS_SM, false));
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
            this.deviceId, this.myProfile.optString("avatar"), 36, 11, true));

        // Network chip
        boolean direct = "direct".equals(networkMode);
        boolean internet = "internet".equals(networkMode);
        String label = !osOnline ? "Offline" : direct ? "Direct only" : internet ? "Connected" : "Connecting…";
        int dotColor = !osOnline ? SyzweftDesign.STATE_INFO
            : (direct || internet) ? SyzweftDesign.STATE_SUCCESS
            : SyzweftDesign.STATE_WARNING;
        netDot.setBackground(SyzweftDesign.surface(activity, dotColor, SyzweftDesign.RADIUS_FULL));
        netLabel.setText(label);
        netLabel.setTextColor(!osOnline || (!direct && !internet) ? SyzweftDesign.TEXT_SECONDARY : SyzweftDesign.TEXT_PRIMARY);
        netChip.setContentDescription(label);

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
                int start = i;
                while (i + 1 < calls.length() && sameCalls(call, calls.optJSONObject(i + 1))) i++;
                rows.add(HomeRow.call(call, i - start + 1));
            }
            onboardingScroll.setVisibility(GONE);
            if (rows.isEmpty()) {
                listView.setVisibility(GONE);
                emptyFilterBox.setVisibility(VISIBLE);
                emptyFilterIcon.setImageDrawable(SyzweftDesign.icon(activity, R.drawable.chat_phone, SyzweftDesign.TEXT_TERTIARY));
                emptyFilterTitle.setText(query.isEmpty() ? "No recent calls" : "No matching calls");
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
            if (!name.toLowerCase(Locale.ROOT).contains(query)) continue;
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
        pTitle.setText(myName.isEmpty() ? "Set up your profile" : myName);
        pCol.addView(pTitle);
        TextView pSub = new TextView(activity);
        SyzweftDesign.applyText(pSub, SyzweftDesign.SECONDARY, SyzweftDesign.REGULAR, SyzweftDesign.TEXT_SECONDARY, false);
        pSub.setText(!handle.isEmpty() ? handle + (bio.isEmpty() ? "" : " · " + bio)
            : !bio.isEmpty() ? bio : "Add photo, display name & bio");
        pSub.setSingleLine(true);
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
        settingsBody.addView(profileGroup);

        // Group 1: Privacy & Security
        addSettingsHeading("Privacy & Security");
        LinearLayout privGroup = buildFlatGroup();
        addSettingsRow(privGroup, R.id.szw_settings_privacy, R.drawable.chat_shield,
            "Privacy", "Typing indicators, read receipts & safety", false, host::onOpenPrivacySettings);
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
        addSettingsHeading("Media & Migration");
        LinearLayout mediaGroup = buildFlatGroup();
        addSettingsRow(mediaGroup, R.id.szw_settings_media, R.drawable.chat_files,
            "Shared media", "Browse photos, videos & documents", false, host::onOpenSharedMediaHub);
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
        ico.setImageDrawable(SyzweftDesign.icon(activity, iconRes, danger ? SyzweftDesign.STATE_ERROR : SyzweftDesign.CRIMSON_BRIGHT));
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

    private static boolean sameCalls(JSONObject first, JSONObject next) {
        if (next == null || !first.optString("target").equals(next.optString("target"))) return false;
        for (String k : new String[] { "outgoing", "video", "answered", "declined" }) {
            if (first.optBoolean(k) != next.optBoolean(k)) return false;
        }
        return Math.abs(first.optLong("time") - next.optLong("time")) < 3600;
    }

    private int dp(int n) {
        return SyzweftDesign.dp(activity, n);
    }

    private static final class HomeRow {
        final int kind; // 0 = chat, 1 = call, 2 = onboarding footer
        final JSONObject data;
        final int count;

        HomeRow(int kind, JSONObject data, int count) {
            this.kind = kind;
            this.data = data;
            this.count = count;
        }

        static HomeRow chat(JSONObject item) { return new HomeRow(0, item, 1); }
        static HomeRow call(JSONObject item, int count) { return new HomeRow(1, item, count); }
        static HomeRow onboarding() { return new HomeRow(2, null, 0); }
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
                wrap.setPadding(dp(16), dp(14), dp(16), dp(16));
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
                row.setMinimumHeight(dp(64));
                row.setPadding(dp(16), dp(10), dp(16), dp(10));
                row.setBackground(SyzweftDesign.pressable(activity, Color.TRANSPARENT, 0, false));
                SpringEngine.attachPress(row);

                avatarHost = new FrameLayout(activity);
                row.addView(avatarHost, new LayoutParams(dp(44), dp(44)));

                LinearLayout col = new LinearLayout(activity);
                col.setOrientation(VERTICAL);
                col.setPadding(dp(12), 0, 0, 0);

                LinearLayout top = new LinearLayout(activity);
                top.setOrientation(HORIZONTAL);
                top.setGravity(Gravity.CENTER_VERTICAL);
                nameView = new TextView(activity);
                nameView.setSingleLine(true);
                nameView.setEllipsize(TextUtils.TruncateAt.END);
                top.addView(nameView, new LayoutParams(-2, -2));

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

                top.addView(new View(activity), new LayoutParams(0, 1, 1));

                timeView = new TextView(activity);
                timeView.setPadding(dp(8), 0, 0, 0);
                top.addView(timeView);
                col.addView(top);

                LinearLayout bot = new LinearLayout(activity);
                bot.setOrientation(HORIZONTAL);
                bot.setGravity(Gravity.CENTER_VERTICAL);
                bot.setPadding(0, dp(3), 0, 0);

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
                unreadBadge.setBackground(SyzweftDesign.surface(activity, SyzweftDesign.CRIMSON, SyzweftDesign.RADIUS_FULL));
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
                44, SyzweftDesign.RADIUS_AVATAR, isSelf));

            SyzweftDesign.applyText(nameView, SyzweftDesign.BODY, SyzweftDesign.SEMIBOLD,
                isBlocked ? SyzweftDesign.TEXT_SECONDARY : SyzweftDesign.TEXT_PRIMARY, false);
            nameView.setText(name);

            if (isSelf) {
                tagView.setVisibility(VISIBLE);
                SyzweftDesign.applyText(tagView, SyzweftDesign.MICRO, SyzweftDesign.BOLD, SyzweftDesign.CRIMSON_BRIGHT, false);
                tagView.setBackground(SyzweftDesign.surface(activity, SyzweftDesign.CRIMSON_WASH, SyzweftDesign.RADIUS_XS));
                tagView.setText("YOU");
            } else if (isBlocked) {
                tagView.setVisibility(VISIBLE);
                SyzweftDesign.applyText(tagView, SyzweftDesign.MICRO, SyzweftDesign.BOLD, SyzweftDesign.STATE_ERROR, false);
                tagView.setBackground(SyzweftDesign.surface(activity, SyzweftDesign.CRIMSON_WASH, SyzweftDesign.RADIUS_XS));
                tagView.setText("BLOCKED");
            } else {
                tagView.setVisibility(GONE);
            }
            muteView.setVisibility(isMuted ? VISIBLE : GONE);

            if (last != null && last.optLong("time") > 0) {
                Date d = new Date(last.optLong("time") * 1000L);
                DateFormat fmt = shortDate.format(d).equals(shortDate.format(new Date())) ? shortTime : shortDate;
                SyzweftDesign.applyText(timeView, SyzweftDesign.CAPTION, SyzweftDesign.REGULAR,
                    unread > 0 ? SyzweftDesign.CRIMSON_BRIGHT : SyzweftDesign.TEXT_SECONDARY, true);
                timeView.setText(fmt.format(d));
            } else {
                timeView.setText("");
            }

            String draft = drafts.getOrDefault(id, "").trim();
            String preview = item.has("members") ? item.optInt("members") + " members"
                : isSelf ? "Notes to self · Saved on device" : "Encrypted chat";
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
                        delivered ? R.drawable.chat_checks : R.drawable.chat_clock,
                        SyzweftDesign.TEXT_SECONDARY));
                }
            }
            statusIco.setVisibility(showStatus ? VISIBLE : GONE);
            SyzweftDesign.applyText(snippetView, SyzweftDesign.SECONDARY,
                unread > 0 ? SyzweftDesign.MEDIUM : SyzweftDesign.REGULAR,
                !draft.isEmpty() ? SyzweftDesign.CRIMSON_BRIGHT : unread > 0 ? SyzweftDesign.TEXT_PRIMARY : SyzweftDesign.TEXT_SECONDARY,
                false);
            snippetView.setText(preview);

            if (unread > 0) {
                unreadBadge.setVisibility(VISIBLE);
                SyzweftDesign.applyText(unreadBadge, SyzweftDesign.MICRO, SyzweftDesign.BOLD, SyzweftDesign.ON_CRIMSON, true);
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
                row.setMinimumHeight(dp(64));
                row.setPadding(dp(16), dp(10), dp(12), dp(10));
                row.setBackground(SyzweftDesign.pressable(activity, Color.TRANSPARENT, 0, false));
                SpringEngine.attachPress(row);

                avatarHost = new FrameLayout(activity);
                row.addView(avatarHost, new LayoutParams(dp(44), dp(44)));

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
                row.addView(callBtn, new LayoutParams(dp(44), dp(44)));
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
                44, SyzweftDesign.RADIUS_AVATAR, false));

            SyzweftDesign.applyText(title, SyzweftDesign.BODY, SyzweftDesign.SEMIBOLD,
                missed ? SyzweftDesign.STATE_ERROR : SyzweftDesign.TEXT_PRIMARY, false);
            title.setText(label + (homeRow.count > 1 ? " (" + homeRow.count + ")" : ""));

            Date stamp = new Date(ev.optLong("time") * 1000L);
            String when = shortTime.format(stamp);
            if (!shortDate.format(stamp).equals(shortDate.format(new Date()))) {
                when = new java.text.SimpleDateFormat("MMM d", Locale.getDefault()).format(stamp) + ", " + when;
            }
            SyzweftDesign.applyText(meta, SyzweftDesign.SECONDARY, SyzweftDesign.REGULAR,
                SyzweftDesign.TEXT_SECONDARY, true);
            meta.setText(state + (video ? " video call · " : " voice call · ") + when);

            callBtn.setImageDrawable(SyzweftDesign.icon(activity, video ? R.drawable.chat_video : R.drawable.chat_phone,
                SyzweftDesign.CRIMSON_BRIGHT));
            callBtn.setContentDescription(video ? "Video call" : "Voice call");
            callBtn.setOnClickListener(v -> {
                SpringEngine.Haptics.click(v);
                host.onStartCallFromHistory(target, video);
            });
            row.setOnClickListener(v -> {
                SpringEngine.Haptics.tick(v);
                host.onPickConversation(target);
            });
            return row;
        }
    }
}
