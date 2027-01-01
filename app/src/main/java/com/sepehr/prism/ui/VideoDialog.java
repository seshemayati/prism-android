package com.sepehr.prism.ui;

import com.sepehr.prism.R;

import android.app.*;
import android.content.*;
import android.text.InputType;
import android.view.*;
import android.widget.*;
import com.sepehr.prism.core.Json;
import com.sepehr.prism.data.*;
import com.sepehr.prism.data.Models.*;
import com.sepehr.prism.i18n.I18n;
import com.sepehr.prism.media.*;
import com.sepehr.prism.service.*;
import com.sepehr.prism.util.Format;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Video window mirroring upstream VideoWindow: paste a page URL, probe
 * with bundled yt-dlp ("Reading available formats…"), pick quality
 * (MP4 qualities / MP3 / M4A / Opus / FLAC), subtitles embed/save,
 * chapters, thumbnail, SponsorBlock off/mark/remove, part of the video,
 * playlist entry selection, then enqueue into the normal list/queues.
 */
public final class VideoDialog {
    private VideoDialog() {}

    public static void show(Activity act, Theme th, String presetUrl) {
        I18n i18n = I18n.get(act);
        Manager manager = Manager.get(act);
        Settings settings = manager.settings();
        List<Category> cats = manager.db().categories();
        List<DownloadQueue> queues = manager.db().queues();

        ScrollView scroll = new ScrollView(act);
        LinearLayout root = Ui.column(act, 20);
        scroll.addView(root);
        root.addView(Ui.text(act, th, i18n.t("Download video"),
                Theme.TEXT_LG, th.textPrimary, true));

        root.addView(label(act, th, i18n.t("Address")));
        EditText urlIn = Ui.input(act, th, "https://…");
        Ui.setInputIcon(act, urlIn, th, R.drawable.ic_clapperboard);
        urlIn.setInputType(InputType.TYPE_TEXT_VARIATION_URI);
        if (presetUrl != null) urlIn.setText(presetUrl);
        root.addView(urlIn, Ui.matchWrap());

        TextView status = Ui.text(act, th, "", Theme.TEXT_SM,
                th.textTertiary, false);
        root.addView(status);

        // Playlist entries (checkboxes) / single-video info
        LinearLayout entriesBox = Ui.column(act, 0);
        root.addView(entriesBox, Ui.matchWrap());
        final List<CheckBox> entryChecks = new ArrayList<>();
        final Video.Info[] probed = {null};
        final List<Video.Choice> choices = new ArrayList<>();

        root.addView(label(act, th, i18n.t("Quality")));
        Spinner qualitySp = new Spinner(act);
        Ui.styleSpinner(act, th, qualitySp);
        root.addView(qualitySp, Ui.matchWrap());

        // Options mirroring upstream VideoWindow "More options"
        Switch embedSubs = switchRow(act, th, root,
                i18n.t("Embed subtitles"), settings.videoEmbedSubtitles());
        Switch writeSubs = switchRow(act, th, root,
                i18n.t("Save subtitles as files"), settings.videoWriteSubtitles());
        root.addView(label(act, th, i18n.t("Subtitle languages")));
        EditText subLangsIn = Ui.input(act, th, "en.*, cs, all");
        subLangsIn.setText(settings.videoSubtitleLangs());
        root.addView(subLangsIn, Ui.matchWrap());
        Switch autoSubs = switchRow(act, th, root,
                i18n.t("Auto-generated subtitles"), settings.videoAutoSubtitles());
        Switch embedThumb = switchRow(act, th, root,
                i18n.t("Embed thumbnail"), settings.videoEmbedThumbnail());
        Switch embedMeta = switchRow(act, th, root,
                i18n.t("Embed metadata"), settings.videoEmbedMetadata());
        Switch embedChapters = switchRow(act, th, root,
                i18n.t("Embed chapters"), settings.videoEmbedChapters());
        root.addView(label(act, th, "SponsorBlock"));
        Spinner sponsorSp = new Spinner(act);
        sponsorSp.setAdapter(Ui.adapter(act, th, Arrays.asList(
                i18n.t("Off"), i18n.t("Mark chapters"), i18n.t("Remove"))));
        Ui.styleSpinner(act, th, sponsorSp);
        sponsorSp.setSelection(settings.videoSponsorblock().equals("mark") ? 1
                : settings.videoSponsorblock().equals("remove") ? 2 : 0);
        root.addView(sponsorSp, Ui.matchWrap());

        Switch partSw = switchRow(act, th, root,
                i18n.t("Only a part"), false);
        LinearLayout partRow = Ui.row(act);
        EditText partStart = Ui.input(act, th, "0:00");
        EditText partEnd = Ui.input(act, th, "1:00");
        partRow.addView(partStart, Ui.weight(1));
        partRow.addView(Ui.gap(act, 8));
        partRow.addView(partEnd, Ui.weight(1));
        partRow.setVisibility(View.GONE);
        root.addView(partRow, Ui.matchWrap());
        partSw.setOnCheckedChangeListener((b, v) ->
                partRow.setVisibility(v ? View.VISIBLE : View.GONE));

        root.addView(label(act, th, i18n.t("Category")));
        Spinner catSp = new Spinner(act);
        List<String> catNames = new ArrayList<>();
        for (Category c : cats) catNames.add(i18n.t(c.name));
        catSp.setAdapter(Ui.adapter(act, th, catNames));
        Ui.styleSpinner(act, th, catSp);
        root.addView(catSp, Ui.matchWrap());

        root.addView(label(act, th, i18n.t("DownloadQueue")));
        Spinner queueSp = new Spinner(act);
        List<String> queueNames = new ArrayList<>();
        for (DownloadQueue q : queues) queueNames.add(q.name);
        queueSp.setAdapter(Ui.adapter(act, th, queueNames));
        Ui.styleSpinner(act, th, queueSp);
        root.addView(queueSp, Ui.matchWrap());

        root.addView(label(act, th, i18n.t("Cookies")));
        EditText cookiesIn = Ui.input(act, th, "name=value; …");
        root.addView(cookiesIn, Ui.matchWrap());
        root.addView(label(act, th, i18n.t("Custom headers")));
        EditText headersIn = Ui.input(act, th, "Header: value");
        root.addView(headersIn, Ui.matchWrap());

        AlertDialog dialog = Dialogs.builder(act, th).setView(scroll).create();

        final int[] probeGen = {0};
        Runnable probe = () -> {
            String url = urlIn.getText().toString().trim();
            if (url.isEmpty()) return;
            final int gen = ++probeGen[0];
            final String cookies = cookiesIn.getText().toString().trim();
            final String headers = headersIn.getText().toString().trim();
            status.setText(i18n.t("Reading available formats…"));
            entriesBox.removeAllViews();
            entryChecks.clear();
            new Thread(() -> {
                File tempCookie = null;
                try {
                    Tools.ensure(act);
                    DownloadItem temp = new DownloadItem();
                    temp.url = url;
                    temp.cookies = cookies;
                    temp.headers = headers;
                    YtDlp.Context ctx = probeContext(act, manager, temp);
                    if (ctx.cookieFile != null && !ctx.cookieFile.isEmpty())
                        tempCookie = new File(ctx.cookieFile);
                    boolean wantPlaylist = url.contains("list=")
                            || url.contains("/playlist") || url.endsWith("/videos");
                    Tools.Result r = Tools.runSync(act, Tools.ytdlpArgv(act,
                            YtDlp.probeArgs(ctx, url, wantPlaylist)), null, null);
                    if (r.exitCode != 0)
                        throw new java.io.IOException(tail(r.stderrTail));
                    Video.Info info = Video.parse(r.stdout);
                    act.runOnUiThread(() -> {
                        if (gen != probeGen[0] || act.isFinishing() || act.isDestroyed() || !dialog.isShowing())
                            return;
                        probed[0] = info;
                        if (info.playlist) {
                            status.setText(i18n.plural(
                                    "Playlist · {count} videos",
                                    info.entries.size())
                                    + " · " + info.playlistTitle);
                            for (Video.Entry e : info.entries) {
                                CheckBox cb = Ui.checkBox(act);
                                cb.setText(e.title
                                        + (e.duration > 0 ? " · "
                                                + Format.duration((long) e.duration)
                                                : ""));
                                cb.setTextColor(th.textPrimary);
                                cb.setChecked(true);
                                entryChecks.add(cb);
                                entriesBox.addView(cb, Ui.matchWrap());
                            }
                            // Quality choices come from settings defaults;
                            // each entry re-probes at download time.
                            fillDefaultChoices(act, th, qualitySp, choices, settings);
                        } else {
                            status.setText(info.title
                                    + (info.duration > 0 ? " · "
                                            + Format.duration((long) info.duration)
                                            : "")
                                    + (info.isLive ? " · " + i18n.t("Live") : ""));
                            choices.clear();
                            choices.addAll(Video.choices(info,
                                    settings.videoContainer(),
                                    settings.videoPreferredCodec()));
                            List<String> labels = new ArrayList<>();
                            for (Video.Choice c : choices)
                                labels.add(c.label + " · " + c.subLabel);
                            qualitySp.setAdapter(Ui.adapter(act, th, labels));
                            Ui.styleSpinner(act, th, qualitySp);
                            int def = Video.defaultChoice(choices,
                                    settings.preferredHeight(),
                                    settings.audioOnlyDefault(),
                                    settings.videoAudioFormat());
                            if (def >= 0) qualitySp.setSelection(def);
                            if (info.hasDrm)
                                status.setText(i18n.t(
                                        "This video is DRM-protected."));
                        }
                    });
                } catch (Exception e) {
                    act.runOnUiThread(() -> {
                        if (gen != probeGen[0] || act.isFinishing() || act.isDestroyed() || !dialog.isShowing())
                            return;
                        status.setText(i18n.t("Couldn’t read this page’s formats")
                                + ": " + e.getMessage());
                    });
                } finally {
                    if (tempCookie != null) tempCookie.delete();
                }
            }).start();
        };
        urlIn.setOnFocusChangeListener((v, has) -> { if (!has) probe.run(); });
        if (presetUrl != null && !presetUrl.isEmpty()) probe.run();

        LinearLayout buttons = Ui.row(act);
        buttons.setPadding(Ui.dp(act, 20), Ui.dp(act, 8),
                Ui.dp(act, 20), Ui.dp(act, 16));
        Button cancel = Ui.ghostButton(act, th, i18n.t("Cancel"), R.drawable.ic_x);
        cancel.setOnClickListener(v -> dialog.dismiss());
        Button later = Ui.ghostButton(act, th, i18n.t("Later"), R.drawable.ic_clock);
        Button start = Ui.primaryButton(act, th, i18n.t("Download"), R.drawable.ic_download);
        View.OnClickListener submit = v -> {
            String url = urlIn.getText().toString().trim();
            if (url.isEmpty()) { urlIn.setError(i18n.t("Address")); return; }
            if (choices.isEmpty()) { probe.run(); return; }
            int qPos = Math.max(0, Math.min(qualitySp.getSelectedItemPosition(), choices.size() - 1));
            Video.Choice choice = choices.get(qPos);
            int catPos = Math.max(0, catSp.getSelectedItemPosition());
            Category cat = cats.isEmpty() ? null : cats.get(Math.min(catPos, cats.size() - 1));
            int queuePos = Math.max(0, queueSp.getSelectedItemPosition());
            DownloadQueue q = queues.isEmpty() ? null
                    : queues.get(Math.min(queuePos, queues.size() - 1));
            Map<String, Object> state = baseState(settings, choice);
            state.put("embedSubtitles", embedSubs.isChecked());
            state.put("writeSubtitles", writeSubs.isChecked());
            state.put("subLangs", subLangsIn.getText().toString().trim());
            state.put("autoSubtitles", autoSubs.isChecked());
            state.put("embedThumbnail", embedThumb.isChecked());
            state.put("embedMetadata", embedMeta.isChecked());
            state.put("embedChapters", embedChapters.isChecked());
            int sPos = Math.max(0, Math.min(2, sponsorSp.getSelectedItemPosition()));
            state.put("sponsorblock", new String[]{"off", "mark", "remove"}[sPos]);
            if (partSw.isChecked()) {
                state.put("sectionStart", parseTime(partStart.getText().toString()));
                state.put("sectionEnd", parseTime(partEnd.getText().toString()));
            }
            boolean startNow = v == start;
            Video.Info info = probed[0];
            if (info != null && info.playlist) {
                int added = 0;
                for (int i = 0; i < info.entries.size(); i++) {
                    if (i < entryChecks.size() && !entryChecks.get(i).isChecked())
                        continue;
                    Video.Entry e = info.entries.get(i);
                    Map<String, Object> s = new LinkedHashMap<>(state);
                    s.put("playlistIndex", i + 1);
                    s.put("playlistTitle", info.playlistTitle);
                    if (settings.videoPlaylistFolder())
                        s.put("playlistFolder",
                                Video.sanitize(info.playlistTitle));
                    DownloadItem d = newItem(e.url, e.title, cat, q, settings,
                            cookiesIn, headersIn, s);
                    manager.addVideo(d, startNow);
                    added++;
                }
                Toast.makeText(act, i18n.plural(
                        "{count} downloads added", added),
                        Toast.LENGTH_SHORT).show();
            } else {
                String title = info != null && !info.title.isEmpty()
                        ? info.title : url;
                DownloadItem d = newItem(url, title, cat, q, settings,
                        cookiesIn, headersIn, state);
                if (info != null) d.totalSize = choice.estSize;
                manager.addVideo(d, startNow);
            }
            dialog.dismiss();
        };
        later.setOnClickListener(submit);
        start.setOnClickListener(submit);
        buttons.addView(cancel);
        buttons.addView(Ui.gap(act, 8));
        buttons.addView(later, Ui.weight(1));
        buttons.addView(Ui.gap(act, 8));
        buttons.addView(start, Ui.weight(1));
        LinearLayout outer = Ui.column(act, 0);
        outer.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        outer.addView(buttons, Ui.matchWrap());
        dialog.setView(outer);
        dialog.show();
    }

