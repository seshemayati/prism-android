package com.sepehr.prism.ui;

import com.sepehr.prism.R;

import android.app.Activity;
import android.content.*;
import android.net.Uri;
import android.os.Bundle;
import android.view.*;
import android.widget.*;
import com.sepehr.prism.core.AllLinks;
import com.sepehr.prism.core.Batch;
import com.sepehr.prism.data.*;
import com.sepehr.prism.data.Models.*;
import com.sepehr.prism.engine.DownloadEngine;
import com.sepehr.prism.i18n.I18n;
import com.sepehr.prism.service.Manager;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Batch download mirroring upstream BatchDialog (Address pattern / Paste a
 * list) + BatchWindow (checkbox list, Select all/none, Download N):
 * pattern expansion [001-120]/[a-z]/step, paste list, import a text file
 * (SAF), paste from clipboard, then enqueue with category/queue/connections.
 */
public final class BatchActivity extends Activity {
    private Theme th;
    private I18n i18n;
    private Manager manager;
    private EditText patternIn, textIn;
    private TextView preview, countView;
    private LinearLayout listBox;
    private Spinner catSp, queueSp;
    private EditText connIn;
    private final List<String> urls = new ArrayList<>();
    private final List<CheckBox> checks = new ArrayList<>();
    private List<Category> cats;
    private List<DownloadQueue> queues;
    private static final int REQ_FILE = 51;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        th = Theme.from(this);
        i18n = I18n.get(this);
        manager = Manager.get(this);
        cats = manager.db().categories();
        queues = manager.db().queues();
        build();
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
        top.addView(Ui.screenTitle(this, th, i18n.t("Batch download")), Ui.weight(1));
        root.addView(top, Ui.matchWrap());

        root.addView(label(i18n.t("Address pattern")));
        patternIn = Ui.input(this, th, "https://example.com/files/photo-[001-120].jpg");
        root.addView(patternIn, Ui.matchWrap());
        root.addView(Ui.text(this, th,
                i18n.t("Use [001-120] for numbers (zero-padded), [a-z] for letters."),
                Theme.TEXT_SM, th.textTertiary, false));
        preview = Ui.text(this, th, "", Theme.TEXT_SM, th.textSecondary, false);
        root.addView(preview, Ui.matchWrap());
        Button expandBtn = Ui.primaryButton(this, th, i18n.t("Continue"), R.drawable.ic_list_plus);
        expandBtn.setOnClickListener(v -> expandPattern());
        root.addView(expandBtn, Ui.matchWrap());

