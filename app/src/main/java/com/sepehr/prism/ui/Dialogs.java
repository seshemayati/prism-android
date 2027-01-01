package com.sepehr.prism.ui;

import com.sepehr.prism.R;

import android.app.*;
import android.content.*;
import android.net.Uri;
import android.text.*;
import android.view.*;
import android.widget.*;
import com.sepehr.prism.core.HuggingFace;
import com.sepehr.prism.data.*;
import com.sepehr.prism.data.Models.*;
import com.sepehr.prism.engine.DownloadEngine;
import com.sepehr.prism.proto.*;
import com.sepehr.prism.engine.Runner;
import com.sepehr.prism.i18n.I18n;
import com.sepehr.prism.service.Manager;
import com.sepehr.prism.util.Format;
import java.util.*;

/** Dialogs mirroring upstream CaptureWindow (Download file), category/queue
 *  editors and CompleteWindow. */
public final class Dialogs {
    private Dialogs() {}

    public interface FolderPicker { void pickFolder(); }

    public static AlertDialog.Builder builder(Context ctx, Theme th) {
        AlertDialog.Builder b = new AlertDialog.Builder(ctx, android.R.style.Theme_DeviceDefault_Dialog_NoActionBar);
        return b;
    }

    private static void styleDialog(AlertDialog d, Theme th) {
        // Lucide icons on the platform dialog buttons (check / x).
        Button pos = d.getButton(AlertDialog.BUTTON_POSITIVE);
        if (pos != null) Ui.setLeadingIcon(pos, R.drawable.ic_check, th.accent);
        Button neg = d.getButton(AlertDialog.BUTTON_NEGATIVE);
        if (neg != null) Ui.setLeadingIcon(neg, R.drawable.ic_x, th.textSecondary);
        if (d.getWindow() != null) {
            d.getWindow().setBackgroundDrawable(th.glass(Theme.R_XL, Ui.density(d.getContext())));
            // Sensible dialog width on phones and tablets alike.
            int screen = d.getContext().getResources()
                    .getDisplayMetrics().widthPixels;
            int width = Math.min((int) (screen * 0.94f),
                    Ui.dp(d.getContext(), 560));
            d.getWindow().setLayout(width,
                    android.view.WindowManager.LayoutParams.WRAP_CONTENT);
        }
    }

    private static TextView label(Context ctx, Theme th, String s) {
        TextView t = Ui.text(ctx, th, s, Theme.TEXT_SM, th.textSecondary, true);
        t.setPadding(0, Ui.dp(ctx, 12), 0, Ui.dp(ctx, 4));
        return t;
    }

