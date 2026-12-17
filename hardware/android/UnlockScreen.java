package dev.syzweft.signingtest;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.graphics.drawable.Drawable;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.text.method.PasswordTransformationMethod;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

/**
 * Pure-SDK AMOLED unlock and device setup screen with 4-segment passphrase meter,
 * inline eye toggle, biometric opt-in/unlock, and progressive-disclosure network & migration drawer.
 */
final class UnlockScreen {
    interface Host {
        boolean hasLocalIdentity();
        void onUnlock(String secret, boolean enrollBiometric);
        void onMoveChats();
    }

    private final Activity activity;
    private final Host host;
    private final BiometricUnlock biometric;

    private final ScrollView scroll;
    private final LinearLayout center;
    private final TextView titleView;
    private final TextView subtitleView;
    private final FrameLayout passWrap;
    private final EditText passphrase;
    private final ImageButton revealBtn;
    private final LinearLayout meterRow;
    private final TextView meterLabel;
    private final View[] meterBars = new View[4];
    private final EditText confirmPass;
    private final TextView inlineStatus;
    private final Button submitBtn;
    private final Button useBiometricBtn;
    private final Button usePassphraseBtn;
    private final LinearLayout enableBiometricRow;
    private final Switch enableBiometric;
    private final LinearLayout networkToggle;
    private final ImageView networkChevron;
    private final LinearLayout advancedBox;
    private final Switch directOnly;
    private final EditText relayUrl;

    private boolean passVisible;
    private boolean unlocked;

