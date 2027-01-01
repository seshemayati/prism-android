package com.sepehr.prism.ui;

import com.sepehr.prism.R;

import android.app.Activity;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.view.*;
import android.widget.*;
import com.sepehr.prism.core.Json;
import com.sepehr.prism.data.*;
import com.sepehr.prism.data.Models.*;
import com.sepehr.prism.i18n.I18n;
import com.sepehr.prism.media.*;
import com.sepehr.prism.service.Manager;
import com.sepehr.prism.util.Format;
import java.util.*;

/**
 * Tools window mirroring upstream ToolsWindow: Convert (pictures, music
 * and videos), Make smaller (target size in MB, upstream presets),
 * Extract MP3, Trim, Pack into ZIP and Extract archive (zip/tar/tar.gz;
 * rar/7z reported unsupported on Android). Jobs run one at a time and
 * appear in the main download list with progress/cancel.
 */
public final class ToolsActivity extends Activity implements Manager.Observer {
    private Theme th;
    private I18n i18n;
    private Manager manager;
    private TextView statusView;
    private LinearLayout jobsBox;

    private static final int REQ_CONVERT = 61, REQ_SHRINK = 62,
            REQ_MP3 = 63, REQ_TRIM = 64, REQ_ZIP_FILES = 65,
            REQ_ZIP_FOLDER = 66, REQ_EXTRACT = 67;

