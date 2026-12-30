package com.sepehr.prism.ui;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.view.*;
import android.widget.*;
import com.sepehr.prism.R;

/**
 * Small view factory using upstream tokens (Theme).
 *
 * Layout rules (v1.0.1, from Sepehr's first on-device screenshot):
 * Android's Material Button style carries an 88dp min-width. Left alone,
 * four toolbar buttons eat the whole row and crush a weighted title into
 * one letter per line. Every button built here therefore clears that
 * min-width, icon buttons get an explicit 48x48dp box, titles are
 * single-line + ellipsized, and touch targets are >= 48dp with 8dp rhythm.
 */
public final class Ui {
    private Ui() {}

    public static int dp(Context ctx, float v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }
    public static float density(Context ctx) {
        return ctx.getResources().getDisplayMetrics().density;
    }

    /**
     * Clears the platform Button 88dp min-width (the header bug), keeps a
     * 48dp touch height, one/two-line ellipsized label, no layout-shifting
     * elevation animator.
     */
    public static void fixButton(Context ctx, Button b) {
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(dp(ctx, 48));
        b.setMinimumHeight(dp(ctx, 48));
        b.setMaxLines(2);
        b.setEllipsize(android.text.TextUtils.TruncateAt.END);
        b.setStateListAnimator(null);
        b.setIncludeFontPadding(false);
    }

    // ---- Lucide vector icons (res/drawable/ic_*.xml, see THIRD_PARTY.md) ----
    // Icons are stroke drawables with a white stroke; every use tints them
    // from Theme tokens, so dark/light and all six accents stay correct.
    // Directional icons (back chevron, send, external) carry
    // android:autoMirrored="true" in their drawable and flip in RTL.

    /** Tinted icon drawable at an exact dp size (bounds set). */
    public static Drawable icon(Context ctx, int res, int color, int sizeDp) {
        Drawable d = ctx.getDrawable(res);
        if (d == null) return null;
        d = d.mutate();
        d.setTint(color);
        int size = dp(ctx, sizeDp);
        d.setBounds(0, 0, size, size);
        return d;
    }

    /**
     * Centers an icon in any view via its foreground layer, sized in dp
     * regardless of the view box (icon buttons, nav items, icon chips).
     */
    public static void setCenterIcon(View v, int res, int color, int sizeDp) {
        Drawable d = icon(v.getContext(), res, color, sizeDp);
        if (d == null) { v.setForeground(null); return; }
        LayerDrawable layer = new LayerDrawable(new Drawable[]{d});
        int size = dp(v.getContext(), sizeDp);
        layer.setLayerSize(0, size, size);
        layer.setLayerGravity(0, Gravity.CENTER);
        v.setForeground(layer);
    }

    /** Leading icon for a labelled button/chip/link/badge (20dp default). */
    public static void setLeadingIcon(TextView t, int res, int color) {
        setLeadingIcon(t, res, color, 20);
    }
    public static void setLeadingIcon(TextView t, int res, int color, int sizeDp) {
        if (res == 0) { clearLeadingIcon(t); return; }
        t.setCompoundDrawablesRelative(
                icon(t.getContext(), res, color, sizeDp), null, null, null);
        t.setCompoundDrawablePadding(dp(t.getContext(), 8));
    }
    public static void clearLeadingIcon(TextView t) {
        t.setCompoundDrawablesRelative(null, null, null, null);
        t.setCompoundDrawablePadding(0);
    }

    /** Compact 52x52dp icon button (touch target above the 48dp floor). */
    public static Button iconButton(Context ctx, Theme th, int iconRes,
                                    String description) {
        return iconButton(ctx, th, iconRes, description, th.textPrimary);
    }
    public static Button iconButton(Context ctx, Theme th, int iconRes,
                                    String description, int tint) {
        Button b = new Button(ctx);
        b.setText(""); b.setAllCaps(false);
        b.setGravity(Gravity.CENTER);
        b.setBackground(th.pill(th.controlBg, density(ctx)));
        fixButton(ctx, b);
        b.setPadding(0, 0, 0, 0);
        setCenterIcon(b, iconRes, tint, 24);
        b.setContentDescription(description);
        b.setLayoutParams(new LinearLayout.LayoutParams(dp(ctx, 52), dp(ctx, 52)));
        return b;
    }

