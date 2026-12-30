package com.sepehr.prism.service;

import android.app.Notification;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import com.sepehr.prism.R;
import com.sepehr.prism.core.HyperIslandPayload;
import java.lang.reflect.Method;
import java.util.List;

/**
 * Xiaomi HyperOS "HyperIsland" (focus notification) support, best-effort.
 *
 * Attaches the focus payload to a standard notification: JSON under
 * {@code miui.focus.param}, icons in the {@code miui.focus.pics} bundle
 * (keys {@code miui.focus.pic_*}), action PendingIntents in
 * {@code miui.focus.actions} (keys {@code miui.focus.action_*}). Payload
 * shape follows Xiaomi's focus-notification protocol as documented by
 * the open-source HyperIsland ToolKit (see THIRD_PARTY.md); no toolkit
 * code is used.
 *
 * Rendering the island is ultimately Xiaomi's call: HyperOS checks the
 * per-app focus-notification permission (canShowFocus) and may require
 * the app to be whitelisted/approved. We always send a correct payload
 * on Xiaomi devices (when the setting is on) and keep the standard rich
 * notification as the fallback everywhere, so extras can never break it.
 */
public final class HyperIsland {
    private HyperIsland() {}

    public enum Status { NOT_XIAOMI, SUPPORTED, PERMISSION_OFF, NO_ISLAND }

    public static boolean isXiaomi() {
        String m = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER;
        String b = Build.BRAND == null ? "" : Build.BRAND;
        return m.equalsIgnoreCase("Xiaomi") || b.equalsIgnoreCase("Xiaomi")
                || b.equalsIgnoreCase("Redmi") || b.equalsIgnoreCase("POCO");
    }

    /** HyperOS version string (ro.mi.os.version.name), "" when unknown. */
    public static String hyperOsVersion() {
        String v = systemProperty("ro.mi.os.version.name");
        if (v.isEmpty()) v = systemProperty("ro.miui.ui.version.name");
        return v;
    }

    static String systemProperty(String key) {
        try {
            Class<?> c = Class.forName("android.os.SystemProperties");
            Method get = c.getDeclaredMethod("get", String.class, String.class);
            Object v = get.invoke(null, key, "");
            return v == null ? "" : String.valueOf(v);
        } catch (Exception e) {
            return "";
        }
    }

    static boolean islandFeature() {
        try {
            Class<?> c = Class.forName("android.os.SystemProperties");
            Method get = c.getDeclaredMethod("getBoolean", String.class, boolean.class);
            Object v = get.invoke(null, "persist.sys.feature.island", false);
            return Boolean.TRUE.equals(v);
        } catch (Exception e) {
            return false;
        }
    }

    /** Xiaomi's per-app focus-notification permission (canShowFocus). */
    public static boolean canShowFocus(Context ctx) {
        try {
            Bundle extras = new Bundle();
            extras.putString("package", ctx.getPackageName());
            Bundle result = ctx.getContentResolver().call(
                    Uri.parse("content://miui.statusbar.notification.public"),
                    "canShowFocus", null, extras);
            return result != null && result.getBoolean("canShowFocus", false);
        } catch (Exception e) {
            return false;
        }
    }

    public static Status status(Context ctx) {
        if (!isXiaomi()) return Status.NOT_XIAOMI;
        if (!canShowFocus(ctx)) return Status.PERMISSION_OFF;
        if (!islandFeature() && hyperOsVersion().isEmpty()) return Status.NO_ISLAND;
        return Status.SUPPORTED;
    }

    /** Send the payload on any Xiaomi device (permission may still gate
     *  rendering); never on other brands. */
    public static boolean shouldAttach(Context ctx, boolean settingOn) {
        return settingOn && isXiaomi();
    }

    /**
     * Attach focus extras to a built notification. actions are the same
     * PendingIntents used by the standard notification actions, keyed by
     * HyperIslandPayload.ACTION_* constants.
     */
    public static void attach(Context ctx, Notification n, String json,
                              List<HyperIslandPayload.Action> actions,
                              java.util.Map<String, PendingIntent> intents,
                              java.util.Map<String, String> titles) {
        try {
            Bundle pics = new Bundle();
            Icon icon = Icon.createWithResource(ctx, R.drawable.ic_stat_prism);
            pics.putParcelable(HyperIslandPayload.PIC_KEY, icon);
            pics.putParcelable("prism", icon);
            Bundle acts = new Bundle();
            if (actions != null) for (HyperIslandPayload.Action a : actions) {
                PendingIntent pi = intents == null ? null : intents.get(a.key);
                if (pi == null) continue;
                int iconRes = HyperIslandPayload.ACTION_PAUSE.equals(a.key)
                        ? R.drawable.ic_pause
                        : HyperIslandPayload.ACTION_RESUME.equals(a.key)
                                ? R.drawable.ic_play : R.drawable.ic_x;
                Notification.Action na = new Notification.Action.Builder(
                        Icon.createWithResource(ctx, iconRes),
                        titles == null ? a.title : titles.getOrDefault(a.key, a.title),
                        pi).build();
                acts.putParcelable(a.key, na);
            }
            Bundle extras = n.extras == null ? new Bundle() : n.extras;
            extras.putBundle("miui.focus.pics", pics);
            extras.putBundle("miui.focus.actions", acts);
            extras.putString("miui.focus.param", json);
            extras.putString("android.substName", "Prism");
        } catch (Exception ignored) {
            // Island extras must never break the base notification.
        }
    }

    /** Settings deep link for focus notifications / app notifications. */
    public static Intent settingsIntent(Context ctx) {
        // MIUI/HyperOS per-app notification settings (focus toggle lives
        // here on HyperOS); fall back to the standard app page.
        try {
            Intent i = new Intent("miui.intent.action.APP_PERM_EDITOR");
            i.setClassName("com.miui.securitycenter",
                    "com.miui.permcenter.permissions.PermissionsEditorActivity");
            i.putExtra("extra_pkgname", ctx.getPackageName());
            if (ctx.getPackageManager().resolveActivity(i, 0) != null) return i;
        } catch (Exception ignored) {}
        return Notify.notificationSettingsIntent(ctx);
    }
}