        root.addView(label(i18n.t("Paste a list")));
        textIn = Ui.input(this, th, i18n.t("Paste links, one per line"));
        textIn.setMinLines(4);
        textIn.setGravity(Gravity.TOP);
        root.addView(textIn, Ui.matchWrap());
        LinearLayout listBtns = Ui.row(this);
        Button fromText = Ui.ghostButton(this, th, i18n.t("Continue"), R.drawable.ic_list);
        fromText.setOnClickListener(v -> setUrls(urlsOf(AllLinks.analyze(textIn.getText().toString()))));
        listBtns.addView(fromText, Ui.weight(1));
        listBtns.addView(Ui.gap(this, 8));
        Button fromClip = Ui.ghostButton(this, th, i18n.t("Paste from clipboard"), R.drawable.ic_clipboard_paste);
        fromClip.setOnClickListener(v -> {
            ClipboardManager cm = getSystemService(ClipboardManager.class);
            if (cm != null && cm.hasPrimaryClip()) {
                CharSequence t = cm.getPrimaryClip().getItemAt(0).coerceToText(this);
                if (t != null) {
                    textIn.setText(t);
                    setUrls(urlsOf(AllLinks.analyze(t.toString())));
                }
            }
        });
        listBtns.addView(fromClip, Ui.weight(1));
        listBtns.addView(Ui.gap(this, 8));
        Button fromFile = Ui.ghostButton(this, th, i18n.t("Import from file…"), R.drawable.ic_file_up);
        fromFile.setOnClickListener(v -> {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                    "text/plain", "text/html", "text/*"});
            startActivityForResult(i, REQ_FILE);
        });
        listBtns.addView(fromFile, Ui.weight(1));
        root.addView(listBtns, Ui.matchWrap());

        // Selection list (upstream BatchWindow)
        LinearLayout selRow = Ui.row(this);
        countView = Ui.text(this, th, "", Theme.TEXT_SM, th.textSecondary, true);
        selRow.addView(countView, Ui.weight(1));
        Button all = Ui.ghostButton(this, th, i18n.t("Select all"), R.drawable.ic_list_checks);
        all.setOnClickListener(v -> setAll(true));
        selRow.addView(all);
        selRow.addView(Ui.gap(this, 8));
        Button none = Ui.ghostButton(this, th, i18n.t("Select none"), R.drawable.ic_x);
        none.setOnClickListener(v -> setAll(false));
        selRow.addView(none);
        root.addView(Ui.spacer(this, 12));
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

    private void expandPattern() {
        String pattern = patternIn.getText().toString().trim();
        if (pattern.isEmpty()) return;
        try {
            List<String> expanded = Batch.expand(pattern);
            preview.setText(expanded.get(0) + "\n"
                    + i18n.t("… {count} files …", "count", expanded.size()) + "\n"
                    + expanded.get(expanded.size() - 1));
            setUrls(expanded);
        } catch (Batch.BatchException e) {
            preview.setText(e.getMessage());
            Toast.makeText(this, i18n.t("Could not build the list") + ": " + e.getMessage(),
                    Toast.LENGTH_LONG).show();
        }
    }

    private static List<String> urlsOf(AllLinks.Result r) {
        List<String> out = new ArrayList<>();
        for (AllLinks.Entry e : r.entries) out.add(e.url);
        return out;
    }

    private void setUrls(List<String> newUrls) {
        urls.clear();
        urls.addAll(newUrls);
        checks.clear();
        listBox.removeAllViews();
        if (urls.isEmpty())
            listBox.addView(Ui.text(this, th,
                    i18n.t("No addresses yet. Paste links or build a pattern above."),
                    Theme.TEXT_SM, th.textTertiary, false), Ui.matchWrap());
        List<AllLinks.Entry> analyzed = urls.isEmpty()
                ? Collections.emptyList() : AllLinks.analyzeUrls(urls).entries;
        for (int i = 0; i < urls.size(); i++) {
            String url = urls.get(i);
            AllLinks.Entry described = i < analyzed.size() ? analyzed.get(i) : null;
            LinearLayout row = Ui.row(this);
            CheckBox cb = Ui.checkBox(this);
            cb.setChecked(true);
            cb.setOnCheckedChangeListener((b, v) -> updateCount());
            checks.add(cb);
            row.addView(cb);
            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            TextView name = Ui.text(this, th, DownloadEngine.fileNameFrom(null, url),
                    Theme.TEXT_MD, th.textPrimary, true);
            name.setMaxLines(1);
            name.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
            Ui.setLeadingIcon(name, Ui.fileIconRes(name.getText().toString()),
                    th.accent, 18);
            LinearLayout nameRow = Ui.row(this);
            nameRow.addView(name, Ui.weight(1));
            if (described != null && described.isPart())
                nameRow.addView(Ui.badge(this,
                        i18n.t("Part {n}", "n", described.part), th.accent,
                        R.drawable.ic_layers));
            col.addView(nameRow, Ui.matchWrap());
            TextView addr = Ui.text(this, th, url, Theme.TEXT_SM, th.textTertiary, false);
            addr.setMaxLines(1);
            addr.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
            col.addView(addr);
            row.addView(col, Ui.weight(1));
            row.setMinimumHeight(Ui.dp(this, 56));
            row.setOnClickListener(v -> cb.setChecked(!cb.isChecked()));
            listBox.addView(row, Ui.matchWrap());
        }
        updateCount();
    }

    private void setAll(boolean on) {
        for (CheckBox cb : checks) cb.setChecked(on);
        updateCount();
    }

    private List<String> selected() {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < urls.size(); i++) if (checks.get(i).isChecked()) out.add(urls.get(i));
        return out;
    }

    private void updateCount() {
        countView.setText(i18n.t("{selected} of {total}",
                "selected", selected().size(), "total", urls.size()));
    }

    private void enqueue(boolean startNow) {
        List<String> sel = selected();
        if (sel.isEmpty()) return;
        int catPos = catSp.getSelectedItemPosition();
        String catKey = catPos <= 0 || catPos - 1 >= cats.size() ? "auto"
                : cats.get(catPos - 1).key;
        int qPos = queueSp.getSelectedItemPosition();
        long queueId = queues.isEmpty() || qPos < 0 ? 0
                : queues.get(Math.min(qPos, queues.size() - 1)).id;
        int conns = Math.max(1, Dialogs.parseInt(connIn.getText().toString()));
        int n = manager.addBatch(sel, catKey, queueId, conns, startNow, "", 0);
        Toast.makeText(this, i18n.plural("{count} downloads added", n),
                Toast.LENGTH_SHORT).show();
        finish();
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == REQ_FILE && result == RESULT_OK && data != null && data.getData() != null) {
            Uri uri = data.getData();
            new Thread(() -> {
                try (InputStream in = getContentResolver().openInputStream(uri)) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    byte[] buf = new byte[16384];
                    int n;
                    while (in != null && (n = in.read(buf)) >= 0) {
                        if (n > 0) out.write(buf, 0, n);
                        if (out.size() > 1024 * 1024) break;
                    }
                    String text = new String(out.toByteArray(), StandardCharsets.UTF_8);
                    List<String> found = urlsOf(AllLinks.analyze(text));
                    runOnUiThread(() -> {
                        if (isFinishing() || isDestroyed()) return;
                        textIn.setText(text.length() > 4000
                                ? text.substring(0, 4000) : text);
                        setUrls(found);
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
}
