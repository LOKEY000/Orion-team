package com.orion.emu.widget;

import android.graphics.BlurMaskFilter;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.graphics.Typeface;

import androidx.core.graphics.ColorUtils;

/**
 * The glass look after Madeira's touch controls (iOS Liquid Glass), shared by the WinMali Default controls and
 * the Glass HUD: a soft shadow, a dark tinted base, lighter toward the rim like a lens, a highlight near the top
 * left, a faint glow inside the rim, and a rim that catches the light (bright at the upper left, softer at the
 * lower right). Callers draw it into cached bitmaps, never per frame.
 */
public final class GlassPainter {
    private static Typeface typeface;
    private static volatile boolean expressiveTheme;
    private static volatile boolean softWetTheme;
    private static volatile int expressiveAccent = 0xFFFFAD66;
    private static volatile int expressiveLightAccent = 0xFFFFD093;
    private static volatile int expressiveSurface = 0xFF191A20;
    private static volatile int appearanceVersion;

    public static final int SOFT_WET_PORCELAIN = 0xFFF2F8FA;
    public static final int SOFT_WET_AQUA = 0xFF9EE6F4;
    public static final int SOFT_WET_AQUA_LIGHT = 0xFFD6F6FC;
    public static final int SOFT_WET_AQUA_DEEP = 0xFF72CBE0;
    public static final int SOFT_WET_SOAP_ROSE = 0xFFF4C6E4;
    public static final int SOFT_WET_GOLD = 0xFFF4CD56;
    public static final int SOFT_WET_CORE = 0xFF071823;

    private GlassPainter() {}

    public static void setExpressiveTheme(boolean expressive, int accent, int lightAccent, int surface) {
        if (expressiveTheme == expressive && expressiveAccent == accent && expressiveLightAccent == lightAccent && expressiveSurface == surface) return;
        expressiveTheme = expressive;
        expressiveAccent = accent;
        expressiveLightAccent = lightAccent;
        expressiveSurface = surface;
        appearanceVersion++;
    }

    public static void setSoftWetTheme(boolean softWet) {
        if (softWetTheme == softWet) return;
        softWetTheme = softWet;
        appearanceVersion++;
    }

    public static int appearanceVersion() {
        return appearanceVersion;
    }

    public static boolean isExpressiveTheme() {
        return expressiveTheme;
    }

    public static boolean isSoftWetTheme() {
        return !expressiveTheme && softWetTheme;
    }

    /** Translates Xbox face button hues into iridescent Soft & Wet Stand jewel tones while keeping neutral buttons pure. */
    public static int softWetFaceTint(int rawTint) {
        if (rawTint == 0xFF5CC24D) return 0xFF57E2AC; // A -> seafoam mint
        if (rawTint == 0xFFE0473D) return 0xFFF4879E; // B / danger -> soap rose coral
        if (rawTint == 0xFF3D87EB) return 0xFF7AD9FF; // X -> glacier sky
        if (rawTint == 0xFFF5C229) return SOFT_WET_GOLD; // Y -> Joestar gold
        return rawTint;
    }

    /** Draws a crisp 5-pointed Joestar Star crest centered at (cx, cy). */
    public static void drawJoestarStar(Canvas c, float cx, float cy, float outerRadius, int color) {
        if (outerRadius <= 0.5f) return;
        float innerRadius = outerRadius * 0.37f;
        Path path = new Path();
        double angle = -Math.PI / 2.0;
        double step = Math.PI / 5.0;
        for (int i = 0; i < 10; i++) {
            float r = (i % 2 == 0) ? outerRadius : innerRadius;
            float px = cx + (float) (Math.cos(angle) * r);
            float py = cy + (float) (Math.sin(angle) * r);
            if (i == 0) path.moveTo(px, py);
            else path.lineTo(px, py);
            angle += step;
        }
        path.close();
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setStyle(Paint.Style.FILL);
        p.setColor(color);
        c.drawPath(path, p);
    }

