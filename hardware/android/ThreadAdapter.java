package dev.syzweft.signingtest;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.text.TextUtils;
import android.text.format.Formatter;
import android.view.ActionMode;
import android.view.Gravity;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Recycled multi-view-type thread adapter with stable 64-bit IDs, tight <5min grouping,
 * zero-outline bubble geometry, integrated tnum timestamps/delivery icons, anchored reactions,
 * and finger-tracked swipe-to-reply with touch disambiguation.
 */
final class ThreadAdapter extends BaseAdapter {
    static final int TYPE_LOAD_MARKER = 0;
    static final int TYPE_DAY_HEADER = 1;
    static final int TYPE_CALL_EVENT = 2;
    static final int TYPE_BUBBLE_OUT = 3;
    static final int TYPE_BUBBLE_IN = 4;

    private static final int MENU_MESSAGE_OPTIONS = View.generateViewId();
    private static final long GROUP_WINDOW_SECS = 300L;

    interface Host {
        void onLoadLatest();
        void onLoadEarlier(int earlierEnd);
        void onCallEventTap(boolean video);
        void onJumpToQuote(JSONObject quote);
        void onOpenMessageSheet(JSONObject message, String messageLabel);
        void onConfirmDeleteLocal(JSONObject message);
        void onSwipeReply(JSONObject message, String messageLabel);
        void onReact(JSONObject message, String emoji);
        void onResendQueued(JSONObject message);
        void onCancelQueued(JSONObject message);
        void onSaveAttachment(String peer, String author, String msgId, String fileName);
        void onToggleSelect(String stableKey, JSONObject message, String messageLabel);
        boolean isMultiSelectActive();
        boolean isSelected(String stableKey);
    }

    static final class ThreadItem {
        final int viewType;
        final long stableId;
        final String stableKey;
        final JSONObject data;
        final String markerLabel;
        final boolean markerLoading;
        final int earlierEnd;
        final String dayLabel;
        final boolean continued;
        final boolean runEnd;
        final String contentHash;

        ThreadItem(int viewType, long stableId, String stableKey, JSONObject data,
                String markerLabel, boolean markerLoading, int earlierEnd,
                String dayLabel, boolean continued, boolean runEnd, String contentHash) {
            this.viewType = viewType;
            this.stableId = stableId;
            this.stableKey = stableKey;
            this.data = data;
            this.markerLabel = markerLabel;
            this.markerLoading = markerLoading;
            this.earlierEnd = earlierEnd;
            this.dayLabel = dayLabel;
            this.continued = continued;
            this.runEnd = runEnd;
            this.contentHash = contentHash;
        }
    }

    private final Activity context;
    private final Host host;
    private final MediaCache mediaCache;
    private final InlineAudioPlayer audioPlayer;
    private final DateFormat timeFormat = DateFormat.getTimeInstance(DateFormat.SHORT);
    private final DateFormat dayFormat = DateFormat.getDateInstance(DateFormat.MEDIUM);

    private final List<ThreadItem> items = new ArrayList<>();
    private String peer = "";
    private String deviceId = "";
    private boolean isSelf;
    private boolean isGroup;
    private boolean active = true;
    private boolean shareReceipts = true;
    private String jumpTarget = "";
    private Map<String, JSONObject> quotes = new LinkedHashMap<>();
    private Set<String> savedAttachments = new HashSet<>();

    ThreadAdapter(Activity context, Host host, MediaCache mediaCache, InlineAudioPlayer audioPlayer) {
        this.context = context;
        this.host = host;
        this.mediaCache = mediaCache;
        this.audioPlayer = audioPlayer;
    }

    void clear() {
        items.clear();
        notifyDataSetChanged();
    }

    void setItems(
            String peer,
            String deviceId,
            boolean isSelf,
            boolean isGroup,
            boolean active,
            boolean shareReceipts,
            String jumpTarget,
            Map<String, JSONObject> quotes,
            Set<String> savedAttachments,
            List<JSONObject> rawRows,
            boolean showLatest,
            boolean showEarlier,
            boolean loadingEarlier,
            int earlierEnd) {
        this.peer = peer == null ? "" : peer;
        this.deviceId = deviceId == null ? "" : deviceId;
        this.isSelf = isSelf;
        this.isGroup = isGroup;
        this.active = active;
        this.shareReceipts = shareReceipts;
        this.jumpTarget = jumpTarget == null ? "" : jumpTarget;
        this.quotes = quotes != null ? quotes : new LinkedHashMap<>();
        this.savedAttachments = savedAttachments != null ? savedAttachments : new HashSet<>();

        List<ThreadItem> next = new ArrayList<>(rawRows.size() + 8);
        Set<Long> usedIds = new HashSet<>();

        if (showLatest) {
            String key = "marker:latest";
            long id = uniqueStableId(key, usedIds);
            next.add(new ThreadItem(TYPE_LOAD_MARKER, id, key, null,
                "Back to latest", false, 0, null, false, false, key));
        } else if (showEarlier) {
            String key = "marker:earlier";
            long id = uniqueStableId(key, usedIds);
            String label = loadingEarlier ? "Loading earlier messages…" : "Earlier messages";
            next.add(new ThreadItem(TYPE_LOAD_MARKER, id, key, null,
                label, loadingEarlier, earlierEnd, null, false, false, key + ":" + loadingEarlier + ":" + earlierEnd));
        }

        String todayStr = dayFormat.format(new Date());
        Calendar cal = Calendar.getInstance();
        cal.add(Calendar.DAY_OF_YEAR, -1);
        String yesterdayStr = dayFormat.format(cal.getTime());
        String lastDayKey = "";

        for (int i = 0; i < rawRows.size(); i++) {
            JSONObject row = rawRows.get(i);
            if (row == null) continue;
            long timeSec = row.optLong("time");
            String dayStr = dayFormat.format(new Date(timeSec * 1000L));
            if (!row.has("answered") && !dayStr.equals(lastDayKey)) {
                lastDayKey = dayStr;
                String dayLabel = dayStr.equals(todayStr) ? "Today"
                    : dayStr.equals(yesterdayStr) ? "Yesterday" : dayStr;
                String dKey = "day:" + dayStr;
                long dId = uniqueStableId(dKey, usedIds);
                next.add(new ThreadItem(TYPE_DAY_HEADER, dId, dKey, null,
                    null, false, 0, dayLabel, false, false, dKey + ":" + dayLabel));
            }

            if (row.has("answered")) {
                String cKey = "call:" + row.optString("target") + ":" + row.optString("id") + ":" + timeSec;
                long cId = uniqueStableId(cKey, usedIds);
                next.add(new ThreadItem(TYPE_CALL_EVENT, cId, cKey, row,
                    null, false, 0, null, false, false, cKey + ":" + row.toString()));
                continue;
            }

            JSONObject prev = i > 0 ? rawRows.get(i - 1) : null;
            JSONObject nextRow = i + 1 < rawRows.size() ? rawRows.get(i + 1) : null;
            boolean continued = prev != null && sameRun(prev, row);
            boolean runEnd = nextRow == null || !sameRun(row, nextRow);

            boolean outgoing = row.optBoolean("outgoing");
            String author = messageAuthor(row);
            String mKey = "msg:" + author + ":" + row.optString("id");
            long mId = uniqueStableId(mKey, usedIds);
            int type = outgoing ? TYPE_BUBBLE_OUT : TYPE_BUBBLE_IN;

            JSONObject replyTo = row.optJSONObject("reply_to");
            JSONObject quote = replyTo == null ? null : this.quotes.get(referenceKey(replyTo));
            String attachKey = this.peer + ":" + row.optString("author") + ":" + row.optString("id");
            boolean saved = this.savedAttachments.contains(attachKey);
            boolean selected = host.isSelected(mKey);
            String msgRefKey = author + ":" + row.optString("id");
            boolean highlighted = !this.jumpTarget.isEmpty() && this.jumpTarget.equals(msgRefKey);

            String sig = this.peer + "|" + row.toString() + "|" + continued + "|" + runEnd
                + "|" + this.active + "|" + this.shareReceipts + "|" + saved
                + "|" + selected + "|" + highlighted
                + "|" + (quote == null ? "" : quote.optString("text"));

            next.add(new ThreadItem(type, mId, mKey, row,
                null, false, 0, null, continued, runEnd, sig));
        }

        items.clear();
        items.addAll(next);
        notifyDataSetChanged();
    }

