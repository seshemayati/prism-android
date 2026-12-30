package com.sepehr.prism.i18n;

import android.content.Context;
import com.sepehr.prism.data.Settings;
import org.json.JSONObject;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Runtime i18n over upstream locale files copied verbatim into assets/locales.
 * Keys are the English source strings (upstream scheme); en.json only carries
 * plural overrides, other locales map key -> translation. English fallback.
 * Default = system language (upstream language="" default).
 */
public final class I18n {
    public static final String[][] LANGUAGES = {
        {"", "System"}, {"en", "English"}, {"fa", "فارسی"}, {"ar", "العربية"},
        {"bn", "বাংলা"}, {"cs", "Čeština"}, {"de", "Deutsch"}, {"el", "Ελληνικά"},
        {"es", "Español"}, {"fr", "Français"}, {"hy", "Հայերեն"}, {"id", "Bahasa Indonesia"},
        {"it", "Italiano"}, {"ja", "日本語"}, {"pl", "Polski"}, {"pt", "Português (Brasil)"},
        {"ru", "Русский"}, {"tr", "Türkçe"}, {"vi", "Tiếng Việt"},
        {"zh", "简体中文"}, {"zh-TW", "繁體中文"},
    };

    private static I18n instance;
    private final Context ctx;
    private JSONObject table = new JSONObject();
    private String code = "en";

    private I18n(Context ctx) { this.ctx = ctx.getApplicationContext(); reload(); }

    public static synchronized I18n get(Context ctx) {
        if (instance == null) instance = new I18n(ctx);
        return instance;
    }

    public synchronized void reload() {
        String wanted = new Settings(ctx).language();
        if (wanted == null || wanted.isEmpty()) {
            Locale sys = Locale.getDefault();
            wanted = sys.getLanguage();
            if (wanted.equals("zh") && "TW".equals(sys.getCountry())) wanted = "zh-TW";
            if (wanted.equals("pt")) wanted = "pt";
        }
        code = wanted;
        table = load(wanted);
        if (table == null) { code = "en"; table = load("en"); }
        if (table == null) table = new JSONObject();
    }

    private JSONObject load(String lang) {
        try (InputStream in = ctx.getAssets().open("locales/" + lang + ".json")) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384]; int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8));
        } catch (Exception e) { return null; }
    }

    public String code() { return code; }
    public boolean isRtl() { return code.equals("fa") || code.equals("ar"); }

    public String t(String key) {
        Object v = table.opt(key);
        if (v instanceof String) return (String) v;
        if (v instanceof JSONObject) {
            String other = ((JSONObject) v).optString("other", "");
            if (!other.isEmpty()) return other;
        }
        return key;
    }

    /** t("Speed limiter on · {limit}", "limit", "5 MB/s") style substitution. */
    public String t(String key, Object... pairs) {
        String s = t(key);
        for (int i = 0; i + 1 < pairs.length; i += 2)
            s = s.replace("{" + pairs[i] + "}", String.valueOf(pairs[i + 1]));
        return s;
    }

    /** Plural-aware: upstream entries are {one, other}. */
    public String plural(String key, long count) {
        Object v = table.opt(key);
        String s = key;
        if (v instanceof JSONObject) {
            JSONObject o = (JSONObject) v;
            s = o.optString(count == 1 ? "one" : "other", o.optString("other", key));
        } else if (v instanceof String) s = (String) v;
        return s.replace("{count}", String.valueOf(count));
    }
}
