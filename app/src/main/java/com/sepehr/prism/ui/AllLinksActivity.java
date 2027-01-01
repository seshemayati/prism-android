package com.sepehr.prism.ui;

import com.sepehr.prism.R;

import android.app.Activity;
import android.content.*;
import android.net.Uri;
import android.os.Bundle;
import android.view.*;
import android.widget.*;
import com.sepehr.prism.core.AllLinks;
import com.sepehr.prism.data.Models.*;
import com.sepehr.prism.engine.DownloadEngine;
import com.sepehr.prism.i18n.I18n;
import com.sepehr.prism.service.Manager;
import com.sepehr.prism.util.Format;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * IDM-style "Add all links": paste any text containing many links (the
 * part list a site gives for IDM, HTML, markdown, mixed page text).
 * Prism extracts the links, recognizes part series, sorts them in part
 * order, warns about missing parts, and enqueues the chosen set with
 * one category/queue/folder/connections/start choice.
 */
public final class AllLinksActivity extends Activity {
    private Theme th;
    private I18n i18n;
    private Manager manager;
    private EditText textIn, connIn;
    private TextView countView, warningView, folderView;
    private LinearLayout listBox;
    private Spinner catSp, queueSp;
    private AllLinks.Result result;
    private final List<CheckBox> checks = new ArrayList<>();
    private final List<AllLinks.Entry> shown = new ArrayList<>();
    private final Map<AllLinks.Entry, TextView> sizeViews = new HashMap<>();
    private List<Category> cats;
    private List<DownloadQueue> queues;
    private volatile boolean cancelled;
    private static final int REQ_FILE = 61;
    private static final int REQ_FOLDER = 62;