    int findPositionByRef(String refKey) {
        if (refKey == null || refKey.isEmpty()) return -1;
        String target = "msg:" + refKey;
        for (int i = 0; i < items.size(); i++) {
            if (target.equals(items.get(i).stableKey)) return i;
        }
        return -1;
    }

    @Override public boolean hasStableIds() {
        return true;
    }

    @Override public int getViewTypeCount() {
        return 5;
    }

    @Override public int getItemViewType(int position) {
        return items.get(position).viewType;
    }

    @Override public int getCount() {
        return items.size();
    }

    @Override public ThreadItem getItem(int position) {
        return items.get(position);
    }

    @Override public long getItemId(int position) {
        return items.get(position).stableId;
    }

    @Override public boolean isEnabled(int position) {
        return false;
    }

    @Override public View getView(int position, View convertView, ViewGroup parent) {
        ThreadItem item = items.get(position);
        switch (item.viewType) {
            case TYPE_LOAD_MARKER:
                return bindMarker(item, convertView);
            case TYPE_DAY_HEADER:
                return bindDayHeader(item, convertView);
            case TYPE_CALL_EVENT:
                return bindCallEvent(item, convertView);
            case TYPE_BUBBLE_OUT:
            case TYPE_BUBBLE_IN:
                return bindBubbleRow(item, convertView);
            default:
                return convertView != null ? convertView : new View(context);
        }
    }

