package dev.syzweft.signingtest;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.util.Base64;
import android.util.LruCache;
import android.view.Gravity;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Locale;

/** Centralized AMOLED dark-only design tokens, typography, tonal surfaces, avatars, and icons. */
final class SyzweftDesign {
    // AMOLED Black & Tonal Surface Elevation
    static final int BG_AMOLED = 0xFF000000;
    static final int SURFACE_SUBTLE = 0xFF0A0A0D;
    static final int SURFACE_CARD = 0xFF121216;
    static final int SURFACE_ELEVATED = 0xFF1A1A20;
    static final int SURFACE_HIGH = 0xFF24242C;
    static final int SCRIM_DARK = 0xCC000000;

    // Single Committed Signature Accent: Deep Crimson
    static final int CRIMSON = 0xFFA4162E;
    static final int CRIMSON_BRIGHT = 0xFFBD1E38;
    static final int CRIMSON_PRESSED = 0xFF8A1125;
    static final int CRIMSON_WASH = 0xFF23070D;
    static final int ON_CRIMSON = 0xFFFFF2F4;
    static final int ON_CRIMSON_MUTED = 0xCCFFF2F4;

    // Text Hierarchy
    static final int TEXT_PRIMARY = 0xFFF5F5F7;
    static final int TEXT_SECONDARY = 0xFF9E9EA9;
    static final int TEXT_TERTIARY = 0xFF656570;

    // Understated Functional States & Structural Hairline
    static final int STATE_SUCCESS = 0xFF2E9E6B;
    static final int STATE_WARNING = 0xFFD99126;
    static final int STATE_ERROR = 0xFFE5484D;
    static final int STATE_INFO = 0xFF8E8E9A;
    static final int HAIRLINE = 0xFF1C1C22;

    // Muted, low-chroma AMOLED-friendly monogram avatar surfaces (zero rainbow hues)
    static final int[] MONOGRAM_TONES = {
        0xFF23070D,
        0xFF1D1F28,
        0xFF1B2420,
        0xFF241D26
    };

    // Spacing Grid (4 / 8 / 12 / 16 / 20 / 24)
    static final int SP_1 = 4;
    static final int SP_2 = 8;
    static final int SP_3 = 12;
    static final int SP_4 = 16;
    static final int SP_5 = 20;
    static final int SP_6 = 24;

    // Component Radii & Touch Targets
    static final int RADIUS_XS = 6;
    static final int RADIUS_SM = 10;
    static final int RADIUS_MD = 14;
    static final int RADIUS_LG = 18;
    static final int RADIUS_SHEET = 24;
    static final int RADIUS_AVATAR = 12;
    static final int RADIUS_BUBBLE = 18;
    static final int RADIUS_BUBBLE_INNER = 5;
    static final int RADIUS_FULL = 999;
    static final int TOUCH_MIN = 48;
    static final int ICON_SM = 16;
    static final int ICON_MD = 20;
    static final int ICON_LG = 24;

    // Type Scale & Optical Weights
    static final int DISPLAY = 28;
    static final int TITLE = 22;
    static final int HEADING = 17;
    static final int BODY = 15;
    static final int SECONDARY = 13;
    static final int CAPTION = 12;
    static final int MICRO = 11;

    static final Typeface REGULAR = Typeface.DEFAULT;
    static final Typeface MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    static final Typeface SEMIBOLD = Typeface.create(Typeface.DEFAULT, 600, false);
    static final Typeface BOLD = Typeface.create(Typeface.DEFAULT, 700, false);
    static final Typeface MONO = Typeface.MONOSPACE;

    private static final LruCache<String, Bitmap> AVATARS = new LruCache<>(64);

    private SyzweftDesign() {}

    static int dp(Context context, int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    static float dpF(Context context, float value) {
        return value * context.getResources().getDisplayMetrics().density;
    }

    static int alpha(int color, int a) {
        return Color.argb(a, Color.red(color), Color.green(color), Color.blue(color));
    }

    static void applyText(TextView view, int sp, Typeface weight, int color, boolean tabularNums) {
        view.setTextSize(sp);
        view.setTypeface(weight != null ? weight : REGULAR);
        view.setTextColor(color);
        view.setIncludeFontPadding(false);
        view.setFontFeatureSettings(tabularNums ? "tnum" : null);
    }

    static GradientDrawable surface(Context context, int fillColor, int radiusDp) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(fillColor);
        shape.setCornerRadius(radiusDp <= 0 ? 0f : dpF(context, radiusDp));
        return shape;
    }

