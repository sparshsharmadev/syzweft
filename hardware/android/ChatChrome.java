package dev.syzweft.signingtest;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.Interpolator;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

/** M1 compatibility bridge delegating layout, surfaces, avatars, and spring physics to SyzweftDesign and SpringEngine. */
final class ChatChrome {
    static final Interpolator IOS_EASE = new PathInterpolator(0.16f, 1f, 0.3f, 1f);
    static final Interpolator IOS_SPRING = IOS_EASE;

    static final int UNIT = SyzweftDesign.SP_1;
    static final int SPACE = SyzweftDesign.SP_2;
    static final int GUTTER = SyzweftDesign.SP_4;
    static final int ICON = 22;
    static final int TARGET = SyzweftDesign.TOUCH_MIN;
    static final int TITLE = 30, NAME = 16, BODY = 16, SECONDARY = 14, META = 12;
    static final int FIELD_RADIUS = SyzweftDesign.RADIUS_SM;
    static final int BUBBLE_RADIUS = 16;
    static final Typeface MEDIUM = SyzweftDesign.MEDIUM;
    static final Typeface SEMIBOLD = SyzweftDesign.SEMIBOLD;
    static final Typeface BOLD = SyzweftDesign.BOLD;

    private ChatChrome() {}

    static void text(TextView text, int size, Typeface weight) {
        SyzweftDesign.applyText(text, size, weight, text.getContext().getColor(R.color.chat_ink), false);
    }

    static void row(LinearLayout row) {
        int x = dp(row.getContext(), GUTTER), y = dp(row.getContext(), SPACE);
        row.setPadding(x, y, x, y);
        row.setMinimumHeight(dp(row.getContext(), TARGET));
        row.setBackground(weightedPill(row.getContext(), Color.TRANSPARENT, 0, 0, false));
    }

    static int dp(Context context, int value) {
        return SyzweftDesign.dp(context, value);
    }

    static int alpha(int color, int a) {
        return SyzweftDesign.alpha(color, a);
    }

    static boolean darkMode(Context context) {
        return true;
    }

    static View divider(Context context) {
        return SyzweftDesign.hairline(context);
    }

    static LinearLayout card(Context context, int radiusDp) {
        LinearLayout box = new LinearLayout(context);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(SyzweftDesign.surface(context, SyzweftDesign.SURFACE_CARD, radiusDp));
        return box;
    }

    static Drawable weightedPill(Context context, int baseColor, int strokeColor, int radiusDp, boolean prominent) {
        return SyzweftDesign.pressable(context, baseColor, radiusDp, prominent);
    }

    static GradientDrawable topRoundedSurface(Context context, int fill, int stroke, int radiusDp) {
        return SyzweftDesign.topRoundedSurface(context, fill, radiusDp);
    }

    static Bitmap decodeAvatar(String dataUri) {
        return SyzweftDesign.decodeAvatar(dataUri);
    }

    static FrameLayout avatar(Context context, String name, String id, String avatarUri, int sizeDp, int radiusDp, boolean isSelf) {
        return SyzweftDesign.avatar(context, name, id, avatarUri, sizeDp, radiusDp, isSelf);
    }

    static Switch styledSwitch(Context context, String contentDescription, boolean checked) {
        Switch toggle = new Switch(context);
        toggle.setContentDescription(contentDescription);
        toggle.setChecked(checked);
        toggle.setMinHeight(dp(context, TARGET));
        int accent = SyzweftDesign.ACCENT_BRIGHT;
        int offTrack = SyzweftDesign.SURFACE_HIGH;
        int offThumb = SyzweftDesign.TEXT_SECONDARY;
        ColorStateList track = new ColorStateList(
            new int[][]{new int[]{android.R.attr.state_checked}, new int[]{}},
            new int[]{alpha(SyzweftDesign.ACCENT, 190), offTrack}
        );
        ColorStateList thumb = new ColorStateList(
            new int[][]{new int[]{android.R.attr.state_checked}, new int[]{}},
            new int[]{accent, offThumb}
        );
        toggle.setTrackTintList(track);
        toggle.setThumbTintList(thumb);
        return toggle;
    }

    static void springPress(View view) {
        SpringEngine.attachPress(view, SpringEngine.DEFAULT_PRESS_SCALE);
    }

    /** Enter a new pane without moving its parent or changing the scroll position. */
    static void slide(View view, int direction) {
        view.animate().cancel();
        view.setTranslationY(0f);
        view.setAlpha(1f);
        if (!ValueAnimator.areAnimatorsEnabled()) {
            view.setTranslationX(0f);
            return;
        }
        view.setTranslationX(direction * dp(view.getContext(), 36));
        view.setAlpha(.42f);
        view.animate().translationX(0f).alpha(1f).setDuration(245).setInterpolator(IOS_EASE).start();
    }

