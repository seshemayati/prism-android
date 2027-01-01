package com.sepehr.prism.ui;

import com.sepehr.prism.R;

import android.app.Activity;
import android.os.Bundle;
import android.view.*;
import android.widget.*;
import com.sepehr.prism.core.*;
import com.sepehr.prism.data.*;
import com.sepehr.prism.data.Models.*;
import com.sepehr.prism.engine.DownloadEngine;
import com.sepehr.prism.i18n.I18n;
import com.sepehr.prism.service.Manager;
import com.sepehr.prism.util.Format;
import java.io.*;
import java.net.*;
import java.util.*;

/**
 * Site Grabber mirroring upstream GrabberSheet: start page, depth, scope,
 * extensions, embedded media, files from any host, max pages, parallel
 * requests, exclude patterns, fetch sizes, login (user/password/cookies),
 * results with selection, and saved projects (save/reopen/delete).
 * Phase 2 additions: min/max size, custom headers.
 */
public final class GrabberActivity extends Activity {
    private Theme th;
    private I18n i18n;
    private Manager manager;
    private EditText urlIn, depthIn, extIn, maxPagesIn, concIn, excludeIn,
            minSizeIn, maxSizeIn, userIn, passIn, cookiesIn, headersIn,
            projectNameIn, filterIn;
    private Spinner scopeSp, queueSp;
    private Switch embeddedSw, anyHostSw, sizesSw;
    private TextView statusView, countView;
    private LinearLayout resultsBox, projectsBox;
    private Button startBtn;
    private final List<Grabber.FoundFile> results =
            Collections.synchronizedList(new ArrayList<>());
    private final List<CheckBox> checks = new ArrayList<>();
    private final Set<String> uncheckedUrls = new HashSet<>();
    private final android.os.Handler uiHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private boolean renderScheduled;
    private final Runnable renderRunnable = () -> {
        renderScheduled = false;
        if (!isFinishing() && !isDestroyed()) renderResults();
    };
    private Grabber.Crawler crawler;
    private long currentProjectId;
    private List<DownloadQueue> queues;
    private static final String[] SCOPES = {"sameHost", "sameDomain", "subPath", "any"};

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        th = Theme.from(this);
        i18n = I18n.get(this);
        manager = Manager.get(this);
        queues = manager.db().queues();
        build();
        refreshProjects();
    }

    @Override protected void onDestroy() {
        uiHandler.removeCallbacksAndMessages(null);
        if (crawler != null) crawler.cancel();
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
        top.addView(Ui.screenTitle(this, th, i18n.t("Site grabber")), Ui.weight(1));
        root.addView(top, Ui.matchWrap());

        root.addView(label(i18n.t("Project name")));
        projectNameIn = Ui.input(this, th, i18n.t("My crawl"));
        root.addView(projectNameIn, Ui.matchWrap());
        projectsBox = Ui.column(this, 0);
        root.addView(projectsBox, Ui.matchWrap());

        root.addView(label(i18n.t("Start page")));
        urlIn = Ui.input(this, th, "https://…");
        Ui.setInputIcon(this, urlIn, th, R.drawable.ic_globe);
        root.addView(urlIn, Ui.matchWrap());

        LinearLayout depthRow = Ui.row(this);
        LinearLayout depthCol = col(label(i18n.t("Link depth")));
        depthIn = numberInput(manager.settings().grabberDepth());
        depthCol.addView(depthIn, Ui.matchWrap());
        depthRow.addView(depthCol, Ui.weight(1));
        depthRow.addView(Ui.gap(this, 8));
        LinearLayout pagesCol = col(label(i18n.t("Maximum pages")));
        maxPagesIn = numberInput(manager.settings().grabberMaxPages());
        pagesCol.addView(maxPagesIn, Ui.matchWrap());
        depthRow.addView(pagesCol, Ui.weight(1));
        depthRow.addView(Ui.gap(this, 8));
        LinearLayout concCol = col(label(i18n.t("Parallel requests")));
        concIn = numberInput(manager.settings().grabberConcurrency());
        concCol.addView(concIn, Ui.matchWrap());
        depthRow.addView(concCol, Ui.weight(1));
        root.addView(depthRow, Ui.matchWrap());

        root.addView(label(i18n.t("Follow links on")));
        scopeSp = new Spinner(this);
        scopeSp.setAdapter(Ui.adapter(this, th, Arrays.asList(
                i18n.t("Same host"), i18n.t("Same site"),
                i18n.t("This folder"), i18n.t("Any site"))));
        Ui.styleSpinner(this, th, scopeSp);
        root.addView(scopeSp, Ui.matchWrap());

        root.addView(label(i18n.t("File types to collect")));
        extIn = Ui.input(this, th, "zip, pdf, mp4");
        root.addView(extIn, Ui.matchWrap());
        root.addView(Ui.text(this, th, i18n.t("Comma separated, edit freely."),
                Theme.TEXT_SM, th.textTertiary, false));

        embeddedSw = switchRow(root, i18n.t("Include embedded images & media (img, video, audio, srcset)"), false);
        anyHostSw = switchRow(root, i18n.t("Accept files hosted on other domains (CDNs)"), true);
        sizesSw = switchRow(root, i18n.t("Look up file sizes (one HEAD request per file)"), true);

        LinearLayout sizeRow = Ui.row(this);
        LinearLayout minCol = col(label(i18n.t("Minimum size") + " (KB)"));
        minSizeIn = numberInput(0);
        minCol.addView(minSizeIn, Ui.matchWrap());
        sizeRow.addView(minCol, Ui.weight(1));
        sizeRow.addView(Ui.gap(this, 8));
        LinearLayout maxCol = col(label(i18n.t("Maximum size") + " (KB)"));
        maxSizeIn = numberInput(0);
        maxCol.addView(maxSizeIn, Ui.matchWrap());
        sizeRow.addView(maxCol, Ui.weight(1));
        root.addView(sizeRow, Ui.matchWrap());

        root.addView(label(i18n.t("Skip addresses containing")));
        excludeIn = Ui.input(this, th, "logout, signout");
        excludeIn.setText("logout, signout");
        root.addView(excludeIn, Ui.matchWrap());

        root.addView(label(i18n.t("The site needs a login")));
        LinearLayout loginRow = Ui.row(this);
        userIn = Ui.input(this, th, i18n.t("User name"));
        passIn = Ui.input(this, th, i18n.t("Password"));
        passIn.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        loginRow.addView(userIn, Ui.weight(1));
        loginRow.addView(Ui.gap(this, 8));
        loginRow.addView(passIn, Ui.weight(1));
        root.addView(loginRow, Ui.matchWrap());
        root.addView(label(i18n.t("Cookies")));
        cookiesIn = Ui.input(this, th,
                i18n.t("Optional — paste a Cookie header to reuse a browser session."));
        root.addView(cookiesIn, Ui.matchWrap());
        root.addView(label(i18n.t("Custom headers")));
        headersIn = Ui.input(this, th, "X-Header: value");
        headersIn.setMinLines(2);
        root.addView(headersIn, Ui.matchWrap());

        LinearLayout crawlRow = Ui.row(this);
        startBtn = Ui.primaryButton(this, th, i18n.t("Start crawl"), R.drawable.ic_globe);
        startBtn.setOnClickListener(v -> startCrawl());
        crawlRow.addView(startBtn, Ui.weight(1));
        crawlRow.addView(Ui.gap(this, 8));
        Button stopBtn = Ui.ghostButton(this, th, i18n.t("Stop crawl"), R.drawable.ic_square);
        stopBtn.setOnClickListener(v -> { if (crawler != null) crawler.cancel(); });
        crawlRow.addView(stopBtn, Ui.weight(1));
        root.addView(Ui.spacer(this, 16));
        root.addView(crawlRow, Ui.matchWrap());
        statusView = Ui.text(this, th, "", Theme.TEXT_SM, th.textSecondary, false);
        root.addView(statusView, Ui.matchWrap());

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
        filterIn = Ui.input(this, th, i18n.t("Filter results"));
        Ui.setInputIcon(this, filterIn, th, R.drawable.ic_list_filter);
        filterIn.addTextChangedListener(new Dialogs.SimpleWatcher() {
            @Override public void afterTextChanged(android.text.Editable s) { renderResults(); }
        });
        root.addView(filterIn, Ui.matchWrap());
        resultsBox = Ui.column(this, 0);
        root.addView(resultsBox, Ui.matchWrap());

        root.addView(label(i18n.t("DownloadQueue")));
        queueSp = new Spinner(this);
        List<String> queueNames = new ArrayList<>();
        for (DownloadQueue q : queues) queueNames.add(q.name);
        queueSp.setAdapter(Ui.adapter(this, th, queueNames));
        Ui.styleSpinner(this, th, queueSp);
        root.addView(queueSp, Ui.matchWrap());

        LinearLayout actions = Ui.row(this);
        Button saveBtn = Ui.ghostButton(this, th, i18n.t("Save project"), R.drawable.ic_save);
        saveBtn.setOnClickListener(v -> saveProject(true));
        actions.addView(saveBtn, Ui.weight(1));
        actions.addView(Ui.gap(this, 8));
        Button download = Ui.primaryButton(this, th, i18n.t("Download selected"), R.drawable.ic_download);
        download.setOnClickListener(v -> downloadSelected());
        actions.addView(download, Ui.weight(1));
        root.addView(Ui.spacer(this, 16));
        root.addView(actions, Ui.matchWrap());

        scroll.addView(root);
        Ui.applyInsets(scroll);
        setContentView(scroll);
    }

    private LinearLayout col(View first) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.addView(first);
        return c;
    }
    private TextView label(String s) {
        TextView t = Ui.text(this, th, s, Theme.TEXT_SM, th.textSecondary, true);
        t.setPadding(0, Ui.dp(this, 14), 0, Ui.dp(this, 4));
        return t;
    }
    private EditText numberInput(int value) {
        EditText e = Ui.input(this, th, String.valueOf(value));
        e.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        e.setText(String.valueOf(value));
        return e;
    }
    private Switch switchRow(LinearLayout root, String text, boolean value) {
        Switch sw = new Switch(this);
        sw.setText(text);
        Ui.styleSwitch(th, sw);
        sw.setChecked(value);
        root.addView(Ui.spacer(this, 8));
        root.addView(sw, Ui.matchWrap());
        return sw;
    }

    private Grabber.Config readConfig() {
        Grabber.Config cfg = new Grabber.Config();
        cfg.startUrl = urlIn.getText().toString().trim();
        cfg.depth = Math.max(0, Math.min(10, Dialogs.parseInt(depthIn.getText().toString())));
        int scopePos = scopeSp.getSelectedItemPosition();
        cfg.scope = SCOPES[scopePos >= 0 && scopePos < SCOPES.length ? scopePos : 0];
        cfg.extensions = ProxySpec.parseList(extIn.getText().toString());
        cfg.includeEmbedded = embeddedSw.isChecked();
        cfg.filesAnyHost = anyHostSw.isChecked();
        cfg.maxPages = Math.max(1, Dialogs.parseInt(maxPagesIn.getText().toString()));
        cfg.concurrency = Math.max(1, Math.min(32, Dialogs.parseInt(concIn.getText().toString())));
        cfg.exclude = ProxySpec.parseList(excludeIn.getText().toString());
        cfg.fetchSizes = sizesSw.isChecked();
        cfg.minSize = Dialogs.parseInt(minSizeIn.getText().toString()) * 1024L;
        cfg.maxSize = Dialogs.parseInt(maxSizeIn.getText().toString()) * 1024L;
        cfg.username = userIn.getText().toString().trim();
        cfg.password = passIn.getText().toString();
        cfg.cookies = cookiesIn.getText().toString().trim();
        cfg.headers = Manager.parseHeaders(headersIn.getText().toString());
        String ua = manager.settings().userAgent();
        cfg.userAgent = ua.isEmpty() ? "Prism/1.1.2 (Android)" : ua;
        return cfg;
    }

    private void loadConfig(Grabber.Config cfg) {
        urlIn.setText(cfg.startUrl);
        depthIn.setText(String.valueOf(cfg.depth));
        scopeSp.setSelection(Math.max(0, Arrays.asList(SCOPES).indexOf(cfg.scope)));
        extIn.setText(ProxySpec.joinList(cfg.extensions));
        embeddedSw.setChecked(cfg.includeEmbedded);
        anyHostSw.setChecked(cfg.filesAnyHost);
        maxPagesIn.setText(String.valueOf(cfg.maxPages));
        concIn.setText(String.valueOf(cfg.concurrency));
        excludeIn.setText(ProxySpec.joinList(cfg.exclude));
        sizesSw.setChecked(cfg.fetchSizes);
        minSizeIn.setText(String.valueOf(cfg.minSize / 1024));
        maxSizeIn.setText(String.valueOf(cfg.maxSize / 1024));
        userIn.setText(cfg.username);
    }

    private void startCrawl() {
        Grabber.Config cfg = readConfig();
        if (!cfg.startUrl.startsWith("http")) {
            Toast.makeText(this, i18n.t("Start page"), Toast.LENGTH_SHORT).show();
            return;
        }
        results.clear();
        uncheckedUrls.clear();
        renderResults();
        startBtn.setEnabled(false);
        statusView.setText(i18n.t("Crawl progress") + "…");
        crawler = new Grabber.Crawler(cfg, new AndroidFetcher(), new Grabber.Listener() {
            @Override public void onPage(String url, int depth, int pages, int queued) {
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    statusView.setText(
                            i18n.t("Pages scanned") + ": " + pages + " · " + url);
                });
            }
            @Override public void onFile(Grabber.FoundFile file) {
                results.add(file);
                if (!renderScheduled) {
                    renderScheduled = true;
                    uiHandler.postDelayed(renderRunnable, 250);
                }
            }
            @Override public void onError(String url, String error) {}
            @Override public void onFinished(int pages, int files, boolean cancelled) {
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    uiHandler.removeCallbacks(renderRunnable);
                    renderScheduled = false;
                    renderResults();
                    startBtn.setEnabled(true);
                    statusView.setText(i18n.t(cancelled ? "Crawl stopped" : "Crawl finished")
                            + " · " + i18n.t("{files} on {count} pages",
                                    "files", files, "count", pages));
                    saveProject(false);
                });
            }
        });
        new Thread(() -> crawler.run(), "prism-grabber").start();
    }

    /** Fetcher over the engine transport: global proxy + auth challenge
     *  handling come from DownloadEngine's HttpTransport/base headers via a
     *  probe-style request; here plain HttpURLConnection with the same
     *  proxy resolution and headers the crawler supplies. */
    private final class AndroidFetcher implements Grabber.Fetcher {
        @Override public Grabber.Page get(String url, Map<String, String> headers) {
            HttpURLConnection c = null;
            try {
                c = open(url, headers);
                int code = c.getResponseCode();
                if (code >= 400) return null;
                String type = c.getContentType();
                if (type != null && !type.contains("html") && !type.contains("xml")
                        && !type.startsWith("text/")) return null;
                Grabber.Page p = new Grabber.Page();
                p.finalUrl = c.getURL().toString();
                p.contentType = type;
                String charset = null;
                if (type != null && type.contains("charset="))
                    charset = type.substring(type.indexOf("charset=") + 8).split(";")[0].trim();
                try (InputStream in = c.getInputStream()) {
                    p.html = Grabber.readText(in, charset);
                }
                return p;
            } catch (Exception e) {
                return null;
            } finally {
                if (c != null) c.disconnect();
            }
        }
        @Override public Grabber.Probe head(String url, Map<String, String> headers) {
            // Range probe (bytes=0-0) like the engine: works where HEAD is
            // refused and gives the total from Content-Range.
            try {
                Map<String, String> h = new LinkedHashMap<>(headers);
                DownloadEngine.Request req = new DownloadEngine.Request();
                req.url = url;
                req.headers = h;
                req.proxy = globalProxy();
                if (h.containsKey("User-Agent")) req.userAgent = h.get("User-Agent");
                if (h.containsKey("Cookie")) req.cookies = h.get("Cookie");
                DownloadEngine.ProbeInfo info =
                        new DownloadEngine(req, null, null).probeOnly();
                Grabber.Probe p = new Grabber.Probe();
                p.size = info.totalSize;
                p.mime = info.mimeType;
                return p;
            } catch (Exception e) {
                return null;
            }
        }
        private ProxySpec globalProxy() {
            ProxySpec spec = new ProxySpec();
            Settings s = manager.settings();
            spec.mode = s.proxyMode(); spec.host = s.proxyHost();
            spec.port = s.proxyPort(); spec.username = s.proxyUsername();
            spec.password = SecretBox.decrypt(s.proxyPasswordEnc());
            spec.bypass = ProxySpec.parseList(s.proxyBypass());
            spec.onlyListed = s.proxyOnlyListed();
            spec.onlyFor = ProxySpec.parseList(s.proxyOnlyFor());
            return spec;
        }
        private HttpURLConnection open(String url, Map<String, String> headers)
                throws IOException {
            ProxySpec spec = globalProxy();
            String current = url;
            String origHost = null;
            try { origHost = new URL(url).getHost(); } catch (Exception ignored) {}
            for (int hop = 0; hop <= 10; hop++) {
                String scheme = current.contains(":")
                        ? current.substring(0, current.indexOf(':')).toLowerCase(Locale.ROOT)
                        : "";
                if (!"http".equals(scheme) && !"https".equals(scheme))
                    throw new IOException("Unsupported redirect scheme");
                URL u = new URL(current);
                boolean crossHost = origHost != null && !origHost.equalsIgnoreCase(u.getHost());
                Proxy proxy = spec.toJavaProxy(current);
                HttpURLConnection c = (HttpURLConnection) (proxy == null
                        ? u.openConnection() : u.openConnection(proxy));
                c.setConnectTimeout(15000);
                c.setReadTimeout(30000);
                c.setInstanceFollowRedirects(false);
                for (Map.Entry<String, String> h : headers.entrySet()) {
                    String k = h.getKey();
                    if (crossHost && ("authorization".equalsIgnoreCase(k)
                            || "cookie".equalsIgnoreCase(k))) continue;
                    c.setRequestProperty(k, h.getValue());
                }
                if (spec.appliesTo(current) && spec.proxyAuthorization() != null)
                    c.setRequestProperty("Proxy-Authorization", spec.proxyAuthorization());
                int code = c.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String loc = c.getHeaderField("Location");
                    c.disconnect();
                    if (loc == null || loc.isEmpty() || hop == 10)
                        throw new IOException("Invalid redirect");
                    current = new URL(u, loc).toString();
                    continue;
                }
                return c;
            }
            throw new IOException("Too many redirects");
        }
    }

    private void renderResults() {
        String filter = filterIn == null ? "" : filterIn.getText().toString()
                .trim().toLowerCase(Locale.ROOT);
        resultsBox.removeAllViews();
        checks.clear();
        synchronized (results) {
            if (results.isEmpty())
                resultsBox.addView(Ui.text(this, th,
                        i18n.t("Nothing found yet. Start a scan to look for files."),
                        Theme.TEXT_SM, th.textTertiary, false), Ui.matchWrap());
        }
        synchronized (results) {
            for (Grabber.FoundFile f : results) {
                boolean show = filter.isEmpty()
                        || f.fileName.toLowerCase(Locale.ROOT).contains(filter)
                        || f.url.toLowerCase(Locale.ROOT).contains(filter);
                LinearLayout row = Ui.row(this);
                CheckBox cb = Ui.checkBox(this);
                cb.setChecked(!uncheckedUrls.contains(f.url));
                cb.setTag(f);
                cb.setOnCheckedChangeListener((b, v) -> {
                    if (v) uncheckedUrls.remove(f.url);
                    else uncheckedUrls.add(f.url);
                    updateCount();
                });
                checks.add(cb);
                row.addView(cb);
                LinearLayout col = new LinearLayout(this);
                col.setOrientation(LinearLayout.VERTICAL);
                TextView name = Ui.text(this, th, f.fileName,
                        Theme.TEXT_MD, th.textPrimary, true);
                name.setMaxLines(1);
                name.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
                Ui.setLeadingIcon(name, Ui.fileIconRes(f.fileName), th.accent, 18);
                col.addView(name);
                col.addView(Ui.text(this, th,
                        (f.size >= 0 ? Format.bytes(f.size) + " · " : "") + f.url,
                        Theme.TEXT_SM, th.textTertiary, false));
                row.addView(col, Ui.weight(1));
                row.setVisibility(show ? View.VISIBLE : View.GONE);
                row.setOnClickListener(v -> cb.setChecked(!cb.isChecked()));
                resultsBox.addView(row, Ui.matchWrap());
            }
        }
        updateCount();
    }

    private void setAll(boolean on) {
        for (CheckBox cb : checks) cb.setChecked(on);
        updateCount();
    }

    private List<Grabber.FoundFile> selected() {
        List<Grabber.FoundFile> out = new ArrayList<>();
        for (CheckBox cb : checks) if (cb.isChecked()) out.add((Grabber.FoundFile) cb.getTag());
        return out;
    }

    private void updateCount() {
        countView.setText(i18n.t("{selected} of {total}",
                "selected", selected().size(), "total", results.size()));
    }

    private void downloadSelected() {
        List<Grabber.FoundFile> sel = selected();
        if (sel.isEmpty()) return;
        int qPos = queueSp.getSelectedItemPosition();
        long queueId = queues.isEmpty() ? 0 : queues.get(qPos >= 0 && qPos < queues.size() ? qPos : 0).id;
        int n = 0;
        List<Category> cats = manager.db().categories();
        for (Grabber.FoundFile f : sel) {
            DownloadItem d = new DownloadItem();
            d.url = f.url;
            d.fileName = f.fileName;
            d.categoryId = Models.classify(cats, f.fileName);
            d.queueId = queueId;
            d.connections = manager.settings().defaultConnections();
            d.referer = f.referer == null ? "" : f.referer;
            d.totalSize = f.size;
            d.grabberProjectId = currentProjectId;
            manager.addFull(d, true);
            n++;
        }
        Toast.makeText(this, i18n.plural("{count} downloads added", n),
                Toast.LENGTH_SHORT).show();
        finish();
    }

    // -------------------------------------------------------------- projects
    private void saveProject(boolean toast) {
        Grabber.Config cfg = readConfig();
        if (cfg.startUrl.isEmpty()) return;
        GrabberProject p = new GrabberProject();
        p.id = currentProjectId;
        String name = projectNameIn.getText().toString().trim();
        p.name = name.isEmpty() ? cfg.startUrl : name;
        p.configJson = Json.write(cfg.toJson());
        List<Object> arr = new ArrayList<>();
        synchronized (results) {
            for (Grabber.FoundFile f : results) arr.add(f.toJson());
        }
        p.resultsJson = Json.write(arr);
        long now = System.currentTimeMillis();
        p.createdAt = now;
        p.updatedAt = now;
        currentProjectId = manager.db().saveGrabberProject(p);
        refreshProjects();
        if (toast) Toast.makeText(this, i18n.t("Save project"), Toast.LENGTH_SHORT).show();
    }

    private void refreshProjects() {
        projectsBox.removeAllViews();
        List<GrabberProject> projects = manager.db().grabberProjects();
        if (projects.isEmpty())
            projectsBox.addView(Ui.text(this, th,
                    i18n.t("No saved projects yet."),
                    Theme.TEXT_SM, th.textTertiary, false), Ui.matchWrap());
        for (GrabberProject p : projects) {
            LinearLayout row = Ui.row(this);
            Button open = Ui.ghostButton(this, th, p.name, R.drawable.ic_folder_open);
            open.setOnClickListener(v -> openProject(p));
            row.addView(open, Ui.weight(1));
            row.addView(Ui.gap(this, 8));
            Button del = Ui.ghostButton(this, th, i18n.t("Delete"), R.drawable.ic_trash_2);
            del.setOnClickListener(v -> {
                manager.db().deleteGrabberProject(p.id);
                if (currentProjectId == p.id) currentProjectId = 0;
                refreshProjects();
            });
            row.addView(del);
            projectsBox.addView(row, Ui.matchWrap());
            projectsBox.addView(Ui.spacer(this, 6));
        }
    }

    private void openProject(GrabberProject p) {
        currentProjectId = p.id;
        projectNameIn.setText(p.name);
        try {
            loadConfig(Grabber.Config.fromJson(Json.parseObject(p.configJson)));
            results.clear();
            uncheckedUrls.clear();
            Object parsed = Json.parse(p.resultsJson);
            if (parsed instanceof List) {
                for (Object o : (List<?>) parsed) {
                    Map<String, Object> m = Json.obj(o);
                    if (m != null) results.add(Grabber.FoundFile.fromJson(m));
                }
            }
        } catch (Exception ignored) {}
        renderResults();
        statusView.setText(p.name + " · " + results.size());
    }
}