    private static DownloadItem newItem(String url, String title, Category cat,
                                        DownloadQueue q, Settings settings,
                                        EditText cookiesIn, EditText headersIn,
                                        Map<String, Object> state) {
        DownloadItem d = new DownloadItem();
        d.url = url;
        d.fileName = Video.sanitize(title);
        d.categoryId = cat == null ? "other" : cat.key;
        d.queueId = q == null ? 0 : q.id;
        d.connections = settings.defaultConnections();
        d.cookies = cookiesIn.getText().toString().trim();
        d.headers = headersIn.getText().toString().trim();
        d.protoState = Json.write(state);
        return d;
    }

    private static Map<String, Object> baseState(Settings settings,
                                                 Video.Choice choice) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("choiceId", choice.id);
        s.put("preferredHeight", settings.preferredHeight());
        s.put("preferredCodec", settings.videoPreferredCodec());
        s.put("audioOnly", choice.kind.equals("audio"));
        s.put("container", settings.videoContainer());
        s.put("audioFormat", choice.kind.equals("audio")
                ? choice.audioFormat : settings.videoAudioFormat());
        s.put("mp3BitrateKbps", settings.videoMp3Bitrate());
        s.put("subtitleFormat", settings.videoSubtitleFormat());
        s.put("sponsorCategories", settings.videoSponsorCategories());
        s.put("accelerate", settings.videoAccelerate());
        s.put("fileTemplate", settings.videoFileTemplate());
        s.put("numberPlaylist", settings.videoNumberPlaylist());
        s.put("sectionStart", -1);
        s.put("sectionEnd", -1);
        return s;
    }

    private static void fillDefaultChoices(Activity act, Theme th,
                                           Spinner qualitySp,
                                           List<Video.Choice> choices,
                                           Settings settings) {
        choices.clear();
        int[] heights = {2160, 1440, 1080, 720, 480, 360};
        for (int h : heights) {
            Video.Choice c = new Video.Choice();
            c.id = "v" + h; c.kind = "video"; c.height = h;
            c.label = h + "p"; c.subLabel = settings.videoContainer().toUpperCase(Locale.ROOT);
            choices.add(c);
        }
        for (String f : new String[]{"mp3", "m4a", "opus", "flac"}) {
            Video.Choice c = new Video.Choice();
            c.id = "a-" + f; c.kind = "audio"; c.audioFormat = f;
            c.label = f.toUpperCase(Locale.ROOT);
            c.subLabel = f.toUpperCase(Locale.ROOT);
            choices.add(c);
        }
        List<String> labels = new ArrayList<>();
        for (Video.Choice c : choices) labels.add(c.label + " · " + c.subLabel);
        qualitySp.setAdapter(Ui.adapter(act, th, labels));
        Ui.styleSpinner(act, th, qualitySp);
        int def = Video.defaultChoice(choices, settings.preferredHeight(),
                settings.audioOnlyDefault(), settings.videoAudioFormat());
        if (def >= 0) qualitySp.setSelection(def);
    }

    static YtDlp.Context probeContext(Activity act, Manager manager,
                                      DownloadItem temp) throws Exception {
        YtDlp.Context c = new YtDlp.Context();
        com.sepehr.prism.engine.DownloadEngine.Request req =
                manager.buildRequest(temp, null);
        c.cookies = temp.cookies;
        c.referer = temp.referer;
        c.userAgent = req.userAgent == null ? "" : req.userAgent;
        c.headers = req.headers;
        c.proxy = req.proxy;
        c.ffmpegDir = Tools.nativeDir(act);
        c.jsRuntimePath = Tools.quickJsPath(act);
        if (!temp.cookies.isEmpty()) {
            File cookieFile = File.createTempFile("prism-cookies-", ".txt", act.getCacheDir());
            java.nio.file.Files.write(cookieFile.toPath(),
                    YtDlp.cookieFileContent(temp.url, temp.cookies)
                            .getBytes(StandardCharsets.UTF_8));
            c.cookieFile = cookieFile.getAbsolutePath();
        }
        return c;
    }

    /** "1:23", "1:02:03" or plain seconds -> seconds; -1 when blank. */
    static double parseTime(String text) {
        if (text == null || text.trim().isEmpty()) return -1;
        try {
            double total = 0;
            for (String part : text.trim().split(":"))
                total = total * 60 + Double.parseDouble(part);
            return total;
        } catch (Exception e) { return -1; }
    }

    private static String tail(String s) {
        if (s == null) return "";
        String[] lines = s.trim().split("\n");
        return lines.length == 0 ? "" : lines[lines.length - 1];
    }

    private static TextView label(Activity act, Theme th, String s) {
        TextView t = Ui.text(act, th, s, Theme.TEXT_SM, th.textSecondary, true);
        t.setPadding(0, Ui.dp(act, 12), 0, Ui.dp(act, 4));
        return t;
    }

    private static Switch switchRow(Activity act, Theme th, LinearLayout root,
                                    String label, boolean value) {
        Switch sw = new Switch(act);
        sw.setText(label);
        Ui.styleSwitch(th, sw);
        sw.setChecked(value);
        root.addView(Ui.spacer(act, 6));
        root.addView(sw, Ui.matchWrap());
        return sw;
    }
}