    static void reveal(View view, int distanceDp) {
        view.setTranslationX(0f);
        view.animate().cancel();
        if (!ValueAnimator.areAnimatorsEnabled()) {
            view.setTranslationY(0f);
            view.setAlpha(1f);
            return;
        }
        view.setTranslationY(dp(view.getContext(), distanceDp));
        view.setAlpha(0.25f);
        view.animate().translationY(0f).alpha(1f).setDuration(240).setInterpolator(IOS_EASE).start();
    }

    static void springPop(View view) {
        if (!ValueAnimator.areAnimatorsEnabled() || view == null) return;
        view.animate().cancel();
        view.setScaleX(0.96f);
        view.setScaleY(0.96f);
        view.setAlpha(0.72f);
        SpringEngine.animateScale(view, 1f, SpringEngine.SNAPPY, null);
        view.animate().alpha(1f).setInterpolator(IOS_EASE).setDuration(140).start();
    }

    static void swapComposerAction(View show, View hide) {
        if (show == null || hide == null) return;
        boolean same = show.getVisibility() == View.VISIBLE && hide.getVisibility() != View.VISIBLE;
        if (same) return;
        hide.animate().cancel();
        hide.setVisibility(View.GONE);
        show.setVisibility(View.VISIBLE);
        if (!ValueAnimator.areAnimatorsEnabled()) {
            show.setScaleX(1f);
            show.setScaleY(1f);
            show.setAlpha(1f);
            return;
        }
        show.animate().cancel();
        show.setScaleX(0.86f);
        show.setScaleY(0.86f);
        show.setAlpha(0.4f);
        SpringEngine.animateScale(show, 1f, SpringEngine.SNAPPY, null);
        show.animate().alpha(1f).setInterpolator(IOS_EASE).setDuration(140).start();
    }

    static void pushTransition(View incoming, View outgoing, boolean reverse, int widthPx, Runnable onComplete) {
        if (incoming == null || outgoing == null) return;
        outgoing.animate().cancel();
        incoming.animate().cancel();
        if (!ValueAnimator.areAnimatorsEnabled() || widthPx <= 0) {
            outgoing.setVisibility(View.GONE);
            outgoing.setTranslationX(0f);
            outgoing.setAlpha(1f);
            incoming.setVisibility(View.VISIBLE);
            incoming.setTranslationX(0f);
            incoming.setAlpha(1f);
            if (onComplete != null) onComplete.run();
            return;
        }
        incoming.setVisibility(View.VISIBLE);
        if (!reverse) {
            incoming.setTranslationX(widthPx);
            incoming.setAlpha(1f);
            SpringEngine.animateTranslationX(outgoing, -widthPx * 0.20f, SpringEngine.SMOOTH, null);
            outgoing.animate().alpha(0.65f).setInterpolator(IOS_EASE).setDuration(180).start();
            SpringEngine.animateTranslationX(incoming, 0f, SpringEngine.SMOOTH, () -> {
                outgoing.setVisibility(View.GONE);
                outgoing.setTranslationX(0f);
                outgoing.setAlpha(1f);
                if (onComplete != null) onComplete.run();
            });
        } else {
            incoming.setTranslationX(-widthPx * 0.20f);
            incoming.setAlpha(0.65f);
            SpringEngine.animateTranslationX(incoming, 0f, SpringEngine.SMOOTH, null);
            incoming.animate().alpha(1f).setInterpolator(IOS_EASE).setDuration(180).start();
            SpringEngine.animateTranslationX(outgoing, widthPx, SpringEngine.SMOOTH, () -> {
                outgoing.setVisibility(View.GONE);
                outgoing.setTranslationX(0f);
                outgoing.setAlpha(1f);
                if (onComplete != null) onComplete.run();
            });
        }
    }

    static View iconBadge(Context context, int iconRes, int badgeBg, int tint) {
        FrameLayout box = new FrameLayout(context);
        ImageView icon = new ImageView(context);
        Drawable d = SyzweftDesign.icon(context, iconRes, tint);
        if (d != null) icon.setImageDrawable(d);
        if (badgeBg != 0 && badgeBg != Color.TRANSPARENT) {
            box.setBackground(SyzweftDesign.surface(context, badgeBg, SyzweftDesign.RADIUS_SM));
            int pad = dp(context, 7);
            box.setPadding(pad, pad, pad, pad);
            int size = dp(context, 36);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(size, size);
            lp.setMarginEnd(dp(context, 12));
            box.setLayoutParams(lp);
        } else {
            int size = dp(context, ICON);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(size, size);
            lp.setMarginEnd(dp(context, 14));
            box.setLayoutParams(lp);
        }
        box.addView(icon, new FrameLayout.LayoutParams(-1, -1));
        return box;
    }