    UnlockScreen(Activity activity, Host host, BiometricUnlock biometric) {
        this.activity = activity;
        this.host = host;
        this.biometric = biometric;

        scroll = new ScrollView(activity);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(SyzweftDesign.BG_AMOLED);

        center = new LinearLayout(activity);
        center.setOrientation(LinearLayout.VERTICAL);
        center.setGravity(Gravity.CENTER);
        center.setPadding(dp(20), dp(24), dp(20), dp(24));
        center.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            int side = Math.max(dp(20), (r - l - dp(410)) / 2);
            if (v.getPaddingLeft() != side) v.setPadding(side, dp(24), side, dp(24));
        });
        scroll.addView(center);

        LinearLayout content = new LinearLayout(activity);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setGravity(Gravity.CENTER_HORIZONTAL);
        center.addView(content, new LinearLayout.LayoutParams(-1, -2));

        // Brand emblem
        FrameLayout crest = new FrameLayout(activity);
        crest.setBackground(SyzweftDesign.surface(activity, SyzweftDesign.CRIMSON_WASH, SyzweftDesign.RADIUS_MD));
        ImageView logo = new ImageView(activity);
        logo.setImageDrawable(SyzweftDesign.icon(activity, R.drawable.chat_brand, SyzweftDesign.CRIMSON_BRIGHT));
        crest.addView(logo, new FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER));
        content.addView(crest, new LinearLayout.LayoutParams(dp(56), dp(56)));

        LinearLayout badge = new LinearLayout(activity);
        badge.setOrientation(LinearLayout.HORIZONTAL);
        badge.setGravity(Gravity.CENTER_VERTICAL);
        badge.setBackground(SyzweftDesign.surface(activity, SyzweftDesign.SURFACE_CARD, SyzweftDesign.RADIUS_SM));
        badge.setPadding(dp(10), dp(5), dp(10), dp(5));
        ImageView shield = new ImageView(activity);
        shield.setImageDrawable(SyzweftDesign.icon(activity, R.drawable.chat_shield, SyzweftDesign.CRIMSON_BRIGHT));
        LinearLayout.LayoutParams shLp = new LinearLayout.LayoutParams(dp(13), dp(13));
        shLp.setMarginEnd(dp(6));
        badge.addView(shield, shLp);
        TextView badgeLbl = new TextView(activity);
        SyzweftDesign.applyText(badgeLbl, SyzweftDesign.MICRO, SyzweftDesign.SEMIBOLD, SyzweftDesign.TEXT_SECONDARY, false);
        badgeLbl.setText("Encrypted device vault");
        badge.addView(badgeLbl);
        LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(-2, -2);
        badgeLp.topMargin = dp(14);
        content.addView(badge, badgeLp);

        titleView = new TextView(activity);
        SyzweftDesign.applyText(titleView, SyzweftDesign.DISPLAY, SyzweftDesign.BOLD, SyzweftDesign.TEXT_PRIMARY, false);
        titleView.setLetterSpacing(-0.03f);
        titleView.setGravity(Gravity.CENTER);
        titleView.setPadding(0, dp(12), 0, dp(4));
        content.addView(titleView);

        subtitleView = new TextView(activity);
        SyzweftDesign.applyText(subtitleView, SyzweftDesign.SECONDARY, SyzweftDesign.REGULAR, SyzweftDesign.TEXT_SECONDARY, false);
        subtitleView.setGravity(Gravity.CENTER);
        subtitleView.setLineSpacing(dp(3), 1f);
        subtitleView.setPadding(dp(8), dp(2), dp(8), dp(20));
        content.addView(subtitleView);

        // Borderless tonal auth container
        LinearLayout authBox = new LinearLayout(activity);
        authBox.setOrientation(LinearLayout.VERTICAL);
        authBox.setBackground(SyzweftDesign.surface(activity, SyzweftDesign.SURFACE_CARD, SyzweftDesign.RADIUS_LG));
        authBox.setPadding(dp(18), dp(18), dp(18), dp(18));
        content.addView(authBox, new LinearLayout.LayoutParams(-1, -2));

        passWrap = new FrameLayout(activity);
        passphrase = styledInput("Device passphrase", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        passphrase.setId(R.id.szw_unlock_passphrase);
        passphrase.setPadding(dp(14), 0, dp(52), 0);
        passWrap.addView(passphrase, new FrameLayout.LayoutParams(-1, -2));

        revealBtn = new ImageButton(activity);
        revealBtn.setImageDrawable(SyzweftDesign.icon(activity, R.drawable.chat_eye, SyzweftDesign.TEXT_SECONDARY));
        revealBtn.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        revealBtn.setContentDescription("Show passphrase");
        revealBtn.setBackground(SyzweftDesign.pressable(activity, 0, SyzweftDesign.RADIUS_FULL, false));
        SpringEngine.attachPress(revealBtn);
        revealBtn.setOnClickListener(v -> {
            SpringEngine.Haptics.tick(v);
            setPassVisible(!passVisible);
        });
        FrameLayout.LayoutParams revLp = new FrameLayout.LayoutParams(dp(44), dp(44), Gravity.END | Gravity.CENTER_VERTICAL);
        revLp.setMarginEnd(dp(4));
        passWrap.addView(revealBtn, revLp);
        authBox.addView(passWrap, new LinearLayout.LayoutParams(-1, -2));

        // Passphrase strength meter
        meterRow = new LinearLayout(activity);
        meterRow.setOrientation(LinearLayout.HORIZONTAL);
        meterRow.setGravity(Gravity.CENTER_VERTICAL);
        meterRow.setPadding(dp(2), dp(10), dp(2), dp(2));
        meterLabel = new TextView(activity);
        meterLabel.setId(R.id.szw_unlock_pass_meter);
        SyzweftDesign.applyText(meterLabel, SyzweftDesign.MICRO, SyzweftDesign.MEDIUM, SyzweftDesign.TEXT_SECONDARY, true);
        meterLabel.setText("0 / 12");
        meterRow.addView(meterLabel);
        LinearLayout bars = new LinearLayout(activity);
        bars.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams bwLp = new LinearLayout.LayoutParams(0, -2, 1);
        bwLp.setMarginStart(dp(12));
        for (int i = 0; i < meterBars.length; i++) {
            meterBars[i] = new View(activity);
            meterBars[i].setBackground(SyzweftDesign.surface(activity, SyzweftDesign.SURFACE_HIGH, 3));
            LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(0, dp(4), 1);
            if (i > 0) bLp.setMarginStart(dp(6));
            bars.addView(meterBars[i], bLp);
        }
        meterRow.addView(bars, bwLp);
        meterRow.setVisibility(View.GONE);
        authBox.addView(meterRow);

        confirmPass = styledInput("Confirm passphrase", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        confirmPass.setId(R.id.szw_unlock_confirm);
        LinearLayout.LayoutParams cfLp = new LinearLayout.LayoutParams(-1, -2);
        cfLp.topMargin = dp(10);
        authBox.addView(confirmPass, cfLp);

        passphrase.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                updatePassMeter();
                clearError();
            }
            @Override public void afterTextChanged(Editable s) {}
        });
        confirmPass.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { clearError(); }
            @Override public void afterTextChanged(Editable s) {}
        });

        inlineStatus = new TextView(activity);
        inlineStatus.setId(R.id.szw_unlock_status);
        SyzweftDesign.applyText(inlineStatus, SyzweftDesign.CAPTION, SyzweftDesign.MEDIUM, SyzweftDesign.STATE_ERROR, false);
        inlineStatus.setBackground(SyzweftDesign.surface(activity, SyzweftDesign.CRIMSON_WASH, SyzweftDesign.RADIUS_SM));
        inlineStatus.setPadding(dp(12), dp(10), dp(12), dp(10));
        inlineStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        inlineStatus.setVisibility(View.GONE);
        LinearLayout.LayoutParams isLp = new LinearLayout.LayoutParams(-1, -2);
        isLp.topMargin = dp(10);
        authBox.addView(inlineStatus, isLp);

        submitBtn = primaryButton("Unlock");
        submitBtn.setId(R.id.szw_unlock_submit);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(-1, -2);
        subLp.topMargin = dp(14);
        authBox.addView(submitBtn, subLp);

        useBiometricBtn = primaryButton("Unlock with biometrics");
        useBiometricBtn.setId(R.id.szw_unlock_biometric);
        useBiometricBtn.setOnClickListener(v -> {
            if (!unlocked && submitBtn.isEnabled()) {
                SpringEngine.Haptics.click(v);
                biometric.unlock(secret -> host.onUnlock(secret, false));
            }
        });
        authBox.addView(useBiometricBtn, new LinearLayout.LayoutParams(-1, -2));

        usePassphraseBtn = secondaryButton("Use passphrase instead");
        usePassphraseBtn.setOnClickListener(v -> {
            SpringEngine.Haptics.tick(v);
            biometric.cancel();
            passWrap.setVisibility(View.VISIBLE);
            submitBtn.setVisibility(View.VISIBLE);
            usePassphraseBtn.setVisibility(View.GONE);
            useBiometricBtn.setVisibility(View.GONE);
            passphrase.requestFocus();
            InputMethodManager imm = activity.getSystemService(InputMethodManager.class);
            if (imm != null) imm.showSoftInput(passphrase, 0);
        });
        LinearLayout.LayoutParams upLp = new LinearLayout.LayoutParams(-1, -2);
        upLp.topMargin = dp(10);
        authBox.addView(usePassphraseBtn, upLp);

        enableBiometricRow = new LinearLayout(activity);
        enableBiometricRow.setOrientation(LinearLayout.HORIZONTAL);
        enableBiometricRow.setGravity(Gravity.CENTER_VERTICAL);
        enableBiometricRow.setBackground(SyzweftDesign.surface(activity, SyzweftDesign.SURFACE_ELEVATED, SyzweftDesign.RADIUS_SM));
        enableBiometricRow.setPadding(dp(12), dp(6), dp(8), dp(6));
        TextView ebLabel = new TextView(activity);
        SyzweftDesign.applyText(ebLabel, SyzweftDesign.SECONDARY, SyzweftDesign.MEDIUM, SyzweftDesign.TEXT_PRIMARY, false);
        ebLabel.setText("Enable biometric unlock");
        enableBiometricRow.addView(ebLabel, new LinearLayout.LayoutParams(0, -2, 1));
        enableBiometric = ChatChrome.styledSwitch(activity, "Enable biometric unlock on this phone", false);
        enableBiometricRow.addView(enableBiometric);
        enableBiometricRow.setOnClickListener(v -> enableBiometric.toggle());
        LinearLayout.LayoutParams ebLp = new LinearLayout.LayoutParams(-1, -2);
        ebLp.topMargin = dp(12);
        authBox.addView(enableBiometricRow, ebLp);

        // Progressive disclosure network & migration drawer
        networkToggle = new LinearLayout(activity);
        networkToggle.setId(R.id.szw_unlock_network_toggle);
        networkToggle.setOrientation(LinearLayout.HORIZONTAL);
        networkToggle.setGravity(Gravity.CENTER_VERTICAL);
        networkToggle.setPadding(dp(12), dp(10), dp(12), dp(10));
        networkToggle.setMinimumHeight(dp(SyzweftDesign.TOUCH_MIN));
        networkToggle.setBackground(SyzweftDesign.pressable(activity, 0, SyzweftDesign.RADIUS_SM, false));
        SpringEngine.attachPress(networkToggle);
        ImageView globe = new ImageView(activity);
        globe.setImageDrawable(SyzweftDesign.icon(activity, R.drawable.chat_shield, SyzweftDesign.TEXT_SECONDARY));
        LinearLayout.LayoutParams glLp = new LinearLayout.LayoutParams(dp(16), dp(16));
        glLp.setMarginEnd(dp(8));
        networkToggle.addView(globe, glLp);
        TextView netLbl = new TextView(activity);
        SyzweftDesign.applyText(netLbl, SyzweftDesign.SECONDARY, SyzweftDesign.MEDIUM, SyzweftDesign.TEXT_SECONDARY, false);
        netLbl.setText("Connection & migration options");
        networkToggle.addView(netLbl);
        networkChevron = new ImageView(activity);
        networkChevron.setImageDrawable(SyzweftDesign.icon(activity, R.drawable.chat_chevron_right, SyzweftDesign.TEXT_SECONDARY));
        LinearLayout.LayoutParams chLp = new LinearLayout.LayoutParams(dp(16), dp(16));
        chLp.setMarginStart(dp(6));
        networkToggle.addView(networkChevron, chLp);
        LinearLayout.LayoutParams ntLp = new LinearLayout.LayoutParams(-2, -2);
        ntLp.topMargin = dp(14);
        content.addView(networkToggle, ntLp);

        advancedBox = new LinearLayout(activity);
        advancedBox.setOrientation(LinearLayout.VERTICAL);
        advancedBox.setBackground(SyzweftDesign.surface(activity, SyzweftDesign.SURFACE_CARD, SyzweftDesign.RADIUS_MD));
        advancedBox.setPadding(dp(14), dp(12), dp(14), dp(14));
        advancedBox.setVisibility(View.GONE);
        LinearLayout.LayoutParams advLp = new LinearLayout.LayoutParams(-1, -2);
        advLp.topMargin = dp(6);
        content.addView(advancedBox, advLp);

        LinearLayout directRow = new LinearLayout(activity);
        directRow.setOrientation(LinearLayout.HORIZONTAL);
        directRow.setGravity(Gravity.CENTER_VERTICAL);
        directRow.setMinimumHeight(dp(44));
        TextView directLbl = new TextView(activity);
        SyzweftDesign.applyText(directLbl, SyzweftDesign.SECONDARY, SyzweftDesign.MEDIUM, SyzweftDesign.TEXT_PRIMARY, false);
        directLbl.setText("Direct connections only");
        directRow.addView(directLbl, new LinearLayout.LayoutParams(0, -2, 1));
        directOnly = ChatChrome.styledSwitch(activity, "Direct connections only", false);
        directOnly.setId(R.id.szw_unlock_direct_only);
        directRow.addView(directOnly);
        directRow.setOnClickListener(v -> directOnly.toggle());
        advancedBox.addView(directRow);

        relayUrl = styledInput("Custom HTTPS relay (optional)",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(-1, -2);
        rLp.topMargin = dp(8);
        advancedBox.addView(relayUrl, rLp);

        directOnly.setOnCheckedChangeListener((btn, checked) -> {
            SpringEngine.Haptics.toggle(btn, checked);
            relayUrl.setVisibility(checked ? View.GONE : View.VISIBLE);
        });

        Button moveBtn = secondaryButton("Move chats from another phone");
        moveBtn.setOnClickListener(v -> {
            SpringEngine.Haptics.click(v);
            host.onMoveChats();
        });
        LinearLayout.LayoutParams mvLp = new LinearLayout.LayoutParams(-1, -2);
        mvLp.topMargin = dp(10);
        advancedBox.addView(moveBtn, mvLp);

        networkToggle.setOnClickListener(v -> {
            SpringEngine.Haptics.tick(v);
            boolean expand = advancedBox.getVisibility() != View.VISIBLE;
            advancedBox.setVisibility(expand ? View.VISIBLE : View.GONE);
            networkChevron.animate().rotation(expand ? 90f : 0f).setDuration(160).start();
            if (expand) scroll.post(() -> scroll.smoothScrollTo(0, content.getHeight()));
        });

        confirmPass.setImeOptions(EditorInfo.IME_ACTION_GO);
        for (EditText field : new EditText[] { passphrase, confirmPass }) {
            field.setOnEditorActionListener((v, action, event) ->
                action == EditorInfo.IME_ACTION_GO && submitBtn.performClick());
        }

        submitBtn.setOnClickListener(v -> {
            String secret = passphrase.getText().toString();
            boolean existing = host.hasLocalIdentity();
            if (secret.isEmpty() || (!existing && secret.codePointCount(0, secret.length()) < 12)) {
                SpringEngine.Haptics.reject(v);
                showError(existing ? "Enter your device passphrase." : "Choose a passphrase of at least 12 characters.");
                return;
            }
            if (confirmPass.getVisibility() == View.VISIBLE && !secret.contentEquals(confirmPass.getText())) {
                SpringEngine.Haptics.reject(v);
                confirmPass.requestFocus();
                confirmPass.selectAll();
                showError("Passphrases don’t match. Try again.");
                return;
            }
            SpringEngine.Haptics.tick(v);
            host.onUnlock(secret, enableBiometric.isChecked());
        });

        configure();
    }

    View getView() {
        return scroll;
    }

    void setUnlocked(boolean unlocked) {
        this.unlocked = unlocked;
        scroll.setVisibility(unlocked ? View.GONE : View.VISIBLE);
        if (!unlocked) configure();
    }

    void configure() {
        boolean existing = host.hasLocalIdentity();
        boolean available = biometric.available();
        boolean quick = existing && available && biometric.enabled();
        passWrap.setVisibility(quick ? View.GONE : View.VISIBLE);
        submitBtn.setVisibility(quick ? View.GONE : View.VISIBLE);
        useBiometricBtn.setVisibility(quick ? View.VISIBLE : View.GONE);
        usePassphraseBtn.setVisibility(quick ? View.VISIBLE : View.GONE);
        enableBiometric.setChecked(false);
        enableBiometricRow.setVisibility(available && !biometric.enabled() ? View.VISIBLE : View.GONE);

        titleView.setText(existing ? "Syzweft" : "Welcome to Syzweft");
        subtitleView.setText(existing
            ? "Unlock your encrypted conversations on this device."
            : "Protect your chats with a 12+ character passphrase. Keep it safe—Syzweft can’t reset it.");
        confirmPass.setVisibility(existing ? View.GONE : View.VISIBLE);
        meterRow.setVisibility(existing ? View.GONE : View.VISIBLE);
        passphrase.setImeOptions(existing ? EditorInfo.IME_ACTION_GO : EditorInfo.IME_ACTION_NEXT);
        submitBtn.setText(existing ? "Unlock" : "Set up this device");
        passphrase.setHint(existing ? "Device passphrase" : "Choose a passphrase (12+ chars)");
        setPassVisible(false);
        updatePassMeter();
        clearError();
    }

    void setBusy(boolean busy) {
        submitBtn.setEnabled(!busy);
        useBiometricBtn.setEnabled(!busy);
        submitBtn.setAlpha(busy ? 0.6f : 1f);
        if (busy) {
            submitBtn.setText(host.hasLocalIdentity() ? "Unlocking…" : "Creating vault…");
        } else {
            submitBtn.setText(host.hasLocalIdentity() ? "Unlock" : "Set up this device");
        }
    }

    void showError(String message) {
        if (message == null || message.trim().isEmpty()) {
            clearError();
            return;
        }
        inlineStatus.setText(message);
        inlineStatus.setVisibility(View.VISIBLE);
    }

    void clearError() {
        inlineStatus.setText("");
        inlineStatus.setVisibility(View.GONE);
    }

    void clearSecrets() {
        setPassVisible(false);
        passphrase.setText("");
        confirmPass.setText("");
    }

    boolean isDirectOnly() {
        return directOnly.isChecked();
    }

    String getRelayUrl() {
        return relayUrl.getText().toString().trim();
    }

    void setNetworkDefaults(String relay, boolean direct) {
        relayUrl.setText(relay == null ? "" : relay);
        directOnly.setChecked(direct);
    }

    private void setPassVisible(boolean visible) {
        passVisible = visible;
        int cursor = passphrase.getSelectionStart();
        passphrase.setTransformationMethod(visible ? null : PasswordTransformationMethod.getInstance());
        passphrase.setSelection(Math.max(0, cursor));
        confirmPass.setTransformationMethod(visible ? null : PasswordTransformationMethod.getInstance());
        revealBtn.setContentDescription(visible ? "Hide passphrase" : "Show passphrase");
        revealBtn.setImageDrawable(SyzweftDesign.icon(activity, R.drawable.chat_eye,
            visible ? SyzweftDesign.CRIMSON_BRIGHT : SyzweftDesign.TEXT_SECONDARY));
    }

    private void updatePassMeter() {
        if (meterRow.getVisibility() != View.VISIBLE) return;
        String text = passphrase.getText().toString();
        int count = text.codePointCount(0, text.length());
        boolean ready = count >= 12;
        meterLabel.setText(ready ? count + " chars · Ready" : count + " / 12");
        meterLabel.setTextColor(ready ? SyzweftDesign.STATE_SUCCESS : SyzweftDesign.TEXT_SECONDARY);
        int level = count == 0 ? 0 : count < 6 ? 1 : count < 12 ? 2 : count < 18 ? 3 : 4;
        int fill = level == 1 ? SyzweftDesign.STATE_ERROR
            : level == 2 ? SyzweftDesign.STATE_WARNING
            : level == 3 ? SyzweftDesign.CRIMSON_BRIGHT
            : SyzweftDesign.STATE_SUCCESS;
        for (int i = 0; i < meterBars.length; i++) {
            meterBars[i].setBackground(SyzweftDesign.surface(activity,
                i < level ? fill : SyzweftDesign.SURFACE_HIGH, 3));
        }
    }

    private EditText styledInput(String hint, int inputType) {
        EditText field = new EditText(activity);
        field.setHint(hint);
        field.setHintTextColor(SyzweftDesign.TEXT_TERTIARY);
        SyzweftDesign.applyText(field, SyzweftDesign.BODY, SyzweftDesign.REGULAR, SyzweftDesign.TEXT_PRIMARY, false);
        field.setInputType(inputType);
        field.setSaveEnabled(false);
        field.setSingleLine(true);
        field.setMinHeight(dp(SyzweftDesign.TOUCH_MIN));
        field.setPadding(dp(14), dp(10), dp(14), dp(10));
        field.setBackground(SyzweftDesign.surface(activity, SyzweftDesign.SURFACE_ELEVATED, SyzweftDesign.RADIUS_SM));
        return field;
    }

    private Button primaryButton(String text) {
        Button b = new Button(activity);
        b.setText(text);
        b.setAllCaps(false);
        b.setStateListAnimator(null);
        SyzweftDesign.applyText(b, SyzweftDesign.BODY, SyzweftDesign.SEMIBOLD, SyzweftDesign.ON_CRIMSON, false);
        b.setMinHeight(dp(SyzweftDesign.TOUCH_MIN));
        b.setMinimumHeight(dp(SyzweftDesign.TOUCH_MIN));
        b.setBackground(SyzweftDesign.pressable(activity, SyzweftDesign.CRIMSON, SyzweftDesign.RADIUS_SM + 2, true));
        SpringEngine.attachPress(b);
        return b;
    }

    private Button secondaryButton(String text) {
        Button b = new Button(activity);
        b.setText(text);
        b.setAllCaps(false);
        b.setStateListAnimator(null);
        SyzweftDesign.applyText(b, SyzweftDesign.SECONDARY, SyzweftDesign.MEDIUM, SyzweftDesign.TEXT_PRIMARY, false);
        b.setMinHeight(dp(SyzweftDesign.TOUCH_MIN));
        b.setMinimumHeight(dp(SyzweftDesign.TOUCH_MIN));
        b.setBackground(SyzweftDesign.pressable(activity, SyzweftDesign.SURFACE_ELEVATED, SyzweftDesign.RADIUS_SM + 2, false));
        SpringEngine.attachPress(b);
        return b;
    }

    private int dp(int n) {
        return SyzweftDesign.dp(activity, n);
    }
}