    /** Inter SemiBold, the closest free match for Madeira's San Francisco semibold (SIL OFL, assets/fonts). */
    public static Typeface typeface(android.content.res.AssetManager assets) {
        if (typeface == null) {
            try {
                typeface = new Typeface.Builder(assets, "fonts/Inter.ttf").setFontVariationSettings("'wght' 600").build();
            } catch (Exception e) {
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL);
            }
        }
        return typeface;
    }

    /**
     * The same glass as a pane behind words: the HUD and the game menu. backing is 0 (nothing at all) to 1; the lens
     * light is fainter than on a button, so that text over it stays readable, and the rim stays thin however large.
     */
    public static void panel(Canvas c, RectF rect, float radius, float backing, float density) {
        float b = Math.max(0f, Math.min(1f, backing));
        if (b <= 0f) return;
        if (expressiveTheme) {
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setColor(ColorUtils.blendARGB(expressiveSurface, expressiveAccent, 0.08f * b));
            c.drawRoundRect(rect, radius, radius, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(Math.max(1f, density));
            p.setColor(ColorUtils.setAlphaComponent(expressiveLightAccent, 80));
            c.drawRoundRect(rect, radius, radius, p);
            return;
        }
        if (softWetTheme) {
            panelSoftWet(c, rect, radius, b, density);
            return;
        }
        float k = Math.min(1f, 0.25f + b);
        float w = rect.width(), h = rect.height();
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        Path shape = new Path();
        shape.addRoundRect(rect, radius, radius, Path.Direction.CW);
        c.save();
        c.clipPath(shape);
        p.setColor(Color.argb((int) (255 * b), 16, 18, 24));
        c.drawRect(rect, p);
        p.setShader(new RadialGradient(rect.centerX(), rect.centerY(), Math.max(w, h) * 0.62f,
            new int[]{Color.argb((int) (255 * k * 0.015f), 255, 255, 255), Color.argb((int) (255 * k * 0.04f), 255, 255, 255),
                      Color.argb((int) (255 * k * 0.12f), 255, 255, 255)},
            new float[]{0f, 0.72f, 1f}, Shader.TileMode.CLAMP));
        c.drawRect(rect, p);
        p.setShader(new RadialGradient(rect.left + w * 0.2f, rect.top, Math.max(1f, Math.min(w, h) * 1.1f),
            new int[]{Color.argb((int) (255 * k * 0.13f), 255, 255, 255), Color.argb(0, 255, 255, 255)},
            null, Shader.TileMode.CLAMP));
        c.drawRect(rect, p);
        p.setShader(null);
        c.restore();
        float rim = density * 1.1f;
        float[] rimAlpha = {0.18f, 0.45f, 0.20f, 0.28f, 0.80f, 0.50f, 0.18f};
        float[] rimStops = {0f, 0.125f, 0.25f, 0.5f, 0.625f, 0.75f, 1f};
        int[] rimColors = new int[rimAlpha.length];
        for (int i = 0; i < rimAlpha.length; i++) rimColors[i] = Color.argb((int) (255 * k * rimAlpha[i]), 255, 255, 255);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(rim);
        p.setShader(new SweepGradient(rect.centerX(), rect.centerY(), rimColors, rimStops));
        RectF inner = new RectF(rect.left + rim * 0.5f, rect.top + rim * 0.5f, rect.right - rim * 0.5f, rect.bottom - rim * 0.5f);
        c.drawRoundRect(inner, Math.max(0, radius - rim * 0.5f), Math.max(0, radius - rim * 0.5f), p);
    }

    private static void panelSoftWet(Canvas c, RectF rect, float radius, float b, float density) {
        float w = rect.width(), h = rect.height();
        float k = Math.min(1f, 0.35f + b);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        Path shape = new Path();
        shape.addRoundRect(rect, radius, radius, Path.Direction.CW);
        c.save();
        c.clipPath(shape);
        p.setColor(ColorUtils.setAlphaComponent(0xFF071622, (int) (255 * b)));
        c.drawRect(rect, p);
        p.setShader(new RadialGradient(rect.left + w * 0.22f, rect.top + h * 0.14f, Math.max(1f, Math.max(w, h) * 0.85f),
            new int[]{
                ColorUtils.setAlphaComponent(SOFT_WET_AQUA_LIGHT, (int) (255 * k * 0.16f)),
                ColorUtils.setAlphaComponent(SOFT_WET_AQUA_DEEP, (int) (255 * k * 0.06f)),
                Color.argb(0, 7, 22, 34),
            },
            new float[]{0f, 0.58f, 1f}, Shader.TileMode.CLAMP));
        c.drawRect(rect, p);
        p.setShader(null);
        c.restore();

        float rim = Math.max(1.2f, density * 1.15f);
        int[] rimColors = {
            ColorUtils.setAlphaComponent(SOFT_WET_AQUA, (int) (255 * k * 0.32f)),
            ColorUtils.setAlphaComponent(SOFT_WET_SOAP_ROSE, (int) (255 * k * 0.36f)),
            ColorUtils.setAlphaComponent(SOFT_WET_AQUA_DEEP, (int) (255 * k * 0.28f)),
            ColorUtils.setAlphaComponent(SOFT_WET_AQUA, (int) (255 * k * 0.44f)),
            ColorUtils.setAlphaComponent(SOFT_WET_PORCELAIN, (int) (255 * k * 0.72f)),
            ColorUtils.setAlphaComponent(SOFT_WET_AQUA_LIGHT, (int) (255 * k * 0.52f)),
            ColorUtils.setAlphaComponent(SOFT_WET_AQUA, (int) (255 * k * 0.32f)),
        };
        float[] rimStops = {0f, 0.14f, 0.30f, 0.50f, 0.64f, 0.78f, 1f};
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(rim);
        p.setShader(new SweepGradient(rect.centerX(), rect.centerY(), rimColors, rimStops));
        RectF inner = new RectF(rect.left + rim * 0.5f, rect.top + rim * 0.5f, rect.right - rim * 0.5f, rect.bottom - rim * 0.5f);
        c.drawRoundRect(inner, Math.max(0, radius - rim * 0.5f), Math.max(0, radius - rim * 0.5f), p);
    }

    /** Paints the glass shape into rect. alpha is 0..255; tint 0 means the neutral dark glass. */
    public static void paint(Canvas c, RectF rect, float radius, int tint, float alpha, boolean pressed, boolean selected) {
        float w = rect.width(), h = rect.height();
        // a button that is drawn before it has a size has nothing to paint (a gradient with no radius throws)
        if (!(w > 0f) || !(h > 0f)) return;
        if (expressiveTheme) {
            Paint solid = new Paint(Paint.ANTI_ALIAS_FLAG);
            int fill = tint == 0 ? expressiveSurface : ColorUtils.blendARGB(expressiveSurface, tint, 0.24f);
            if (pressed || selected) fill = ColorUtils.blendARGB(fill, expressiveAccent, selected ? 0.2f : 0.12f);
            solid.setColor(ColorUtils.setAlphaComponent(fill, (int) (255 * Math.max(0f, Math.min(1f, alpha / 255f)))));
            c.drawRoundRect(rect, radius, radius, solid);
            solid.setStyle(Paint.Style.STROKE);
            solid.setStrokeWidth(Math.max(1.5f, Math.min(w, h) * 0.022f));
            int outline = selected || pressed ? expressiveAccent : expressiveLightAccent;
            solid.setColor(ColorUtils.setAlphaComponent(outline, (int) (255 * Math.max(0f, Math.min(1f, alpha / 255f)) * (selected ? 0.64f : 0.3f))));
            c.drawRoundRect(rect, radius, radius, solid);
            return;
        }
        if (softWetTheme) {
            paintSoftWet(c, rect, radius, tint, alpha, pressed, selected);
            return;
        }
        float cx = rect.centerX(), cy = rect.centerY();
        float min = Math.min(w, h);
        float rim = Math.max(1.5f, min * 0.022f);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        float a = alpha / 255f;
        Path shapePath = new Path();
        shapePath.addRoundRect(rect, radius, radius, Path.Direction.CW);

        // Soft shadow under the glass.
        p.setColor(Color.argb((int) (255 * a * 0.28f), 0, 0, 0));
        p.setMaskFilter(new BlurMaskFilter(Math.max(1f, min * 0.07f), BlurMaskFilter.Blur.NORMAL));
        c.save();
        c.translate(0, min * 0.035f);
        c.drawRoundRect(rect, radius, radius, p);
        c.restore();
        p.setMaskFilter(null);

        // The glass: its tint, then lighter toward the rim (a lens), a little more when pressed.
        c.save();
        c.clipPath(shapePath);
        // A dark base keeps the glass readable over bright scenes, the lens light over dark ones.
        if (tint != 0) {
            p.setColor(ColorUtils.setAlphaComponent(tint, (int) (255 * a * (pressed ? 0.75f : 0.60f))));
            c.drawRect(rect, p);
        } else {
            p.setColor(Color.argb((int) (255 * a * 0.36f), 20, 22, 28));
            c.drawRect(rect, p);
        }
        float lens = pressed ? 1.45f : 1.0f;
        p.setShader(new RadialGradient(cx, cy, Math.max(1f, Math.max(w, h) * 0.62f),
            new int[]{Color.argb((int) (255 * a * 0.07f * lens), 255, 255, 255), Color.argb((int) (255 * a * 0.13f * lens), 255, 255, 255),
                      Color.argb((int) (255 * a * 0.32f * lens), 255, 255, 255)},
            new float[]{0f, 0.72f, 1f}, Shader.TileMode.CLAMP));
        c.drawRect(rect, p);
        // The highlight near the top, toward the left.
        p.setShader(new RadialGradient(cx - w * 0.14f, rect.top + h * 0.16f, Math.max(1f, min * 0.55f),
            new int[]{Color.argb((int) (255 * a * 0.26f), 255, 255, 255), Color.argb(0, 255, 255, 255)},
            null, Shader.TileMode.CLAMP));
        c.drawRect(rect, p);
        p.setShader(null);
        // A faint glow just inside the rim.
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(rim * 3f);
        p.setColor(Color.argb((int) (255 * a * 0.16f), 255, 255, 255));
        p.setMaskFilter(new BlurMaskFilter(rim * 2f, BlurMaskFilter.Blur.NORMAL));
        c.drawRoundRect(rect, radius, radius, p);
        p.setMaskFilter(null);
        c.restore();

        // The rim, catching the light: bright at the upper left, softer at the lower right, dim at the sides.
        float[] rimAlpha = {0.26f, 0.60f, 0.30f, 0.40f, 1.0f, 0.70f, 0.26f};  // right, lower right, bottom, left, upper left, top, right
        float[] rimStops = {0f, 0.125f, 0.25f, 0.5f, 0.625f, 0.75f, 1f};
        int[] rimColors = new int[rimAlpha.length];
        for (int i = 0; i < rimAlpha.length; i++)
            rimColors[i] = Color.argb((int) (255 * a * Math.min(1f, rimAlpha[i] * (selected ? 1.6f : (pressed ? 1.2f : 1f)))), 255, 255, 255);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(selected ? rim * 1.8f : rim);
        p.setShader(new SweepGradient(cx, cy, rimColors, rimStops));
        RectF rimRect = new RectF(rect.left + rim * 0.5f, rect.top + rim * 0.5f, rect.right - rim * 0.5f, rect.bottom - rim * 0.5f);
        float rimRadius = Math.max(0, radius - rim * 0.5f);
        c.drawRoundRect(rimRect, rimRadius, rimRadius, p);
        p.setShader(null);
    }

    private static void paintSoftWet(Canvas c, RectF rect, float radius, int rawTint, float alpha, boolean pressed, boolean selected) {
        float w = rect.width(), h = rect.height();
        float cx = rect.centerX(), cy = rect.centerY();
        float min = Math.min(w, h);
        float rim = Math.max(1.5f, min * 0.032f);
        float a = Math.max(0f, Math.min(1f, alpha / 255f));
        int jewel = softWetFaceTint(rawTint);
        int rimPrimary = jewel != 0 ? jewel : SOFT_WET_AQUA;
        int rimSecondary = selected ? SOFT_WET_GOLD : (jewel != 0 ? SOFT_WET_AQUA_LIGHT : SOFT_WET_SOAP_ROSE);

        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        Path shapePath = new Path();
        shapePath.addRoundRect(rect, radius, radius, Path.Direction.CW);

        // Abyssal drop shadow (plus aqua/gold optical aura when pressed or toggled)
        p.setColor(Color.argb((int) (255 * a * 0.34f), 2, 10, 16));
        p.setMaskFilter(new BlurMaskFilter(Math.max(1f, min * 0.075f), BlurMaskFilter.Blur.NORMAL));
        c.save();
        c.translate(0, min * 0.032f);
        c.drawRoundRect(rect, radius, radius, p);
        c.restore();
        if (pressed || selected) {
            int auraColor = selected ? SOFT_WET_GOLD : rimPrimary;
            p.setColor(ColorUtils.setAlphaComponent(auraColor, (int) (255 * a * 0.30f)));
            p.setMaskFilter(new BlurMaskFilter(Math.max(2f, min * 0.11f), BlurMaskFilter.Blur.NORMAL));
            c.drawRoundRect(rect, radius, radius, p);
        }
        p.setMaskFilter(null);

        // Deep obsidian-sea-teal bubble cavity + iridescent Fresnel sheen
        c.save();
        c.clipPath(shapePath);
        int coreBase = jewel != 0
            ? ColorUtils.blendARGB(SOFT_WET_CORE, jewel, pressed ? 0.42f : 0.28f)
            : (pressed ? 0xFF0A2433 : SOFT_WET_CORE);
        p.setColor(ColorUtils.setAlphaComponent(coreBase, (int) (255 * a * (pressed ? 0.68f : 0.56f))));
        c.drawRect(rect, p);

        float lensScale = pressed ? 1.42f : 1.0f;
        p.setShader(new RadialGradient(
            cx - w * 0.18f, cy - h * 0.18f, Math.max(1f, Math.max(w, h) * 0.72f),
            new int[]{
                ColorUtils.setAlphaComponent(SOFT_WET_PORCELAIN, (int) (255 * a * Math.min(0.28f, 0.10f * lensScale))),
                ColorUtils.setAlphaComponent(rimPrimary, (int) (255 * a * Math.min(0.22f, 0.09f * lensScale))),
                ColorUtils.setAlphaComponent(rimPrimary, (int) (255 * a * Math.min(0.42f, 0.24f * lensScale))),
                ColorUtils.setAlphaComponent(rimSecondary, (int) (255 * a * Math.min(0.45f, 0.26f * lensScale))),
            },
            new float[]{0f, 0.56f, 0.86f, 1f}, Shader.TileMode.CLAMP));
        c.drawRect(rect, p);
        p.setShader(null);

        // Soft interior crystalline bloom inside the rim
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(rim * 2.4f);
        p.setColor(ColorUtils.setAlphaComponent(rimPrimary, (int) (255 * a * (pressed ? 0.34f : 0.18f))));
        p.setMaskFilter(new BlurMaskFilter(Math.max(1f, rim * 1.6f), BlurMaskFilter.Blur.NORMAL));
        c.drawRoundRect(rect, radius, radius, p);
        p.setMaskFilter(null);

        // Crisp windowpane optical specular arc (circles/squares) or smooth upper bevel streak (pills/wide/pads)
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setColor(ColorUtils.setAlphaComponent(Color.WHITE, (int) (255 * a * (pressed ? 0.86f : 0.70f))));
        boolean roundLike = Math.abs(w - h) <= min * 0.15f && radius >= min * 0.42f;
        if (roundLike) {
            float inset = min * 0.17f;
            RectF arcBox = new RectF(rect.left + inset, rect.top + inset, rect.right - inset, rect.bottom - inset);
            p.setStrokeWidth(Math.max(1.2f, min * 0.042f));
            c.drawArc(arcBox, 206f, 52f, false, p);
            p.setStyle(Paint.Style.FILL);
            p.setColor(ColorUtils.setAlphaComponent(Color.WHITE, (int) (255 * a * (pressed ? 0.90f : 0.78f))));
            c.drawCircle(cx - min * 0.25f, cy - min * 0.25f, Math.max(1.1f, min * 0.032f), p);
        } else {
            float padX = Math.max(radius * 0.65f, min * 0.24f);
            float barY = rect.top + Math.max(2f, min * 0.14f);
            p.setStrokeWidth(Math.max(1.1f, min * 0.038f));
            if (rect.right - rect.left > padX * 2f + 4f) {
                c.drawLine(rect.left + padX, barY, Math.min(rect.right - padX, cx + w * 0.14f), barY, p);
            }
            p.setStyle(Paint.Style.FILL);
            p.setColor(ColorUtils.setAlphaComponent(Color.WHITE, (int) (255 * a * 0.72f)));
            c.drawCircle(rect.left + Math.max(min * 0.24f, radius * 0.50f), rect.top + min * 0.23f, Math.max(1.0f, min * 0.028f), p);
        }
        c.restore();

        // Crisp iridescent Fresnel rim around perimeter (bright pearl top-left -> glacier aqua -> soap rose)
        float boost = selected ? 1.35f : (pressed ? 1.25f : 1.0f);
        int c0 = ColorUtils.setAlphaComponent(rimPrimary, (int) (255 * Math.min(1f, a * 0.62f * boost)));
        int c1 = ColorUtils.setAlphaComponent(rimSecondary, (int) (255 * Math.min(1f, a * 0.56f * boost)));
        int c2 = ColorUtils.setAlphaComponent(SOFT_WET_AQUA_DEEP, (int) (255 * Math.min(1f, a * 0.52f * boost)));
        int c3 = ColorUtils.setAlphaComponent(rimPrimary, (int) (255 * Math.min(1f, a * 0.68f * boost)));
        int c4 = ColorUtils.setAlphaComponent(SOFT_WET_PORCELAIN, (int) (255 * Math.min(1f, a * 0.94f)));
        int c5 = ColorUtils.setAlphaComponent(SOFT_WET_AQUA_LIGHT, (int) (255 * Math.min(1f, a * 0.80f)));
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth((pressed || selected) ? rim * 1.45f : rim);
        p.setShader(new SweepGradient(cx, cy, new int[]{c0, c1, c2, c3, c4, c5, c0}, new float[]{0f, 0.14f, 0.30f, 0.48f, 0.625f, 0.78f, 1f}));
        RectF rimRect = new RectF(rect.left + rim * 0.5f, rect.top + rim * 0.5f, rect.right - rim * 0.5f, rect.bottom - rim * 0.5f);
        c.drawRoundRect(rimRect, Math.max(0f, radius - rim * 0.5f), Math.max(0f, radius - rim * 0.5f), p);
        p.setShader(null);

        // Joestar Gold inner toggle lock indicator
        if (selected) {
            float lockInset = rim * 2.2f;
            RectF innerLock = new RectF(rect.left + lockInset, rect.top + lockInset, rect.right - lockInset, rect.bottom - lockInset);
            p.setStrokeWidth(Math.max(1.2f, rim * 0.78f));
            p.setColor(ColorUtils.setAlphaComponent(SOFT_WET_GOLD, (int) (255 * a * 0.88f)));
            c.drawRoundRect(innerLock, Math.max(0f, radius - lockInset), Math.max(0f, radius - lockInset), p);
        }
    }
}