    static Dialog page(Activity host, String title, LinearLayout body) {
        return page(host, title, null, null, null, body);
    }

    static Dialog page(Activity host, String title, String subtitle,
            String actionLabel, Runnable onAction, LinearLayout body) {
        Dialog page = new Dialog(host, R.style.SyzweftChat);
        LinearLayout screen = new LinearLayout(host);
        screen.setOrientation(LinearLayout.VERTICAL);
        screen.setBackgroundColor(SyzweftDesign.BG_AMOLED);
        screen.setOnApplyWindowInsetsListener((v, window) -> {
            android.graphics.Insets safe = window.getInsets(android.view.WindowInsets.Type.systemBars()
                | android.view.WindowInsets.Type.displayCutout() | android.view.WindowInsets.Type.ime());
            v.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            return android.view.WindowInsets.CONSUMED;
        });
        LinearLayout bar = new LinearLayout(host);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(SyzweftDesign.BG_AMOLED);
        bar.setPadding(dp(host, 4), dp(host, 6), dp(host, GUTTER), dp(host, 6));
        ImageView back = new ImageView(host);
        back.setImageResource(R.drawable.chat_back);
        back.setColorFilter(SyzweftDesign.TEXT_PRIMARY);
        back.setContentDescription("Back");
        int pad = dp(host, 12);
        back.setPadding(pad, pad, pad, pad);
        back.setBackground(weightedPill(host, 0, 0, 24, false));
        springPress(back);
        back.setOnClickListener(v -> {
            SpringEngine.Haptics.tick(v);
            page.dismiss();
        });
        bar.addView(back, dp(host, TARGET), dp(host, TARGET));

        LinearLayout titleCol = new LinearLayout(host);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        titleCol.setPadding(dp(host, 4), 0, dp(host, 8), 0);
        TextView heading = new TextView(host);
        SyzweftDesign.applyText(heading, SyzweftDesign.TITLE, BOLD, SyzweftDesign.TEXT_PRIMARY, false);
        heading.setLetterSpacing(-0.025f);
        heading.setSingleLine(true);
        heading.setEllipsize(TextUtils.TruncateAt.END);
        heading.setText(title);
        heading.setAccessibilityHeading(true);
        titleCol.addView(heading);
        if (subtitle != null && !subtitle.isEmpty()) {
            TextView sub = new TextView(host);
            SyzweftDesign.applyText(sub, SyzweftDesign.CAPTION, MEDIUM, SyzweftDesign.TEXT_SECONDARY, false);
            sub.setText(subtitle);
            sub.setSingleLine(true);
            sub.setEllipsize(TextUtils.TruncateAt.END);
            sub.setPadding(0, dp(host, 2), 0, 0);
            titleCol.addView(sub);
        }
        bar.addView(titleCol, new LinearLayout.LayoutParams(0, -2, 1));
        if (actionLabel != null && onAction != null) {
            TextView actionBtn = new TextView(host);
            SyzweftDesign.applyText(actionBtn, SyzweftDesign.SECONDARY, SEMIBOLD, SyzweftDesign.ACTION_INK, false);
            actionBtn.setText(actionLabel);
            actionBtn.setGravity(Gravity.CENTER);
            actionBtn.setPadding(dp(host, 14), dp(host, 8), dp(host, 14), dp(host, 8));
            actionBtn.setMinHeight(dp(host, 36));
            actionBtn.setBackground(SyzweftDesign.pressable(host, SyzweftDesign.ACCENT, SyzweftDesign.RADIUS_SM, true));
            springPress(actionBtn);
            actionBtn.setOnClickListener(v -> {
                SpringEngine.Haptics.click(v);
                onAction.run();
            });
            bar.addView(actionBtn);
        }
        screen.addView(bar);
        screen.addView(divider(host), new LinearLayout.LayoutParams(-1, 1));

        ScrollView scroll = new ScrollView(host);
        scroll.setDefaultFocusHighlightEnabled(false);
        scroll.setFillViewport(true);
        scroll.addView(body);
        scroll.setPadding(dp(host, GUTTER), dp(host, 12), dp(host, GUTTER), dp(host, 28));
        scroll.setClipToPadding(false);
        screen.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        page.setContentView(screen);
        Window window = page.getWindow();
        if (window != null) {
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            window.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(SyzweftDesign.BG_AMOLED));
        }
        page.show();
        slide(screen, 1);
        if (window != null) window.setLayout(-1, -1);
        return page;
    }

    static LinearLayout quickAction(Activity activity, int iconRes, String label, Runnable action) {
        LinearLayout tile = new LinearLayout(activity);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setGravity(Gravity.CENTER);
        tile.setPadding(0, dp(activity, 8), 0, dp(activity, 8));
        tile.setBackground(SyzweftDesign.pressable(activity, Color.TRANSPARENT, SyzweftDesign.RADIUS_MD, false));
        ImageView icon = new ImageView(activity);
        icon.setImageDrawable(SyzweftDesign.icon(activity, iconRes, SyzweftDesign.ACCENT_BRIGHT));
        icon.setBackground(SyzweftDesign.surface(activity, SyzweftDesign.ACCENT_WASH, 22));
        int inset = dp(activity, 11);
        icon.setPadding(inset, inset, inset, inset);
        tile.addView(icon, new LinearLayout.LayoutParams(dp(activity, 44), dp(activity, 44)));
        TextView caption = new TextView(activity);
        SyzweftDesign.applyText(caption, SyzweftDesign.CAPTION, SEMIBOLD, SyzweftDesign.TEXT_PRIMARY, false);
        caption.setText(label);
        caption.setGravity(Gravity.CENTER);
        caption.setIncludeFontPadding(false);
        caption.setMaxLines(1);
        caption.setEllipsize(TextUtils.TruncateAt.END);
        caption.setPadding(0, dp(activity, 7), 0, 0);
        tile.addView(caption, new LinearLayout.LayoutParams(-1, -2));
        SpringEngine.attachPress(tile);
        tile.setOnClickListener(v -> {
            SpringEngine.Haptics.tick(v);
            action.run();
        });
        return tile;
    }

    static Dialog bottomSheet(Activity host, String titleText, LinearLayout body) {
        Dialog dialog = new Dialog(host);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout container = new LinearLayout(host);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setBackground(SyzweftDesign.topRoundedSurface(host, SyzweftDesign.SURFACE_CARD, SyzweftDesign.RADIUS_SHEET));

        View handle = new View(host);
        GradientDrawable handleBg = SyzweftDesign.surface(host, SyzweftDesign.alpha(SyzweftDesign.TEXT_SECONDARY, 110), 3);
        handle.setBackground(handleBg);
        LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(dp(host, 36), dp(host, 4));
        hLp.gravity = Gravity.CENTER_HORIZONTAL;
        hLp.topMargin = dp(host, 10);
        hLp.bottomMargin = dp(host, 4);
        container.addView(handle, hLp);

        LinearLayout header = new LinearLayout(host);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(host, 18), dp(host, 6), dp(host, 12), dp(host, 8));
        TextView title = new TextView(host);
        title.setText(titleText);
        SyzweftDesign.applyText(title, SyzweftDesign.HEADING, BOLD, SyzweftDesign.TEXT_PRIMARY, false);
        title.setLetterSpacing(-0.015f);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));

        ImageView close = new ImageView(host);
        close.setImageResource(R.drawable.chat_close);
        close.setColorFilter(SyzweftDesign.TEXT_SECONDARY);
        close.setContentDescription("Close");
        int closePad = dp(host, 12);
        close.setPadding(closePad, closePad, closePad, closePad);
        close.setBackground(weightedPill(host, Color.TRANSPARENT, Color.TRANSPARENT, SyzweftDesign.RADIUS_FULL, false));
        springPress(close);
        close.setOnClickListener(v -> {
            SpringEngine.Haptics.tick(v);
            dialog.dismiss();
        });
        header.addView(close, new LinearLayout.LayoutParams(dp(host, TARGET), dp(host, TARGET)));
        container.addView(header);
        container.addView(divider(host), new LinearLayout.LayoutParams(-1, 1));

        body.setPadding(dp(host, 16), dp(host, 10), dp(host, 16), dp(host, 22));
        ScrollView scroll = new ScrollView(host);
        scroll.setOverScrollMode(View.OVER_SCROLL_ALWAYS);
        scroll.addView(body);
        container.addView(scroll, new LinearLayout.LayoutParams(-1, -2));

        dialog.setContentView(container);
        dialog.setCanceledOnTouchOutside(true);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            window.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
            window.setGravity(Gravity.BOTTOM);
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.setDimAmount(0.80f);
        }
        dialog.show();
        if (ValueAnimator.areAnimatorsEnabled()) {
            reveal(container, 32);
        }
        return dialog;
    }
}