    private Spinner convertTargetSp, shrinkSizeSp;
    private Switch highQualitySw;
    private EditText shrinkCustomIn, trimStartIn, trimEndIn;
    private final List<Map<String, Object>> zipInputs = new ArrayList<>();
    private TextView zipListView;
    private final android.os.Handler refreshHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private boolean refreshScheduled;
    private final Runnable refreshRunnable = () -> {
        refreshScheduled = false;
        if (!isFinishing() && !isDestroyed()) refreshJobs();
    };

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        th = Theme.from(this);
        i18n = I18n.get(this);
        manager = Manager.get(this);
        build();
        manager.addObserver(this);
        refreshJobs();
        String op = getIntent().getStringExtra("op");
        if ("shrink".equals(op)) statusView.setText(i18n.t("Make smaller"));
        else if ("convert".equals(op)) statusView.setText(i18n.t("Convert"));
    }

    @Override protected void onDestroy() {
        refreshHandler.removeCallbacksAndMessages(null);
        manager.removeObserver(this);
        super.onDestroy();
    }

    private void build() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackground(th.ambientBackground());
        if (i18n.isRtl()) scroll.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        LinearLayout root = Ui.column(this, 20);

        LinearLayout top = Ui.row(this);
        Button back = Ui.iconButton(this, th, R.drawable.ic_chevron_left, i18n.t("Back"));
        back.setContentDescription(i18n.t("Back"));
        back.setOnClickListener(v -> finish());
        top.addView(back);
        top.addView(Ui.screenTitle(this, th, i18n.t("Tools")), Ui.weight(1));
        root.addView(top, Ui.matchWrap());
        statusView = Ui.text(this, th,
                i18n.t("Pick files to see what they can become."),
                Theme.TEXT_SM, th.textTertiary, false);
        root.addView(statusView, Ui.matchWrap());

        // ---------------------------------------------------------- Convert
        root.addView(section(i18n.t("Convert"), R.drawable.ic_arrow_right_left));
        root.addView(Ui.text(this, th,
                i18n.t("Or choose files. Several at once get the same format."),
                Theme.TEXT_SM, th.textTertiary, false), Ui.matchWrap());
        root.addView(label(i18n.t("Convert to")));
        convertTargetSp = new Spinner(this);
        List<String> targets = new ArrayList<>();
        for (Ffmpeg.Target t : Ffmpeg.Target.values())
            targets.add(t.ext().toUpperCase(Locale.ROOT));
        convertTargetSp.setAdapter(Ui.adapter(this, th, targets));
        Ui.styleSpinner(this, th, convertTargetSp);
        root.addView(convertTargetSp, Ui.matchWrap());
        highQualitySw = switchRow(root, i18n.t("High quality"), false);
        Button convertBtn = Ui.primaryButton(this, th, i18n.t("Choose files…"), R.drawable.ic_arrow_right_left);
        convertBtn.setOnClickListener(v -> pickFiles(REQ_CONVERT, true));
        root.addView(Ui.spacer(this, 8));
        root.addView(convertBtn, Ui.matchWrap());

        Button mp3Btn = Ui.ghostButton(this, th, i18n.t("Extract MP3"), R.drawable.ic_music);
        mp3Btn.setOnClickListener(v -> pickFiles(REQ_MP3, true));
        root.addView(Ui.spacer(this, 8));
        root.addView(mp3Btn, Ui.matchWrap());

        // ----------------------------------------------------- Make smaller
        root.addView(section(i18n.t("Make smaller"), R.drawable.ic_minimize_2));
        root.addView(Ui.text(this, th,
                i18n.t("Or choose files. Prism fits each one under the size you pick."),
                Theme.TEXT_SM, th.textTertiary, false), Ui.matchWrap());
        root.addView(label(i18n.t("Size in MB")));
        shrinkSizeSp = new Spinner(this);
        shrinkSizeSp.setAdapter(Ui.adapter(this, th, Arrays.asList(
                "10 MB", "25 MB", "50 MB", "100 MB", "200 MB",
                i18n.t("Custom size"))));
        Ui.styleSpinner(this, th, shrinkSizeSp);
        shrinkSizeSp.setSelection(1);
        root.addView(shrinkSizeSp, Ui.matchWrap());
        shrinkCustomIn = Ui.input(this, th, i18n.t("Any size in MB"));
        shrinkCustomIn.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        root.addView(shrinkCustomIn, Ui.matchWrap());
        Button shrinkBtn = Ui.primaryButton(this, th, i18n.t("Make it fit"), R.drawable.ic_minimize_2);
        shrinkBtn.setOnClickListener(v -> pickFiles(REQ_SHRINK, true));
        root.addView(Ui.spacer(this, 8));
        root.addView(shrinkBtn, Ui.matchWrap());

        // ------------------------------------------------------------- Trim
        root.addView(section(i18n.t("Trim"), R.drawable.ic_scissors));
        LinearLayout trimRow = Ui.row(this);
        trimStartIn = Ui.input(this, th, "0:00");
        trimEndIn = Ui.input(this, th, "1:00");
        trimRow.addView(trimStartIn, Ui.weight(1));
        trimRow.addView(Ui.gap(this, 8));
        trimRow.addView(trimEndIn, Ui.weight(1));
        root.addView(trimRow, Ui.matchWrap());
        Button trimBtn = Ui.ghostButton(this, th, i18n.t("Choose files…"), R.drawable.ic_scissors);
        trimBtn.setOnClickListener(v -> pickFiles(REQ_TRIM, false));
        root.addView(Ui.spacer(this, 8));
        root.addView(trimBtn, Ui.matchWrap());

        // ------------------------------------------------------ Pack to ZIP
        root.addView(section(i18n.t("Pack into ZIP"), R.drawable.ic_archive));
        zipListView = Ui.text(this, th, "", Theme.TEXT_SM,
                th.textSecondary, false);
        root.addView(zipListView, Ui.matchWrap());
        LinearLayout zipRow = Ui.row(this);
        Button zipFilesBtn = Ui.ghostButton(this, th, i18n.t("Add files…"), R.drawable.ic_file_plus);
        zipFilesBtn.setOnClickListener(v -> pickFiles(REQ_ZIP_FILES, true));
        Button zipFolderBtn = Ui.ghostButton(this, th, i18n.t("Add folder…"), R.drawable.ic_folder_plus);
        zipFolderBtn.setOnClickListener(v -> {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            startActivityForResult(i, REQ_ZIP_FOLDER);
        });
        zipRow.addView(zipFilesBtn, Ui.weight(1));
        zipRow.addView(Ui.gap(this, 8));
        zipRow.addView(zipFolderBtn, Ui.weight(1));
        root.addView(zipRow, Ui.matchWrap());
        Button zipBtn = Ui.primaryButton(this, th, i18n.t("Pack into ZIP"), R.drawable.ic_archive);
        zipBtn.setOnClickListener(v -> startZip());
        root.addView(Ui.spacer(this, 8));
        root.addView(zipBtn, Ui.matchWrap());

        // --------------------------------------------------- Extract archive
        root.addView(section(i18n.t("Extract archive"), R.drawable.ic_package_open));
        root.addView(Ui.text(this, th,
                i18n.t("ZIP, 7z, RAR and tar files go into a new folder named after the archive, next to it."),
                Theme.TEXT_SM, th.textTertiary, false), Ui.matchWrap());
        Button extractBtn = Ui.ghostButton(this, th, i18n.t("Choose files…"), R.drawable.ic_package_open);
        extractBtn.setOnClickListener(v -> pickFiles(REQ_EXTRACT, true));
        root.addView(Ui.spacer(this, 8));
        root.addView(extractBtn, Ui.matchWrap());

        // ------------------------------------------------------------ Jobs
        root.addView(section(i18n.t("Jobs"), R.drawable.ic_list_checks));
        jobsBox = Ui.column(this, 0);
        root.addView(jobsBox, Ui.matchWrap());
        root.addView(Ui.spacer(this, 24));

        scroll.addView(root);
        Ui.applyInsets(scroll);
        setContentView(scroll);
    }

    private TextView section(String title) { return section(title, 0); }
    private TextView section(String title, int iconRes) {
        TextView t = Ui.text(this, th, title.toUpperCase(Locale.ROOT),
                Theme.TEXT_XS, th.textTertiary, true);
        t.setPadding(0, Ui.dp(this, 20), 0, Ui.dp(this, 6));
        if (iconRes != 0) Ui.setLeadingIcon(t, iconRes, th.textTertiary, 16);
        return t;
    }
    private TextView label(String s) {
        TextView t = Ui.text(this, th, s, Theme.TEXT_SM, th.textSecondary, true);
        t.setPadding(0, Ui.dp(this, 12), 0, Ui.dp(this, 4));
        return t;
    }
    private Switch switchRow(LinearLayout root, String label, boolean value) {
        Switch sw = new Switch(this);
        sw.setText(label);
        Ui.styleSwitch(th, sw);
        sw.setChecked(value);
        root.addView(Ui.spacer(this, 6));
        root.addView(sw, Ui.matchWrap());
        return sw;
    }

    private void pickFiles(int request, boolean multiple) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        if (multiple) i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(i, request);
    }

    private String displayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0 && c.getString(idx) != null) return c.getString(idx);
            }
        } catch (Exception ignored) {}
        String last = uri.getLastPathSegment();
        return last == null ? "file" : last;
    }

    private List<Uri> pickedUris(Intent data) {
        List<Uri> out = new ArrayList<>();
        if (data == null) return out;
        if (data.getClipData() != null) {
            for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                Uri u = data.getClipData().getItemAt(i).getUri();
                if (u != null) out.add(u);
            }
        } else if (data.getData() != null) {
            out.add(data.getData());
        }
        for (Uri uri : out) {
            try {
                getContentResolver().takePersistableUriPermission(uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) {}
        }
        return out;
    }

    private DownloadItem mediaItem(String op, Uri inputUri, String inputName,
                                   String outputName, String category,
                                   Map<String, Object> state) {
        state.put("op", op);
        state.put("inputName", inputName);
        if (outputName != null) state.put("outputName", outputName);
        DownloadItem d = new DownloadItem();
        d.url = inputUri == null ? "" : inputUri.toString();
        d.fileName = outputName == null ? inputName : outputName;
        d.categoryId = category;
        List<DownloadQueue> queues = manager.db().queues();
        d.queueId = queues.isEmpty() ? 0 : queues.get(0).id;
        d.protoState = Json.write(state);
        return manager.addMediaJob(d);
    }

    private String stem(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private void startZip() {
        if (zipInputs.isEmpty()) {
            Toast.makeText(this, i18n.t("Choose files…"), Toast.LENGTH_SHORT).show();
            return;
        }
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("inputs", new ArrayList<>(zipInputs));
        String first = String.valueOf(zipInputs.get(0).get("name"));
        String outName = zipInputs.size() == 1
                ? stem(first) + ".zip" : "archive.zip";
        mediaItem("zip", null, first, outName, "compressed", state);
        zipInputs.clear();
        zipListView.setText("");
        statusView.setText(i18n.t("Packing… {percent}").replace("{percent}", ""));
        refreshJobs();
    }

    @Override protected void onActivityResult(int request, int result,
                                              Intent data) {
        super.onActivityResult(request, result, data);
        if (result != RESULT_OK || data == null) return;
        if (request == REQ_ZIP_FOLDER && data.getData() != null) {
            Uri tree = data.getData();
            try {
                getContentResolver().takePersistableUriPermission(tree,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) {}
            String docId = DocumentsContract.getTreeDocumentId(tree);
            String name = docId.contains(":")
                    ? docId.substring(docId.lastIndexOf('/') + 1) : docId;
            if (name.isEmpty()) name = "folder";
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("uri", tree.toString());
            m.put("name", name);
            m.put("tree", true);
            zipInputs.add(m);
            zipListView.setText(zipListView.getText() + name + "\n");
            return;
        }
        List<Uri> uris = pickedUris(data);
        for (Uri uri : uris) {
            String name = displayName(uri);
            Map<String, Object> state = new LinkedHashMap<>();
            switch (request) {
                case REQ_CONVERT: {
                    Ffmpeg.Target[] values = Ffmpeg.Target.values();
                    int tPos = convertTargetSp.getSelectedItemPosition();
                    Ffmpeg.Target target = values[tPos >= 0 && tPos < values.length ? tPos : 0];
                    state.put("target", target.name());
                    state.put("high", highQualitySw.isChecked());
                    mediaItem("convert", uri, name,
                            stem(name) + "." + target.ext(),
                            target.isAudio() ? "music"
                                    : target.isImage() ? "images" : "video",
                            state);
                    break;
                }
                case REQ_MP3:
                    state.put("target", "MP3");
                    state.put("high", highQualitySw.isChecked());
                    mediaItem("extractMp3", uri, name, stem(name) + ".mp3",
                            "music", state);
                    break;
                case REQ_SHRINK: {
                    long[] sizes = {10, 25, 50, 100, 200};
                    int idx = Math.max(0, shrinkSizeSp.getSelectedItemPosition());
                    long mb = idx < sizes.length ? sizes[idx]
                            : parseLong(shrinkCustomIn.getText().toString(), 25);
                    state.put("targetBytes", mb * 1024L * 1024L);
                    boolean audio = Ffmpeg.MediaInfo.byName(name, 0)
                            .kind.equals("audio");
                    mediaItem("shrink", uri, name,
                            stem(name) + " (smaller)." + (audio ? "mp3" : "mp4"),
                            audio ? "music" : "video", state);
                    break;
                }
                case REQ_TRIM:
                    state.put("trimStart",
                            VideoDialog.parseTime(trimStartIn.getText().toString()));
                    state.put("trimEnd",
                            VideoDialog.parseTime(trimEndIn.getText().toString()));
                    mediaItem("trim", uri, name,
                            stem(name) + " (part)." + Models.extensionOf(name),
                            "video", state);
                    break;
                case REQ_ZIP_FILES: {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("uri", uri.toString());
                    m.put("name", name);
                    m.put("tree", false);
                    zipInputs.add(m);
                    zipListView.setText(zipListView.getText() + name + "\n");
                    break;
                }
                case REQ_EXTRACT: {
                    Archive.Detected detected = Archive.detect(name);
                    if (detected == null) {
                        Toast.makeText(this, name + ": "
                                + i18n.t("not an archive"),
                                Toast.LENGTH_LONG).show();
                        break;
                    }
                    if (!detected.supported()) {
                        Toast.makeText(this, name + ": " + detected.format
                                + " — " + i18n.t(
                                        "not supported on Android yet (zip, tar and tar.gz are)"),
                                Toast.LENGTH_LONG).show();
                        break;
                    }
                    mediaItem("extract", uri, name, detected.stem,
                            "compressed", state);
                    break;
                }
                default: break;
            }
        }
        refreshJobs();
    }

    private long parseLong(String text, long def) {
        try { return Math.max(1, Long.parseLong(text.trim())); }
        catch (Exception e) { return def; }
    }

    private void refreshJobs() {
        if (jobsBox == null) return;
        jobsBox.removeAllViews();
        int shown = 0;
        for (DownloadItem d : manager.db().downloads()) {
            if (!"media".equals(d.kind) && !"video".equals(d.kind)) continue;
            if (d.status.equals("trashed")) continue;
            LinearLayout row = Ui.row(this);
            String line = d.fileName + " · " + d.status
                    + (d.isActive() && d.totalSize > 0
                            ? " · " + String.format(Locale.US, "%.0f%%",
                                    d.percent()) : "")
                    + (d.isFinished() ? " · " + Format.bytes(d.totalSize) : "")
                    + (d.status.equals("failed") ? " · " + d.error : "");
            row.addView(Ui.text(this, th, line, Theme.TEXT_SM,
                    th.textSecondary, false), Ui.weight(1));
            if (d.isActive() || d.status.equals("queued")) {
                Button stop = Ui.ghostButton(this, th, i18n.t("Stop"), R.drawable.ic_square);
                stop.setOnClickListener(v -> { manager.pause(d.id); refreshJobs(); });
                row.addView(stop);
            }
            jobsBox.addView(row, Ui.matchWrap());
            if (++shown >= 10) break;
        }
        if (shown == 0)
            jobsBox.addView(Ui.text(this, th, "—", Theme.TEXT_SM,
                    th.textTertiary, false), Ui.matchWrap());
    }

    private void scheduleRefresh() {
        if (!refreshScheduled) {
            refreshScheduled = true;
            refreshHandler.postDelayed(refreshRunnable, 300);
        }
    }

    @Override public void onChanged() { scheduleRefresh(); }
    @Override public void onCompleted(DownloadItem item) {
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) return;
            refreshJobs();
            if (manager.settings().showCompletionDialog()
                    && ("media".equals(item.kind) || "video".equals(item.kind))) {
                Dialogs.completion(this, th, item,
                        () -> openItem(item), () -> shareItem(item));
            }
        });
    }
    @Override public void onFailed(DownloadItem item) { scheduleRefresh(); }

    private void openItem(DownloadItem d) {
        if (d.targetUri == null || d.targetUri.isEmpty()) return;
        Intent i = new Intent(Intent.ACTION_VIEW);
        i.setDataAndType(Uri.parse(d.targetUri), Storage.mimeOf(d.fileName));
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try { startActivity(i); }
        catch (Exception e) {
            Toast.makeText(this, String.valueOf(e.getMessage()),
                    Toast.LENGTH_SHORT).show();
        }
    }
    private void shareItem(DownloadItem d) {
        if (d.targetUri == null || d.targetUri.isEmpty()) return;
        Intent i = new Intent(Intent.ACTION_SEND);
        i.setType(Storage.mimeOf(d.fileName));
        i.putExtra(Intent.EXTRA_STREAM, Uri.parse(d.targetUri));
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(Intent.createChooser(i, i18n.t("Share")));
    }
}
