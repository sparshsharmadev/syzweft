package dev.syzweft.signingtest;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Outline;
import android.net.Uri;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewOutlineProvider;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

/**
 * Modular Android message composer with inline reply preview, multi-item inline attachment staging,
 * 1-5 line multiline EditText, spring-animated mic/send transition, hold/tap voice recording,
 * and blocked/removed-from-group access banners.
 */
final class MessageComposerView extends LinearLayout {
    static final class PendingAttachment {
        final Uri uri;
        final String name;
        final long length;
        final String mime;
        final Bitmap thumb;
        final boolean isVideo;
        final boolean isAudio;

        private final java.io.File edited;

        void discardEdit() {
            if (edited != null) edited.delete();
        }

        PendingAttachment(Uri uri, String name, long length, String mime,
                Bitmap thumb, boolean isVideo, boolean isAudio, java.io.File edited) {
            this.edited = edited;
            this.uri = uri;
            this.name = name;
            this.length = length;
            this.mime = mime;
            this.thumb = thumb;
            this.isVideo = isVideo;
            this.isAudio = isAudio;
        }
    }

    interface Host {
        void onSend(String text, List<PendingAttachment> attachments);
        void onPickAttachment();
        void onTyping(String text);
        void onCancelReply();
        void onRequestUnblock();
        boolean onCheckMicPermission();
        void onFeedback(String message);
        String activePeer();
    }

    private final Activity activity;
    private final Host host;
    private final LinearLayout blockedBanner;
    private final TextView blockedText;
    private final TextView groupInactiveBanner;
    private final LinearLayout replyStrip;
    private final TextView replyLabel;
    private final HorizontalScrollView attachmentScroll;
    private final LinearLayout attachmentRow;
    private final FrameLayout dockSlot;
    private final LinearLayout composeRow;
    private final ImageButton attachButton;
    private final EditText input;
    private final ImageButton micButton;
    private final ImageButton sendButton;
    private final InlineVoiceRecorder recorder;

    private final List<PendingAttachment> pendingAttachments = new ArrayList<>();
    private boolean canReply = true;
    private boolean blocked;
    private boolean showSend;
    private boolean suppressingWatcher;

