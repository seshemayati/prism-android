package com.sepehr.prism.ui;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.drawable.*;
import com.sepehr.prism.data.Settings;

/**
 * "Noir" design tokens (v1.1.0 redesign per Sepehr's reference photos):
 * pure-black canvas, very dark gray cards with hairline borders, huge
 * corner radius, full-pill controls, lime primary accent with black text,
 * white primary text and muted gray secondary. Light theme is the same
 * shapes on white. Features/labels/defaults unchanged — visual only.
 */
public final class Theme {
    public final boolean dark;
    public final String accentName;
    public int bgCanvas, surfaceSunken, surfaceBase, surfaceRaised, surfaceOverlay;
    public int textPrimary, textSecondary, textTertiary, textDisabled;
    public int borderSubtle, borderDefault, controlBg, inputBg, trackBg, scrim;
    public int success, warning, danger, info, neutral;
    public int accent, accentSolid, accentContrast, accent2;
    public int glassTint, glassTintStrong;
    public int chipSelectedBg, chipSelectedText;
    public int[] spectrum, typeColors;

    // Radii / type — Noir: cards 28, controls pill, big tight titles.
    public static final int R_XS = 8, R_SM = 12, R_MD = 16, R_LG = 24, R_XL = 28, R_2XL = 999;
    public static final int TEXT_XS = 11, TEXT_SM = 13, TEXT_BASE = 14, TEXT_MD = 15,
            TEXT_LG = 17, TEXT_XL = 22, TEXT_2XL = 34;

    private Theme(boolean dark, String accentName) {
        this.dark = dark; this.accentName = accentName;
        if (dark) {
            bgCanvas = c("#000000"); surfaceSunken = c("#0a0a0a"); surfaceBase = c("#111111");
            surfaceRaised = c("#141414"); surfaceOverlay = c("#1c1c1c");
            textPrimary = c("#ffffff"); textSecondary = c("#a8a8a8");
            textTertiary = c("#8a8a8a"); textDisabled = c("#5c5c5c");
            borderSubtle = a(255,255,255,0.07); borderDefault = a(255,255,255,0.10);
            controlBg = c("#171717"); inputBg = c("#111111");
            trackBg = a(255,255,255,0.14); scrim = a(0,0,0,0.66);
            success = c("#c8f542"); warning = c("#f5b544"); danger = c("#ff6b5e");
            info = c("#5cc8f0"); neutral = c("#9a9a9a");
            glassTint = c("#111111"); glassTintStrong = c("#141414");
            chipSelectedBg = c("#ffffff"); chipSelectedText = c("#000000");
            spectrum = new int[]{c("#c8f542"),c("#ffffff"),c("#8a8a8a"),c("#5cc8f0"),
                    c("#ff8aa5"),c("#f5bd55"),c("#46d99c"),c("#b37bff")};
            typeColors = new int[]{c("#c8f542"),c("#ff8aa5"),c("#5cc8f0"),c("#a8a8a8"),
                    c("#f5bd55"),c("#46d99c"),c("#8a8a8a")};
        } else {
            bgCanvas = c("#f4f4f2"); surfaceSunken = c("#ececea"); surfaceBase = c("#ffffff");
            surfaceRaised = c("#ffffff"); surfaceOverlay = c("#ffffff");
            textPrimary = c("#0a0a0a"); textSecondary = c("#5c5c5c");
            textTertiary = c("#767676"); textDisabled = c("#b0b0b0");
            borderSubtle = a(0,0,0,0.07); borderDefault = a(0,0,0,0.10);
            controlBg = c("#efefed"); inputBg = c("#ffffff");
            trackBg = a(0,0,0,0.12); scrim = a(0,0,0,0.36);
            success = c("#4c7a00"); warning = c("#9a5800"); danger = c("#c42f35");
            info = c("#0a70a0"); neutral = c("#646464");
            glassTint = c("#ffffff"); glassTintStrong = c("#ffffff");
            chipSelectedBg = c("#0a0a0a"); chipSelectedText = c("#ffffff");
            spectrum = new int[]{c("#6fa300"),c("#0a0a0a"),c("#767676"),c("#0a7899"),
                    c("#c42d58"),c("#a35f00"),c("#087f53"),c("#7a4fd0")};
            typeColors = new int[]{c("#6fa300"),c("#c42d58"),c("#0a7899"),c("#5c5c5c"),
                    c("#a35f00"),c("#087f53"),c("#767676")};
        }
        // Accents: {accent(text/icon), accentSolid(fill), accentContrast, accent2}
        // Default "prism" is now the reference lime; picker still works.
        String[][] darkAccents = {
            {"#c8f542","#c8f542","#000000","#ffffff"},   // prism -> lime
            {"#4fd3ee","#36c5e6","#03141b","#6a8cff"},   // cyan
            {"#46d99c","#2fc489","#04150e","#2fcbe6"},   // emerald
            {"#f5bd55","#f2b54a","#1a1203","#ff8f6b"},   // amber
            {"#ff8aa5","#ff8aa5","#2a0a14","#b37bff"},   // rose
            {"#ffffff","#ffffff","#000000","#9a9a9a"},   // graphite -> white
        };
        String[][] lightAccents = {
            {"#5c8500","#c8f542","#000000","#0a0a0a"},
            {"#0a7899","#0b7fa0","#ffffff","#4f6ff0"},
            {"#087f53","#087f53","#ffffff","#0b8fb0"},
            {"#a35f00","#f2b54a","#1a1203","#d0503a"},
            {"#c42d58","#ff8aa5","#2a0a14","#8b5cf6"},
            {"#0a0a0a","#0a0a0a","#ffffff","#5c5c5c"},
        };
        int idx = accentIndex(accentName);
        String[] ac = (dark ? darkAccents : lightAccents)[idx];
        accent = c(ac[0]); accentSolid = c(ac[1]); accentContrast = c(ac[2]); accent2 = c(ac[3]);
    }