    @Override protected void onDestroy() {
        cancelled = true;
        super.onDestroy();
    }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        th = Theme.from(this);
        i18n = I18n.get(this);
        manager = Manager.get(this);
        cats = manager.db().categories();
        queues = manager.db().queues();
        build();
        String preset = getIntent().getStringExtra("text");
        if (preset != null && !preset.isEmpty()) {
            textIn.setText(preset);
            analyze();
        }
    }

    private void build() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackground(th.ambientBackground());
        if (i18n.isRtl()) scroll.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        LinearLayout root = Ui.column(this, 20);

        LinearLayout top = Ui.row(this);
        Button back = Ui.iconButton(this, th, R.drawable.ic_chevron_left,
                i18n.t("Back"));
        back.setOnClickListener(v -> finish());
        top.addView(back);
        top.addView(Ui.screenTitle(this, th, i18n.t("Add all links")),
                Ui.weight(1));
        root.addView(top, Ui.matchWrap());
        root.addView(Ui.spacer(this, 4));
        root.addView(Ui.text(this, th, i18n.t(
                "Paste all the links together — Prism finds every link, "
                        + "sorts the parts and downloads them all."),
                Theme.TEXT_SM, th.textSecondary, false), Ui.matchWrap());

        root.addView(label(i18n.t("Paste links into the list")));
        textIn = Ui.input(this, th, i18n.t("Paste links, one per line"));
        textIn.setMinLines(5);
        textIn.setGravity(Gravity.TOP);
        root.addView(textIn, Ui.matchWrap());

        LinearLayout sourceBtns = Ui.row(this);
        Button analyzeBtn = Ui.primaryButton(this, th, i18n.t("Continue"), R.drawable.ic_list_checks);
        analyzeBtn.setOnClickListener(v -> analyze());
        sourceBtns.addView(analyzeBtn, Ui.weight(1));
        sourceBtns.addView(Ui.gap(this, 8));
        Button fromClip = Ui.ghostButton(this, th,
                i18n.t("Paste from clipboard"), R.drawable.ic_clipboard_paste);
        fromClip.setOnClickListener(v -> {
            ClipboardManager cm = getSystemService(ClipboardManager.class);
            if (cm != null && cm.hasPrimaryClip()) {
                CharSequence t = cm.getPrimaryClip().getItemAt(0)
                        .coerceToText(this);
                if (t != null) { textIn.setText(t); analyze(); }
            }
        });
        sourceBtns.addView(fromClip, Ui.weight(1));
        sourceBtns.addView(Ui.gap(this, 8));
        Button fromFile = Ui.ghostButton(this, th,
                i18n.t("Import from file…"), R.drawable.ic_file_up);
        fromFile.setOnClickListener(v -> {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                    "text/plain", "text/html", "text/*"});
            startActivityForResult(i, REQ_FILE);
        });
        sourceBtns.addView(fromFile, Ui.weight(1));
        root.addView(Ui.spacer(this, 8));
        root.addView(sourceBtns, Ui.matchWrap());

        warningView = Ui.text(this, th, "", Theme.TEXT_SM, th.warning, true);
        Ui.setLeadingIcon(warningView, R.drawable.ic_triangle_alert,
                th.warning, 18);
        warningView.setVisibility(View.GONE);
        root.addView(Ui.spacer(this, 8));
        root.addView(warningView, Ui.matchWrap());

        countView = Ui.text(this, th, "", Theme.TEXT_SM, th.textSecondary, true);
        Ui.singleLine(countView);
        root.addView(Ui.spacer(this, 8));
        root.addView(countView, Ui.matchWrap());
        LinearLayout selRow = Ui.row(this);
        Button sizes = Ui.ghostButton(this, th, i18n.t("Check sizes"), R.drawable.ic_gauge);
        sizes.setOnClickListener(v -> probeSizes());
        selRow.addView(sizes, Ui.weight(1));
        selRow.addView(Ui.gap(this, 8));
        Button all = Ui.ghostButton(this, th, i18n.t("Select all"), R.drawable.ic_list_checks);
        all.setOnClickListener(v -> setAll(true));
        selRow.addView(all, Ui.weight(1));
        selRow.addView(Ui.gap(this, 8));
        Button none = Ui.ghostButton(this, th, i18n.t("Select none"), R.drawable.ic_x);
        none.setOnClickListener(v -> setAll(false));
        selRow.addView(none, Ui.weight(1));
        root.addView(Ui.spacer(this, 8));
        root.addView(selRow, Ui.matchWrap());

        listBox = Ui.column(this, 0);
        root.addView(listBox, Ui.matchWrap());

        root.addView(label(i18n.t("Category")));
        catSp = new Spinner(this);
        List<String> catNames = new ArrayList<>();
        catNames.add(i18n.t("Automatic"));
        for (Category c : cats) catNames.add(i18n.t(c.name));
        catSp.setAdapter(Ui.adapter(this, th, catNames));
        Ui.styleSpinner(this, th, catSp);
        root.addView(catSp, Ui.matchWrap());

        root.addView(label(i18n.t("DownloadQueue")));
        queueSp = new Spinner(this);
        List<String> queueNames = new ArrayList<>();
        for (DownloadQueue q : queues) queueNames.add(q.name);
        queueSp.setAdapter(Ui.adapter(this, th, queueNames));
        Ui.styleSpinner(this, th, queueSp);
        root.addView(queueSp, Ui.matchWrap());

        root.addView(label(i18n.t("Save to")));
        LinearLayout folderRow = Ui.row(this);
        folderView = Ui.text(this, th, folderLabel(), Theme.TEXT_MD,
                th.textPrimary, false);
        Ui.singleLine(folderView);
        folderRow.addView(folderView, Ui.weight(1));
        folderRow.addView(Ui.gap(this, 8));
        Button browse = Ui.ghostButton(this, th, i18n.t("Browse…"), R.drawable.ic_folder_open);
        browse.setOnClickListener(v -> {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            startActivityForResult(i, REQ_FOLDER);
        });
        folderRow.addView(browse);
        root.addView(folderRow, Ui.matchWrap());

        root.addView(label(i18n.t("Connections")));
        connIn = Ui.input(this, th, "8");
        connIn.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        connIn.setText(String.valueOf(manager.settings().defaultConnections()));
        root.addView(connIn, Ui.matchWrap());

        LinearLayout actions = Ui.row(this);
        Button later = Ui.ghostButton(this, th, i18n.t("Later"), R.drawable.ic_clock);
        later.setOnClickListener(v -> enqueue(false));
        actions.addView(later, Ui.weight(1));
        actions.addView(Ui.gap(this, 8));
        Button download = Ui.primaryButton(this, th, i18n.t("Download"), R.drawable.ic_download);
        download.setOnClickListener(v -> enqueue(true));
        actions.addView(download, Ui.weight(1));
        root.addView(Ui.spacer(this, 16));
        root.addView(actions, Ui.matchWrap());

        scroll.addView(root);
        Ui.applyInsets(scroll);
        setContentView(scroll);
    }

    private TextView label(String s) {
        TextView t = Ui.text(this, th, s, Theme.TEXT_SM, th.textSecondary, true);
        t.setPadding(0, Ui.dp(this, 14), 0, Ui.dp(this, 4));
        return t;
    }

    private String folderLabel() {
        if (!manager.settings().customFolderUri().isEmpty())
            return manager.settings().customFolderName().isEmpty()
                    ? i18n.t("Custom folder")
                    : manager.settings().customFolderName();
        return "Download/Prism";
    }

    private void analyze() {
        result = AllLinks.analyze(textIn.getText().toString());
        checks.clear();
        shown.clear();
        sizeViews.clear();
        listBox.removeAllViews();
        if (result.entries.isEmpty()) {
            listBox.addView(Ui.text(this, th, i18n.t(
                    "No links found in that text."),
                    Theme.TEXT_SM, th.textTertiary, false), Ui.matchWrap());
        }
        StringBuilder warnings = new StringBuilder();
        for (AllLinks.Group group : result.groups) {
            if (group.isSeries()) {
                TextView header = Ui.text(this, th,
                        group.name + " · " + group.entries.size() + " "
                                + i18n.t("parts"),
                        Theme.TEXT_SM, th.accent, true);
                Ui.singleLine(header);
                header.setPadding(0, Ui.dp(this, 12), 0, Ui.dp(this, 4));
                listBox.addView(header, Ui.matchWrap());
                if (!group.missing.isEmpty()) {
                    StringBuilder miss = new StringBuilder();
                    for (int m : group.missing) {
                        if (miss.length() > 0) miss.append(", ");
                        miss.append(m);
                    }
                    if (warnings.length() > 0) warnings.append("\n");
                    warnings.append(i18n.t("Missing parts")).append(": ")
                            .append(group.name).append(" — ").append(miss);
                }
            }
            for (AllLinks.Entry entry : group.entries) addRow(entry);
        }
        if (result.duplicatesRemoved > 0) {
            if (warnings.length() > 0) warnings.append("\n");
            warnings.append(i18n.t("{count} duplicate links removed",
                    "count", result.duplicatesRemoved));
        }
        warningView.setText(warnings.toString());
        warningView.setVisibility(warnings.length() > 0
                ? View.VISIBLE : View.GONE);
        updateCount();
    }

    private void addRow(AllLinks.Entry entry) {
        LinearLayout row = Ui.row(this);
        row.setMinimumHeight(Ui.dp(this, 56));
        row.setPadding(Ui.dp(this, 4), Ui.dp(this, 6),
                Ui.dp(this, 4), Ui.dp(this, 6));
        CheckBox cb = Ui.checkBox(this);
        cb.setChecked(true);
        cb.setContentDescription(entry.fileName);
        cb.setOnCheckedChangeListener((b, v) -> updateCount());
        checks.add(cb);
        shown.add(entry);
        row.addView(cb);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        LinearLayout nameRow = Ui.row(this);
        TextView name = Ui.text(this, th, entry.fileName,
                Theme.TEXT_MD, th.textPrimary, true);
        name.setMaxLines(1);
        name.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        Ui.setLeadingIcon(name, Ui.fileIconRes(entry.fileName), th.accent, 18);
        nameRow.addView(name, Ui.weight(1));
        if (entry.isPart())
            nameRow.addView(Ui.badge(this,
                    i18n.t("Part {n}", "n", entry.part), th.accent,
                    R.drawable.ic_layers));
        col.addView(nameRow, Ui.matchWrap());
        TextView addr = Ui.text(this, th, entry.url,
                Theme.TEXT_SM, th.textTertiary, false);
        addr.setMaxLines(1);
        addr.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        col.addView(addr);
        TextView size = Ui.text(this, th, "", Theme.TEXT_SM,
                th.textSecondary, false);
        size.setVisibility(View.GONE);
        sizeViews.put(entry, size);
        col.addView(size);
        row.addView(col, Ui.weight(1));
        row.setOnClickListener(v -> cb.setChecked(!cb.isChecked()));
        listBox.addView(row, Ui.matchWrap());
    }

    private void setAll(boolean on) {
        for (CheckBox cb : checks) cb.setChecked(on);
        updateCount();
    }

    private List<AllLinks.Entry> selected() {
        List<AllLinks.Entry> out = new ArrayList<>();
        for (int i = 0; i < shown.size(); i++)
            if (checks.get(i).isChecked()) out.add(shown.get(i));
        return out;
    }

    private void updateCount() {
        long known = 0;
        int knownCount = 0;
        for (AllLinks.Entry e : selected())
            if (e.size > 0) { known += e.size; knownCount++; }
        String text = i18n.t("{selected} of {total}",
                "selected", selected().size(), "total", shown.size());
        if (knownCount > 0)
            text += " · " + i18n.t("Total size") + ": " + Format.bytes(known)
                    + (knownCount < selected().size() ? "+" : "");
        countView.setText(text);
    }

    /** Lazy, optional: probe selected http(s) links for sizes in the
     *  background; the list stays usable while it runs. */
    private void probeSizes() {
        List<AllLinks.Entry> targets = selected();
        if (targets.isEmpty()) return;
        Toast.makeText(this, i18n.t("Checking…"), Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            for (AllLinks.Entry entry : targets) {
                if (cancelled || isFinishing() || isDestroyed()) return;
                if (!entry.url.startsWith("http")) continue;
                try {
                    DownloadEngine.Request req = new DownloadEngine.Request();
                    req.url = entry.url;
                    DownloadEngine.ProbeInfo p =
                            new DownloadEngine(req, null, null).probeOnly();
                    entry.size = p.totalSize;
                } catch (Exception ignored) { entry.size = -1; }
                runOnUiThread(() -> {
                    if (cancelled || isFinishing() || isDestroyed()) return;
                    TextView size = sizeViews.get(entry);
                    if (size != null && entry.size > 0) {
                        size.setText(Format.bytes(entry.size));
                        size.setVisibility(View.VISIBLE);
                    }
                    updateCount();
                });
            }
        }).start();
    }

    private void enqueue(boolean startNow) {
        List<AllLinks.Entry> sel = selected();
        if (sel.isEmpty()) {
            Toast.makeText(this, i18n.t("No links found in that text."),
                    Toast.LENGTH_SHORT).show();
            return;
        }
        int catPos = catSp.getSelectedItemPosition();
        String catKey = catPos <= 0 || catPos - 1 >= cats.size() ? "auto"
                : cats.get(catPos - 1).key;
        int qPos = queueSp.getSelectedItemPosition();
        long queueId = queues.isEmpty() || qPos < 0 ? 0
                : queues.get(Math.min(qPos, queues.size() - 1)).id;
        int conns = Math.max(1, Math.min(manager.settings().maxConnections(),
                Dialogs.parseInt(connIn.getText().toString())));
        List<String> urls = new ArrayList<>();
        int magnets = 0;
        for (AllLinks.Entry e : sel) {
            if (e.url.startsWith("magnet:")) {
                try {
                    manager.addMagnet(e.url, null,
                            catKey.equals("auto") ? "other" : catKey,
                            queueId, startNow);
                    magnets++;
                } catch (Exception ignored) {}
            } else urls.add(e.url);
        }
        int n = magnets + (urls.isEmpty() ? 0
                : manager.addBatch(urls, catKey, queueId, conns, startNow,
                        "", 0));
        Toast.makeText(this, i18n.plural("{count} downloads added", n),
                Toast.LENGTH_SHORT).show();
        finish();
    }

    @Override protected void onActivityResult(int request, int result,
                                              Intent data) {
        super.onActivityResult(request, result, data);
        if (result != RESULT_OK || data == null || data.getData() == null)
            return;
        Uri uri = data.getData();
        if (request == REQ_FOLDER) {
            try {
                getContentResolver().takePersistableUriPermission(uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            } catch (Exception ignored) {}
            manager.settings().put("downloads.customFolderUri", uri.toString());
            manager.settings().put("downloads.customFolderName",
                    android.provider.DocumentsContract.getTreeDocumentId(uri));
            folderView.setText(folderLabel());
            return;
        }
        if (request != REQ_FILE) return;
        new Thread(() -> {
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int n;
                while (in != null && (n = in.read(buf)) >= 0) {
                    if (n > 0) out.write(buf, 0, n);
                    if (out.size() > 1024 * 1024) break;
                }
                String text = new String(out.toByteArray(),
                        StandardCharsets.UTF_8);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    textIn.setText(text.length() > 20000
                            ? text.substring(0, 20000) : text);
                    analyze();
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    Toast.makeText(this, String.valueOf(e.getMessage()),
                            Toast.LENGTH_LONG).show();
                });
            }
        }).start();
    }
}