    MessageComposerView(Activity activity, Host host, Executor worker) {
        super(activity);
        this.activity = activity;
        this.host = host;

        setOrientation(VERTICAL);
        setBackgroundColor(SyzweftDesign.BG_AMOLED);
        addView(SyzweftDesign.hairline(activity), new LayoutParams(-1, 1));

        // Blocked banner
        blockedBanner = new LinearLayout(activity);
        blockedBanner.setId(R.id.szw_blocked_banner);
        blockedBanner.setOrientation(HORIZONTAL);
        blockedBanner.setGravity(Gravity.CENTER);
        blockedBanner.setPadding(dp(14), dp(12), dp(14), dp(12));
        blockedBanner.setBackground(SyzweftDesign.pressable(activity, SyzweftDesign.ACCENT_WASH, SyzweftDesign.RADIUS_MD, false));
        SpringEngine.attachPress(blockedBanner);
        ImageView blockIco = new ImageView(activity);
        blockIco.setImageDrawable(SyzweftDesign.icon(activity, R.drawable.chat_block, SyzweftDesign.STATE_ERROR));
        LayoutParams biLp = new LayoutParams(dp(18), dp(18));
        biLp.setMarginEnd(dp(8));
        blockedBanner.addView(blockIco, biLp);
        blockedText = new TextView(activity);
        SyzweftDesign.applyText(blockedText, SyzweftDesign.SECONDARY, SyzweftDesign.SEMIBOLD,
            SyzweftDesign.ON_BUBBLE, false);
        blockedBanner.addView(blockedText);
        blockedBanner.setOnClickListener(v -> {
            SpringEngine.Haptics.click(v);
            host.onRequestUnblock();
        });
        LayoutParams bbLp = new LayoutParams(-1, -2);
        bbLp.setMargins(dp(12), dp(8), dp(12), dp(10));
        blockedBanner.setVisibility(GONE);
        addView(blockedBanner, bbLp);

        // Group inactive banner
        groupInactiveBanner = new TextView(activity);
        SyzweftDesign.applyText(groupInactiveBanner, SyzweftDesign.SECONDARY, SyzweftDesign.MEDIUM,
            SyzweftDesign.TEXT_SECONDARY, false);
        groupInactiveBanner.setText("You’re no longer a member of this group — history is read-only.");
        groupInactiveBanner.setGravity(Gravity.CENTER);
        groupInactiveBanner.setPadding(dp(16), dp(14), dp(16), dp(14));
        groupInactiveBanner.setBackground(SyzweftDesign.surface(activity, SyzweftDesign.SURFACE_CARD, 0));
        groupInactiveBanner.setVisibility(GONE);
        addView(groupInactiveBanner, new LayoutParams(-1, -2));

        // Inline reply strip
        replyStrip = new LinearLayout(activity);
        replyStrip.setId(R.id.szw_reply_strip);
        replyStrip.setOrientation(HORIZONTAL);
        replyStrip.setGravity(Gravity.CENTER_VERTICAL);
        replyStrip.setBackground(SyzweftDesign.surface(activity, SyzweftDesign.SURFACE_CARD, SyzweftDesign.RADIUS_MD));
        replyStrip.setPadding(dp(12), dp(8), dp(6), dp(8));
        View accentBar = new View(activity);
        accentBar.setBackground(SyzweftDesign.surface(activity, SyzweftDesign.ACCENT, 2));
        LayoutParams abLp = new LayoutParams(dp(3), dp(24));
        abLp.setMarginEnd(dp(10));
        replyStrip.addView(accentBar, abLp);
        ImageView replyIco = new ImageView(activity);
        replyIco.setImageDrawable(SyzweftDesign.icon(activity, R.drawable.chat_reply, SyzweftDesign.ACCENT_BRIGHT));
        LayoutParams riLp = new LayoutParams(dp(16), dp(16));
        riLp.setMarginEnd(dp(8));
        replyStrip.addView(replyIco, riLp);
        replyLabel = new TextView(activity);
        SyzweftDesign.applyText(replyLabel, SyzweftDesign.SECONDARY, SyzweftDesign.REGULAR,
            SyzweftDesign.TEXT_PRIMARY, false);
        replyLabel.setMaxLines(2);
        replyLabel.setEllipsize(TextUtils.TruncateAt.END);
        replyStrip.addView(replyLabel, new LayoutParams(0, -2, 1));
        ImageButton cancelReply = new ImageButton(activity);
        cancelReply.setImageDrawable(SyzweftDesign.icon(activity, R.drawable.chat_close, SyzweftDesign.TEXT_SECONDARY));
        cancelReply.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        cancelReply.setContentDescription("Cancel reply");
        cancelReply.setBackground(SyzweftDesign.pressable(activity, 0, SyzweftDesign.RADIUS_FULL, false));
        SpringEngine.attachPress(cancelReply);
        cancelReply.setOnClickListener(v -> {
            SpringEngine.Haptics.tick(v);
            host.onCancelReply();
        });
        replyStrip.addView(cancelReply, new LayoutParams(dp(48), dp(48)));
        LayoutParams rsLp = new LayoutParams(-1, -2);
        rsLp.setMargins(dp(12), dp(8), dp(12), 0);
        replyStrip.setVisibility(GONE);
        addView(replyStrip, rsLp);

        // Inline attachment preview strip
        attachmentScroll = new HorizontalScrollView(activity);
        attachmentScroll.setId(R.id.szw_composer_preview);
        attachmentScroll.setHorizontalScrollBarEnabled(false);
        attachmentScroll.setVisibility(GONE);
        attachmentRow = new LinearLayout(activity);
        attachmentRow.setOrientation(HORIZONTAL);
        attachmentRow.setPadding(dp(12), dp(8), dp(12), dp(2));
        attachmentScroll.addView(attachmentRow);
        addView(attachmentScroll, new LayoutParams(-1, -2));

        // Composer dock slot (holds composeRow or InlineVoiceRecorder controls)
        dockSlot = new FrameLayout(activity);
        LayoutParams dsLp = new LayoutParams(-1, -2);
        dsLp.setMargins(dp(12), dp(8), dp(12), dp(10));
        addView(dockSlot, dsLp);

        composeRow = new LinearLayout(activity);
        composeRow.setId(R.id.szw_composer_row);
        composeRow.setOrientation(HORIZONTAL);
        composeRow.setGravity(Gravity.BOTTOM);
        composeRow.setBackground(SyzweftDesign.field(activity, false, 28));
        composeRow.setPadding(dp(4), dp(4), dp(4), dp(4));
        dockSlot.addView(composeRow, new FrameLayout.LayoutParams(-1, -2));

        attachButton = new ImageButton(activity);
        attachButton.setId(R.id.szw_composer_attach);
        attachButton.setImageDrawable(SyzweftDesign.icon(activity, R.drawable.chat_clip, SyzweftDesign.TEXT_SECONDARY));
        attachButton.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        attachButton.setContentDescription("Attach file");
        attachButton.setBackground(SyzweftDesign.pressable(activity, 0, SyzweftDesign.RADIUS_FULL, false));
        SpringEngine.attachPress(attachButton);
        attachButton.setOnClickListener(v -> {
            SpringEngine.Haptics.tick(v);
            host.onPickAttachment();
        });
        composeRow.addView(attachButton, new LayoutParams(dp(48), dp(48)));

        input = new EditText(activity);
        input.setId(R.id.szw_composer_input);
        input.setHint("Message");
        input.setHintTextColor(SyzweftDesign.TEXT_TERTIARY);
        SyzweftDesign.applyText(input, SyzweftDesign.MESSAGE, SyzweftDesign.REGULAR, SyzweftDesign.TEXT_PRIMARY, false);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        input.setMinLines(1);
        input.setMaxLines(5);
        input.setHorizontallyScrolling(false);
        input.setVerticalScrollBarEnabled(true);
        input.setBackground(null);
        input.setPadding(dp(6), dp(10), dp(6), dp(10));
        input.setMinHeight(dp(48));
        input.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        input.setImeOptions(EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                if (suppressingWatcher) return;
                syncActionState(true);
                String str = s.toString();
                if (!str.trim().isEmpty()) host.onTyping(str);
            }
            @Override public void afterTextChanged(Editable s) {}
        });
        input.setOnFocusChangeListener((view, focused) -> {
            composeRow.setBackground(SyzweftDesign.field(activity, focused, 28));
        });
        composeRow.addView(input, new LayoutParams(0, -2, 1));

        // Fixed-width 44dp action slot so mic <-> send swap never jitters composer width
        FrameLayout actionSlot = new FrameLayout(activity);
        composeRow.addView(actionSlot, new LayoutParams(dp(48), dp(48)));

        micButton = new ImageButton(activity);
        micButton.setId(R.id.szw_composer_mic);
        micButton.setImageDrawable(SyzweftDesign.icon(activity, R.drawable.chat_mic, SyzweftDesign.TEXT_PRIMARY));
        micButton.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        micButton.setContentDescription("Record voice note");
        micButton.setBackground(SyzweftDesign.pressable(activity, 0, SyzweftDesign.RADIUS_FULL, false));
        actionSlot.addView(micButton, new FrameLayout.LayoutParams(-1, -1));

        sendButton = new ImageButton(activity);
        sendButton.setId(R.id.szw_composer_send);
        sendButton.setImageDrawable(SyzweftDesign.icon(activity, R.drawable.chat_send, SyzweftDesign.ACTION_INK));
        sendButton.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        sendButton.setContentDescription("Send");
        sendButton.setBackground(SyzweftDesign.pressable(activity, SyzweftDesign.ACCENT, SyzweftDesign.RADIUS_FULL, true));
        SpringEngine.attachPress(sendButton);
        sendButton.setOnClickListener(v -> dispatchSend());
        sendButton.setVisibility(GONE);
        actionSlot.addView(sendButton, new FrameLayout.LayoutParams(-1, -1));

        recorder = new InlineVoiceRecorder(activity, dockSlot, worker, host::onFeedback, () -> syncActionState(false));
        installMicGestureHandler();
        syncActionState(false);
    }

    private void installMicGestureHandler() {
        final int cancelDistPx = dp(64);
        final long holdThresholdMs = 280L;
        final Runnable startHoldRunnable = new Runnable() {
            @Override public void run() {
                // Already started on ACTION_DOWN; switching into hold-mode hides/shows slide hint.
                recorder.setHoldMode(true);
            }
        };

        micButton.setOnTouchListener(new OnTouchListener() {
            float downRawX;
            long downTime;
            boolean startedHere;
            boolean cancelledByDrag;

            @Override public boolean onTouch(View v, MotionEvent ev) {
                int action = ev.getActionMasked();
                if (action == MotionEvent.ACTION_DOWN) {
                    if (!v.isEnabled() || !canReply || blocked) return false;
                    downRawX = ev.getRawX();
                    downTime = android.os.SystemClock.elapsedRealtime();
                    startedHere = false;
                    cancelledByDrag = false;
                    SpringEngine.animateScale(v, SpringEngine.DEFAULT_PRESS_SCALE, SpringEngine.SNAPPY, null);
                    if (!host.onCheckMicPermission()) {
                        return true;
                    }
                    String target = host.activePeer();
                    if (target == null || target.isEmpty()) return true;
                    hideKeyboard();
                    startedHere = true;
                    recorder.begin(target, false);
                    v.postDelayed(startHoldRunnable, holdThresholdMs);
                    return true;
                }
                if (action == MotionEvent.ACTION_MOVE) {
                    if (!startedHere || !recorder.isRecording()) return false;
                    float dragLeft = Math.max(0f, downRawX - ev.getRawX());
                    recorder.updateHoldDrag(dragLeft);
                    cancelledByDrag = dragLeft >= cancelDistPx;
                    return true;
                }
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    v.removeCallbacks(startHoldRunnable);
                    SpringEngine.animateScale(v, 1f, SpringEngine.SNAPPY, null);
                    if (!startedHere || !recorder.isRecording()) return true;
                    long heldMs = android.os.SystemClock.elapsedRealtime() - downTime;
                    if (action == MotionEvent.ACTION_CANCEL || cancelledByDrag) {
                        recorder.completeHold(false);
                    } else if (heldMs >= holdThresholdMs) {
                        recorder.completeHold(true);
                    } else {
                        // Quick tap locks into Cancel / Send inline recorder controls
                        recorder.setHoldMode(false);
                    }
                    startedHere = false;
                    return true;
                }
                return false;
            }
        });
    }

    private void dispatchSend() {
        String text = getText();
        List<PendingAttachment> snapshot = new ArrayList<>(pendingAttachments);
        if (text.trim().isEmpty() && snapshot.isEmpty()) return;
        SpringEngine.Haptics.confirm(sendButton);
        pendingAttachments.clear();
        rebuildAttachmentStrip();
        host.onSend(text, snapshot);
        syncActionState(true);
    }

    void setAccessState(boolean canReply, boolean blocked, String blockedName) {
        this.canReply = canReply;
        this.blocked = blocked;
        boolean allowWrite = canReply && !blocked;
        dockSlot.setVisibility(allowWrite ? VISIBLE : GONE);
        replyStrip.setVisibility(allowWrite && replyLabel.length() > 0 ? VISIBLE : GONE);
        attachmentScroll.setVisibility(allowWrite && !pendingAttachments.isEmpty() ? VISIBLE : GONE);
        if (blocked) {
            blockedText.setText("You blocked " + (blockedName == null || blockedName.isEmpty() ? "this contact" : blockedName) + ". Tap to unblock.");
            blockedBanner.setVisibility(VISIBLE);
            groupInactiveBanner.setVisibility(GONE);
        } else if (!canReply) {
            blockedBanner.setVisibility(GONE);
            groupInactiveBanner.setVisibility(VISIBLE);
        } else {
            blockedBanner.setVisibility(GONE);
            groupInactiveBanner.setVisibility(GONE);
        }
    }

    void setReplyPreview(String text) {
        if (text == null || text.isEmpty() || !canReply || blocked) {
            replyLabel.setText("");
            replyStrip.setVisibility(GONE);
            return;
        }
        replyLabel.setText("Replying to " + text);
        boolean firstShow = replyStrip.getVisibility() != VISIBLE;
        replyStrip.setVisibility(VISIBLE);
        if (firstShow && ValueAnimator.areAnimatorsEnabled()) {
            replyStrip.setAlpha(0f);
            replyStrip.setTranslationY(dp(8));
            SpringEngine.animateTranslationY(replyStrip, 0f, SpringEngine.SMOOTH, null);
            replyStrip.animate().alpha(1f).setDuration(140).start();
        }
    }

    void stageAttachment(PendingAttachment attachment) {
        if (attachment == null) return;
        pendingAttachments.add(attachment);
        rebuildAttachmentStrip();
        syncActionState(true);
    }

    void clearAttachments() {
        for (PendingAttachment item : pendingAttachments) {
            item.discardEdit();
            if (item.thumb != null && !item.thumb.isRecycled()) item.thumb.recycle();
        }
        pendingAttachments.clear();
        rebuildAttachmentStrip();
        syncActionState(false);
    }

    private void rebuildAttachmentStrip() {
        attachmentRow.removeAllViews();
        if (pendingAttachments.isEmpty() || !canReply || blocked) {
            attachmentScroll.setVisibility(GONE);
            return;
        }
        attachmentScroll.setVisibility(VISIBLE);
        for (int i = 0; i < pendingAttachments.size(); i++) {
            final int index = i;
            PendingAttachment item = pendingAttachments.get(i);
            FrameLayout chip = new FrameLayout(activity);
            if (item.thumb != null && !item.thumb.isRecycled()) {
                chip.setBackgroundColor(SyzweftDesign.SURFACE_ELEVATED);
                final float r = SyzweftDesign.dpF(activity, SyzweftDesign.RADIUS_SM);
                chip.setClipToOutline(true);
                chip.setOutlineProvider(new ViewOutlineProvider() {
                    @Override public void getOutline(View view, Outline outline) {
                        outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), r);
                    }
                });
                ImageView iv = new ImageView(activity);
                iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                iv.setImageBitmap(item.thumb);
                chip.addView(iv, new FrameLayout.LayoutParams(dp(64), dp(64)));
                if (item.isVideo) {
                    ImageView vBadge = new ImageView(activity);
                    vBadge.setImageDrawable(SyzweftDesign.icon(activity, R.drawable.chat_video, SyzweftDesign.TEXT_PRIMARY));
                    vBadge.setBackground(SyzweftDesign.surface(activity, 0x99000000, SyzweftDesign.RADIUS_XS));
                    vBadge.setPadding(dp(3), dp(3), dp(3), dp(3));
                    FrameLayout.LayoutParams vlp = new FrameLayout.LayoutParams(dp(20), dp(20), Gravity.BOTTOM | Gravity.START);
                    vlp.setMargins(dp(4), 0, 0, dp(4));
                    chip.addView(vBadge, vlp);
                }
            } else {
                LinearLayout docCard = new LinearLayout(activity);
                docCard.setOrientation(HORIZONTAL);
                docCard.setGravity(Gravity.CENTER_VERTICAL);
                docCard.setBackground(SyzweftDesign.surface(activity, SyzweftDesign.SURFACE_ELEVATED, SyzweftDesign.RADIUS_AVATAR));
                docCard.setPadding(dp(10), dp(10), dp(28), dp(10));
                ImageView ico = new ImageView(activity);
                ico.setImageDrawable(SyzweftDesign.icon(activity,
                    item.isAudio ? R.drawable.chat_audio : R.drawable.chat_files, SyzweftDesign.ACCENT_BRIGHT));
                LayoutParams ilp = new LayoutParams(dp(20), dp(20));
                ilp.setMarginEnd(dp(8));
                docCard.addView(ico, ilp);
                LinearLayout meta = new LinearLayout(activity);
                meta.setOrientation(VERTICAL);
                TextView nameTv = new TextView(activity);
                SyzweftDesign.applyText(nameTv, SyzweftDesign.CAPTION, SyzweftDesign.MEDIUM,
                    SyzweftDesign.TEXT_PRIMARY, false);
                nameTv.setMaxWidth(dp(150));
                nameTv.setSingleLine(true);
                nameTv.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                nameTv.setText(item.name);
                meta.addView(nameTv);
                TextView sizeTv = new TextView(activity);
                SyzweftDesign.applyText(sizeTv, SyzweftDesign.MICRO, SyzweftDesign.REGULAR,
                    SyzweftDesign.TEXT_SECONDARY, true);
                sizeTv.setText(item.length >= 0 ? Formatter.formatFileSize(activity, item.length) : "Ready");
                meta.addView(sizeTv);
                docCard.addView(meta);
                chip.addView(docCard, new FrameLayout.LayoutParams(-2, dp(64)));
            }

            ImageButton remove = new ImageButton(activity);
            remove.setImageDrawable(SyzweftDesign.icon(activity, R.drawable.chat_close, SyzweftDesign.TEXT_PRIMARY));
            remove.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            remove.setContentDescription("Remove " + item.name);
            remove.setPadding(dp(4), dp(4), dp(4), dp(4));
            remove.setBackground(SyzweftDesign.pressable(activity, 0xCC000000, SyzweftDesign.RADIUS_FULL, false));
            SpringEngine.attachPress(remove);
            remove.setOnClickListener(v -> {
                SpringEngine.Haptics.tick(v);
                if (index >= 0 && index < pendingAttachments.size()) {
                    PendingAttachment removed = pendingAttachments.remove(index);
                    removed.discardEdit();
                    if (removed.thumb != null && !removed.thumb.isRecycled()) removed.thumb.recycle();
                    rebuildAttachmentStrip();
                    syncActionState(true);
                }
            });
            FrameLayout.LayoutParams rlp = new FrameLayout.LayoutParams(dp(24), dp(24), Gravity.TOP | Gravity.END);
            rlp.setMargins(0, dp(4), dp(4), 0);
            chip.addView(remove, rlp);

            LayoutParams clp = new LayoutParams(-2, dp(64));
            if (i > 0) clp.setMarginStart(dp(8));
            attachmentRow.addView(chip, clp);
        }
    }

    private void syncActionState(boolean animate) {
        if (recorder.isRecording()) return;
        boolean nextSend = !input.getText().toString().trim().isEmpty() || !pendingAttachments.isEmpty();
        if (nextSend == showSend && sendButton.getVisibility() == (nextSend ? VISIBLE : GONE)
                && micButton.getVisibility() == (nextSend ? GONE : VISIBLE)) {
            return;
        }
        showSend = nextSend;
        View show = nextSend ? sendButton : micButton;
        View hide = nextSend ? micButton : sendButton;
        if (!animate || !ValueAnimator.areAnimatorsEnabled()) {
            hide.animate().cancel();
            show.animate().cancel();
            hide.setVisibility(GONE);
            show.setVisibility(VISIBLE);
            show.setScaleX(1f);
            show.setScaleY(1f);
            show.setAlpha(1f);
            return;
        }
        hide.animate().cancel();
        hide.setVisibility(GONE);
        show.animate().cancel();
        show.setVisibility(VISIBLE);
        show.setScaleX(0.76f);
        show.setScaleY(0.76f);
        show.setAlpha(0.35f);
        SpringEngine.animateScale(show, 1f, SpringEngine.SNAPPY, null);
        show.animate().alpha(1f).setDuration(130).start();
    }

    String getText() {
        return input.getText().toString();
    }

    void setText(String text) {
        suppressingWatcher = true;
        input.setText(text == null ? "" : text);
        input.setSelection(input.getText().length());
        suppressingWatcher = false;
        syncActionState(false);
    }

    void setAttachmentBusy(boolean busy) {
        attachButton.setEnabled(!busy);
        attachButton.setAlpha(busy ? 0.45f : 1f);
    }

    void setSendEnabled(boolean enabled) {
        sendButton.setEnabled(enabled);
        sendButton.setAlpha(enabled ? 1f : 0.45f);
    }

    void focusForInput() {
        input.requestFocus();
        InputMethodManager imm = activity.getSystemService(InputMethodManager.class);
        if (imm != null) imm.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT);
    }

    void hideKeyboard() {
        if (input.hasFocus()) input.clearFocus();
        InputMethodManager imm = activity.getSystemService(InputMethodManager.class);
        if (imm != null) imm.hideSoftInputFromWindow(getWindowToken(), 0);
    }

    void startVoiceFromPermission() {
        String target = host.activePeer();
        if (target == null || target.isEmpty() || recorder.isRecording()) return;
        hideKeyboard();
        recorder.begin(target, false);
    }

    void cancelVoice() {
        recorder.cancel();
    }

    private int dp(int n) {
        return SyzweftDesign.dp(activity, n);
    }
}