    private View bindMarker(ThreadItem item, View convertView) {
        FrameLayout wrap;
        TextView pill;
        if (convertView instanceof FrameLayout && convertView.getTag() instanceof TextView) {
            wrap = (FrameLayout) convertView;
            pill = (TextView) convertView.getTag();
        } else {
            wrap = new FrameLayout(context);
            wrap.setPadding(dp(16), dp(10), dp(16), dp(6));
            pill = new TextView(context);
            pill.setGravity(Gravity.CENTER);
            pill.setMinHeight(dp(40));
            pill.setPadding(dp(16), dp(8), dp(16), dp(8));
            pill.setBackground(SyzweftDesign.pressable(context, SyzweftDesign.SURFACE_CARD, SyzweftDesign.RADIUS_MD, false));
            SpringEngine.attachPress(pill);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER);
            wrap.addView(pill, lp);
            wrap.setTag(pill);
        }
        SyzweftDesign.applyText(pill, SyzweftDesign.CAPTION, SyzweftDesign.SEMIBOLD,
            item.markerLoading ? SyzweftDesign.TEXT_TERTIARY : SyzweftDesign.TEXT_SECONDARY, true);
        pill.setText(item.markerLabel);
        pill.setEnabled(!item.markerLoading);
        pill.setOnClickListener(v -> {
            SpringEngine.Haptics.tick(v);
            if ("marker:latest".equals(item.stableKey)) host.onLoadLatest();
            else host.onLoadEarlier(item.earlierEnd);
        });
        return wrap;
    }

    private View bindDayHeader(ThreadItem item, View convertView) {
        FrameLayout wrap;
        TextView label;
        if (convertView instanceof FrameLayout && convertView.getTag() instanceof TextView) {
            wrap = (FrameLayout) convertView;
            label = (TextView) convertView.getTag();
        } else {
            wrap = new FrameLayout(context);
            wrap.setPadding(dp(16), dp(14), dp(16), dp(6));
            label = new TextView(context);
            label.setGravity(Gravity.CENTER);
            label.setPadding(dp(12), dp(4), dp(12), dp(4));
            label.setBackground(SyzweftDesign.surface(context, SyzweftDesign.SURFACE_CARD, SyzweftDesign.RADIUS_AVATAR));
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER);
            wrap.addView(label, lp);
            wrap.setTag(label);
        }
        SyzweftDesign.applyText(label, SyzweftDesign.CAPTION, SyzweftDesign.MEDIUM,
            SyzweftDesign.TEXT_SECONDARY, true);
        label.setText(item.dayLabel);
        return wrap;
    }

    private View bindCallEvent(ThreadItem item, View convertView) {
        LinearLayout row;
        ImageView icon;
        TextView text;
        if (convertView instanceof FrameLayout && convertView.getTag() instanceof View[]) {
            View[] refs = (View[]) convertView.getTag();
            row = (LinearLayout) refs[0];
            icon = (ImageView) refs[1];
            text = (TextView) refs[2];
        } else {
            FrameLayout wrap = new FrameLayout(context);
            wrap.setPadding(dp(16), dp(8), dp(16), dp(4));
            row = new LinearLayout(context);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(12), dp(8), dp(14), dp(8));
            row.setBackground(SyzweftDesign.pressable(context, SyzweftDesign.SURFACE_CARD, SyzweftDesign.RADIUS_AVATAR, false));
            SpringEngine.attachPress(row);

            icon = new ImageView(context);
            LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(16), dp(16));
            iconLp.setMarginEnd(dp(8));
            row.addView(icon, iconLp);

            text = new TextView(context);
            row.addView(text);
            wrap.addView(row, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
            wrap.setTag(new View[] { row, icon, text });
            convertView = wrap;
        }
        JSONObject ev = item.data;
        boolean video = ev.optBoolean("video");
        String state = ev.optBoolean("declined") ? "Declined"
            : ev.optBoolean("outgoing") ? "Outgoing"
            : ev.optBoolean("answered") ? "Incoming" : "Missed";
        boolean missed = "Missed".equals(state);
        int tint = missed ? SyzweftDesign.STATE_ERROR : SyzweftDesign.TEXT_SECONDARY;
        icon.setImageDrawable(SyzweftDesign.icon(context, video ? R.drawable.chat_video : R.drawable.chat_phone, tint));
        SyzweftDesign.applyText(text, SyzweftDesign.SECONDARY, SyzweftDesign.MEDIUM, tint, true);
        String when = formatTime(ev.optLong("time"));
        text.setText(state + (video ? " video call" : " voice call") + " · " + when);
        row.setOnClickListener(v -> {
            SpringEngine.Haptics.tick(v);
            host.onCallEventTap(video);
        });
        return convertView;
    }

    private View bindBubbleRow(ThreadItem item, View convertView) {
        boolean outgoing = item.viewType == TYPE_BUBBLE_OUT;
        BubbleHolder h;
        if (convertView != null && convertView.getTag() instanceof BubbleHolder
                && ((BubbleHolder) convertView.getTag()).outgoing == outgoing) {
            h = (BubbleHolder) convertView.getTag();
        } else {
            h = createBubbleHolder(outgoing);
        }

        // Cancel any active spring from recycled row before evaluating or binding.
        cancelViewSpring(h.bubbleColumn, R.id.syz_spring_tx);
        cancelViewSpring(h.bubbleBox, R.id.syz_spring_scale);
        h.bubbleColumn.setTranslationX(0f);
        h.bubbleBox.setScaleX(1f);
        h.bubbleBox.setScaleY(1f);
        h.replyHint.setAlpha(0f);
        h.replyHint.setScaleX(0.6f);
        h.replyHint.setScaleY(0.6f);

        if (item.contentHash.equals(h.boundHash) && item.stableKey.equals(h.boundKey)) {
            return h.root;
        }
        h.boundHash = item.contentHash;
        h.boundKey = item.stableKey;
        h.boundItem = item;
        bindHolderContent(h, item);
        return h.root;
    }

    private static void cancelViewSpring(View view, int tagKey) {
        if (view == null) return;
        Object tag = view.getTag(tagKey);
        if (tag instanceof SpringEngine.Spring) {
            ((SpringEngine.Spring) tag).cancel();
        }
    }

    private BubbleHolder createBubbleHolder(boolean outgoing) {
        BubbleHolder h = new BubbleHolder(outgoing);
        h.root = new LinearLayout(context);
        h.root.setOrientation(LinearLayout.VERTICAL);

        h.swipeLayer = new SwipeReplyFrame(context, h);
        h.root.addView(h.swipeLayer, new LinearLayout.LayoutParams(-1, -2));

        h.replyHint = new ImageView(context);
        h.replyHint.setImageDrawable(SyzweftDesign.icon(context, R.drawable.chat_reply, SyzweftDesign.TEXT_SECONDARY));
        h.replyHint.setAlpha(0f);
        FrameLayout.LayoutParams hintLp = new FrameLayout.LayoutParams(dp(20), dp(20), Gravity.START | Gravity.CENTER_VERTICAL);
        hintLp.setMarginStart(dp(16));
        h.swipeLayer.addView(h.replyHint, hintLp);

        h.bubbleColumn = new LinearLayout(context);
        h.bubbleColumn.setOrientation(LinearLayout.VERTICAL);
        h.bubbleColumn.setGravity(outgoing ? Gravity.END : Gravity.START);
        FrameLayout.LayoutParams colLp = new FrameLayout.LayoutParams(-1, -2);
        colLp.setMargins(outgoing ? dp(52) : dp(16), 0, outgoing ? dp(16) : dp(52), 0);
        h.swipeLayer.addView(h.bubbleColumn, colLp);

        h.bubbleBox = new LinearLayout(context);
        h.bubbleBox.setId(R.id.szw_msg_bubble);
        h.bubbleBox.setOrientation(LinearLayout.VERTICAL);
        h.bubbleColumn.addView(h.bubbleBox, new LinearLayout.LayoutParams(-2, -2));

        h.senderLabel = new TextView(context);
        SyzweftDesign.applyText(h.senderLabel, SyzweftDesign.CAPTION, SyzweftDesign.SEMIBOLD,
            SyzweftDesign.CRIMSON_BRIGHT, false);
        h.senderLabel.setPadding(0, 0, 0, dp(3));
        h.bubbleBox.addView(h.senderLabel);

        h.quoteBox = new LinearLayout(context);
        h.quoteBox.setId(R.id.szw_msg_quote);
        h.quoteBox.setOrientation(LinearLayout.HORIZONTAL);
        h.quoteBox.setGravity(Gravity.CENTER_VERTICAL);
        h.quoteBox.setPadding(dp(8), dp(6), dp(10), dp(6));
        ImageView quoteIcon = new ImageView(context);
        quoteIcon.setImageDrawable(SyzweftDesign.icon(context, R.drawable.chat_reply,
            outgoing ? SyzweftDesign.ON_CRIMSON_MUTED : SyzweftDesign.CRIMSON_BRIGHT));
        LinearLayout.LayoutParams qiLp = new LinearLayout.LayoutParams(dp(14), dp(14));
        qiLp.setMarginEnd(dp(6));
        h.quoteBox.addView(quoteIcon, qiLp);
        h.quoteText = new TextView(context);
        h.quoteText.setMaxLines(2);
        h.quoteText.setEllipsize(TextUtils.TruncateAt.END);
        h.quoteBox.addView(h.quoteText, new LinearLayout.LayoutParams(0, -2, 1));
        LinearLayout.LayoutParams qbLp = new LinearLayout.LayoutParams(-1, -2);
        qbLp.bottomMargin = dp(5);
        h.bubbleBox.addView(h.quoteBox, qbLp);

        h.inlineRow = new LinearLayout(context);
        h.inlineRow.setOrientation(LinearLayout.HORIZONTAL);
        h.inlineRow.setGravity(Gravity.BOTTOM);
        h.bubbleBox.addView(h.inlineRow, new LinearLayout.LayoutParams(-2, -2));

        h.textView = new TextView(context);
        h.textView.setId(R.id.szw_msg_text);
        h.textView.setLineSpacing(dp(3), 1f);
        int maxTextW = Math.min(dp(310), Math.max(dp(190),
            context.getResources().getDisplayMetrics().widthPixels - dp(96)));
        h.textView.setMaxWidth(maxTextW);
        h.bubbleBox.addView(h.textView);

        h.voiceSlot = audioPlayer.createSlot();
        h.bubbleBox.addView(h.voiceSlot.root);

        h.mediaSlot = new FrameLayout(context);
        h.bubbleBox.addView(h.mediaSlot, new LinearLayout.LayoutParams(-2, -2));

        h.docSlot = buildDocSlot(h, outgoing);
        h.bubbleBox.addView(h.docSlot, new LinearLayout.LayoutParams(-2, -2));

        h.metaRow = new LinearLayout(context);
        h.metaRow.setId(R.id.szw_msg_meta);
        h.metaRow.setOrientation(LinearLayout.HORIZONTAL);
        h.metaRow.setGravity(Gravity.CENTER_VERTICAL);
        h.editedView = new TextView(context);
        h.editedView.setText("Edited · ");
        h.metaRow.addView(h.editedView);
        h.timeView = new TextView(context);
        h.metaRow.addView(h.timeView);
        h.statusIcon = new ImageView(context);
        LinearLayout.LayoutParams siLp = new LinearLayout.LayoutParams(dp(13), dp(13));
        siLp.setMarginStart(dp(4));
        h.metaRow.addView(h.statusIcon, siLp);
        LinearLayout.LayoutParams mrLp = new LinearLayout.LayoutParams(-2, -2);
        mrLp.gravity = Gravity.END;
        mrLp.topMargin = dp(3);
        h.bubbleBox.addView(h.metaRow, mrLp);

        h.pendingOps = new LinearLayout(context);
        h.pendingOps.setOrientation(LinearLayout.HORIZONTAL);
        h.pendingOps.setGravity(Gravity.END);
        LinearLayout.LayoutParams poLp = new LinearLayout.LayoutParams(-2, -2);
        poLp.gravity = Gravity.END;
        poLp.topMargin = dp(6);
        h.resendBtn = buildMiniAction("Resend", false);
        h.cancelBtn = buildMiniAction("Cancel", true);
        LinearLayout.LayoutParams cbLp = new LinearLayout.LayoutParams(-2, -2);
        cbLp.setMarginStart(dp(6));
        h.pendingOps.addView(h.resendBtn);
        h.pendingOps.addView(h.cancelBtn, cbLp);
        h.bubbleBox.addView(h.pendingOps, poLp);

        h.reactionsRow = new LinearLayout(context);
        h.reactionsRow.setId(R.id.szw_msg_reactions);
        h.reactionsRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rrLp = new LinearLayout.LayoutParams(-2, -2);
        rrLp.topMargin = -dp(4);
        rrLp.setMarginStart(dp(8));
        rrLp.setMarginEnd(dp(8));
        h.bubbleColumn.addView(h.reactionsRow, rrLp);

        installTouchAndSelection(h);
        h.root.setTag(h);
        return h;
    }

    private LinearLayout buildDocSlot(BubbleHolder h, boolean outgoing) {
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumWidth(dp(230));
        row.setPadding(0, dp(2), 0, dp(2));

        FrameLayout badge = new FrameLayout(context);
        badge.setBackground(SyzweftDesign.surface(context,
            outgoing ? SyzweftDesign.alpha(SyzweftDesign.ON_CRIMSON, 36) : SyzweftDesign.SURFACE_ELEVATED,
            SyzweftDesign.RADIUS_SM));
        h.docIcon = new ImageView(context);
        h.docIcon.setImageDrawable(SyzweftDesign.icon(context, R.drawable.chat_files,
            outgoing ? SyzweftDesign.ON_CRIMSON : SyzweftDesign.TEXT_PRIMARY));
        badge.addView(h.docIcon, new FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER));
        row.addView(badge, new LinearLayout.LayoutParams(dp(40), dp(40)));

        LinearLayout info = new LinearLayout(context);
        info.setOrientation(LinearLayout.VERTICAL);
        info.setPadding(dp(10), 0, dp(8), 0);
        h.docName = new TextView(context);
        h.docName.setSingleLine(true);
        h.docName.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        info.addView(h.docName);
        h.docSize = new TextView(context);
        h.docSize.setPadding(0, dp(2), 0, 0);
        info.addView(h.docSize);
        row.addView(info, new LinearLayout.LayoutParams(0, -2, 1));

        h.docSaveBtn = new TextView(context);
        h.docSaveBtn.setGravity(Gravity.CENTER);
        h.docSaveBtn.setMinHeight(dp(34));
        h.docSaveBtn.setPadding(dp(12), dp(6), dp(12), dp(6));
        SpringEngine.attachPress(h.docSaveBtn);
        row.addView(h.docSaveBtn);
        return row;
    }

    private TextView buildMiniAction(String label, boolean danger) {
        TextView btn = new TextView(context);
        btn.setText(label);
        btn.setGravity(Gravity.CENTER);
        btn.setMinHeight(dp(32));
        btn.setPadding(dp(12), dp(4), dp(12), dp(4));
        SyzweftDesign.applyText(btn, SyzweftDesign.CAPTION, SyzweftDesign.SEMIBOLD,
            danger ? SyzweftDesign.STATE_ERROR : SyzweftDesign.TEXT_PRIMARY, false);
        btn.setBackground(SyzweftDesign.pressable(context,
            danger ? SyzweftDesign.CRIMSON_WASH : SyzweftDesign.SURFACE_ELEVATED,
            SyzweftDesign.RADIUS_XS, false));
        SpringEngine.attachPress(btn);
        return btn;
    }

    private void bindHolderContent(BubbleHolder h, ThreadItem item) {
        JSONObject message = item.data;
        boolean outgoing = h.outgoing;
        int topGap = dp(item.continued ? 2 : SyzweftDesign.SP_3);
        h.root.setPadding(0, topGap, 0, 0);

        boolean selected = host.isSelected(item.stableKey);
        h.root.setBackgroundColor(selected ? SyzweftDesign.CRIMSON_WASH : Color.TRANSPARENT);
        h.root.setActivated(selected);

        String msgRef = messageAuthor(message) + ":" + message.optString("id");
        boolean highlighted = !jumpTarget.isEmpty() && jumpTarget.equals(msgRef);

        if (highlighted || selected) {
            h.bubbleBox.setBackground(SyzweftDesign.surface(context, SyzweftDesign.CRIMSON_WASH, SyzweftDesign.RADIUS_BUBBLE));
        } else {
            h.bubbleBox.setBackground(SyzweftDesign.bubbleShape(context, outgoing, item.continued, item.runEnd));
        }

        // Sender label in groups
        if (!outgoing && !item.continued && isGroup && message.has("author_label")) {
            h.senderLabel.setVisibility(View.VISIBLE);
            h.senderLabel.setText(message.optString("author_label"));
        } else {
            h.senderLabel.setVisibility(View.GONE);
        }

        JSONObject marks = message.optJSONObject("marks");
        JSONObject content = marks == null ? null : marks.optJSONObject("content");
        boolean deleted = content != null && content.optBoolean("deleted");
        boolean edited = !deleted && content != null && content.optLong("revision") > 0;

        // Quote
        JSONObject original = deleted ? null : message.optJSONObject("reply_to");
        if (original != null) {
            JSONObject quote = quotes.get(referenceKey(original));
            h.quoteBox.setVisibility(View.VISIBLE);
            h.quoteBox.setBackground(SyzweftDesign.surface(context,
                outgoing ? SyzweftDesign.alpha(SyzweftDesign.BG_AMOLED, 68) : SyzweftDesign.SURFACE_ELEVATED,
                SyzweftDesign.RADIUS_XS + 2));
            SyzweftDesign.applyText(h.quoteText, SyzweftDesign.SECONDARY, SyzweftDesign.REGULAR,
                outgoing ? SyzweftDesign.ON_CRIMSON_MUTED : SyzweftDesign.TEXT_SECONDARY, false);
            h.quoteText.setText(quote == null ? "Original message unavailable" : quote.optString("text"));
            h.quoteBox.setOnClickListener(quote == null ? null : v -> {
                SpringEngine.Haptics.tick(v);
                host.onJumpToQuote(quote);
            });
        } else {
            h.quoteBox.setVisibility(View.GONE);
            h.quoteBox.setOnClickListener(null);
        }

        JSONObject file = deleted ? null : message.optJSONObject("attachment");
        JSONObject voice = file == null ? null : file.optJSONObject("voice");
        boolean isMedia = !deleted && file != null && voice == null && MediaCache.kind(file) != 2;
        boolean isVoice = !deleted && voice != null;
        boolean isDoc = !deleted && file != null && !isVoice && !isMedia;

        String messageLabel = file == null ? message.optString("text")
            : voice == null ? file.optString("name") : "Voice note";
        h.boundLabel = messageLabel;

        // Reset slot attachments & parents cleanly without removing non-media views
        detachFromParent(h.textView);
        detachFromParent(h.metaRow);

        h.inlineRow.setVisibility(View.GONE);
        h.textView.setVisibility(View.GONE);
        h.voiceSlot.root.setVisibility(View.GONE);
        h.mediaSlot.setVisibility(View.GONE);
        h.docSlot.setVisibility(View.GONE);

        // Compute metadata display
        Date sentAt = new Date(message.optLong("time") * 1000L);
        String stamp = timeFormat.format(sentAt);
        int deliveredCount = message.optInt("delivered_count");
        int recipientCount = message.optInt("recipient_count");
        boolean pending = !isSelf && outgoing && (isGroup ? deliveredCount == 0 : !message.optBoolean("delivered"));
        JSONArray readers = marks == null ? null : marks.optJSONArray("read_by");
        int readCount = !isSelf && outgoing && shareReceipts && readers != null ? readers.length() : 0;

        String deliveryDesc = "";
        int statusDrawable = 0;
        int statusTint = outgoing ? SyzweftDesign.ON_CRIMSON_MUTED : SyzweftDesign.TEXT_SECONDARY;
        if (!deleted) {
            if (isSelf) {
                statusDrawable = R.drawable.chat_check;
                deliveryDesc = "Saved on this device";
            } else if (readCount > 0) {
                statusDrawable = R.drawable.chat_checks;
                statusTint = outgoing ? SyzweftDesign.ON_CRIMSON : SyzweftDesign.CRIMSON_BRIGHT;
                deliveryDesc = isGroup ? "Read by " + readCount + " of " + recipientCount : "Read";
            } else if (outgoing) {
                if (pending) {
                    statusDrawable = R.drawable.chat_clock;
                    deliveryDesc = "Queued locally";
                } else {
                    statusDrawable = R.drawable.chat_checks;
                    deliveryDesc = isGroup ? "Delivered to " + deliveredCount + " of " + recipientCount
                        : (file == null ? "Delivered" : "File offered");
                }
            }
        }

        h.editedView.setVisibility(edited ? View.VISIBLE : View.GONE);
        int metaInk = isMedia ? Color.WHITE
            : outgoing ? SyzweftDesign.ON_CRIMSON_MUTED : SyzweftDesign.TEXT_SECONDARY;
        SyzweftDesign.applyText(h.editedView, SyzweftDesign.MICRO, SyzweftDesign.MEDIUM, metaInk, false);
        SyzweftDesign.applyText(h.timeView, SyzweftDesign.MICRO, SyzweftDesign.MEDIUM, metaInk, true);
        h.timeView.setText(stamp);
        if (statusDrawable != 0) {
            h.statusIcon.setVisibility(View.VISIBLE);
            h.statusIcon.setImageDrawable(SyzweftDesign.icon(context, statusDrawable,
                isMedia && readCount == 0 ? Color.WHITE : statusTint));
        } else {
            h.statusIcon.setVisibility(View.GONE);
        }
        h.metaRow.setContentDescription(deliveryDesc.isEmpty() ? stamp : stamp + ", " + deliveryDesc);

        boolean hasReactions = countActiveReactions(marks) > 0;
        boolean compactInline = !deleted && file == null && !edited && !hasReactions
            && messageLabel.length() <= 22 && messageLabel.indexOf('\n') < 0;

        if (isMedia) {
            h.bubbleBox.setPadding(dp(4), dp(4), dp(4), dp(4));
            h.mediaSlot.setVisibility(View.VISIBLE);
            h.metaRow.setBackground(SyzweftDesign.surface(context, 0xA8000000, SyzweftDesign.RADIUS_SM));
            h.metaRow.setPadding(dp(7), dp(3), dp(7), dp(3));
            String mediaKey = message.optBoolean("outgoing") && file.optJSONArray("hash") != null
                ? "sent:" + file.optJSONArray("hash")
                : peer + ":" + message.optString("author") + ":" + message.optString("id");
            if (!mediaKey.equals(h.boundMediaKey) || h.mediaSlot.getChildCount() == 0) {
                h.boundMediaKey = mediaKey;
                h.mediaSlot.removeAllViews();
                FrameLayout card = mediaCache.card(peer, message, false, h.metaRow);
                h.mediaSlot.addView(card);
            } else {
                // Re-attach updated metaRow onto existing media card without resetting Bitmap!
                FrameLayout card = (FrameLayout) h.mediaSlot.getChildAt(0);
                FrameLayout.LayoutParams mlp = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.END);
                mlp.setMargins(0, 0, dp(6), dp(6));
                card.addView(h.metaRow, mlp);
            }
        } else {
            h.boundMediaKey = "";
            h.mediaSlot.removeAllViews();
            h.bubbleBox.setPadding(dp(12), dp(8), dp(12), dp(8));
            h.metaRow.setBackground(null);
            h.metaRow.setPadding(compactInline ? dp(10) : 0, 0, 0, 0);

            if (isVoice) {
                h.voiceSlot.root.setVisibility(View.VISIBLE);
                audioPlayer.bind(h.voiceSlot, peer, message, voice.optInt("duration_ms"));
                LinearLayout.LayoutParams mrLp = new LinearLayout.LayoutParams(-2, -2);
                mrLp.gravity = Gravity.END;
                mrLp.topMargin = dp(2);
                h.bubbleBox.addView(h.metaRow, h.bubbleBox.indexOfChild(h.pendingOps), mrLp);
            } else if (isDoc) {
                h.docSlot.setVisibility(View.VISIBLE);
                SyzweftDesign.applyText(h.docName, SyzweftDesign.SECONDARY, SyzweftDesign.MEDIUM,
                    outgoing ? SyzweftDesign.ON_CRIMSON : SyzweftDesign.TEXT_PRIMARY, false);
                h.docName.setText(messageLabel);
                SyzweftDesign.applyText(h.docSize, SyzweftDesign.CAPTION, SyzweftDesign.REGULAR,
                    outgoing ? SyzweftDesign.ON_CRIMSON_MUTED : SyzweftDesign.TEXT_SECONDARY, true);
                h.docSize.setText(Formatter.formatFileSize(context, file.optLong("length")));

                if (!outgoing) {
                    String author = message.optString("author");
                    String msgId = message.optString("id");
                    String key = peer + ":" + author + ":" + msgId;
                    boolean saved = savedAttachments.contains(key);
                    h.docSaveBtn.setVisibility(View.VISIBLE);
                    h.docSaveBtn.setText(saved ? "Saved" : "Save");
                    h.docSaveBtn.setContentDescription((saved ? "Saved " : "Save ") + messageLabel);
                    SyzweftDesign.applyText(h.docSaveBtn, SyzweftDesign.CAPTION, SyzweftDesign.SEMIBOLD,
                        saved ? SyzweftDesign.CRIMSON_BRIGHT : SyzweftDesign.ON_CRIMSON, false);
                    h.docSaveBtn.setBackground(SyzweftDesign.pressable(context,
                        saved ? SyzweftDesign.CRIMSON_WASH : SyzweftDesign.CRIMSON,
                        SyzweftDesign.RADIUS_SM, !saved));
                    Drawable icon = SyzweftDesign.icon(context,
                        saved ? R.drawable.chat_check : R.drawable.chat_download,
                        saved ? SyzweftDesign.CRIMSON_BRIGHT : SyzweftDesign.ON_CRIMSON);
                    if (icon != null) {
                        int sz = dp(14);
                        icon.setBounds(0, 0, sz, sz);
                        h.docSaveBtn.setCompoundDrawables(icon, null, null, null);
                        h.docSaveBtn.setCompoundDrawablePadding(dp(4));
                    }
                    h.docSaveBtn.setOnClickListener(v -> {
                        SpringEngine.Haptics.tick(v);
                        host.onSaveAttachment(peer, author, msgId, file.optString("name"));
                    });
                } else {
                    h.docSaveBtn.setVisibility(View.GONE);
                    h.docSaveBtn.setOnClickListener(null);
                }
                LinearLayout.LayoutParams mrLp = new LinearLayout.LayoutParams(-2, -2);
                mrLp.gravity = Gravity.END;
                mrLp.topMargin = dp(4);
                h.bubbleBox.addView(h.metaRow, h.bubbleBox.indexOfChild(h.pendingOps), mrLp);
            } else {
                h.textView.setVisibility(View.VISIBLE);
                if (deleted) {
                    SyzweftDesign.applyText(h.textView, SyzweftDesign.SECONDARY, SyzweftDesign.REGULAR,
                        outgoing ? SyzweftDesign.ON_CRIMSON_MUTED : SyzweftDesign.TEXT_TERTIARY, false);
                    h.textView.setTypeface(Typeface.DEFAULT, Typeface.ITALIC);
                    h.textView.setText("Message deleted");
                } else {
                    SyzweftDesign.applyText(h.textView, SyzweftDesign.BODY, SyzweftDesign.REGULAR,
                        outgoing ? SyzweftDesign.ON_CRIMSON : SyzweftDesign.TEXT_PRIMARY, false);
                    h.textView.setText(messageLabel);
                }
                h.textView.setTextIsSelectable(!deleted && !host.isMultiSelectActive());
                if (compactInline) {
                    h.inlineRow.setVisibility(View.VISIBLE);
                    h.inlineRow.addView(h.textView, new LinearLayout.LayoutParams(-2, -2));
                    h.inlineRow.addView(h.metaRow, new LinearLayout.LayoutParams(-2, -2));
                } else {
                    int idx = h.bubbleBox.indexOfChild(h.pendingOps);
                    h.bubbleBox.addView(h.textView, idx);
                    LinearLayout.LayoutParams mrLp = new LinearLayout.LayoutParams(-2, -2);
                    mrLp.gravity = Gravity.END;
                    mrLp.topMargin = dp(3);
                    h.bubbleBox.addView(h.metaRow, h.bubbleBox.indexOfChild(h.pendingOps), mrLp);
                }
            }
        }

        // Pending queued ops
        if (pending && active && !deleted) {
            h.pendingOps.setVisibility(View.VISIBLE);
            h.resendBtn.setOnClickListener(v -> {
                SpringEngine.Haptics.tick(v);
                host.onResendQueued(message);
            });
            h.cancelBtn.setOnClickListener(v -> {
                SpringEngine.Haptics.click(v);
                host.onCancelQueued(message);
            });
        } else {
            h.pendingOps.setVisibility(View.GONE);
            h.resendBtn.setOnClickListener(null);
            h.cancelBtn.setOnClickListener(null);
        }

        // Anchored Reactions
        bindReactions(h, message, marks, deleted);
    }

    private void bindReactions(BubbleHolder h, JSONObject message, JSONObject marks, boolean deleted) {
        h.reactionsRow.removeAllViews();
        if (deleted || marks == null) {
            h.reactionsRow.setVisibility(View.GONE);
            return;
        }
        JSONObject reactions = marks.optJSONObject("reactions");
        if (reactions == null) {
            h.reactionsRow.setVisibility(View.GONE);
            return;
        }
        Map<String, Integer> counts = new LinkedHashMap<>();
        Iterator<String> it = reactions.keys();
        while (it.hasNext()) {
            JSONObject r = reactions.optJSONObject(it.next());
            if (r != null && !r.isNull("emoji")) {
                String emoji = r.optString("emoji");
                if (!emoji.isEmpty()) counts.merge(emoji, 1, Integer::sum);
            }
        }
        if (counts.isEmpty()) {
            h.reactionsRow.setVisibility(View.GONE);
            return;
        }
        h.reactionsRow.setVisibility(View.VISIBLE);
        String mine = myReaction(message);
        int idx = 0;
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            String emoji = entry.getKey();
            int count = entry.getValue();
            boolean activeMine = emoji.equals(mine);
            TextView chip = new TextView(context);
            SyzweftDesign.applyText(chip, SyzweftDesign.CAPTION, SyzweftDesign.MEDIUM,
                activeMine ? SyzweftDesign.ON_CRIMSON : SyzweftDesign.TEXT_PRIMARY, true);
            chip.setText(count > 1 ? emoji + " " + count : emoji);
            chip.setContentDescription("React " + emoji + " (" + count + ")");
            chip.setPadding(dp(8), dp(4), dp(8), dp(4));
            chip.setMinHeight(dp(28));
            chip.setGravity(Gravity.CENTER);
            chip.setBackground(SyzweftDesign.pressable(context,
                activeMine ? SyzweftDesign.CRIMSON_WASH : SyzweftDesign.SURFACE_ELEVATED,
                SyzweftDesign.RADIUS_AVATAR, false));
            SpringEngine.attachPress(chip);
            chip.setEnabled(active);
            chip.setOnClickListener(v -> {
                SpringEngine.Haptics.click(v);
                host.onReact(message, activeMine ? null : emoji);
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            if (idx > 0) lp.setMarginStart(dp(4));
            h.reactionsRow.addView(chip, lp);
            idx++;
        }
    }

    private void installTouchAndSelection(BubbleHolder h) {
        View.OnClickListener selectTap = v -> {
            ThreadItem item = h.boundItem;
            if (item == null || item.data == null) return;
            if (host.isMultiSelectActive()) {
                SpringEngine.Haptics.tick(v);
                host.onToggleSelect(item.stableKey, item.data, h.boundLabel);
            }
        };
        h.root.setOnClickListener(selectTap);
        h.bubbleBox.setOnClickListener(selectTap);

        View.OnLongClickListener longPress = v -> {
            ThreadItem item = h.boundItem;
            if (item == null || item.data == null || !active) return false;
            JSONObject marks = item.data.optJSONObject("marks");
            JSONObject content = marks == null ? null : marks.optJSONObject("content");
            boolean deleted = content != null && content.optBoolean("deleted");
            SpringEngine.Haptics.click(v);
            if (deleted) {
                host.onConfirmDeleteLocal(item.data);
            } else {
                host.onOpenMessageSheet(item.data, h.boundLabel);
            }
            return true;
        };
        h.bubbleBox.setOnLongClickListener(longPress);

        h.textView.setCustomSelectionActionModeCallback(new ActionMode.Callback() {
            @Override public boolean onCreateActionMode(ActionMode mode, Menu menu) {
                if (active) menu.add(0, MENU_MESSAGE_OPTIONS, Menu.NONE, "Message options");
                return true;
            }
            @Override public boolean onPrepareActionMode(ActionMode mode, Menu menu) { return false; }
            @Override public boolean onActionItemClicked(ActionMode mode, MenuItem menuItem) {
                if (menuItem.getItemId() != MENU_MESSAGE_OPTIONS) return false;
                mode.finish();
                ThreadItem item = h.boundItem;
                if (item != null && item.data != null && active) {
                    host.onOpenMessageSheet(item.data, h.boundLabel);
                }
                return true;
            }
            @Override public void onDestroyActionMode(ActionMode mode) {}
        });
    }

    /** Intercepts horizontal right-swipes even over selectable TextViews/media without breaking vertical scroll or tap/long-press. */
    private final class SwipeReplyFrame extends FrameLayout {
        private final BubbleHolder h;
        private final int touchSlop;
        private final float triggerPx;
        private final float maxDragPx;
        private final float leftEdgePx;
        private float downRawX;
        private float downRawY;
        private boolean edgeBlocked;
        private boolean dragging;
        private boolean thresholdCrossed;
        private boolean swipeEligible;

        SwipeReplyFrame(Context ctx, BubbleHolder h) {
            super(ctx);
            this.h = h;
            this.touchSlop = ViewConfiguration.get(ctx).getScaledTouchSlop();
            this.triggerPx = SyzweftDesign.dpF(ctx, 56);
            this.maxDragPx = SyzweftDesign.dpF(ctx, 78);
            this.leftEdgePx = SyzweftDesign.dpF(ctx, 28);
        }

        private boolean isDeleted() {
            ThreadItem item = h.boundItem;
            if (item == null || item.data == null) return true;
            JSONObject marks = item.data.optJSONObject("marks");
            JSONObject content = marks == null ? null : marks.optJSONObject("content");
            return content != null && content.optBoolean("deleted");
        }

        @Override public boolean onInterceptTouchEvent(MotionEvent ev) {
            int action = ev.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                downRawX = ev.getRawX();
                downRawY = ev.getRawY();
                edgeBlocked = downRawX < leftEdgePx;
                dragging = false;
                thresholdCrossed = false;
                swipeEligible = active && !isDeleted() && !host.isMultiSelectActive();
                if (!edgeBlocked && !isDeleted()) {
                    SpringEngine.animateScale(h.bubbleBox, SpringEngine.DEFAULT_PRESS_SCALE, SpringEngine.SNAPPY, null);
                }
                return false;
            }
            if (action == MotionEvent.ACTION_MOVE) {
                if (edgeBlocked || !swipeEligible) return false;
                float dx = ev.getRawX() - downRawX;
                float dy = Math.abs(ev.getRawY() - downRawY);
                if (dy > touchSlop && dy > Math.abs(dx)) {
                    SpringEngine.animateScale(h.bubbleBox, 1f, SpringEngine.SNAPPY, null);
                    return false;
                }
                if (dx > touchSlop && dx > dy * 1.4f) {
                    beginSwipe();
                    return true;
                }
                return false;
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                SpringEngine.animateScale(h.bubbleBox, 1f, SpringEngine.SNAPPY, null);
            }
            return false;
        }

        @Override public boolean onTouchEvent(MotionEvent ev) {
            int action = ev.getActionMasked();
            if (action == MotionEvent.ACTION_MOVE && dragging) {
                float dx = ev.getRawX() - downRawX;
                float clamped;
                if (dx <= 0f) clamped = 0f;
                else if (dx <= triggerPx) clamped = dx;
                else clamped = Math.min(maxDragPx, triggerPx + (dx - triggerPx) * 0.35f);
                h.bubbleColumn.setTranslationX(clamped);
                float frac = Math.max(0f, Math.min(1f, clamped / triggerPx));
                h.replyHint.setAlpha(frac);
                float s = 0.6f + 0.4f * frac;
                h.replyHint.setScaleX(s);
                h.replyHint.setScaleY(s);
                if (!thresholdCrossed && clamped >= triggerPx) {
                    thresholdCrossed = true;
                    SpringEngine.Haptics.tick(h.bubbleBox);
                } else if (thresholdCrossed && clamped < triggerPx * 0.85f) {
                    thresholdCrossed = false;
                }
                return true;
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                SpringEngine.animateScale(h.bubbleBox, 1f, SpringEngine.SNAPPY, null);
                if (dragging) {
                    boolean trigger = action == MotionEvent.ACTION_UP && thresholdCrossed;
                    dragging = false;
                    thresholdCrossed = false;
                    ViewParent p = getParent();
                    if (p != null) p.requestDisallowInterceptTouchEvent(false);
                    SpringEngine.Haptics.gestureEnd(h.bubbleBox);
                    SpringEngine.animateTranslationX(h.bubbleColumn, 0f, SpringEngine.SMOOTH, null);
                    h.replyHint.animate().alpha(0f).scaleX(0.6f).scaleY(0.6f).setDuration(140).start();
                    if (trigger && h.boundItem != null && h.boundItem.data != null) {
                        host.onSwipeReply(h.boundItem.data, h.boundLabel);
                    }
                    return true;
                }
            }
            return super.onTouchEvent(ev);
        }

        private void beginSwipe() {
            dragging = true;
            ViewParent p = getParent();
            if (p != null) p.requestDisallowInterceptTouchEvent(true);
            SpringEngine.animateScale(h.bubbleBox, 1f, SpringEngine.SNAPPY, null);
            SpringEngine.Haptics.gestureStart(h.bubbleBox);
        }
    }

    private boolean sameRun(JSONObject first, JSONObject second) {
        if (first == null || second == null || first.has("answered") || second.has("answered")) {
            return false;
        }
        JSONObject m1 = first.optJSONObject("marks");
        JSONObject c1 = m1 == null ? null : m1.optJSONObject("content");
        JSONObject m2 = second.optJSONObject("marks");
        JSONObject c2 = m2 == null ? null : m2.optJSONObject("content");
        if ((c1 != null && c1.optBoolean("deleted")) || (c2 != null && c2.optBoolean("deleted"))) {
            return false;
        }
        long start = first.optLong("time");
        long end = second.optLong("time");
        if (Math.abs(end - start) >= GROUP_WINDOW_SECS) return false;
        if (first.optBoolean("outgoing") != second.optBoolean("outgoing")) return false;
        if (!messageAuthor(first).equals(messageAuthor(second))) return false;
        return dayFormat.format(new Date(start * 1000L)).equals(dayFormat.format(new Date(end * 1000L)));
    }

    private String messageAuthor(JSONObject message) {
        if (message == null) return "";
        if (message.has("author") && !message.isNull("author")) {
            return message.optString("author");
        }
        return message.optBoolean("outgoing") ? deviceId : peer;
    }

    private String myReaction(JSONObject message) {
        JSONObject marks = message.optJSONObject("marks");
        JSONObject reactions = marks == null ? null : marks.optJSONObject("reactions");
        JSONObject mine = reactions == null ? null : reactions.optJSONObject(deviceId);
        return mine == null || mine.isNull("emoji") ? "" : mine.optString("emoji");
    }

    private static int countActiveReactions(JSONObject marks) {
        if (marks == null) return 0;
        JSONObject reactions = marks.optJSONObject("reactions");
        if (reactions == null) return 0;
        int n = 0;
        Iterator<String> it = reactions.keys();
        while (it.hasNext()) {
            JSONObject r = reactions.optJSONObject(it.next());
            if (r != null && !r.isNull("emoji") && !r.optString("emoji").isEmpty()) n++;
        }
        return n;
    }

    private String formatTime(long epochSec) {
        Date stamp = new Date(epochSec * 1000L);
        DateFormat day = DateFormat.getDateInstance(DateFormat.SHORT);
        String when = timeFormat.format(stamp);
        if (!day.format(stamp).equals(day.format(new Date()))) {
            when = new java.text.SimpleDateFormat("MMM d", Locale.getDefault()).format(stamp) + ", " + when;
        }
        return when;
    }

    private static String referenceKey(JSONObject target) {
        return target == null ? "" : target.optString("author") + ":" + target.optString("id");
    }

    private static long uniqueStableId(String key, Set<Long> used) {
        long h = 0xcbf29ce484222325L;
        for (int i = 0; i < key.length(); i++) {
            h ^= key.charAt(i);
            h *= 0x100000001b3L;
        }
        while (h == 0 || used.contains(h)) h++;
        used.add(h);
        return h;
    }

    private static void detachFromParent(View v) {
        if (v != null && v.getParent() instanceof ViewGroup) {
            ((ViewGroup) v.getParent()).removeView(v);
        }
    }

    private int dp(int n) {
        return SyzweftDesign.dp(context, n);
    }

    private static final class BubbleHolder {
        final boolean outgoing;
        LinearLayout root;
        FrameLayout swipeLayer;
        ImageView replyHint;
        LinearLayout bubbleColumn;
        LinearLayout bubbleBox;
        TextView senderLabel;
        LinearLayout quoteBox;
        TextView quoteText;
        LinearLayout inlineRow;
        TextView textView;
        InlineAudioPlayer.PlayerSlot voiceSlot;
        FrameLayout mediaSlot;
        LinearLayout docSlot;
        ImageView docIcon;
        TextView docName;
        TextView docSize;
        TextView docSaveBtn;
        LinearLayout metaRow;
        TextView editedView;
        TextView timeView;
        ImageView statusIcon;
        LinearLayout pendingOps;
        TextView resendBtn;
        TextView cancelBtn;
        LinearLayout reactionsRow;

        String boundHash = "";
        String boundKey = "";
        String boundMediaKey = "";
        String boundLabel = "";
        ThreadItem boundItem;

        BubbleHolder(boolean outgoing) {
            this.outgoing = outgoing;
        }
    }
}