    // ------------------------------------------------------- Download file
    public static void addDownload(Activity act, Theme th, String presetUrl,
                                   String username, String password, FolderPicker picker) {
        I18n i18n = I18n.get(act);
        Manager manager = Manager.get(act);
        Settings settings = manager.settings();
        List<Category> cats = manager.db().categories();
        List<DownloadQueue> queues = manager.db().queues();

        ScrollView scroll = new ScrollView(act);
        LinearLayout root = Ui.column(act, 20);
        scroll.addView(root);
        root.addView(Ui.text(act, th, i18n.t("Download file"), Theme.TEXT_LG, th.textPrimary, true));

        root.addView(label(act, th, i18n.t("Address")));
        EditText urlIn = Ui.input(act, th, "https://…");
        Ui.setInputIcon(act, urlIn, th, R.drawable.ic_link);
        urlIn.setInputType(InputType.TYPE_TEXT_VARIATION_URI);
        if (presetUrl != null) urlIn.setText(presetUrl);
        root.addView(urlIn, Ui.matchWrap());
        // Pasting many links at once (IDM part lists) routes to the
        // all-links preview instead of squeezing them into one download.
        final boolean[] routedToAllLinks = {false};
        final AlertDialog[] dialogHolder = {null};
        urlIn.addTextChangedListener(new SimpleWatcher() {
            @Override public void afterTextChanged(Editable s) {
                if (routedToAllLinks[0]) return;
                String text = s.toString();
                if (!text.contains("\n") && !text.contains(" ")) return;
                if (com.sepehr.prism.core.AllLinks.extract(text).size() <= 1)
                    return;
                routedToAllLinks[0] = true;
                urlIn.postDelayed(() -> {
                    if (act.isFinishing() || act.isDestroyed()) return;
                    if (dialogHolder[0] != null && dialogHolder[0].isShowing())
                        dialogHolder[0].dismiss();
                    Intent i = new Intent(act, AllLinksActivity.class);
                    i.putExtra("text", text);
                    act.startActivity(i);
                }, 400);
            }
        });

        TextView probeInfo = Ui.text(act, th, "", Theme.TEXT_SM, th.textTertiary, false);
        Ui.setLeadingIcon(probeInfo, R.drawable.ic_info, th.textTertiary, 16);
        root.addView(probeInfo);

        // Phase 3 quality picker (HLS variants / DASH representations),
        // shown when the probe finds a stream.
        final String[] detectedKind = {""};
        final int[] variantIndex = {-1};
        final String[] videoRepId = {""};
        final String[] audioRepId = {""};
        final boolean[] audioSeparate = {false};
        final boolean[] audioOnlyPick = {false};
        TextView qualityLabel = label(act, th, i18n.t("Quality"));
        qualityLabel.setVisibility(View.GONE);
        root.addView(qualityLabel);
        Spinner qualitySp = new Spinner(act);
        qualitySp.setVisibility(View.GONE);
        root.addView(qualitySp, Ui.matchWrap());
        TextView audioLabel = label(act, th, i18n.t("Audio"));
        audioLabel.setVisibility(View.GONE);
        root.addView(audioLabel);
        Spinner audioSp = new Spinner(act);
        audioSp.setVisibility(View.GONE);
        root.addView(audioSp, Ui.matchWrap());

        root.addView(label(act, th, i18n.t("File name")));
        EditText nameIn = Ui.input(act, th, i18n.t("File name"));
        root.addView(nameIn, Ui.matchWrap());

        root.addView(label(act, th, i18n.t("Save to")));
        TextView saveTo = Ui.text(act, th, saveToLabel(act, settings, i18n), Theme.TEXT_MD, th.textPrimary, false);
        LinearLayout saveRow = Ui.row(act);
        saveRow.addView(saveTo, Ui.weight(1));
        Button browse = Ui.ghostButton(act, th, i18n.t("Browse…"), R.drawable.ic_folder_open);
        browse.setOnClickListener(v -> { if (picker != null) picker.pickFolder(); });
        saveRow.addView(browse);
        root.addView(saveRow, Ui.matchWrap());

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

        root.addView(label(act, th, i18n.t("Connections")));
        LinearLayout connRow = Ui.row(act);
        Button minus = Ui.iconButton(act, th, R.drawable.ic_minus, i18n.t("Connections"));
        TextView connVal = Ui.text(act, th, String.valueOf(settings.defaultConnections()),
                Theme.TEXT_MD, th.textPrimary, true);
        connVal.setGravity(Gravity.CENTER);
        Button plus = Ui.iconButton(act, th, R.drawable.ic_plus, i18n.t("Connections"));
        final int[] conns = {settings.defaultConnections()};
        minus.setOnClickListener(v -> { conns[0] = Math.max(1, conns[0] - 1); connVal.setText(String.valueOf(conns[0])); });
        plus.setOnClickListener(v -> { conns[0] = Math.min(settings.maxConnections(), conns[0] + 1); connVal.setText(String.valueOf(conns[0])); });
        connRow.addView(minus); connRow.addView(connVal, Ui.weight(1)); connRow.addView(plus);
        root.addView(connRow, Ui.matchWrap());

        root.addView(label(act, th, i18n.t("Description")));
        EditText descIn = Ui.input(act, th, i18n.t("Optional note shown in the list"));
        root.addView(descIn, Ui.matchWrap());

        Switch openSw = new Switch(act);
        openSw.setText(i18n.t("Open when finished"));
        Ui.styleSwitch(th, openSw);
        openSw.setChecked(settings.openWhenFinished());
        root.addView(Ui.spacer(act, 8));
        root.addView(openSw, Ui.matchWrap());

        // Phase 2 advanced section: auth / referer / UA / cookies / headers /
        // mirrors / checksum / per-download proxy (upstream Properties +
        // Add URL auth; proxy mirrors Settings > Connection).
        Advanced adv = new Advanced(act, th, i18n, root, username, password);

        // Live probe like upstream capture dialog: size, resumable, free space.
        final boolean[] nameEdited = {false};
        nameIn.addTextChangedListener(new SimpleWatcher() {
            @Override public void afterTextChanged(Editable s) { nameEdited[0] = true; }
        });
        final int[] probeGen = {0};
        Runnable probe = () -> {
            String url = urlIn.getText().toString().trim();
            if (url.isEmpty()) return;
            HuggingFace.Link hfProbe = HuggingFace.parse(url,
                    settings.hfEndpoint());
            if (hfProbe != null && hfProbe.isRepo()) {
                probeInfo.setText(i18n.t(
                        "Hugging Face model — Start opens Download a model"));
                return;
            }
            String kind = Proto.kindOf(url);
            final int gen = ++probeGen[0];
            probeInfo.setText(i18n.t("Checking…"));
            new Thread(() -> {
                try {
                    DownloadItem temp = new DownloadItem();
                    temp.url = url;
                    temp.username = username == null ? "" : username;
                    if (password != null && !password.isEmpty())
                        temp.passwordEnc = SecretBox.encrypt(password);
                    if (kind.equals("torrent")) {
                        act.runOnUiThread(() -> {
                            if (gen != probeGen[0] || act.isFinishing() || act.isDestroyed()
                                    || (dialogHolder[0] != null && !dialogHolder[0].isShowing())) return;
                            probeInfo.setText(
                                    i18n.t("Torrent — you will choose the files next."));
                        });
                        return;
                    }
                    if (kind.equals("ftp")) {
                        Ftp.SocketChannelFactory factory =
                                new Ftp.SocketChannelFactory();
                        factory.proxy = manager.fetcherFor(temp).proxy;
                        Ftp.Probe p = Ftp.probe(factory, url, username, password);
                        act.runOnUiThread(() -> {
                            if (gen != probeGen[0] || act.isFinishing() || act.isDestroyed()
                                    || (dialogHolder[0] != null && !dialogHolder[0].isShowing())) return;
                            detectedKind[0] = "ftp";
                            probeInfo.setText(Format.bytes(p.size) + " · "
                                    + i18n.t(p.resumable ? "Resumable" : "Not resumable")
                                    + (p.tls ? " · FTPS" : " · FTP"));
                            if (!nameEdited[0]) nameIn.setText(p.fileName);
                        });
                        return;
                    }
                    if (kind.equals("hls")) {
                        Hls.Probe p = Hls.probe(manager.fetcherFor(temp), url);
                        act.runOnUiThread(() -> {
                            if (gen != probeGen[0] || act.isFinishing() || act.isDestroyed()
                                    || (dialogHolder[0] != null && !dialogHolder[0].isShowing())) return;
                            detectedKind[0] = "hls";
                            if (p.master && p.masterPlaylist != null && !p.masterPlaylist.variants.isEmpty()) {
                                List<String> labels = new ArrayList<>();
                                final List<Integer> indexes = new ArrayList<>();
                                for (int i = 0; i < p.masterPlaylist.variants.size(); i++) {
                                    labels.add(p.masterPlaylist.variants.get(i).label());
                                    indexes.add(i);
                                }
                                for (Hls.Rendition r : p.masterPlaylist.renditions) {
                                    if (r.type.equals("AUDIO") && r.uri != null) {
                                        labels.add(i18n.t("Audio only") + " · " + r.name);
                                        indexes.add(-2);
                                    }
                                }
                                qualitySp.setAdapter(Ui.adapter(act, th, labels));
                                Ui.styleSpinner(act, th, qualitySp);
                                qualityLabel.setVisibility(View.VISIBLE);
                                qualitySp.setVisibility(View.VISIBLE);
                                int best = Math.max(0, Math.min(p.masterPlaylist.variants.size() - 1,
                                        Hls.chooseVariant(p.masterPlaylist.variants, settings.preferredHeight())));
                                qualitySp.setSelection(best);
                                variantIndex[0] = best;
                                qualitySp.setOnItemSelectedListener(
                                        new AdapterView.OnItemSelectedListener() {
                                    @Override public void onItemSelected(
                                            AdapterView<?> parent, View view,
                                            int position, long id) {
                                        if (position < 0 || position >= indexes.size()) return;
                                        int idx = indexes.get(position);
                                        audioOnlyPick[0] = idx == -2;
                                        variantIndex[0] = idx >= 0 ? idx : -1;
                                        if (idx >= 0 && idx < p.masterPlaylist.variants.size()) {
                                            Hls.Rendition audio = Hls.chooseAudio(
                                                    p.masterPlaylist,
                                                    p.masterPlaylist.variants.get(idx));
                                            audioSeparate[0] = audio != null;
                                        }
                                    }
                                    @Override public void onNothingSelected(
                                            AdapterView<?> parent) {}
                                });
                                Hls.Rendition audio = Hls.chooseAudio(
                                        p.masterPlaylist,
                                        p.masterPlaylist.variants.get(best));
                                audioSeparate[0] = audio != null;
                                probeInfo.setText(i18n.t("Stream") + " · "
                                        + p.masterPlaylist.variants.size() + " "
                                        + i18n.t("Quality"));
                            } else {
                                probeInfo.setText((p.live ? i18n.t("Live stream")
                                        : Format.duration((long) p.durationSeconds))
                                        + (p.fmp4 ? " · fMP4" : " · MPEG-TS"));
                            }
                            if (!nameEdited[0]) {
                                String name = DownloadEngine.fileNameFrom(null, url);
                                nameIn.setText(streamName(name,
                                        p.fmp4 ? ".mp4" : ".ts"));
                            }
                        });
                        return;
                    }
                    if (kind.equals("dash")) {
                        Dash.Mpd mpd = Dash.probe(manager.fetcherFor(temp), url);
                        act.runOnUiThread(() -> {
                            if (gen != probeGen[0] || act.isFinishing() || act.isDestroyed()
                                    || (dialogHolder[0] != null && !dialogHolder[0].isShowing())) return;
                            detectedKind[0] = "dash";
                            List<Dash.Representation> videos = mpd.videoReps();
                            List<Dash.Representation> audios = mpd.audioReps();
                            List<String> labels = new ArrayList<>();
                            for (Dash.Representation r : videos) labels.add(r.label());
                            labels.add(i18n.t("Audio only"));
                            qualitySp.setAdapter(Ui.adapter(act, th, labels));
                            Ui.styleSpinner(act, th, qualitySp);
                            qualityLabel.setVisibility(View.VISIBLE);
                            qualitySp.setVisibility(View.VISIBLE);
                            Dash.Representation best = videos.isEmpty() ? null
                                    : Dash.choose(videos, settings.preferredHeight());
                            if (best != null) {
                                int bestIdx = videos.indexOf(best);
                                if (bestIdx >= 0) qualitySp.setSelection(bestIdx);
                                videoRepId[0] = best.id;
                            }
                            qualitySp.setOnItemSelectedListener(
                                    new AdapterView.OnItemSelectedListener() {
                                @Override public void onItemSelected(
                                        AdapterView<?> parent, View view,
                                        int position, long id) {
                                    if (position < 0) return;
                                    audioOnlyPick[0] = position >= videos.size();
                                    if (!audioOnlyPick[0])
                                        videoRepId[0] = videos.get(position).id;
                                }
                                @Override public void onNothingSelected(
                                        AdapterView<?> parent) {}
                            });
                            if (!audios.isEmpty()) {
                                List<String> audioLabels = new ArrayList<>();
                                for (Dash.Representation r : audios)
                                    audioLabels.add(r.label());
                                audioSp.setAdapter(Ui.adapter(act, th, audioLabels));
                                Ui.styleSpinner(act, th, audioSp);
                                audioLabel.setVisibility(View.VISIBLE);
                                audioSp.setVisibility(View.VISIBLE);
                                audioRepId[0] = audios.get(0).id;
                                audioSeparate[0] = true;
                                audioSp.setOnItemSelectedListener(
                                        new AdapterView.OnItemSelectedListener() {
                                    @Override public void onItemSelected(
                                            AdapterView<?> parent, View view,
                                            int position, long id) {
                                        if (position >= 0 && position < audios.size())
                                            audioRepId[0] = audios.get(position).id;
                                    }
                                    @Override public void onNothingSelected(
                                            AdapterView<?> parent) {}
                                });
                            }
                            probeInfo.setText((mpd.dynamic
                                    ? i18n.t("Live stream")
                                    : Format.duration((long) mpd.durationSeconds))
                                    + " · DASH");
                            if (!nameEdited[0]) {
                                String name = DownloadEngine.fileNameFrom(null, url);
                                nameIn.setText(streamName(name, ".mp4"));
                            }
                        });
                        return;
                    }
                    if (!url.startsWith("http")) return;
                    DownloadEngine.Request req = new DownloadEngine.Request();
                    req.url = url; req.username = username; req.password = password;
                    DownloadEngine engine = new DownloadEngine(req, null, null);
                    DownloadEngine.ProbeInfo p = engine.probeOnly();
                    String streamKind = Proto.kindOfContentType(p.mimeType);
                    if (streamKind != null && !streamKind.equals("torrent")) {
                        // Extensionless stream URL: re-probe as HLS/DASH by
                        // rewriting the kind and running the stream branch.
                        act.runOnUiThread(() -> {
                            if (gen != probeGen[0] || act.isFinishing() || act.isDestroyed()
                                    || (dialogHolder[0] != null && !dialogHolder[0].isShowing())) return;
                            detectedKind[0] = streamKind;
                            probeInfo.setText(i18n.t("Stream") + " · "
                                    + streamKind.toUpperCase(Locale.ROOT));
                        });
                        return;
                    }
                    act.runOnUiThread(() -> {
                        if (gen != probeGen[0] || act.isFinishing() || act.isDestroyed()
                                || (dialogHolder[0] != null && !dialogHolder[0].isShowing())) return;
                        long free = Storage.freeSpace();
                        probeInfo.setText(Format.bytes(p.totalSize) + " · "
                                + i18n.t(p.resumable ? "Resumable" : "Not resumable")
                                + (free > 0 ? " · " + Format.bytes(free) + " free" : ""));
                        if (!nameEdited[0] && p.fileName != null) {
                            nameEdited[0] = false;
                            nameIn.setText(p.fileName);
                            nameEdited[0] = false;
                        }
                        String catKey = Models.classify(cats, nameIn.getText().toString());
                        for (int i = 0; i < cats.size(); i++)
                            if (cats.get(i).key.equals(catKey)) catSp.setSelection(i);
                    });
                } catch (Exception e) {
                    act.runOnUiThread(() -> {
                        if (gen != probeGen[0] || act.isFinishing() || act.isDestroyed()
                                || (dialogHolder[0] != null && !dialogHolder[0].isShowing())) return;
                        probeInfo.setText(String.valueOf(e.getMessage()));
                    });
                }
            }).start();
        };
        urlIn.setOnFocusChangeListener((v, has) -> { if (!has) probe.run(); });
        if (presetUrl != null && !presetUrl.isEmpty()) probe.run();

        AlertDialog dialog = builder(act, th).setView(scroll).create();
        dialogHolder[0] = dialog;
        LinearLayout buttons = Ui.row(act);
        buttons.setPadding(Ui.dp(act, 20), Ui.dp(act, 8), Ui.dp(act, 20), Ui.dp(act, 16));
        Button cancel = Ui.ghostButton(act, th, i18n.t("Cancel"), R.drawable.ic_x);
        cancel.setOnClickListener(v -> dialog.dismiss());
        Button later = Ui.ghostButton(act, th, i18n.t("Later"), R.drawable.ic_clock);
        Button start = Ui.primaryButton(act, th, i18n.t("Start download"), R.drawable.ic_download);
        View.OnClickListener submit = v -> {
            String url = urlIn.getText().toString().trim();
            if (url.isEmpty()) { urlIn.setError(i18n.t("Address")); return; }
            if (com.sepehr.prism.core.AllLinks.extract(url).size() > 1) {
                dialog.dismiss();
                Intent i = new Intent(act, AllLinksActivity.class);
                i.putExtra("text", url);
                act.startActivity(i);
                return;
            }
            HuggingFace.Link hf = HuggingFace.parse(url,
                    settings.hfEndpoint());
            if (hf != null && hf.isRepo()) {
                dialog.dismiss();
                Intent model = new Intent(act, ModelActivity.class);
                model.putExtra("source", url);
                act.startActivity(model);
                return;
            }
            if (hf != null && hf.filePageUrl != null)
                url = hf.filePageUrl;
            // Reject garbage instead of creating a download that fails later.
            if (!url.matches("(?i)^(https?|ftps?)://\\S+") && !url.startsWith("magnet:")) {
                urlIn.setError(i18n.t("Address"));
                return;
            }
            if (Proto.kindOf(url).equals("torrent")) {
                dialog.dismiss();
                addTorrent(act, th, url, null, picker);
                return;
            }
            String name = nameIn.getText().toString().trim();
            if (name.isEmpty()) name = DownloadEngine.fileNameFrom(null, url);
            String kind = detectedKind[0].isEmpty()
                    ? Proto.kindOf(url) : detectedKind[0];
            if (kind.equals("hls")) name = streamName(name, ".ts");
            if (kind.equals("dash")) name = streamName(name, ".mp4");
            final String finalName = name;
            final String finalUrl = url;
            int catPos = catSp.getSelectedItemPosition();
            Category cat = cats.isEmpty() ? null : cats.get(catPos >= 0 && catPos < cats.size() ? catPos : 0);
            int qPos = queueSp.getSelectedItemPosition();
            DownloadQueue q = queues.isEmpty() ? null : queues.get(qPos >= 0 && qPos < queues.size() ? qPos : 0);
            Runnable doAdd = () -> {
                DownloadItem d = new DownloadItem();
                d.url = finalUrl; d.fileName = finalName; d.categoryId = cat == null ? "other" : cat.key;
                d.kind = kind;
                Map<String, String> protoState = new LinkedHashMap<>();
                protoState.put("variantIndex", String.valueOf(variantIndex[0]));
                protoState.put("videoRepId", videoRepId[0]);
                protoState.put("audioRepId", audioRepId[0]);
                protoState.put("audioSeparate", audioSeparate[0] ? "1" : "0");
                protoState.put("audioOnly", audioOnlyPick[0] ? "1" : "0");
                d.protoState = Proto.encodeState(protoState);
                d.queueId = q == null ? 0 : q.id; d.connections = conns[0];
                d.description = descIn.getText().toString();
                d.openWhenFinished = openSw.isChecked();
                adv.applyTo(d);
                manager.addFull(d, v == start);
                dialog.dismiss();
            };
            // Conflict handling (upstream conflict=ask/rename/overwrite)
            if (cat != null && settings.conflict().equals("ask") && existsAlready(act, settings, cat, name)) {
                confirmConflict(act, th, i18n, name, doAdd);
                return;
            }
            doAdd.run();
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
        styleDialog(dialog, th);
    }


    static String streamName(String name, String extension) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".m3u8") || lower.endsWith(".m3u")
                || lower.endsWith(".mpd")) {
            name = name.substring(0, name.lastIndexOf('.'));
        }
        if (name.isEmpty()) name = "stream";
        if (!name.toLowerCase(Locale.ROOT).endsWith(extension))
            name = name + extension;
        return name;
    }

    // ------------------------------------------------------- Add torrent
    /** Upstream TorrentWindow: name, info hash, file tree with selection
     *  and priority, category, Start/Later. Magnet metadata is fetched
     *  from peers first ("Fetching from peers…"). */
    public static void addTorrent(Activity act, Theme th, String magnetUri,
                                  byte[] torrentBytes, FolderPicker picker) {
        I18n i18n = I18n.get(act);
        Manager manager = Manager.get(act);
        List<Category> cats = manager.db().categories();
        List<DownloadQueue> queues = manager.db().queues();

        ScrollView scroll = new ScrollView(act);
        LinearLayout root = Ui.column(act, 20);
        scroll.addView(root);
        root.addView(Ui.text(act, th, i18n.t("Add torrent"),
                Theme.TEXT_LG, th.textPrimary, true));
        TextView status = Ui.text(act, th,
                torrentBytes != null ? "" : i18n.t("Fetching from peers…"),
                Theme.TEXT_SM, th.textSecondary, false);
        root.addView(status, Ui.matchWrap());
        LinearLayout filesRoot = Ui.column(act, 0);
        root.addView(filesRoot, Ui.matchWrap());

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

        AlertDialog dialog = builder(act, th).setView(scroll).create();
        final Torrent.Meta[] metaHolder = {null};
        final int[][] prioritiesHolder = {null};
        final Runner[] fetchHolder = {null};

        Runnable showFiles = () -> {
            Torrent.Meta meta = metaHolder[0];
            if (meta == null) return;
            int[] priorities = new int[meta.files.size()];
            Arrays.fill(priorities, 1);
            prioritiesHolder[0] = priorities;
            status.setText(meta.name + "\n" + i18n.t("Info hash") + ": "
                    + meta.infoHashHex() + "\n" + meta.files.size() + " "
                    + i18n.t("Files") + " · " + Format.bytes(meta.totalSize));
            filesRoot.removeAllViews();
            for (Torrent.FileEntry file : meta.files) {
                LinearLayout row = Ui.row(act);
                CheckBox check = Ui.checkBox(act);
                check.setChecked(true);
                check.setOnCheckedChangeListener((button, checked) ->
                        priorities[file.index] = checked ? 1 : 0);
                row.addView(check);
                TextView name = Ui.text(act, th,
                        file.path + "  ·  " + Format.bytes(file.length),
                        Theme.TEXT_SM, th.textPrimary, false);
                row.addView(name, Ui.weight(1));
                Button priority = Ui.ghostButton(act, th, i18n.t("Normal"), R.drawable.ic_flag);
                priority.setOnClickListener(v -> {
                    if (priorities[file.index] == 2) {
                        priorities[file.index] = 1;
                        priority.setText(i18n.t("Normal"));
                    } else {
                        priorities[file.index] = 2;
                        priority.setText(i18n.t("High"));
                        check.setChecked(true);
                    }
                });
                row.addView(priority);
                filesRoot.addView(row, Ui.matchWrap());
            }
            String catKey = Models.classify(cats,
                    meta.files.isEmpty() ? meta.name : meta.files.get(0).path);
            for (int i = 0; i < cats.size(); i++)
                if (cats.get(i).key.equals(catKey)) catSp.setSelection(i);
        };

        if (torrentBytes != null) {
            try {
                metaHolder[0] = Torrent.parse(torrentBytes);
                showFiles.run();
            } catch (Exception e) {
                status.setText(i18n.t("Couldn’t read the torrent") + ": "
                        + e.getMessage());
            }
        } else {
            fetchHolder[0] = manager.fetchTorrentMetadata(magnetUri,
                    (meta, error) -> act.runOnUiThread(() -> {
                        if (act.isFinishing() || act.isDestroyed() || !dialog.isShowing()) return;
                        if (meta != null) {
                            metaHolder[0] = meta;
                            showFiles.run();
                        } else {
                            status.setText(i18n.t("Could not add the torrent")
                                    + ": " + error);
                        }
                    }));
        }
        dialog.setOnDismissListener(d -> {
            if (fetchHolder[0] != null) fetchHolder[0].cancel();
        });

        LinearLayout buttons = Ui.row(act);
        buttons.setPadding(Ui.dp(act, 20), Ui.dp(act, 8), Ui.dp(act, 20), Ui.dp(act, 16));
        Button cancel = Ui.ghostButton(act, th, i18n.t("Cancel"), R.drawable.ic_x);
        cancel.setOnClickListener(v -> dialog.dismiss());
        Button later = Ui.ghostButton(act, th, i18n.t("Later"), R.drawable.ic_clock);
        Button start = Ui.primaryButton(act, th, i18n.t("Start download"), R.drawable.ic_download);
        View.OnClickListener submit = v -> {
            int catPos = catSp.getSelectedItemPosition();
            String catKey = cats.isEmpty() ? "other"
                    : cats.get(catPos >= 0 && catPos < cats.size() ? catPos : 0).key;
            int qPos = queueSp.getSelectedItemPosition();
            DownloadQueue q = queues.isEmpty() ? null
                    : queues.get(qPos >= 0 && qPos < queues.size() ? qPos : 0);
            try {
                if (torrentBytes != null) {
                    manager.addTorrentBytes(torrentBytes, prioritiesHolder[0],
                            catKey, q == null ? 0 : q.id, v == start);
                } else {
                    manager.addMagnet(magnetUri, prioritiesHolder[0],
                            catKey, q == null ? 0 : q.id, v == start);
                }
                dialog.dismiss();
            } catch (Exception e) {
                status.setText(i18n.t("Could not add the torrent") + ": "
                        + e.getMessage());
            }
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
        styleDialog(dialog, th);
    }

    /** Choose files for an existing torrent (details / item menu). */
    public static void chooseTorrentFiles(Activity act, Theme th,
                                          DownloadItem item, Runnable done) {
        I18n i18n = I18n.get(act);
        Manager manager = Manager.get(act);
        Torrent.Meta meta = manager.torrentMeta(item);
        if (meta == null) {
            Toast.makeText(act, i18n.t("Fetching from peers…"),
                    Toast.LENGTH_SHORT).show();
            return;
        }
        Map<String, String> state = Proto.decodeState(item.protoState);
        int[] priorities = new int[meta.files.size()];
        Arrays.fill(priorities, 1);
        String saved = state.getOrDefault("priorities", "");
        if (!saved.isEmpty()) {
            String[] parts = saved.split(",");
            for (int i = 0; i < Math.min(parts.length, priorities.length); i++)
                try { priorities[i] = Integer.parseInt(parts[i]); }
                catch (Exception ignored) {}
        }
        ScrollView scroll = new ScrollView(act);
        LinearLayout root = Ui.column(act, 20);
        scroll.addView(root);
        root.addView(Ui.text(act, th, i18n.t("Choose files"),
                Theme.TEXT_LG, th.textPrimary, true));
        for (Torrent.FileEntry file : meta.files) {
            LinearLayout row = Ui.row(act);
            CheckBox check = Ui.checkBox(act);
            check.setChecked(priorities[file.index] > 0);
            check.setOnCheckedChangeListener((button, checked) ->
                    priorities[file.index] = checked ? 1 : 0);
            row.addView(check);
            row.addView(Ui.text(act, th,
                    file.path + "  ·  " + Format.bytes(file.length),
                    Theme.TEXT_SM, th.textPrimary, false), Ui.weight(1));
            Button priority = Ui.ghostButton(act, th,
                    i18n.t(priorities[file.index] == 2 ? "High" : "Normal"),
                    R.drawable.ic_flag);
            priority.setOnClickListener(v -> {
                if (priorities[file.index] == 2) {
                    priorities[file.index] = 1;
                    priority.setText(i18n.t("Normal"));
                } else {
                    priorities[file.index] = 2;
                    priority.setText(i18n.t("High"));
                    check.setChecked(true);
                }
            });
            row.addView(priority);
            root.addView(row, Ui.matchWrap());
        }
        AlertDialog dialog = builder(act, th).setView(scroll)
                .setPositiveButton(i18n.t("Save"), (d, w) -> {
                    manager.setTorrentPriorities(item.id, priorities);
                    if (done != null) done.run();
                })
                .setNegativeButton(i18n.t("Cancel"), null)
                .create();
        dialog.show();
        styleDialog(dialog, th);
    }

    private static String saveToLabel(Context ctx, Settings s, I18n i18n) {
        if (!s.customFolderUri().isEmpty())
            return s.customFolderName().isEmpty() ? i18n.t("Custom folder") : s.customFolderName();
        return "Download/Prism";
    }

    private static boolean existsAlready(Context ctx, Settings s, Category cat, String name) {
        if (!s.customFolderUri().isEmpty()) return false; // SAF check happens at create
        String folder = s.useCategoryFolders() ? Storage.categoryFolderName(cat.name) : "";
        String rel = "Download/Prism" + (folder.isEmpty() ? "" : "/" + folder);
        return Storage.mediaStoreExists(ctx, rel, name);
    }

    private static void confirmConflict(Activity act, Theme th, I18n i18n, String name, Runnable onOverwrite) {
        AlertDialog d = builder(act, th)
                .setTitle(i18n.t("When a file exists"))
                .setMessage(i18n.t("A file with this name already exists.") + "\n" + name)
                .setPositiveButton(i18n.t("Overwrite"), (dlg, w) -> onOverwrite.run())
                .setNegativeButton(i18n.t("Cancel"), null)
                .create();
        d.show(); styleDialog(d, th);
    }

    // ------------------------------------------------------------ category
    public static void editCategory(Activity act, Theme th, Category existing, Runnable done) {
        I18n i18n = I18n.get(act);
        Manager manager = Manager.get(act);
        LinearLayout root = Ui.column(act, 20);
        root.addView(Ui.text(act, th, i18n.t(existing == null ? "New category" : "Edit category…"),
                Theme.TEXT_LG, th.textPrimary, true));
        root.addView(label(act, th, i18n.t("Name")));
        EditText nameIn = Ui.input(act, th, i18n.t("Name"));
        if (existing != null) nameIn.setText(existing.name);
        root.addView(nameIn, Ui.matchWrap());
        root.addView(label(act, th, i18n.t("Extensions")));
        EditText extIn = Ui.input(act, th, "mp4, mkv, webm");
        if (existing != null) extIn.setText(existing.extensions);
        root.addView(extIn, Ui.matchWrap());
        AlertDialog d = builder(act, th).setView(root)
                .setPositiveButton(i18n.t("Save"), (dlg, w) -> {
                    String name = nameIn.getText().toString().trim();
                    if (name.isEmpty()) return;
                    if (existing == null) {
                        Category c = new Category();
                        c.key = "custom-" + System.currentTimeMillis();
                        c.name = name; c.icon = "cat-other";
                        c.extensions = extIn.getText().toString();
                        c.builtin = false;
                        c.position = manager.db().categories().size();
                        manager.db().insertCategory(c);
                    } else {
                        existing.name = name;
                        existing.extensions = extIn.getText().toString();
                        manager.db().updateCategory(existing);
                    }
                    done.run();
                })
                .setNegativeButton(i18n.t("Cancel"), null).create();
        d.show(); styleDialog(d, th);
    }

    // ---------------------------------------------------------------- queue
    public static void editQueue(Activity act, Theme th, DownloadQueue existing, Runnable done) {
        I18n i18n = I18n.get(act);
        Manager manager = Manager.get(act);
        LinearLayout root = Ui.column(act, 20);
        root.addView(Ui.text(act, th, i18n.t(existing == null ? "New queue" : "Edit queue"),
                Theme.TEXT_LG, th.textPrimary, true));
        root.addView(label(act, th, i18n.t("Name")));
        EditText nameIn = Ui.input(act, th, i18n.t("Name"));
        if (existing != null) nameIn.setText(existing.name);
        root.addView(nameIn, Ui.matchWrap());
        root.addView(label(act, th, i18n.t("Max concurrent") + " (0 = " + i18n.t("Unlimited") + ")"));
        EditText maxIn = Ui.input(act, th, "0");
        maxIn.setInputType(InputType.TYPE_CLASS_NUMBER);
        if (existing != null) maxIn.setText(String.valueOf(existing.maxConcurrent));
        root.addView(maxIn, Ui.matchWrap());
        root.addView(label(act, th, i18n.t("Speed limit") + " (KB/s, 0 = " + i18n.t("Unlimited") + ")"));
        EditText speedIn = Ui.input(act, th, "0");
        speedIn.setInputType(InputType.TYPE_CLASS_NUMBER);
        if (existing != null) speedIn.setText(String.valueOf(existing.speedLimit / 1024));
        root.addView(speedIn, Ui.matchWrap());
        AlertDialog d = builder(act, th).setView(root)
                .setPositiveButton(i18n.t("Save"), (dlg, w) -> {
                    String name = nameIn.getText().toString().trim();
                    if (name.isEmpty()) return;
                    DownloadQueue q = existing == null ? new DownloadQueue() : existing;
                    q.name = name;
                    q.maxConcurrent = parseInt(maxIn.getText().toString());
                    q.speedLimit = parseInt(speedIn.getText().toString()) * 1024L;
                    if (existing == null) {
                        q.position = manager.db().queues().size();
                        q.running = true;
                        manager.db().insertQueue(q);
                    } else manager.db().updateQueue(q);
                    manager.pump();
                    done.run();
                })
                .setNegativeButton(i18n.t("Cancel"), null).create();
        d.show(); styleDialog(d, th);
    }

    static int parseInt(String s) {
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return 0; }
    }

    /** Advanced per-download fields shared by add/edit dialogs. */
    static final class Advanced {
        final EditText userIn, passIn, refererIn, uaIn, cookiesIn, headersIn,
                mirrorsIn, checksumIn, proxyHostIn, proxyPortIn, proxyUserIn, proxyPassIn;
        final Spinner authSp, proxySp;
        static final String[] AUTH_MODES = {"auto", "basic", "digest", "ntlm"};
        static final String[] PROXY_MODES = {"", "none", "system", "http", "https", "socks5"};

        Advanced(Activity act, Theme th, I18n i18n, LinearLayout root,
                 String presetUser, String presetPass) {
            root.addView(label(act, th, i18n.t("Use a user name and password")));
            LinearLayout authRow = Ui.row(act);
            userIn = Ui.input(act, th, i18n.t("User name"));
            if (presetUser != null) userIn.setText(presetUser);
            passIn = Ui.input(act, th, i18n.t("Password"));
            passIn.setInputType(InputType.TYPE_CLASS_TEXT
                    | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            if (presetPass != null) passIn.setText(presetPass);
            authRow.addView(userIn, Ui.weight(1));
            authRow.addView(Ui.gap(act, 8));
            authRow.addView(passIn, Ui.weight(1));
            root.addView(authRow, Ui.matchWrap());
            root.addView(label(act, th, i18n.t("Authentication")));
            authSp = new Spinner(act);
            authSp.setAdapter(Ui.adapter(act, th, Arrays.asList(
                    i18n.t("Automatic"), "Basic", "Digest", "NTLM")));
            Ui.styleSpinner(act, th, authSp);
            root.addView(authSp, Ui.matchWrap());

            root.addView(label(act, th, i18n.t("Referer")));
            refererIn = Ui.input(act, th, "https://…");
            root.addView(refererIn, Ui.matchWrap());
            root.addView(label(act, th, i18n.t("User-Agent")));
            uaIn = Ui.input(act, th, i18n.t("Default"));
            root.addView(uaIn, Ui.matchWrap());
            root.addView(label(act, th, i18n.t("Cookies")));
            cookiesIn = Ui.input(act, th, "name=value; …");
            root.addView(cookiesIn, Ui.matchWrap());
            root.addView(label(act, th, i18n.t("Custom headers")));
            headersIn = Ui.input(act, th, "X-Header: value");
            headersIn.setMinLines(2);
            root.addView(headersIn, Ui.matchWrap());
            root.addView(label(act, th, i18n.t("Mirrors")));
            mirrorsIn = Ui.input(act, th, i18n.t("One address per line"));
            mirrorsIn.setMinLines(2);
            root.addView(mirrorsIn, Ui.matchWrap());
            root.addView(label(act, th, i18n.t("Checksum")));
            checksumIn = Ui.input(act, th, "sha256:…");
            root.addView(checksumIn, Ui.matchWrap());

            root.addView(label(act, th, i18n.t("Proxy")));
            proxySp = new Spinner(act);
            proxySp.setAdapter(Ui.adapter(act, th, Arrays.asList(
                    i18n.t("Use global setting"), i18n.t("No proxy"),
                    i18n.t("System proxy"), "HTTP", "HTTPS", "SOCKS5")));
            Ui.styleSpinner(act, th, proxySp);
            root.addView(proxySp, Ui.matchWrap());
            LinearLayout proxyRow = Ui.row(act);
            proxyHostIn = Ui.input(act, th, i18n.t("Proxy host"));
            proxyPortIn = Ui.input(act, th, i18n.t("Port"));
            proxyPortIn.setInputType(InputType.TYPE_CLASS_NUMBER);
            proxyRow.addView(proxyHostIn, Ui.weight(2));
            proxyRow.addView(Ui.gap(act, 8));
            proxyRow.addView(proxyPortIn, Ui.weight(1));
            root.addView(proxyRow, Ui.matchWrap());
            LinearLayout proxyAuth = Ui.row(act);
            proxyUserIn = Ui.input(act, th, i18n.t("User name"));
            proxyPassIn = Ui.input(act, th, i18n.t("Password"));
            proxyPassIn.setInputType(InputType.TYPE_CLASS_TEXT
                    | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            proxyAuth.addView(proxyUserIn, Ui.weight(1));
            proxyAuth.addView(Ui.gap(act, 8));
            proxyAuth.addView(proxyPassIn, Ui.weight(1));
            root.addView(proxyAuth, Ui.matchWrap());
        }

        void loadFrom(DownloadItem d) {
            userIn.setText(d.username);
            // password stays blank = unchanged (upstream Properties)
            authSp.setSelection(Math.max(0, Arrays.asList(AUTH_MODES).indexOf(d.authMode)));
            refererIn.setText(d.referer);
            uaIn.setText(d.userAgent);
            cookiesIn.setText(d.cookies);
            headersIn.setText(d.headers);
            mirrorsIn.setText(d.mirrors);
            checksumIn.setText(d.checksum);
            proxySp.setSelection(Math.max(0, Arrays.asList(PROXY_MODES).indexOf(d.proxyMode)));
            proxyHostIn.setText(d.proxyHost);
            if (d.proxyPort > 0) proxyPortIn.setText(String.valueOf(d.proxyPort));
            proxyUserIn.setText(d.proxyUsername);
        }

        void applyTo(DownloadItem d) {
            d.username = userIn.getText().toString().trim();
            String pass = passIn.getText().toString();
            if (!pass.isEmpty() || d.passwordEnc.isEmpty())
                d.passwordEnc = SecretBox.encrypt(pass);
            int authPos = authSp.getSelectedItemPosition();
            d.authMode = AUTH_MODES[authPos >= 0 && authPos < AUTH_MODES.length ? authPos : 0];
            d.referer = refererIn.getText().toString().trim();
            d.userAgent = uaIn.getText().toString().trim();
            d.cookies = cookiesIn.getText().toString().trim();
            d.headers = headersIn.getText().toString().trim();
            d.mirrors = mirrorsIn.getText().toString().trim();
            String prevChecksum = d.checksum == null ? "" : d.checksum;
            String checksum = checksumIn.getText().toString().trim();
            com.sepehr.prism.core.Checksum.Expected parsed =
                    com.sepehr.prism.core.Checksum.parse(checksum);
            d.checksum = parsed != null ? parsed.toString() : checksum;
            if (!d.checksum.equals(prevChecksum))
                d.checksumStatus = "";
            int proxyPos = proxySp.getSelectedItemPosition();
            d.proxyMode = PROXY_MODES[proxyPos >= 0 && proxyPos < PROXY_MODES.length ? proxyPos : 0];
            d.proxyHost = proxyHostIn.getText().toString().trim();
            d.proxyPort = parseInt(proxyPortIn.getText().toString());
            d.proxyUsername = proxyUserIn.getText().toString().trim();
            String ppass = proxyPassIn.getText().toString();
            if (!ppass.isEmpty() || d.proxyPasswordEnc.isEmpty())
                d.proxyPasswordEnc = SecretBox.encrypt(ppass);
        }
    }

    /** Edit/properties dialog (upstream PropertiesDialog + Phase 2 fields). */
    public static void editDownload(Activity act, Theme th, DownloadItem item, Runnable done) {
        I18n i18n = I18n.get(act);
        Manager manager = Manager.get(act);
        ScrollView scroll = new ScrollView(act);
        LinearLayout root = Ui.column(act, 20);
        scroll.addView(root);
        root.addView(Ui.text(act, th, i18n.t("Properties"),
                Theme.TEXT_LG, th.textPrimary, true));
        root.addView(label(act, th, i18n.t("File name")));
        EditText nameIn = Ui.input(act, th, i18n.t("File name"));
        nameIn.setText(item.fileName);
        root.addView(nameIn, Ui.matchWrap());
        root.addView(label(act, th, i18n.t("Address")));
        EditText urlIn = Ui.input(act, th, "https://…");
        Ui.setInputIcon(act, urlIn, th, R.drawable.ic_link);
        urlIn.setText(item.url);
        root.addView(urlIn, Ui.matchWrap());
        root.addView(label(act, th, i18n.t("Description")));
        EditText descIn = Ui.input(act, th, i18n.t("Optional note"));
        descIn.setText(item.description);
        root.addView(descIn, Ui.matchWrap());
        Advanced adv = new Advanced(act, th, i18n, root, null, null);
        adv.loadFrom(item);
        AlertDialog d = builder(act, th).setView(scroll)
                .setPositiveButton(i18n.t("Save"), (dlg, w) -> {
                    DownloadItem fresh = manager.db().download(item.id);
                    if (fresh == null) return;
                    fresh.fileName = nameIn.getText().toString().trim();
                    fresh.description = descIn.getText().toString();
                    adv.applyTo(fresh);
                    manager.db().update(fresh);
                    String newUrl = urlIn.getText().toString().trim();
                    if (!newUrl.equals(fresh.url) && !newUrl.isEmpty()) {
                        manager.changeUrl(fresh.id, newUrl, (ok, detail) ->
                                act.runOnUiThread(() -> {
                                    if (act.isFinishing() || act.isDestroyed()) return;
                                    Toast.makeText(act,
                                            ok ? i18n.t("Address refreshed") : detail,
                                            Toast.LENGTH_LONG).show();
                                }));
                    }
                    done.run();
                })
                .setNegativeButton(i18n.t("Cancel"), null).create();
        d.show(); styleDialog(d, th);
    }

    /** Upstream RefreshUrlDialog: replace an expired link, keep progress. */
    public static void changeUrl(Activity act, Theme th, DownloadItem item, Runnable done) {
        I18n i18n = I18n.get(act);
        Manager manager = Manager.get(act);
        LinearLayout root = Ui.column(act, 20);
        root.addView(Ui.text(act, th, i18n.t("Refresh download address"),
                Theme.TEXT_LG, th.textPrimary, true));
        root.addView(Ui.spacer(act, 8));
        root.addView(Ui.text(act, th, i18n.t(
                "Expired links (403 / 410) can be replaced without losing progress. Open the original page again, copy the fresh download link and paste it here — Prism checks that it is the same file."),
                Theme.TEXT_SM, th.textSecondary, false));
        root.addView(label(act, th, i18n.t("Current address")));
        root.addView(Ui.text(act, th, item.url, Theme.TEXT_SM, th.textTertiary, false));
        root.addView(label(act, th, i18n.t("New address")));
        EditText urlIn = Ui.input(act, th, "https://…");
        Ui.setInputIcon(act, urlIn, th, R.drawable.ic_link);
        root.addView(urlIn, Ui.matchWrap());
        TextView status = Ui.text(act, th, "", Theme.TEXT_SM, th.textSecondary, false);
        root.addView(status);
        AlertDialog d = builder(act, th).setView(root)
                .setPositiveButton(i18n.t("Use new address"), null)
                .setNegativeButton(i18n.t("Cancel"), null).create();
        d.setOnShowListener(dlg -> d.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    String url = urlIn.getText().toString().trim();
                    if (url.isEmpty()) return;
                    status.setText(i18n.t("Checking…"));
                    manager.changeUrl(item.id, url, (ok, detail) ->
                            act.runOnUiThread(() -> {
                                if (act.isFinishing() || act.isDestroyed() || !d.isShowing()) return;
                                if (ok) {
                                    Toast.makeText(act, i18n.t("Address refreshed"),
                                            Toast.LENGTH_SHORT).show();
                                    d.dismiss();
                                    done.run();
                                } else {
                                    status.setText(i18n.t("The new address was rejected")
                                            + ": " + detail);
                                }
                            }));
                }));
        d.show(); styleDialog(d, th);
    }

    // ------------------------------------------------------------- complete
    public static void completion(Activity act, Theme th, DownloadItem item,
                                  Runnable onOpen, Runnable onShare) {
        I18n i18n = I18n.get(act);
        LinearLayout root = Ui.column(act, 20);
        TextView doneTitle = Ui.text(act, th, i18n.t("Download complete"),
                Theme.TEXT_LG, th.success, true);
        Ui.setLeadingIcon(doneTitle, R.drawable.ic_circle_check, th.success, 22);
        root.addView(doneTitle);
        root.addView(Ui.spacer(act, 8));
        root.addView(Ui.text(act, th, item.fileName, Theme.TEXT_MD, th.textPrimary, true));
        root.addView(Ui.text(act, th, Format.bytes(item.totalSize) + " · " + item.savePath,
                Theme.TEXT_SM, th.textSecondary, false));
        // Phase 4 completion actions: verify checksum / extract archive.
        if (!item.checksum.isEmpty()) {
            Button verify = Ui.ghostButton(act, th, i18n.t("Verify checksum"), R.drawable.ic_shield_check);
            verify.setOnClickListener(v -> Manager.get(act).verifyChecksum(
                    item.id, (ok, detail) -> act.runOnUiThread(() -> {
                        if (act.isFinishing() || act.isDestroyed()) return;
                        Toast.makeText(act, i18n.t(ok
                                ? "Checksum verified" : "Checksum mismatch")
                                + " · " + detail, Toast.LENGTH_LONG).show();
                    })));
            root.addView(Ui.spacer(act, 8));
            root.addView(verify, Ui.matchWrap());
        }
        if (com.sepehr.prism.media.Archive.isArchiveName(item.fileName)) {
            Button extract = Ui.ghostButton(act, th, i18n.t("Extract here"), R.drawable.ic_package_open);
            extract.setOnClickListener(v -> {
                com.sepehr.prism.media.Archive.Detected detected =
                        com.sepehr.prism.media.Archive.detect(item.fileName);
                if (detected == null || !detected.supported()) {
                    Toast.makeText(act, i18n.t(
                            "not supported on Android yet (zip, tar and tar.gz are)"),
                            Toast.LENGTH_LONG).show();
                    return;
                }
                Map<String, Object> state = new LinkedHashMap<>();
                state.put("op", "extract");
                state.put("inputName", item.fileName);
                state.put("outputName", detected.stem);
                DownloadItem job = new DownloadItem();
                job.url = item.targetUri;
                job.fileName = detected.stem;
                job.categoryId = "compressed";
                job.queueId = item.queueId;
                job.protoState = com.sepehr.prism.core.Json.write(state);
                Manager.get(act).addMediaJob(job);
                Toast.makeText(act, i18n.t("Extract archive"),
                        Toast.LENGTH_SHORT).show();
            });
            root.addView(Ui.spacer(act, 8));
            root.addView(extract, Ui.matchWrap());
        }
        AlertDialog d = builder(act, th).setView(root)
                .setPositiveButton(i18n.t("Open"), (dlg, w) -> onOpen.run())
                .setNeutralButton(i18n.t("Share"), (dlg, w) -> onShare.run())
                .setNegativeButton(i18n.t("Don't show again"), (dlg, w) ->
                        Manager.get(act).settings().put("general.showCompletionDialog", false))
                .create();
        d.show(); styleDialog(d, th);
        Button openBtn = d.getButton(AlertDialog.BUTTON_POSITIVE);
        if (openBtn != null)
            Ui.setLeadingIcon(openBtn, R.drawable.ic_external_link, th.accent);
        Button shareBtn = d.getButton(AlertDialog.BUTTON_NEUTRAL);
        if (shareBtn != null)
            Ui.setLeadingIcon(shareBtn, R.drawable.ic_share_2, th.textSecondary);
    }

    static abstract class SimpleWatcher implements TextWatcher {
        @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
        @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
    }
}