    public static final String[] ACCENTS = {"prism", "cyan", "emerald", "amber", "rose", "graphite"};
    public static int accentIndex(String name) {
        for (int i = 0; i < ACCENTS.length; i++) if (ACCENTS[i].equals(name)) return i;
        return 0;
    }

    public static Theme from(Context ctx) {
        Settings s = new Settings(ctx);
        boolean dark;
        switch (s.theme()) {
            case "dark": dark = true; break;
            case "light": dark = false; break;
            default:
                int mode = ctx.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
                dark = mode == Configuration.UI_MODE_NIGHT_YES;
        }
        return new Theme(dark, s.accent());
    }

    public Theme withAccent(String accentName) {
        return new Theme(this.dark, accentName);
    }

    public int statusColor(String status) {
        switch (status) {
            case "downloading": case "connecting": return accent;
            case "completed": return success;
            case "paused": return warning;
            case "failed": return danger;
            case "queued": return neutral;
            default: return neutral;
        }
    }

    /** Card surface: flat dark gray, hairline border, huge radius. */
    public GradientDrawable glass(float radiusDp, float density) {
        return solid(surfaceBase, radiusDp, density);
    }

    public GradientDrawable solid(int color, float radiusDp, float density) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(radiusDp * density);
        d.setStroke(Math.max(1, (int) density), borderSubtle);
        return d;
    }

    /** Full-pill fill (buttons, chips, search, bottom nav). */
    public GradientDrawable pill(int color, float density) {
        return solid(color, 999, density);
    }

    /** Canvas: pure black (white in light) with one faint top glow. */
    public LayerDrawable ambientBackground() {
        GradientDrawable base = new GradientDrawable(); base.setColor(bgCanvas);
        RadialGradientDrawable glow = new RadialGradientDrawable(
                withAlpha(accentSolid, dark ? 0.07f : 0.10f), 0.5f, -0.25f);
        return new LayerDrawable(new Drawable[]{base, glow});
    }

    static final class RadialGradientDrawable extends Drawable {
        private final int color; private final float cx, cy;
        private final android.graphics.Paint paint =
                new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private int lastW = -1, lastH = -1, lastLeft, lastTop;
        RadialGradientDrawable(int color, float cx, float cy) { this.color = color; this.cx = cx; this.cy = cy; }
        @Override public void draw(android.graphics.Canvas canvas) {
            android.graphics.Rect b = getBounds();
            int w = b.width(), h = b.height();
            if (w <= 0 || h <= 0) return;
            if (w != lastW || h != lastH || b.left != lastLeft || b.top != lastTop) {
                lastW = w; lastH = h; lastLeft = b.left; lastTop = b.top;
                float radius = Math.max(w, h) * 0.65f;
                paint.setShader(new android.graphics.RadialGradient(
                        b.left + cx * w, b.top + cy * h, radius,
                        color, Color.TRANSPARENT, android.graphics.Shader.TileMode.CLAMP));
            }
            canvas.drawRect(b, paint);
        }
        @Override public void setAlpha(int a) {}
        @Override public void setColorFilter(android.graphics.ColorFilter f) {}
        @Override public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }
    }

    public static int c(String hex) { return Color.parseColor(hex); }
    public static int a(int r, int g, int b, double alpha) {
        return Color.argb((int) Math.round(alpha * 255), r, g, b);
    }
    public static int withAlpha(int color, float alpha) {
        return Color.argb((int) (alpha * 255), Color.red(color), Color.green(color), Color.blue(color));
    }
    public static int blend(int base, int over) {
        float a = Color.alpha(over) / 255f;
        return Color.argb(255,
            (int) (Color.red(over) * a + Color.red(base) * (1 - a)),
            (int) (Color.green(over) * a + Color.green(base) * (1 - a)),
            (int) (Color.blue(over) * a + Color.blue(base) * (1 - a)));
    }

    public static int bg(Context ctx) { return from(ctx).bgCanvas; }
    public static int surface(Context ctx) { return from(ctx).surfaceBase; }
    public static int text(Context ctx) { return from(ctx).textPrimary; }
    public static int muted(Context ctx) { return from(ctx).textSecondary; }
    public static int danger(Context ctx) { return from(ctx).danger; }
    public static int accent(Context ctx) { return from(ctx).accent; }
    public static int success(Context ctx) { return from(ctx).success; }
}
