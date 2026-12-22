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


/** Centralized AMOLED dark-only design tokens, typography, tonal surfaces, avatars, and icons. */
final class SyzweftDesign {
    // AMOLED Black & Tonal Surface Elevation
    static final int BG_AMOLED = 0xFF000000;
    static final int SURFACE_SUBTLE = 0xFF0E0E10;
    static final int SURFACE_CARD = 0xFF171719;
    static final int SURFACE_ELEVATED = 0xFF202023;
    static final int SURFACE_HIGH = 0xFF303034;
    static final int SCRIM_DARK = 0xCC000000;

    // Glacier blue on graphite
    static final int ACCENT = 0xFFDFE9FF;
    static final int ACCENT_BRIGHT = 0xFFB4CCFF;
    static final int ACCENT_PRESSED = 0xFFB9CCF1;
    static final int ACCENT_WASH = 0xFF1C2230;
    static final int OUTGOING = 0xFF202D45;
    static final int ACTION_INK = 0xFF10151F;
    static final int ON_BUBBLE = 0xFFF5F8FF;
    static final int ON_BUBBLE_MUTED = 0xCCF5F8FF;

    // Text Hierarchy
    static final int TEXT_PRIMARY = 0xFFF5F5F6;
    static final int TEXT_SECONDARY = 0xFFADADB5;
    static final int TEXT_TERTIARY = 0xFF91919B;

    // Understated Functional States & Structural Hairline
    static final int STATE_SUCCESS = 0xFF2E9E6B;
    static final int STATE_WARNING = 0xFFD99126;
    static final int STATE_ERROR = 0xFFFF7E83;
    static final int STATE_INFO = 0xFF8E8E9A;
    static final int HAIRLINE = 0xFF222225;

    // Muted, low-chroma AMOLED-friendly monogram avatar surfaces (zero rainbow hues)
    static final int[] AVATAR_TONES = {
        0xFF382C29,
        0xFF222D42,
        0xFF213434,
        0xFF322A40
    };

    static final int[] AVATAR_INK = {0xFFF3CABB, 0xFFB4CCFF, 0xFFABE0D6, 0xFFD9C5F5};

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
    static final int RADIUS_AVATAR = 16;
    static final int RADIUS_BUBBLE = 19;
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
    static final int MESSAGE = 16;
    static final int SECONDARY = 13;
    static final int CAPTION = 12;
    static final int MICRO = 11;

    // Loaded once by ChatTheme before any views or ChatChrome aliases are created.
    static Typeface REGULAR, MEDIUM, SEMIBOLD, BOLD;

    static void loadFonts(Context context) {
        REGULAR = Typeface.createFromAsset(context.getAssets(), "Inter.ttf");
        MEDIUM = Typeface.create(REGULAR, 500, false);
        SEMIBOLD = Typeface.create(REGULAR, 600, false);
        BOLD = Typeface.create(REGULAR, 700, false);
    }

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

    /** Fine rim on interactive fields. One physical pixel keeps the highlight quiet at high DPI. */
    static GradientDrawable field(Context context, boolean focused, int radius) {
        GradientDrawable bg = surface(context, SURFACE_CARD, radius);
        bg.setColors(new int[]{focused ? 0xFF23252B : 0xFF1B1B1E, SURFACE_CARD});
        bg.setStroke(focused ? dp(context, 1) : 1, focused ? 0x90B4CCFF : 0x20FFFFFF);
        return bg;
    }

    static GradientDrawable topRoundedSurface(Context context, int fillColor, int radiusDp) {
        GradientDrawable shape = new GradientDrawable();
        float r = radiusDp <= 0 ? 0f : dpF(context, radiusDp);
        shape.setCornerRadii(new float[]{r, r, r, r, 0f, 0f, 0f, 0f});
        shape.setColors(new int[]{SURFACE_ELEVATED, fillColor});
        shape.setStroke(1, 0x19FFFFFF);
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

        int ripple = prominent ? 0x26F5F8FF : 0x1FFFFFFF;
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
        shape.setColors(outgoing ? new int[]{0xFF26344D, OUTGOING} : new int[]{0xFF1D1D20, SURFACE_CARD});
        shape.setStroke(1, 0x0FFFFFFF);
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
        final float radiusPx = radiusDp > 0 ? sizePx / 2f : 0f;

        String key = id == null || id.isEmpty() ? name : id;
        int tone = key == null || key.isEmpty() ? 0 : key.charAt(key.length() - 1) % AVATAR_TONES.length;
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(radiusPx);
        int base = isSelf ? ACCENT_WASH : AVATAR_TONES[tone];
        int top = Color.rgb(Color.red(base) + 13, Color.green(base) + 13, Color.blue(base) + 13);
        bg.setOrientation(GradientDrawable.Orientation.TL_BR);
        bg.setColors(new int[]{top, base});
        bg.setStroke(1, 0x14FFFFFF);
        box.setBackground(bg);

        ImageView fallback = new ImageView(context);
        boolean group = id != null && id.length() == 32;
        fallback.setImageDrawable(icon(context, group ? R.drawable.chat_group : R.drawable.chat_person,
            isSelf ? ACCENT_BRIGHT : AVATAR_INK[tone]));
        int glyph = Math.round(sizePx * .56f);
        box.addView(fallback, new FrameLayout.LayoutParams(glyph, glyph, Gravity.CENTER));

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
            fallback.setVisibility(View.GONE);
        }
        box.setLayoutParams(new LinearLayout.LayoutParams(sizePx, sizePx));
        return box;
    }
}