    /** Screen title: always one line, ellipsized, never squeezed vertical. */
    public static TextView screenTitle(Context ctx, Theme th, String s) {
        TextView t = text(ctx, th, s, 20, th.textPrimary, true);
        singleLine(t);
        t.setPadding(dp(ctx, 12), 0, dp(ctx, 8), 0);
        return t;
    }

    public static void singleLine(TextView t) {
        t.setSingleLine(true);
        t.setMaxLines(1);
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        t.setMinWidth(0);
    }

    /** Horizontal 8dp-rhythm gap for rows (spacer() is vertical). */
    public static View gap(Context ctx, int wDp) {
        View v = new View(ctx);
        v.setLayoutParams(new LinearLayout.LayoutParams(dp(ctx, wDp), 1));
        return v;
    }

    /**
     * Status/nav-bar insets: pads the root by the system bars on top of
     * its existing padding, so headers and bottom bars never sit under
     * OS chrome (notch, gesture bar) on any Android version.
     */
    public static void applyInsets(final View root) {
        final int pl = root.getPaddingLeft(), pt = root.getPaddingTop();
        final int pr = root.getPaddingRight(), pb = root.getPaddingBottom();
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets bars = insets.getInsets(
                    android.view.WindowInsets.Type.systemBars()
                            | android.view.WindowInsets.Type.displayCutout());
            v.setPadding(pl + bars.left, pt + bars.top,
                    pr + bars.right, pb + bars.bottom);
            return insets;
        });
        root.requestApplyInsets();
    }

    public static TextView text(Context ctx, Theme th, String s, float sp, int color, boolean bold) {
        TextView t = new TextView(ctx);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        t.setLineSpacing(0, 1.15f);
        t.setIncludeFontPadding(false);
        return t;
    }

    public static Button primaryButton(Context ctx, Theme th, String label,
                                       int iconRes) {
        Button b = primaryButton(ctx, th, label);
        if (iconRes != 0) {
            setLeadingIcon(b, iconRes, th.accentContrast);
            b.setPadding(dp(ctx, 20), dp(ctx, 12), dp(ctx, 24), dp(ctx, 12));
        }
        return b;
    }
    public static Button primaryButton(Context ctx, Theme th, String label) {
        Button b = new Button(ctx);
        b.setText(label); b.setAllCaps(false);
        b.setTextSize(16);
        b.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        b.setTextColor(th.accentContrast);
        b.setBackground(th.pill(th.accentSolid, density(ctx)));
        fixButton(ctx, b);
        b.setMinHeight(dp(ctx, 56));
        b.setPadding(dp(ctx, 24), dp(ctx, 12), dp(ctx, 24), dp(ctx, 12));
        return b;
    }

    public static Button ghostButton(Context ctx, Theme th, String label,
                                     int iconRes) {
        Button b = ghostButton(ctx, th, label);
        if (iconRes != 0) {
            setLeadingIcon(b, iconRes, th.textPrimary);
            b.setPadding(dp(ctx, 16), dp(ctx, 10), dp(ctx, 20), dp(ctx, 10));
        }
        return b;
    }
    public static Button ghostButton(Context ctx, Theme th, String label) {
        Button b = new Button(ctx);
        b.setText(label); b.setAllCaps(false);
        b.setTextSize(15);
        b.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        b.setTextColor(th.textPrimary);
        b.setBackground(th.pill(th.controlBg, density(ctx)));
        fixButton(ctx, b);
        b.setMinHeight(dp(ctx, 52));
        b.setPadding(dp(ctx, 20), dp(ctx, 10), dp(ctx, 20), dp(ctx, 10));
        return b;
    }

    public static EditText input(Context ctx, Theme th, String hint) {
        EditText e = new EditText(ctx);
        e.setHint(hint);
        e.setHintTextColor(th.textTertiary);
        e.setTextColor(th.textPrimary);
        e.setTextSize(Theme.TEXT_MD);
        e.setBackground(th.solid(th.inputBg, 24, density(ctx)));
        e.setPadding(dp(ctx, 20), dp(ctx, 14), dp(ctx, 20), dp(ctx, 14));
        e.setMinHeight(dp(ctx, 56));
        return e;
    }

    public static LinearLayout column(Context ctx, int padDp) {
        LinearLayout l = new LinearLayout(ctx);
        l.setOrientation(LinearLayout.VERTICAL);
        int p = dp(ctx, padDp);
        l.setPadding(p, p, p, p);
        return l;
    }

    public static LinearLayout row(Context ctx) {
        LinearLayout l = new LinearLayout(ctx);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    public static View spacer(Context ctx, int hDp) {
        View v = new View(ctx);
        v.setLayoutParams(new LinearLayout.LayoutParams(1, dp(ctx, hDp)));
        return v;
    }

    public static LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }
    public static LinearLayout.LayoutParams wrapWrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }
    public static LinearLayout.LayoutParams weight(float w) {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, w);
    }

    /** Weighted width, full height of the row (equal-height stat cards). */
    public static LinearLayout.LayoutParams weightMatch(float w) {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, w);
    }

    /** Lucide search icon inside a pill input. */
    public static void setSearchIcon(Context ctx, EditText e, Theme th) {
        setLeadingIcon(e, R.drawable.ic_search, th.textSecondary, 22);
        e.setCompoundDrawablePadding(dp(ctx, 10));
    }
    /** Leading icon inside an input (link, folder, key, ...). */
    public static void setInputIcon(Context ctx, EditText e, Theme th, int res) {
        setLeadingIcon(e, res, th.textSecondary, 22);
        e.setCompoundDrawablePadding(dp(ctx, 10));
    }

    public static void styleSpinner(Context ctx, Theme th, Spinner sp) {
        sp.setBackground(th.pill(th.controlBg, density(ctx)));
        sp.setMinimumHeight(dp(ctx, 56));
        sp.setPadding(dp(ctx, 16), 0, dp(ctx, 16), 0);
    }

    public static ArrayAdapter<String> adapter(Context ctx, Theme th, java.util.List<String> items) {
        ArrayAdapter<String> a = new ArrayAdapter<String>(ctx,
                android.R.layout.simple_spinner_item, items) {
            @Override public View getView(int pos, View convert, ViewGroup parent) {
                TextView t = (TextView) super.getView(pos, convert, parent);
                t.setTextColor(th.textPrimary); t.setTextSize(Theme.TEXT_MD);
                singleLine(t);
                t.setMinHeight(dp(ctx, 48));
                t.setGravity(Gravity.CENTER_VERTICAL);
                return t;
            }
            @Override public View getDropDownView(int pos, View convert, ViewGroup parent) {
                TextView t = (TextView) super.getDropDownView(pos, convert, parent);
                t.setTextColor(th.textPrimary); t.setTextSize(Theme.TEXT_MD);
                t.setBackgroundColor(th.surfaceOverlay);
                t.setPadding(dp(ctx, 14), dp(ctx, 12), dp(ctx, 14), dp(ctx, 12));
                return t;
            }
        };
        a.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        return a;
    }

    public static void styleSwitch(Theme th, Switch sw) {
        sw.setTextColor(th.textPrimary);
        sw.setTextSize(Theme.TEXT_MD);
        sw.setMinHeight(dp(sw.getContext(), 48));
    }

    /** Checkbox with a full 48dp touch box. */
    public static CheckBox checkBox(Context ctx) {
        CheckBox cb = new CheckBox(ctx);
        cb.setMinWidth(dp(ctx, 48));
        cb.setMinHeight(dp(ctx, 48));
        cb.setGravity(Gravity.CENTER);
        return cb;
    }

    // ---- Phase 5 helpers (Model/Send screens) ----
    public static LinearLayout bar(Context ctx, String title,
                                   View.OnClickListener back) {
        Theme th = Theme.from(ctx);
        LinearLayout bar = row(ctx);
        bar.setPadding(dp(ctx, 0), dp(ctx, 8), dp(ctx, 0), dp(ctx, 12));
        // chevron-left is autoMirrored: it points right in RTL by itself.
        Button backBtn = iconButton(ctx, th, R.drawable.ic_chevron_left,
                com.sepehr.prism.i18n.I18n.get(ctx).t("Back"));
        backBtn.setOnClickListener(back);
        bar.addView(backBtn);
        bar.addView(screenTitle(ctx, th, title), weight(1));
        return bar;
    }

    public static TextView title(Context ctx, String s) {
        TextView t = text(ctx, Theme.from(ctx), s, 20,
                Theme.from(ctx).textPrimary, true);
        singleLine(t);
        return t;
    }
    public static TextView label(Context ctx, String s) {
        Theme th = Theme.from(ctx);
        return text(ctx, th, s, Theme.TEXT_MD, th.textPrimary, true);
    }
    public static TextView body(Context ctx, String s) {
        Theme th = Theme.from(ctx);
        return text(ctx, th, s, Theme.TEXT_MD, th.textPrimary, false);
    }
    public static TextView small(Context ctx, String s) {
        Theme th = Theme.from(ctx);
        return text(ctx, th, s, Theme.TEXT_SM, th.textSecondary, false);
    }
    public static TextView section(Context ctx, String s) {
        Theme th = Theme.from(ctx);
        TextView t = text(ctx, th, s.toUpperCase(java.util.Locale.ROOT),
                Theme.TEXT_XS, th.textTertiary, true);
        t.setLetterSpacing(0.12f);
        LinearLayout.LayoutParams lp = matchWrap();
        lp.topMargin = dp(ctx, 24);
        lp.bottomMargin = dp(ctx, 10);
        lp.setMarginStart(dp(ctx, 4));
        t.setLayoutParams(lp);
        return t;
    }
    public static TextView empty(Context ctx, String s) {
        Theme th = Theme.from(ctx);
        TextView t = text(ctx, th, s, Theme.TEXT_MD, th.textSecondary, false);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(ctx, 16), dp(ctx, 28), dp(ctx, 16), dp(ctx, 28));
        return t;
    }
    public static LinearLayout card(Context ctx) {
        Theme th = Theme.from(ctx);
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(th.solid(th.surfaceBase, Theme.R_XL, density(ctx)));
        int p = dp(ctx, 20);
        card.setPadding(p, p, p, p);
        return card;
    }
    public static TextView badge(Context ctx, String s, int color, int iconRes) {
        TextView t = badge(ctx, s, color);
        if (iconRes != 0) setLeadingIcon(t, iconRes, color, 14);
        return t;
    }
    /** Icon-only badge (e.g. favourite star), no text. */
    public static TextView iconBadge(Context ctx, int iconRes, int color,
                                     String description) {
        Theme th = Theme.from(ctx);
        TextView t = text(ctx, th, "", Theme.TEXT_XS, color, true);
        t.setBackground(th.pill(Theme.withAlpha(color, 0.16f), density(ctx)));
        t.setPadding(dp(ctx, 7), dp(ctx, 5), dp(ctx, 7), dp(ctx, 5));
        setLeadingIcon(t, iconRes, color, 14);
        t.setCompoundDrawablePadding(0);
        t.setContentDescription(description);
        LinearLayout.LayoutParams lp = wrapWrap();
        lp.setMarginStart(dp(ctx, 6));
        t.setLayoutParams(lp);
        return t;
    }
    public static TextView badge(Context ctx, String s, int color) {
        Theme th = Theme.from(ctx);
        TextView t = text(ctx, th, s, Theme.TEXT_XS, color, true);
        t.setBackground(th.pill(Theme.withAlpha(color, 0.16f), density(ctx)));
        t.setPadding(dp(ctx, 10), dp(ctx, 4), dp(ctx, 10), dp(ctx, 4));
        LinearLayout.LayoutParams lp = wrapWrap();
        lp.setMarginStart(dp(ctx, 6));
        t.setLayoutParams(lp);
        return t;
    }
    public static TextView chip(Context ctx, String s, boolean selected,
                                int iconRes) {
        TextView t = chip(ctx, s, selected);
        if (iconRes != 0) {
            Theme th = Theme.from(ctx);
            setLeadingIcon(t, iconRes,
                    selected ? th.chipSelectedText : th.textPrimary, 18);
            t.setPadding(dp(ctx, 14), dp(ctx, 10), dp(ctx, 18), dp(ctx, 10));
        }
        return t;
    }
    public static TextView chip(Context ctx, String s, boolean selected) {
        Theme th = Theme.from(ctx);
        TextView t = text(ctx, th, s, 15,
                selected ? th.chipSelectedText : th.textPrimary, true);
        t.setBackground(th.pill(selected ? th.chipSelectedBg : th.controlBg,
                density(ctx)));
        t.setPadding(dp(ctx, 18), dp(ctx, 10), dp(ctx, 18), dp(ctx, 10));
        t.setMinHeight(dp(ctx, 48));
        t.setGravity(Gravity.CENTER);
        return t;
    }
    public static TextView link(Context ctx, String s, int iconRes,
                                View.OnClickListener onClick) {
        TextView t = link(ctx, s, onClick);
        if (iconRes != 0) setLeadingIcon(t, iconRes, Theme.from(ctx).accent, 18);
        return t;
    }
    public static TextView link(Context ctx, String s,
                                View.OnClickListener onClick) {
        Theme th = Theme.from(ctx);
        TextView t = text(ctx, th, s, Theme.TEXT_MD, th.accent, false);
        t.setPadding(dp(ctx, 4), dp(ctx, 8), dp(ctx, 4), dp(ctx, 8));
        t.setMinHeight(dp(ctx, 48));
        t.setGravity(Gravity.CENTER_VERTICAL);
        t.setOnClickListener(onClick);
        return t;
    }
    public static Button primaryButton(Context ctx, String label,
                                       View.OnClickListener onClick) {
        Button b = primaryButton(ctx, Theme.from(ctx), label);
        b.setOnClickListener(onClick);
        return b;
    }
    public static Button primaryButton(Context ctx, String label, int iconRes,
                                       View.OnClickListener onClick) {
        Button b = primaryButton(ctx, Theme.from(ctx), label, iconRes);
        b.setOnClickListener(onClick);
        return b;
    }
    public static Button button(Context ctx, String label,
                                View.OnClickListener onClick) {
        Button b = ghostButton(ctx, Theme.from(ctx), label);
        b.setOnClickListener(onClick);
        return b;
    }
    public static Button button(Context ctx, String label, int iconRes,
                                View.OnClickListener onClick) {
        Button b = ghostButton(ctx, Theme.from(ctx), label, iconRes);
        b.setOnClickListener(onClick);
        return b;
    }
    public static EditText input(Context ctx, String hint) {
        return input(ctx, Theme.from(ctx), hint);
    }
    public static View spacer(Context ctx) {
        View v = new View(ctx);
        v.setLayoutParams(new LinearLayout.LayoutParams(0, 1, 1f));
        return v;
    }
    public static LinearLayout.LayoutParams weight() { return weight(1f); }
    public static LinearLayout.LayoutParams weightTall() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
    }
    public static LinearLayout.LayoutParams wrap() { return wrapWrap(); }

    // ---- Noir helpers (v1.1.0 reference redesign) ----
    /** Huge tight screen title, e.g. reference "Servers" 36sp extra-bold. */
    public static TextView bigTitle(Context ctx, Theme th, String s) {
        TextView t = text(ctx, th, s, Theme.TEXT_2XL, th.textPrimary, true);
        t.setLetterSpacing(-0.02f);
        singleLine(t);
        return t;
    }
    /** Small uppercase gray section label with letter spacing. */
    public static TextView sectionLabel(Context ctx, Theme th, String s) {
        TextView t = text(ctx, th, s.toUpperCase(java.util.Locale.ROOT),
                Theme.TEXT_XS, th.textTertiary, true);
        t.setLetterSpacing(0.12f);
        singleLine(t);
        return t;
    }
    /** Circular icon chip (settings rows, download cards, empty states). */
    public static TextView iconChip(Context ctx, Theme th, int iconRes,
                                    int iconColor, int bgColor, int sizeDp) {
        TextView t = text(ctx, th, "", 20, iconColor, true);
        t.setGravity(Gravity.CENTER);
        t.setBackground(th.pill(bgColor, density(ctx)));
        setChipIcon(t, iconRes, iconColor, sizeDp);
        t.setLayoutParams(new LinearLayout.LayoutParams(
                dp(ctx, sizeDp), dp(ctx, sizeDp)));
        return t;
    }
    /** (Re)sets the icon inside an iconChip, e.g. recycled list tiles. */
    public static void setChipIcon(TextView chip, int iconRes, int iconColor,
                                   int sizeDp) {
        int iconDp = Math.max(20, Math.min(32, Math.round(sizeDp * 0.52f)));
        setCenterIcon(chip, iconRes, iconColor, iconDp);
    }
    /** Lime circular primary action (reference + button). */
    public static Button circleAccentButton(Context ctx, Theme th, int iconRes,
                                            String description) {
        Button b = iconButton(ctx, th, iconRes, description, th.accentContrast);
        b.setBackground(th.pill(th.accentSolid, density(ctx)));
        return b;
    }
    /** Lucide icon for a file name, by extension (file rows and tiles). */
    public static int fileIconRes(String name) {
        if (name == null) return R.drawable.ic_file;
        String n = name.toLowerCase(java.util.Locale.ROOT);
        int dot = n.lastIndexOf('.');
        String ext = dot >= 0 ? n.substring(dot + 1) : "";
        switch (ext) {
            case "mp4": case "mkv": case "webm": case "avi": case "mov":
            case "m4v": case "ts": case "flv": case "wmv":
                return R.drawable.ic_clapperboard;
            case "mp3": case "flac": case "ogg": case "wav": case "m4a":
            case "aac": case "opus": case "wma":
                return R.drawable.ic_music;
            case "jpg": case "jpeg": case "png": case "gif": case "webp":
            case "bmp": case "svg": case "heic": case "avif":
                return R.drawable.ic_image;
            case "zip": case "rar": case "7z": case "tar": case "gz":
            case "xz": case "bz2": case "zst":
                return R.drawable.ic_archive;
            case "apk": case "exe": case "msi": case "dmg": case "deb":
            case "rpm": case "appimage":
                return R.drawable.ic_app_window;
            case "pdf": case "doc": case "docx": case "txt": case "md":
            case "rtf": case "odt": case "xls": case "xlsx": case "ppt":
            case "pptx": case "csv":
                return R.drawable.ic_file_text;
            case "epub": case "mobi": case "azw3":
                return R.drawable.ic_book_open;
            case "iso": case "img": case "bin": case "cue":
                return R.drawable.ic_disc_3;
            case "java": case "kt": case "py": case "js": case "tsx":
            case "c": case "cpp": case "h": case "go": case "rs":
            case "json": case "xml": case "html": case "css": case "sh":
                return R.drawable.ic_file_code;
            case "gguf": case "safetensors": case "onnx": case "pt":
            case "pth": case "ckpt":
                return R.drawable.ic_cpu;
            case "torrent":
                return R.drawable.ic_magnet;
            default:
                return R.drawable.ic_file;
        }
    }

    /** PopupMenu with visible, theme-tinted Lucide icons on every item. */
    public static PopupMenu popupMenu(Context ctx, Theme th, View anchor) {
        PopupMenu menu = new PopupMenu(ctx, anchor);
        menu.setForceShowIcon(true);
        return menu;
    }
    public static MenuItem menuItem(PopupMenu menu, Theme th, String title,
                                    int iconRes) {
        MenuItem item = menu.getMenu().add(title);
        if (iconRes != 0) {
            item.setIcon(iconRes);
            item.setIconTintList(android.content.res.ColorStateList
                    .valueOf(th.textSecondary));
        }
        return item;
    }
    /** Hairline divider inside grouped cards. */
    public static View divider(Context ctx, Theme th) {
        View v = new View(ctx);
        v.setBackgroundColor(th.borderSubtle);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(ctx, 1)));
        lp.topMargin = dp(ctx, 6); lp.bottomMargin = dp(ctx, 6);
        v.setLayoutParams(lp);
        return v;
    }
}
