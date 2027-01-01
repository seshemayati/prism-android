package com.sepehr.prism.core;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Xiaomi HyperOS focus-notification ("HyperIsland") payload builder.
 *
 * Pure JSON construction (JVM-testable): the shape follows Xiaomi's
 * focus-notification protocol as documented by the open-source
 * HyperIsland ToolKit (github.com/D4vidDf/HyperIsland-ToolKit, see
 * THIRD_PARTY.md) — a {@code param_v2} object (protocol 3) carrying a
 * baseInfo template, a linear progressInfo, action definitions and a
 * {@code param_island} block with small/big island areas. The JSON goes
 * into the notification extras under {@code miui.focus.param}; icons and
 * PendingIntents ride in the {@code miui.focus.pics} /
 * {@code miui.focus.actions} bundles (see service/HyperIsland.java).
 *
 * Xiaomi caps the payload at 3072 bytes, so titles are truncated and
 * the result is re-checked (and shrunk) before returning.
 */
public final class HyperIslandPayload {
    private HyperIslandPayload() {}

    public static final int MAX_BYTES = 3072;
    public static final String PIC_KEY = "miui.focus.pic_prism";
    public static final String ACTION_PAUSE = "miui.focus.action_pause";
    public static final String ACTION_RESUME = "miui.focus.action_resume";
    public static final String ACTION_CANCEL = "miui.focus.action_cancel";
    public static final String LIME = "#C8F542";

    /** One island action button definition. intentType: 1=activity,
     *  2=broadcast, 3=service (Xiaomi actionIntentType). */
    public static final class Action {
        public final String key, title;
        public final int intentType;
        public Action(String key, String title, int intentType) {
            this.key = key; this.title = title; this.intentType = intentType;
        }
    }

    /**
     * Build the miui.focus.param JSON for a live download.
     * percent < 0 means indeterminate (unknown total size).
     */
    public static String download(String fileName, String statusLine,
                                  String speedLine, int percent,
                                  List<Action> actions) {
        String title = truncate(fileName == null ? "Prism" : fileName, 64);
        String content = truncate(statusLine == null ? "" : statusLine, 96);
        String sub = truncate(speedLine == null ? "" : speedLine, 64);
        int pct = Math.max(0, Math.min(100, percent));

        Map<String, Object> baseInfo = new LinkedHashMap<>();
        baseInfo.put("type", 1);
        baseInfo.put("title", title);
        baseInfo.put("content", content);
        if (!sub.isEmpty()) baseInfo.put("subContent", sub);
        baseInfo.put("picFunction", PIC_KEY);
        List<Object> refs = new ArrayList<>();
        if (actions != null) for (Action a : actions) {
            Map<String, Object> ref = new LinkedHashMap<>();
            ref.put("type", 2); // text button
            ref.put("actionIntent", a.key);
            ref.put("actionIntentType", a.intentType);
            ref.put("actionTitle", truncate(a.title, 24));
            refs.add(ref);
        }
        if (!refs.isEmpty()) baseInfo.put("actions", refs);

        Map<String, Object> progressInfo = new LinkedHashMap<>();
        progressInfo.put("progress", percent < 0 ? 0 : pct);
        progressInfo.put("colorProgress", LIME);

        // Island areas: small = icon with circular progress ring,
        // big = icon + title/speed on the left, % ring on the right.
        Map<String, Object> picInfo = new LinkedHashMap<>();
        picInfo.put("type", 1);
        picInfo.put("pic", PIC_KEY);
        Map<String, Object> circle = new LinkedHashMap<>();
        circle.put("progress", percent < 0 ? 0 : pct);
        circle.put("colorReach", LIME);
        circle.put("isCCW", false);
        Map<String, Object> combine = new LinkedHashMap<>();
        combine.put("picInfo", picInfo);
        combine.put("progressInfo", circle);
        Map<String, Object> small = new LinkedHashMap<>();
        small.put("combinePicInfo", combine);

        Map<String, Object> textInfo = new LinkedHashMap<>();
        textInfo.put("title", title);
        textInfo.put("content", sub.isEmpty() ? content : sub);
        Map<String, Object> left = new LinkedHashMap<>();
        left.put("type", 1);
        left.put("picInfo", picInfo);
        left.put("textInfo", textInfo);
        Map<String, Object> pctText = new LinkedHashMap<>();
        pctText.put("title", percent < 0 ? "…" : pct + "%");
        Map<String, Object> progressText = new LinkedHashMap<>();
        progressText.put("progressInfo", circle);
        progressText.put("textInfo", pctText);
        Map<String, Object> big = new LinkedHashMap<>();
        big.put("imageTextInfoLeft", left);
        big.put("progressTextInfo", progressText);

        Map<String, Object> island = new LinkedHashMap<>();
        island.put("islandProperty", 1);
        island.put("islandPriority", 2);
        island.put("smallIslandArea", small);
        island.put("bigIslandArea", big);

        List<Object> defs = new ArrayList<>();
        if (actions != null) for (Action a : actions) {
            Map<String, Object> def = new LinkedHashMap<>();
            def.put("type", 2);
            def.put("action", a.key);
            def.put("actionIntentType", a.intentType);
            def.put("actionTitle", truncate(a.title, 24));
            defs.add(def);
        }

        Map<String, Object> paramV2 = new LinkedHashMap<>();
        paramV2.put("business", "prism_download");
        paramV2.put("protocol", 3);
        paramV2.put("ticker", title);
        // enableFloat=true means "expand the island on every update"
        // (Xiaomi focus-notification protocol; default false) — that
        // was the bug: each 1s progress re-post re-expanded the
        // island. Updates stay silent; only first appearance floats.
        // updatable marks same-id posts as in-place updates.
        paramV2.put("enableFloat", false);
        paramV2.put("updatable", true);
        paramV2.put("islandFirstFloat", true);
        paramV2.put("baseInfo", baseInfo);
        paramV2.put("progressInfo", progressInfo);
        if (!defs.isEmpty()) paramV2.put("actions", defs);
        paramV2.put("param_island", island);

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("param_v2", paramV2);
        // Legacy mirrors for early HyperOS builds.
        root.put("title", title);
        root.put("content", content);
        root.put("scene", "prism_download");

        String json = compact(Json.write(root));
        if (json.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
            // Shrink: drop legacy mirrors and shorten the title.
            root.remove("title"); root.remove("content");
            baseInfo.put("title", truncate(title, 32));
            textInfo.put("title", truncate(title, 32));
            paramV2.put("ticker", truncate(title, 32));
            json = compact(Json.write(root));
        }
        return json;
    }

    /** Json.write pretty-prints; the island payload must be compact. */
    static String compact(String pretty) {
        StringBuilder b = new StringBuilder(pretty.length());
        boolean inString = false, escaped = false;
        for (int i = 0; i < pretty.length(); i++) {
            char c = pretty.charAt(i);
            if (inString) {
                b.append(c);
                if (escaped) escaped = false;
                else if (c == '\\') escaped = true;
                else if (c == '"') inString = false;
            } else if (c == '"') {
                inString = true; b.append(c);
            } else if (c != '\n' && c != '\r' && c != ' ' && c != '\t') {
                b.append(c);
            }
        }
        return b.toString();
    }

    static String truncate(String s, int max) {
        if (s == null) return "";
        s = s.replace('\n', ' ').trim();
        if (s.length() <= max) return s;
        return s.substring(0, Math.max(0, max - 1)) + "…";
    }
}
