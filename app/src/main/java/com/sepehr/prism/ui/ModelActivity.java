package com.sepehr.prism.ui;

import com.sepehr.prism.R;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import com.sepehr.prism.core.HuggingFace;
import com.sepehr.prism.data.Db;
import com.sepehr.prism.data.Models;
import com.sepehr.prism.data.Settings;
import com.sepehr.prism.data.Storage;
import com.sepehr.prism.i18n.I18n;
import com.sepehr.prism.service.HfApi;
import com.sepehr.prism.service.Manager;
import com.sepehr.prism.util.Format;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * "Download a model" (upstream ModelWindow): search Hugging Face models
 * and datasets, paste a name or link, pick one GGUF quantization (or the
 * recommended files), then download into Models/<owner>/<name> through
 * the normal engine — small files first, SHA-256 verified.
 */
public final class ModelActivity extends Activity {
    private static final int REQ_FOLDER = 7001;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private I18n i18n;
    private Settings settings;

    private EditText queryInput;
    private TextView problemView;
    private LinearLayout tokenCard;
    private EditText tokenInput;
    private LinearLayout body;
    private TextView statusView;
    private LinearLayout footer;
    private TextView downloadButton;
    private ProgressBar spinner;

    private List<HuggingFace.Hit> hits;
    private boolean searching;
    private HuggingFace.Repo repo;
    private HuggingFace.Suggestion suggestion;
    private final Set<String> selected = new HashSet<>();
    private final Map<String, String> present = new LinkedHashMap<>();
    private String chosenVariant;
    private boolean extrasOn = true;
    private boolean loadingRepo;
    private int generation;
    private String folderUri;      // null = default Download/Prism/Models
    private String folderLabel;
    private Runnable pendingSearch;
    private String sort = "";

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        i18n = I18n.get(this);
        settings = new Settings(this);
        folderUri = settings.hfFolderUri();
        folderLabel = settings.hfFolderName();
        if (folderUri != null && folderUri.isEmpty()) folderUri = null;
        buildUi();
        String source = getIntent().getStringExtra("source");
        if (source != null && !source.trim().isEmpty()) {
            queryInput.setText(source.trim());
            HuggingFace.Link link = HuggingFace.parse(source.trim(),
                    settings.hfEndpoint());
            if (link != null && link.isRepo()) loadRepo(source.trim());
            else runSearch(source.trim());
        } else {
            runSearch("");
        }
    }

    private LinearLayout sortRow;

    @Override protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        io.shutdownNow();
        super.onDestroy();
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Theme.bg(this));

        LinearLayout bar = Ui.bar(this, i18n.t("Download a model"),
                new View.OnClickListener() {
                    @Override public void onClick(View v) { finish(); }
                });
        spinner = new ProgressBar(this, null,
                android.R.attr.progressBarStyleSmall);
        spinner.setVisibility(View.GONE);
        bar.addView(spinner);
        root.addView(bar);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(Ui.dp(this, 16), Ui.dp(this, 4),
                Ui.dp(this, 16), Ui.dp(this, 16));

        LinearLayout searchRow = new LinearLayout(this);
        searchRow.setOrientation(LinearLayout.HORIZONTAL);
        queryInput = Ui.input(this, i18n.t(
                "Model name, link or search (e.g. Qwen/Qwen3-8B)"));
        Ui.setInputIcon(this, queryInput, Theme.from(this), R.drawable.ic_cpu);
        queryInput.setSingleLine(true);
        queryInput.setImeOptions(
                android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        queryInput.setOnEditorActionListener(
                new TextView.OnEditorActionListener() {
                    @Override public boolean onEditorAction(TextView v,
                            int actionId, android.view.KeyEvent event) {
                        submitQuery();
                        return true;
                    }
                });
        queryInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a,
                    int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a,
                    int b, int c) {}
            @Override public void afterTextChanged(Editable e) {
                String q = e.toString().trim();
                if (pendingSearch != null)
                    handler.removeCallbacks(pendingSearch);
                // A repo name/link opens on Enter (upstream); free text
                // searches after a short pause.
                if (HuggingFace.looksLikeRepo(q)
                        && repo == null) return;
                pendingSearch = new Runnable() {
                    @Override public void run() {
                        if (repo == null) runSearch(q);
                    }
                };
                handler.postDelayed(pendingSearch, 350);
            }
        });
        searchRow.addView(queryInput, Ui.weight());
        TextView openBtn = Ui.primaryButton(this, i18n.t("Open"), R.drawable.ic_search,
                new View.OnClickListener() {
                    @Override public void onClick(View v) { submitQuery(); }
                });
        LinearLayout.LayoutParams ob = Ui.wrap();
        ob.leftMargin = Ui.dp(this, 8);
        searchRow.addView(openBtn, ob);
        content.addView(searchRow);

        // Sort choice (Android addition; upstream sorts by downloads for a
        // query and trending for the empty list).
        sortRow = new LinearLayout(this);
        sortRow.setOrientation(LinearLayout.HORIZONTAL);
        sortRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams sr = Ui.matchWrap();
        sr.topMargin = Ui.dp(this, 6);
        sortRow.setLayoutParams(sr);
        renderSortRow();
        content.addView(sortRow);

        problemView = Ui.small(this, "");
        problemView.setTextColor(Theme.danger(this));
        problemView.setVisibility(View.GONE);
        LinearLayout.LayoutParams pp = Ui.matchWrap();
        pp.topMargin = Ui.dp(this, 8);
        problemView.setLayoutParams(pp);
        content.addView(problemView);

        tokenCard = buildTokenCard();
        tokenCard.setVisibility(View.GONE);
        content.addView(tokenCard);

        body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        content.addView(body);

        statusView = Ui.small(this, "");
        LinearLayout.LayoutParams sp = Ui.matchWrap();
        sp.topMargin = Ui.dp(this, 10);
        statusView.setLayoutParams(sp);
        content.addView(statusView);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(content);
        root.addView(scroll, Ui.weightTall());

        footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        footer.setPadding(Ui.dp(this, 16), Ui.dp(this, 10),
                Ui.dp(this, 16), Ui.dp(this, 12));
        footer.setBackgroundColor(Theme.surface(this));
        footer.setVisibility(View.GONE);
        TextView later = Ui.button(this, i18n.t("Download later"), R.drawable.ic_clock,
                new View.OnClickListener() {
                    @Override public void onClick(View v) { download("later"); }
                });
        footer.addView(later);
        TextView now = Ui.button(this, i18n.t("Start now"), R.drawable.ic_play,
                new View.OnClickListener() {
                    @Override public void onClick(View v) { download("now"); }
                });
        LinearLayout.LayoutParams np = Ui.wrap();
        np.leftMargin = Ui.dp(this, 8);
        footer.addView(now, np);
        footer.addView(Ui.spacer(this));
        downloadButton = Ui.primaryButton(this, i18n.t("Download"), R.drawable.ic_download,
                new View.OnClickListener() {
                    @Override public void onClick(View v) { download("queue"); }
                });
        footer.addView(downloadButton);
        root.addView(footer);

        if (i18n.isRtl()) root.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        Ui.applyInsets(root);
        setContentView(root);
    }

    /** Refresh only the sort chips without recreating the entire view tree. */
    private void renderSortRow() {
        if (sortRow == null) return;
        sortRow.removeAllViews();
        TextView sortLabel = Ui.small(this, i18n.t("Sort by"));
        sortRow.addView(sortLabel);
        final String[][] sorts = {
            {"", "Most downloaded"}, {"trendingScore", "Trending"},
            {"likes", "Most liked"}};
        int[] sortIcons = {R.drawable.ic_download, R.drawable.ic_trending_up,
                R.drawable.ic_heart};
        for (int oi = 0; oi < sorts.length; oi++) {
            final String[] option = sorts[oi];
            final TextView chip = Ui.chip(this, i18n.t(option[1]),
                    sort.equals(option[0]), sortIcons[oi]);
            LinearLayout.LayoutParams cp = Ui.wrap();
            cp.leftMargin = Ui.dp(this, 6);
            chip.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (sort.equals(option[0])) return;
                    sort = option[0];
                    renderSortRow();
                    if (repo == null)
                        runSearch(queryInput.getText().toString().trim());
                }
            });
            sortRow.addView(chip, cp);
        }
    }

    private LinearLayout buildTokenCard() {
        LinearLayout card = Ui.card(this);
        LinearLayout.LayoutParams lp = Ui.matchWrap();
        lp.topMargin = Ui.dp(this, 10);
        card.setLayoutParams(lp);
        TextView title = Ui.label(this, i18n.t("Access token"));
        card.addView(title);
        TextView hint = Ui.small(this, i18n.t(
                "Needed for gated and private models. It is sent only to "
                + "the Hugging Face server, never stored with a download."));
        card.addView(hint);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rp = Ui.matchWrap();
        rp.topMargin = Ui.dp(this, 8);
        row.setLayoutParams(rp);
        tokenInput = Ui.input(this, "hf_…");
        tokenInput.setSingleLine(true);
        tokenInput.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        row.addView(tokenInput, Ui.weight());
        TextView save = Ui.primaryButton(this, i18n.t("Save"), R.drawable.ic_key_round,
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        String token = HuggingFace.cleanToken(
                                tokenInput.getText().toString());
                        HfApi.saveToken(ModelActivity.this, token);
                        tokenInput.setText("");
                        Toast.makeText(ModelActivity.this,
                                i18n.t("Token saved"), Toast.LENGTH_SHORT)
                                .show();
                        if (repo != null) loadRepo(repo.id);
                        else runSearch(queryInput.getText().toString().trim());
                    }
                });
        LinearLayout.LayoutParams sv = Ui.wrap();
        sv.leftMargin = Ui.dp(this, 8);
        row.addView(save, sv);
        card.addView(row);
        TextView create = Ui.link(this, i18n.t("Create a token"), R.drawable.ic_external_link,
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        openUrl("https://huggingface.co/settings/tokens");
                    }
                });
        LinearLayout.LayoutParams cp = Ui.matchWrap();
        cp.topMargin = Ui.dp(this, 6);
        create.setLayoutParams(cp);
        card.addView(create);
        return card;
    }

    private void openUrl(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Exception e) {
            Toast.makeText(this, url, Toast.LENGTH_LONG).show();
        }
    }

    private void submitQuery() {
        String q = queryInput.getText().toString().trim();
        if (q.isEmpty()) {
            repo = null;
            runSearch("");
            return;
        }
        HuggingFace.Link link = HuggingFace.parse(q, settings.hfEndpoint());
        if (link != null && link.isRepo()) loadRepo(q);
        else {
            repo = null;
            runSearch(q);
        }
    }

    // ---------------------------------------------------------------- data
    private void runSearch(final String query) {
        final int gen = ++generation;
        searching = true;
        spinner.setVisibility(View.VISIBLE);
        final String sortBy = sort;
        io.execute(new Runnable() {
            @Override public void run() {
                try {
                    final List<HuggingFace.Hit> result = HfApi.search(
                            ModelActivity.this, query, sortBy);
                    handler.post(new Runnable() {
                        @Override public void run() {
                            if (gen != generation || isFinishing() || isDestroyed()) return;
                            searching = false;
                            spinner.setVisibility(View.GONE);
                            hits = result;
                            showProblem(null);
                            render();
                        }
                    });
                } catch (final HfApi.HfException e) {
                    handler.post(new Runnable() {
                        @Override public void run() {
                            if (gen != generation || isFinishing() || isDestroyed()) return;
                            searching = false;
                            spinner.setVisibility(View.GONE);
                            hits = new ArrayList<>();
                            showProblem(problemText(e.problem));
                            render();
                        }
                    });
                }
            }
        });
    }

    private void loadRepo(final String input) {
        final int gen = ++generation;
        loadingRepo = true;
        spinner.setVisibility(View.VISIBLE);
        final String fUri = folderUri;
        io.execute(new Runnable() {
            @Override public void run() {
                try {
                    final HuggingFace.Repo loaded = HfApi.repo(
                            ModelActivity.this, input);
                    final Map<String, String> foundPresent = computePresentFor(loaded, fUri);
                    handler.post(new Runnable() {
                        @Override public void run() {
                            if (gen != generation || isFinishing() || isDestroyed()) return;
                            loadingRepo = false;
                            spinner.setVisibility(View.GONE);
                            repo = loaded;
                            queryInput.setText(loaded.id);
                            suggestion = loaded.suggestion;
                            chosenVariant = suggestion.variant;
                            extrasOn = true;
                            present.clear();
                            present.putAll(foundPresent);
                            applySelection();
                            selected.removeAll(present.keySet());
                            showProblem(null);
                            render();
                        }
                    });
                } catch (final HfApi.HfException e) {
                    handler.post(new Runnable() {
                        @Override public void run() {
                            if (gen != generation || isFinishing() || isDestroyed()) return;
                            loadingRepo = false;
                            spinner.setVisibility(View.GONE);
                            repo = null;
                            showProblem(problemText(e.problem));
                            maybeTokenCard(e.problem);
                            render();
                        }
                    });
                }
            }
        });
    }

    private void refreshPresentAsync() {
        final HuggingFace.Repo r = repo;
        if (r == null) {
            present.clear();
            render();
            return;
        }
        final String fUri = folderUri;
        final int gen = ++generation;
        io.execute(() -> {
            final Map<String, String> found = computePresentFor(r, fUri);
            handler.post(() -> {
                if (gen != generation || isFinishing() || isDestroyed()) return;
                present.clear();
                present.putAll(found);
                selected.removeAll(present.keySet());
                render();
            });
        });
    }

    private void applySelection() {
        selected.clear();
        if (suggestion == null) return;
        if (!suggestion.variants.isEmpty()) {
            for (HuggingFace.Variant v : suggestion.variants)
                if (v.label.equals(chosenVariant)) selected.addAll(v.files);
            if (extrasOn) selected.addAll(suggestion.extras);
            // Essentials (config/tokenizer) ride along with the quant.
            for (String f : suggestion.files)
                if (!isVariantFile(f)) selected.add(f);
        } else {
            selected.addAll(suggestion.files);
        }
    }

    private boolean isVariantFile(String path) {
        for (HuggingFace.Variant v : suggestion.variants)
            if (v.files.contains(path)) return true;
        return suggestion.extras.contains(path);
    }

    /** Files already downloaded or in the list start unselected. Runs off UI thread. */
    private Map<String, String> computePresentFor(HuggingFace.Repo r, String fUri) {
        Map<String, String> out = new LinkedHashMap<>();
        if (r == null) return out;
        String endpoint = settings.hfEndpoint();
        Set<String> listedUrls = new HashSet<>();
        for (Models.DownloadItem d : Db.get(this).downloads())
            if (!"trashed".equals(d.status) && !"failed".equals(d.status))
                listedUrls.add(d.url);
        String subdir = fUri == null
                ? HuggingFace.modelSubdir(r.kind, r.id)
                : HuggingFace.modelSubdirInFolder(r.kind, r.id);
        for (HuggingFace.RepoFile f : r.files) {
            String url = HuggingFace.fileUrl(
                    HuggingFace.endpoint(endpoint), r.kind, r.id,
                    r.sha, f.path);
            if (listedUrls.contains(url)) {
                out.put(f.path, "listed");
                continue;
            }
            if (f.size <= 0) continue;
            String rel = subdir + "/" + f.path;
            int slash = rel.lastIndexOf('/');
            String dir = rel.substring(0, slash);
            String name = rel.substring(slash + 1);
            long onDisk;
            if (fUri != null) {
                String relInFolder = HuggingFace.modelSubdirInFolder(
                        r.kind, r.id)
                        + "/" + f.path;
                onDisk = Storage.safLength(this, Uri.parse(fUri),
                        relInFolder);
            } else {
                onDisk = Storage.mediaStoreLength(this,
                        "Download/Prism/" + dir, name);
            }
            if (onDisk == f.size) out.put(f.path, "disk");
        }
        return out;
    }

    private String problemText(HuggingFace.Problem p) {
        if (p == null) return null;
        switch (p) {
            case NEEDS_TOKEN:
                return i18n.t("This model needs an access token. "
                        + "Add yours below, then try again.");
            case GATED:
                return i18n.t("This is a gated model. Accept its licence on "
                        + "Hugging Face and add an access token, then try again.");
            case BAD_TOKEN:
                return i18n.t("Hugging Face did not accept this access "
                        + "token. Check it and try again.");
            case NOT_FOUND:
                return i18n.t("Not found. Check the model name or link.");
            case RATE_LIMITED:
                return i18n.t("Hugging Face is rate-limiting requests. "
                        + "Wait a little and try again.");
            case NETWORK:
                return i18n.t("Could not reach Hugging Face. "
                        + "Check the connection (or the server in Settings).");
            default:
                return i18n.t("Hugging Face returned an error. "
                        + "Try again in a little while.");
        }
    }

    private void showProblem(String text) {
        if (text == null) {
            problemView.setVisibility(View.GONE);
        } else {
            problemView.setText(text);
            problemView.setVisibility(View.VISIBLE);
        }
        if (repo == null && text == null) tokenCard.setVisibility(View.GONE);
    }

    private void maybeTokenCard(HuggingFace.Problem p) {
        boolean show = p == HuggingFace.Problem.NEEDS_TOKEN
                || p == HuggingFace.Problem.BAD_TOKEN
                || (p == HuggingFace.Problem.GATED
                        && !HfApi.hasToken(this));
        tokenCard.setVisibility(show ? View.VISIBLE : View.GONE);
    }

    // -------------------------------------------------------------- render
    private void render() {
        body.removeAllViews();
        if (repo != null) renderRepo();
        else renderHits();
        updateStatus();
    }

    private void renderHits() {
        footer.setVisibility(View.GONE);
        if (hits == null) {
            body.addView(Ui.small(this, searching
                    ? i18n.t("Searching…") : i18n.t("Trending models")));
            return;
        }
        String q = queryInput.getText().toString().trim();
        TextView heading = Ui.section(this, q.isEmpty()
                ? i18n.t("Trending models") : i18n.t("Models"));
        body.addView(heading);
        if (hits.isEmpty()) {
            body.addView(Ui.empty(this, i18n.t("No models found.")));
            return;
        }
        for (final HuggingFace.Hit hit : hits) {
            LinearLayout row = Ui.card(this);
            LinearLayout.LayoutParams lp = Ui.matchWrap();
            lp.topMargin = Ui.dp(this, 8);
            row.setLayoutParams(lp);
            row.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    loadRepo(hit.id);
                }
            });
            LinearLayout titleRow = new LinearLayout(this);
            titleRow.setOrientation(LinearLayout.HORIZONTAL);
            titleRow.setGravity(Gravity.CENTER_VERTICAL);
            TextView name = Ui.label(this, hit.id);
            titleRow.addView(name, Ui.weight());
            if (hit.gguf)
                titleRow.addView(Ui.badge(this, "GGUF", Theme.accent(this), R.drawable.ic_cpu));
            if (hit.gated)
                titleRow.addView(Ui.badge(this, i18n.t("Gated"),
                        Theme.danger(this), R.drawable.ic_lock));
            row.addView(titleRow);
            String meta = i18n.t("{count} downloads", "count",
                    Format.count(hit.downloads));
            if (hit.likes > 0)
                meta += " · " + i18n.t("{count} likes", "count",
                        Format.count(hit.likes));
            if (hit.pipelineTag != null && !hit.pipelineTag.isEmpty())
                meta += " · " + hit.pipelineTag;
            row.addView(Ui.small(this, meta));
            body.addView(row);
        }
    }

    private void renderRepo() {
        footer.setVisibility(View.VISIBLE);
        tokenCard.setVisibility(
                repo.gated && !HfApi.hasToken(this)
                        ? View.VISIBLE : View.GONE);
        // Back to search.
        TextView back = Ui.link(this, i18n.t("Search models"),
                R.drawable.ic_chevron_left,
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        repo = null;
                        queryInput.setText("");
                        runSearch("");
                        render();
                    }
                });
        LinearLayout.LayoutParams bp = Ui.matchWrap();
        bp.topMargin = Ui.dp(this, 8);
        back.setLayoutParams(bp);
        body.addView(back);

        LinearLayout card = Ui.card(this);
        LinearLayout.LayoutParams cp = Ui.matchWrap();
        cp.topMargin = Ui.dp(this, 8);
        card.setLayoutParams(cp);
        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView name = Ui.title(this, repo.id);
        titleRow.addView(name, Ui.weight());
        if (repo.gguf) titleRow.addView(Ui.badge(this, "GGUF", Theme.accent(this), R.drawable.ic_cpu));
        if (repo.gated)
            titleRow.addView(Ui.badge(this, i18n.t("Gated"),
                    Theme.danger(this), R.drawable.ic_lock));
        if (repo.kind == HuggingFace.Kind.DATASET)
            titleRow.addView(Ui.badge(this, i18n.t("Dataset"),
                    Theme.muted(this), R.drawable.ic_database));
        card.addView(titleRow);
        StringBuilder meta = new StringBuilder();
        if (repo.pipelineTag != null && !repo.pipelineTag.isEmpty())
            meta.append(repo.pipelineTag).append(" · ");
        meta.append(i18n.t("{count} downloads", "count",
                Format.count(repo.downloads)));
        meta.append(" · ").append(i18n.t("{count} likes", "count",
                Format.count(repo.likes)));
        if (repo.library != null && !repo.library.isEmpty())
            meta.append(" · ").append(repo.library);
        card.addView(Ui.small(this, meta.toString()));
        TextView open = Ui.link(this, i18n.t("Open on Hugging Face"),
                R.drawable.ic_external_link,
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        openUrl(HuggingFace.pageUrl(settings.hfEndpoint(),
                                repo.kind, repo.id));
                    }
                });
        LinearLayout.LayoutParams op = Ui.matchWrap();
        op.topMargin = Ui.dp(this, 4);
        open.setLayoutParams(op);
        card.addView(open);
        body.addView(card);

        // Quantization variants.
        if (suggestion != null && !suggestion.variants.isEmpty()) {
            body.addView(Ui.section(this, i18n.t("Quantization")));
            HorizontalScrollView hsv = new HorizontalScrollView(this);
            hsv.setHorizontalScrollBarEnabled(false);
            LinearLayout chips = new LinearLayout(this);
            chips.setOrientation(LinearLayout.HORIZONTAL);
            for (final HuggingFace.Variant v : suggestion.variants) {
                String label = v.label + " · " + Format.bytes(v.size);
                TextView chip = Ui.chip(this, label,
                        v.label.equals(chosenVariant),
                        v.label.equals(suggestion.variant)
                                ? R.drawable.ic_star : 0);
                LinearLayout.LayoutParams lp = Ui.wrap();
                lp.rightMargin = Ui.dp(this, 6);
                chip.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v2) {
                        chosenVariant = v.label;
                        applySelection();
                        selected.removeAll(present.keySet());
                        render();
                    }
                });
                chips.addView(chip, lp);
            }
            hsv.addView(chips);
            body.addView(hsv);
            if (!suggestion.extras.isEmpty()) {
                CheckBox extras = Ui.checkBox(this);
                extras.setText(i18n.t(
                        "Also download the vision file (mmproj)"));
                extras.setTextColor(Theme.text(this));
                extras.setChecked(extrasOn);
                extras.setOnCheckedChangeListener(
                        new CompoundButton.OnCheckedChangeListener() {
                            @Override public void onCheckedChanged(
                                    CompoundButton b, boolean checked) {
                                extrasOn = checked;
                                applySelection();
                                selected.removeAll(present.keySet());
                                render();
                            }
                        });
                body.addView(extras);
            }
        }

        // Files.
        LinearLayout filesHead = new LinearLayout(this);
        filesHead.setOrientation(LinearLayout.HORIZONTAL);
        filesHead.setGravity(Gravity.CENTER_VERTICAL);
        filesHead.addView(Ui.section(this, i18n.t("Files")), Ui.weight());
        filesHead.addView(Ui.link(this, i18n.t("Recommended"), R.drawable.ic_star,
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        applySelection();
                        selected.removeAll(present.keySet());
                        render();
                    }
                }));
        TextView all = Ui.link(this, i18n.t("Select all"), R.drawable.ic_list_checks,
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        for (HuggingFace.RepoFile f : repo.files)
                            selected.add(f.path);
                        render();
                    }
                });
        LinearLayout.LayoutParams alp = Ui.wrap();
        alp.leftMargin = Ui.dp(this, 12);
        filesHead.addView(all, alp);
        TextView none = Ui.link(this, i18n.t("None"), R.drawable.ic_x,
                new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        selected.clear();
                        render();
                    }
                });
        LinearLayout.LayoutParams nlp = Ui.wrap();
        nlp.leftMargin = Ui.dp(this, 12);
        filesHead.addView(none, nlp);
        body.addView(filesHead);

        if (repo.files.isEmpty()) {
            body.addView(Ui.empty(this,
                    i18n.t("This repository has no files.")));
        } else {
            renderFileTree();
        }

        // Save to.
        body.addView(Ui.section(this, i18n.t("Save to")));
        LinearLayout folderCard = Ui.card(this);
        String subdir = folderUri == null
                ? HuggingFace.modelSubdir(repo.kind, repo.id)
                : HuggingFace.modelSubdirInFolder(repo.kind, repo.id);
        String shown = folderUri == null
                ? "Download/Prism/" + subdir
                : (folderLabel == null || folderLabel.isEmpty()
                        ? i18n.t("Custom folder") : folderLabel)
                        + "/" + subdir;
        folderCard.addView(Ui.label(this, shown));
        folderCard.addView(Ui.small(this, folderUri == null
                ? i18n.t("Models folder: Download/Prism/Models")
                : i18n.t("Picked folder — models keep the "
                        + "owner/name layout (LM Studio reads this)")));
        LinearLayout folderRow = new LinearLayout(this);
        folderRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams frp = Ui.matchWrap();
        frp.topMargin = Ui.dp(this, 8);
        folderRow.setLayoutParams(frp);
        folderRow.addView(Ui.button(this, i18n.t("Browse…"), R.drawable.ic_folder_open,
                new View.OnClickListener() {
                    @Override public void onClick(View v) { pickFolder(); }
                }));
        if (folderUri != null) {
            TextView reset = Ui.button(this, i18n.t("Use default folder"),
                    R.drawable.ic_rotate_ccw,
                    new View.OnClickListener() {
                        @Override public void onClick(View v) {
                            folderUri = null;
                            folderLabel = null;
                            settings.setHfFolder(null, null);
                            refreshPresentAsync();
                        }
                    });
            LinearLayout.LayoutParams rp2 = Ui.wrap();
            rp2.leftMargin = Ui.dp(ModelActivity.this, 8);
            folderRow.addView(reset, rp2);
        }
        folderCard.addView(folderRow);
        body.addView(folderCard);
    }

    private void renderFileTree() {
        // Folder groups in first-seen order; files indented under them.
        Map<String, List<HuggingFace.RepoFile>> groups =
                new LinkedHashMap<>();
        for (HuggingFace.RepoFile f : repo.files) {
            int slash = f.path.lastIndexOf('/');
            String dir = slash > 0 ? f.path.substring(0, slash) : "";
            List<HuggingFace.RepoFile> list = groups.get(dir);
            if (list == null) {
                list = new ArrayList<>();
                groups.put(dir, list);
            }
            list.add(f);
        }
        LinearLayout card = Ui.card(this);
        boolean first = true;
        for (Map.Entry<String, List<HuggingFace.RepoFile>> e
                : groups.entrySet()) {
            if (!e.getKey().isEmpty()) {
                TextView dirView = Ui.small(this, e.getKey() + "/");
                Ui.setLeadingIcon(dirView, R.drawable.ic_folder,
                        Theme.muted(this), 16);
                dirView.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
                LinearLayout.LayoutParams dp = Ui.matchWrap();
                dp.topMargin = first ? 0 : Ui.dp(this, 10);
                dirView.setLayoutParams(dp);
                card.addView(dirView);
            }
            for (final HuggingFace.RepoFile f : e.getValue()) {
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(e.getKey().isEmpty() ? 0 : Ui.dp(this, 16),
                        Ui.dp(this, 3), 0, Ui.dp(this, 3));
                CheckBox box = Ui.checkBox(this);
                box.setChecked(selected.contains(f.path));
                box.setContentDescription(f.path);
                box.setOnCheckedChangeListener(
                        new CompoundButton.OnCheckedChangeListener() {
                            @Override public void onCheckedChanged(
                                    CompoundButton b, boolean checked) {
                                if (checked) selected.add(f.path);
                                else selected.remove(f.path);
                                updateStatus();
                            }
                        });
                row.addView(box);
                String name = f.path.substring(f.path.lastIndexOf('/') + 1);
                TextView label = Ui.body(this, name);
                label.setSingleLine(false);
                Ui.setLeadingIcon(label, Ui.fileIconRes(name),
                        Theme.muted(this), 16);
                row.addView(label, Ui.weight());
                String state = present.get(f.path);
                if (state != null)
                    row.addView(Ui.badge(this,
                            "disk".equals(state)
                                    ? i18n.t("Downloaded")
                                    : i18n.t("In the list"),
                            Theme.success(this),
                            "disk".equals(state)
                                    ? R.drawable.ic_circle_check
                                    : R.drawable.ic_list));
                TextView size = Ui.small(this,
                        f.size <= 0 ? "—" : Format.bytes(f.size));
                LinearLayout.LayoutParams szp = Ui.wrap();
                szp.leftMargin = Ui.dp(this, 8);
                row.addView(size, szp);
                card.addView(row);
            }
            first = false;
        }
        body.addView(card);
    }

    private long selectedTotal() {
        long total = 0;
        if (repo == null) return 0;
        for (HuggingFace.RepoFile f : repo.files)
            if (selected.contains(f.path) && f.size > 0) total += f.size;
        return total;
    }

    private void updateStatus() {
        if (repo == null) {
            statusView.setText("");
            return;
        }
        long total = selectedTotal();
        long free = Storage.freeSpace();
        String text = i18n.t("{count} files · {size}", "count",
                selected.size(), "size", Format.bytes(total));
        if (free >= 0)
            text += " · " + i18n.t("{size} free", "size",
                    Format.bytes(free));
        statusView.setText(text);
        boolean lowSpace = free >= 0 && total > free && folderUri == null;
        if (lowSpace)
            statusView.setText(text + "\n" + i18n.t(
                    "Not enough free space for this model."));
        statusView.setTextColor(lowSpace
                ? Theme.danger(this) : Theme.muted(this));
        boolean canDownload = !selected.isEmpty() && !lowSpace
                && !(repo.gated && !HfApi.hasToken(this));
        downloadButton.setEnabled(canDownload);
        downloadButton.setAlpha(canDownload ? 1f : 0.45f);
    }

    private void pickFolder() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            startActivityForResult(intent, REQ_FOLDER);
        } catch (Exception e) {
            Toast.makeText(this, i18n.t("No file picker available"),
                    Toast.LENGTH_SHORT).show();
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode,
            Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_FOLDER || resultCode != RESULT_OK
                || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        try {
            getContentResolver().takePersistableUriPermission(uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                            | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        } catch (Exception ignored) {}
        folderUri = uri.toString();
        folderLabel = Storage.safDisplayName(this, uri);
        settings.setHfFolder(folderUri, folderLabel);
        refreshPresentAsync();
    }

    private void download(String mode) {
        if (repo == null || selected.isEmpty()) return;
        if (repo.gated && !HfApi.hasToken(this)) {
            tokenCard.setVisibility(View.VISIBLE);
            Toast.makeText(this, problemText(HuggingFace.Problem.GATED),
                    Toast.LENGTH_LONG).show();
            return;
        }
        List<HuggingFace.RepoFile> chosen = new ArrayList<>();
        for (HuggingFace.RepoFile f : repo.files)
            if (selected.contains(f.path)) chosen.add(f);
        String subdir = folderUri == null
                ? HuggingFace.modelSubdir(repo.kind, repo.id)
                : HuggingFace.modelSubdirInFolder(repo.kind, repo.id);
        int added = Manager.get(this).addModelFiles(repo, chosen, subdir,
                folderUri, folderLabel, mode);
        Toast.makeText(this, i18n.t(
                "Added {count} files to the download list", "count", added),
                Toast.LENGTH_SHORT).show();
        finish();
    }
}