    static GradientDrawable topRoundedSurface(Context context, int fillColor, int radiusDp) {
        GradientDrawable shape = new GradientDrawable();
        float r = radiusDp <= 0 ? 0f : dpF(context, radiusDp);
        shape.setCornerRadii(new float[]{r, r, r, r, 0f, 0f, 0f, 0f});
        shape.setColor(fillColor);
        return shape;
    }

    static Drawable pressable(Context context, int fillColor, int radiusDp, boolean prominent) {
        float r = radiusDp <= 0 ? 0f : dpF(context, radiusDp);
        GradientDrawable body = new GradientDrawable();
        body.setCornerRadius(r);
        body.setColor(fillColor);

        GradientDrawable mask = new GradientDrawable();
        mask.setCornerRadius(r);
        mask.setColor(Color.WHITE);

        int ripple = prominent ? 0x26FFF2F4 : 0x1FFFFFFF;
        return new RippleDrawable(ColorStateList.valueOf(ripple), body, mask);
    }

    static GradientDrawable bubbleShape(Context context, boolean outgoing, boolean continued, boolean runEnd) {
        float outer = dpF(context, RADIUS_BUBBLE);
        float inner = dpF(context, RADIUS_BUBBLE_INNER);
        float tl = (!outgoing && continued) ? inner : outer;
        float tr = (outgoing && continued) ? inner : outer;
        float br = (outgoing && !runEnd) ? inner : outer;
        float bl = (!outgoing && !runEnd) ? inner : outer;
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(outgoing ? CRIMSON : SURFACE_CARD);
        shape.setCornerRadii(new float[]{tl, tl, tr, tr, br, br, bl, bl});
        return shape;
    }

    static View hairline(Context context) {
        View line = new View(context);
        line.setBackgroundColor(HAIRLINE);
        line.setLayoutParams(new LinearLayout.LayoutParams(-1, 1));
        return line;
    }

    static Drawable icon(Context context, int resId, int tint) {
        Drawable base = context.getDrawable(resId);
        if (base == null) return null;
        Drawable d = base.mutate();
        d.setTint(tint);
        return d;
    }

    static Bitmap decodeAvatar(String dataUri) {
        if (dataUri == null || dataUri.isEmpty()) return null;
        Bitmap cached = AVATARS.get(dataUri);
        if (cached != null) return cached;
        int comma = dataUri.indexOf(',');
        String b64 = comma >= 0 ? dataUri.substring(comma + 1) : dataUri;
        try {
            byte[] raw = Base64.decode(b64, Base64.DEFAULT);
            Bitmap bmp = BitmapFactory.decodeByteArray(raw, 0, raw.length);
            if (bmp != null) AVATARS.put(dataUri, bmp);
            return bmp;
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    static FrameLayout avatar(Context context, String name, String id, String avatarUri, int sizeDp, int radiusDp, boolean isSelf) {
        FrameLayout box = new FrameLayout(context);
        int sizePx = dp(context, sizeDp);
        final float radiusPx = Math.min(dpF(context, Math.max(0, radiusDp)), sizePx / 2f);

        int tone = Math.floorMod((id == null ? "" : id).hashCode(), MONOGRAM_TONES.length);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(radiusPx);
        bg.setColor(isSelf ? CRIMSON : MONOGRAM_TONES[tone]);
        box.setBackground(bg);

        TextView initials = new TextView(context);
        StringBuilder letters = new StringBuilder();
        if (name != null) {
            for (String word : name.trim().split("\\s+", 3)) {
                if (!word.isEmpty() && letters.codePointCount(0, letters.length()) < 2) {
                    letters.appendCodePoint(word.codePointAt(0));
                }
            }
        }
        initials.setText(letters.length() == 0 ? "?" : letters.toString().toUpperCase(Locale.ROOT));
        initials.setTextSize(Math.max(12, Math.round(sizeDp * 0.34f)));
        initials.setTypeface(BOLD);
        initials.setGravity(Gravity.CENTER);
        initials.setIncludeFontPadding(false);
        initials.setTextColor(isSelf ? ON_CRIMSON : TEXT_PRIMARY);
        box.addView(initials, new FrameLayout.LayoutParams(-1, -1));

        Bitmap bmp = decodeAvatar(avatarUri);
        if (bmp != null) {
            ImageView img = new ImageView(context);
            img.setScaleType(ImageView.ScaleType.CENTER_CROP);
            img.setImageBitmap(bmp);
            img.setClipToOutline(true);
            img.setOutlineProvider(new ViewOutlineProvider() {
                @Override public void getOutline(View view, Outline outline) {
                    outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), radiusPx);
                }
            });
            box.addView(img, new FrameLayout.LayoutParams(-1, -1));
            initials.setVisibility(View.GONE);
        }
        box.setLayoutParams(new LinearLayout.LayoutParams(sizePx, sizePx));
        return box;
    }
}
