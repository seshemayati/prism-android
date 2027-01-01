package com.sepehr.prism.ui;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.*;
import android.view.*;
import android.widget.*;
import com.sepehr.prism.R;
import com.sepehr.prism.core.HuggingFace;
import com.sepehr.prism.core.ListPrep;
import com.sepehr.prism.data.*;
import com.sepehr.prism.data.Models.*;
import com.sepehr.prism.i18n.I18n;
import com.sepehr.prism.service.*;
import com.sepehr.prism.util.Format;
import java.util.*;

/**
 * Main window mirroring upstream MainWindow: glass sidebar (Library /
 * Categories / Queues / Tools / Trash, total speed, theme, Settings) becomes
 * a drawer on phones; toolbar with Add URL, search and overflow; download
 * table becomes cards with the same columns (name, size, status, progress,
 * speed, eta, added).
 */
public final class MainActivity extends Activity implements Manager.Observer {
    private Theme th;
    private I18n i18n;
    private Manager manager;
    private ListView list;
    private DownloadAdapter adapter;
    private FrameLayout drawerWrap;
    private LinearLayout sidebar;
    private View scrim;
    private EditText searchIn;
    private TextView titleView, totalSpeedView, countView, activeView, finishedView;
    private LinearLayout activeCard;
    private Visuals.SpeedGraphView spark;
    private final List<TextView> chipViews = new ArrayList<>();
    private final List<String> chipKeys = new ArrayList<>();
    private long lastSparkPush;
    private String filter = "all";       // all|unfinished|finished|trash|cat:<key>|queue:<id>
    private String query = "";
    private List<DownloadItem> visible = new ArrayList<>();
    private static final int REQ_FOLDER = 42;
    private static final int REQ_TORRENT = 43;
    private boolean clipboardChecked;
    private TextView emptyView;
    private LinearLayout notifBanner;
    private boolean notifAskedThisSession;
    private LinearLayout emptyBox;
    private final Handler refreshHandler = new Handler(Looper.getMainLooper());
    private boolean refreshPending;
    private String lastListSignature = "";
    private static final int[] CHIP_ICONS = {
            R.drawable.ic_layout_grid, R.drawable.ic_hourglass,
            R.drawable.ic_circle_check, R.drawable.ic_trash_2};
    private static final String[] CHIP_LABELS = {
            "All downloads", "Unfinished", "Finished", "Trash"};
    private String lastFilterRendered;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        th = Theme.from(this);
        i18n = I18n.get(this);
        manager = Manager.get(this);
        manager.recover();
        Scheduler.rescheduleAll(this);
        Notify.ensureChannels(this);
        buildUi();
        manager.addObserver(this);
        handleIntent(getIntent());
        refresh();
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    @Override protected void onResume() {
        super.onResume();
        refresh();
        checkClipboard();
    }

    @Override protected void onDestroy() {
        refreshHandler.removeCallbacksAndMessages(null);
        refreshPending = false;
        manager.removeObserver(this);
        super.onDestroy();
    }

    // ------------------------------------------------------------------- UI
    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackground(th.ambientBackground());
        if (i18n.isRtl()) root.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);

        LinearLayout main = new LinearLayout(this);
        main.setOrientation(LinearLayout.VERTICAL);
        main.setPadding(Ui.dp(this, 20), 0, Ui.dp(this, 20), 0);
        // Don't let the search field grab focus (and pop the keyboard) on launch.
        main.setFocusableInTouchMode(true);
        main.requestFocus();

        // Header (Noir reference): lime mark + wordmark, circular icon
        // buttons, lime circular + as the primary Add URL action.
        LinearLayout header = Ui.row(this);
        header.setPadding(0, Ui.dp(this, 14), 0, Ui.dp(this, 4));
        TextView mark = Ui.iconChip(this, th, R.drawable.ic_gem, th.accentContrast,
                th.accentSolid, 44);
        mark.setBackground(th.solid(th.accentSolid, 14, Ui.density(this)));
        header.addView(mark);
        header.addView(Ui.gap(this, 12));
        header.addView(Ui.text(this, th, "Prism", 22, th.textPrimary, true),
                Ui.weight(1));
        Button searchBtn = iconButton(R.drawable.ic_search, i18n.t("Search downloads"));
        searchBtn.setOnClickListener(v -> {
            searchIn.requestFocus();
            android.view.inputmethod.InputMethodManager imm =
                    getSystemService(android.view.inputmethod.InputMethodManager.class);
            if (imm != null) imm.showSoftInput(searchIn, 0);
        });
        header.addView(searchBtn);
        header.addView(Ui.gap(this, 8));
        Button overflow = iconButton(R.drawable.ic_ellipsis_vertical, i18n.t("More options"));
        overflow.setOnClickListener(v -> showOverflow(overflow));
        header.addView(overflow);
        header.addView(Ui.gap(this, 8));
        Button addBtn = Ui.circleAccentButton(this, th, R.drawable.ic_plus, i18n.t("Add URL"));
        addBtn.setOnClickListener(v -> Dialogs.addDownload(this, th, null, null, null, this::pickFolder));
        header.addView(addBtn);
        main.addView(header, Ui.matchWrap());

        // Big title + count, like reference "Servers · 15 SERVERS".
        LinearLayout titleRow = Ui.row(this);
        titleRow.setPadding(0, Ui.dp(this, 18), 0, 0);
        titleView = Ui.bigTitle(this, th, i18n.t("All downloads"));
        titleRow.addView(titleView, Ui.weight(1));
        countView = Ui.sectionLabel(this, th, "");
        titleRow.addView(countView);
        main.addView(titleRow, Ui.matchWrap());

        // Pill search, always visible like the reference.
        searchIn = Ui.input(this, th, i18n.t("Search downloads"));
        Ui.setSearchIcon(this, searchIn, th);
        searchIn.setSingleLine(true);
        searchIn.addTextChangedListener(new Dialogs.SimpleWatcher() {
            @Override public void afterTextChanged(android.text.Editable s) {
                query = s.toString().trim().toLowerCase(Locale.ROOT);
                refresh();
            }
        });
        LinearLayout.LayoutParams searchLp = Ui.matchWrap();
        searchLp.topMargin = Ui.dp(this, 16);
        main.addView(searchIn, searchLp);

        // Filter chips with counts (selected = white pill).
        HorizontalScrollView chipScroll = new HorizontalScrollView(this);
        chipScroll.setHorizontalScrollBarEnabled(false);
        chipScroll.setHorizontalFadingEdgeEnabled(true);
        chipScroll.setFadingEdgeLength(Ui.dp(this, 36));
        LinearLayout chips = Ui.row(this);
        chips.setPadding(0, Ui.dp(this, 14), 0, Ui.dp(this, 2));
        String[][] chipDefs = {{"all", "All downloads"}, {"unfinished", "Unfinished"},
                {"finished", "Finished"}, {"trash", "Trash"}};
        int[] chipIcons = {R.drawable.ic_layout_grid, R.drawable.ic_hourglass,
                R.drawable.ic_circle_check, R.drawable.ic_trash_2};
        for (int ci = 0; ci < chipDefs.length; ci++) {
            String[] def = chipDefs[ci];
            TextView chip = Ui.chip(this, i18n.t(def[1]), def[0].equals(filter),
                    chipIcons[ci]);
            chip.setOnClickListener(v -> {
                filter = def[0];
                titleView.setText(i18n.t(def[1]));
                refresh();
            });
            chipViews.add(chip);
            chipKeys.add(def[0]);
            chips.addView(chip);
            chips.addView(Ui.gap(this, 8));
        }
        chipScroll.addView(chips);
        main.addView(chipScroll, Ui.matchWrap());

        // Notification permission banner: shown only while notifications
        // are actually invisible (permission denied / channel off), with
        // a one-tap fix. Without this the download notification silently
        // never appears on Android 13+/HyperOS.
        notifBanner = Ui.card(this);
        TextView bannerText = Ui.text(this, th,
                i18n.t("Notifications are off — download progress and "
                        + "completion notices won't show."),
                Theme.TEXT_SM, th.textPrimary, true);
        notifBanner.addView(bannerText, Ui.matchWrap());
        Button bannerBtn = Ui.primaryButton(this, th,
                i18n.t("Allow notifications"), R.drawable.ic_bell);
        bannerBtn.setOnClickListener(v -> requestNotificationPermission(true));
        LinearLayout.LayoutParams bannerBtnLp = Ui.matchWrap();
        bannerBtnLp.topMargin = Ui.dp(this, 10);
        notifBanner.addView(bannerBtn, bannerBtnLp);
        LinearLayout.LayoutParams bannerLp = Ui.matchWrap();
        bannerLp.topMargin = Ui.dp(this, 14);
        notifBanner.setVisibility(View.GONE);
        main.addView(notifBanner, bannerLp);

        // Stat cards: total speed + sparkline, active/finished counts.
        LinearLayout stats = Ui.row(this);
        LinearLayout.LayoutParams statsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 134));
        statsLp.topMargin = Ui.dp(this, 14);
        LinearLayout speedCard = Ui.card(this);
        TextView speedLabel = Ui.sectionLabel(this, th, i18n.t("Total speed"));
        Ui.setLeadingIcon(speedLabel, R.drawable.ic_gauge, th.textTertiary, 16);
        speedCard.addView(speedLabel);
        totalSpeedView = Ui.text(this, th, "0 B/s", 28, th.textPrimary, true);
        Ui.singleLine(totalSpeedView);
        speedCard.addView(totalSpeedView);
        spark = new Visuals.SpeedGraphView(this, th);
        LinearLayout.LayoutParams sparkLp = Ui.matchWrap();
        sparkLp.height = Ui.dp(this, 34);
        speedCard.addView(spark, sparkLp);
        stats.addView(speedCard, Ui.weightMatch(1));
        stats.addView(Ui.gap(this, 12));
        activeCard = Ui.card(this);
        activeCard.addView(Ui.sectionLabel(this, th, i18n.t("Downloading")));
        activeView = Ui.text(this, th, "0", 28, th.textPrimary, true);
        activeCard.addView(activeView);
        finishedView = Ui.text(this, th, "", Theme.TEXT_SM, th.textSecondary, false);
        finishedView.setPadding(0, Ui.dp(this, 8), 0, 0);
        activeCard.addView(finishedView);
        // Paused pile-up (e.g. 23 parts after an update/process death):
        // tapping the card resumes everything, and refresh() labels it.
        activeCard.setOnClickListener(v -> { manager.startAll(); refresh(); });
        stats.addView(activeCard, Ui.weightMatch(1));
        main.addView(stats, statsLp);

        list = new ListView(this);
        list.setDivider(new android.graphics.drawable.ColorDrawable(
                android.graphics.Color.TRANSPARENT));
        list.setDividerHeight(Ui.dp(this, 14));
        list.setPadding(0, Ui.dp(this, 16), 0, Ui.dp(this, 132));
        list.setClipToPadding(false);
        list.setVerticalScrollBarEnabled(false);
        adapter = new DownloadAdapter();
        list.setAdapter(adapter);
        list.setOnItemClickListener((p, v, pos, id) -> openDetails(visible.get(pos)));
        list.setOnItemLongClickListener((p, v, pos, id) -> { showItemMenu(v, visible.get(pos)); return true; });
        FrameLayout listWrap = new FrameLayout(this);
        listWrap.addView(list, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        emptyBox = new LinearLayout(this);
        emptyBox.setOrientation(LinearLayout.VERTICAL);
        emptyBox.setGravity(Gravity.CENTER);
        emptyBox.setPadding(Ui.dp(this, 24), Ui.dp(this, 24), Ui.dp(this, 24), Ui.dp(this, 110));
        emptyBox.addView(Ui.iconChip(this, th, R.drawable.ic_download, th.accentContrast,
                th.accentSolid, 64));
        emptyBox.addView(Ui.spacer(this, 18));
        emptyView = Ui.text(this, th, "", 17, th.textSecondary, true);
        emptyView.setGravity(Gravity.CENTER);
        emptyBox.addView(emptyView, Ui.matchWrap());
        emptyBox.addView(Ui.spacer(this, 20));
        Button emptyAdd = Ui.primaryButton(this, th, i18n.t("Add URL"), R.drawable.ic_plus);
        emptyAdd.setOnClickListener(v -> Dialogs.addDownload(this, th, null, null, null, this::pickFolder));
        emptyBox.addView(emptyAdd, Ui.wrapWrap());
        emptyBox.addView(Ui.spacer(this, 10));
        Button emptyLinks = Ui.ghostButton(this, th, i18n.t("Add all links"), R.drawable.ic_link);
        emptyLinks.setOnClickListener(v -> openAllLinks(null));
        emptyBox.addView(emptyLinks, Ui.wrapWrap());
        emptyBox.setVisibility(View.GONE);
        listWrap.addView(emptyBox, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        main.addView(listWrap, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        root.addView(main, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Floating pill bottom navigation (reference): Downloads selected
        // as a white pill; drawer (categories/queues/tools/trash), Tools
        // and Settings beside it. Every destination stays reachable.
        LinearLayout nav = Ui.row(this);
        nav.setBackground(th.pill(th.surfaceBase, Ui.density(this)));
        nav.setPadding(Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 8));
        nav.addView(navItem(R.drawable.ic_house, i18n.t("All downloads"), true, v -> {
            filter = "all";
            titleView.setText(i18n.t("All downloads"));
            refresh();
        }), Ui.weight(1));
        nav.addView(navItem(R.drawable.ic_layout_grid, i18n.t("Categories") + " · " + i18n.t("Queues"),
                false, v -> toggleDrawer(true)), Ui.weight(1));
        nav.addView(navItem(R.drawable.ic_wrench, i18n.t("Tools"), false,
                v -> startActivity(new Intent(this, ToolsActivity.class))), Ui.weight(1));
        nav.addView(navItem(R.drawable.ic_settings, i18n.t("Settings"), false,
                v -> startActivity(new Intent(this, SettingsActivity.class))), Ui.weight(1));
        FrameLayout.LayoutParams navLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 76));
        navLp.gravity = Gravity.BOTTOM;
        navLp.setMargins(Ui.dp(this, 20), 0, Ui.dp(this, 20), Ui.dp(this, 16));
        root.addView(nav, navLp);

        // Drawer = categories / queues / tools / trash
        drawerWrap = new FrameLayout(this);
        drawerWrap.setVisibility(View.GONE);
        scrim = new View(this);
        scrim.setBackgroundColor(th.scrim);
        scrim.setOnClickListener(v -> toggleDrawer(false));
        drawerWrap.addView(scrim, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        sidebar = new LinearLayout(this);
        sidebar.setOrientation(LinearLayout.VERTICAL);
        sidebar.setBackground(th.solid(th.surfaceBase, 0, Ui.density(this)));
        int drawerWidth = Math.min(Ui.dp(this, 320),
                (int) (getResources().getDisplayMetrics().widthPixels * 0.88f));
        FrameLayout.LayoutParams sideLp = new FrameLayout.LayoutParams(
                drawerWidth, ViewGroup.LayoutParams.MATCH_PARENT);
        sideLp.gravity = Gravity.START;
        drawerWrap.addView(sidebar, sideLp);
        root.addView(drawerWrap, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        Ui.applyInsets(root);
        setContentView(root);
        buildSidebar();
    }

    private Button navItem(int iconRes, String description, boolean selected,
                           View.OnClickListener onClick) {
        Button b = new Button(this);
        b.setText("");
        b.setAllCaps(false);
        Ui.setCenterIcon(b, iconRes,
                selected ? th.chipSelectedText : th.textSecondary, 24);
        if (selected) b.setBackground(th.pill(th.chipSelectedBg, Ui.density(this)));
        else b.setBackgroundColor(android.graphics.Color.TRANSPARENT);
        Ui.fixButton(this, b);
        b.setPadding(0, 0, 0, 0);
        b.setContentDescription(description);
        b.setOnClickListener(onClick);
        return b;
    }

    private Button iconButton(int iconRes, String description) {
        return Ui.iconButton(this, th, iconRes, description);
    }

    void openAllLinks(String presetText) {
        Intent i = new Intent(this, AllLinksActivity.class);
        if (presetText != null) i.putExtra("text", presetText);
        startActivity(i);
    }

    private void toggleDrawer(boolean open) {
        if (open) buildSidebar();
        drawerWrap.setVisibility(open ? View.VISIBLE : View.GONE);
    }

    private TextView sidebarHeader(String s) {
        TextView t = Ui.text(this, th, s.toUpperCase(Locale.ROOT), Theme.TEXT_XS, th.textTertiary, true);
        t.setPadding(Ui.dp(this, 16), Ui.dp(this, 16), Ui.dp(this, 16), Ui.dp(this, 4));
        return t;
    }

    private View sidebarItem(int icon, String label, String filterKey, int count, View.OnClickListener extra) {
        LinearLayout row = Ui.row(this);
        row.setPadding(Ui.dp(this, 12), Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 8));
        row.setMinimumHeight(Ui.dp(this, 56));
        boolean selected = filter.equals(filterKey);
        if (selected) row.setBackground(th.pill(th.chipSelectedBg, Ui.density(this)));
        TextView ic = Ui.iconChip(this, th, icon,
                selected ? th.chipSelectedText : th.textPrimary,
                selected ? th.chipSelectedBg : th.controlBg, 40);
        row.addView(ic);
        row.addView(Ui.gap(this, 12));
        TextView labelView = Ui.text(this, th, label, 16,
                selected ? th.chipSelectedText : th.textPrimary, true);
        Ui.singleLine(labelView);
        row.addView(labelView, Ui.weight(1));
        if (count > 0) row.addView(Ui.text(this, th, String.valueOf(count),
                Theme.TEXT_SM, selected ? th.chipSelectedText : th.textTertiary, true));
        row.setContentDescription(count > 0 ? label + ", " + count : label);
        row.setOnClickListener(v -> {
            filter = filterKey;
            titleView.setText(label);
            toggleDrawer(false);
            refresh();
        });
        if (extra != null) row.setOnLongClickListener(v -> { extra.onClick(v); return true; });
        return row;
    }

    private void buildSidebar() {
        sidebar.removeAllViews();
        ScrollView scroll = new ScrollView(this);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(Ui.dp(this, 8), Ui.dp(this, 12), Ui.dp(this, 8), Ui.dp(this, 12));
        scroll.addView(col);

        LinearLayout brand = Ui.row(this);
        brand.setPadding(Ui.dp(this, 16), Ui.dp(this, 4), Ui.dp(this, 16), Ui.dp(this, 4));
        brand.addView(Ui.text(this, th, "Prism", 26, th.textPrimary, true), Ui.weight(1));
        col.addView(brand);

        Map<String, Integer> catCounts = new HashMap<>();
        Map<Long, Integer> queueCounts = new HashMap<>();
        int[] counts = ListPrep.counts(manager.db().downloads(),
                catCounts, queueCounts);
        int unfinished = counts[0], finished = counts[1], trashed = counts[2];

        col.addView(sidebarHeader(i18n.t("Library")));
        col.addView(sidebarItem(R.drawable.ic_layout_grid, i18n.t("All downloads"), "all", unfinished + finished, null));
        col.addView(sidebarItem(R.drawable.ic_hourglass, i18n.t("Unfinished"), "unfinished", unfinished, null));
        col.addView(sidebarItem(R.drawable.ic_circle_check, i18n.t("Finished"), "finished", finished, null));

        col.addView(sidebarHeader(i18n.t("Categories")));
        int[] catIcons = {R.drawable.ic_clapperboard, R.drawable.ic_music,
                R.drawable.ic_file_text, R.drawable.ic_app_window,
                R.drawable.ic_archive, R.drawable.ic_image, R.drawable.ic_folder};
        List<Category> cats = manager.db().categories();
        for (int i = 0; i < cats.size(); i++) {
            Category c = cats.get(i);
            int icon = c.builtin && i < catIcons.length ? catIcons[i] : R.drawable.ic_folder;
            col.addView(sidebarItem(icon, i18n.t(c.name), "cat:" + c.key,
                    catCounts.getOrDefault(c.key, 0), v -> showCategoryMenu(v, c)));
        }
        col.addView(sidebarItem(R.drawable.ic_plus, i18n.t("New category"), "newcat", 0, null));
        // replace click for new category
        col.getChildAt(col.getChildCount() - 1).setOnClickListener(v -> {
            toggleDrawer(false);
            Dialogs.editCategory(this, th, null, this::refresh);
        });

        col.addView(sidebarHeader(i18n.t("Queues")));
        for (DownloadQueue q : manager.db().queues()) {
            col.addView(sidebarItem(q.running ? R.drawable.ic_play : R.drawable.ic_pause, q.name, "queue:" + q.id,
                    queueCounts.getOrDefault(q.id, 0), v -> showQueueMenu(v, q)));
        }
        col.addView(sidebarItem(R.drawable.ic_plus, i18n.t("New queue"), "newqueue", 0, null));
        col.getChildAt(col.getChildCount() - 1).setOnClickListener(v -> {
            toggleDrawer(false);
            Dialogs.editQueue(this, th, null, this::refresh);
        });

        col.addView(sidebarHeader(i18n.t("Tools")));
        col.addView(toolItem(R.drawable.ic_clapperboard, i18n.t("Download video")));
        col.getChildAt(col.getChildCount() - 1).setOnClickListener(v -> {
            toggleDrawer(false);
            VideoDialog.show(this, th, null);
        });
        col.addView(toolItem(R.drawable.ic_arrow_right_left, i18n.t("Convert")));
        col.getChildAt(col.getChildCount() - 1).setOnClickListener(v -> {
            toggleDrawer(false);
            Intent i = new Intent(this, ToolsActivity.class);
            i.putExtra("op", "convert");
            startActivity(i);
        });
        col.addView(toolItem(R.drawable.ic_minimize_2, i18n.t("Make smaller")));
        col.getChildAt(col.getChildCount() - 1).setOnClickListener(v -> {
            toggleDrawer(false);
            Intent i = new Intent(this, ToolsActivity.class);
            i.putExtra("op", "shrink");
            startActivity(i);
        });
        col.addView(toolItem(R.drawable.ic_cpu, i18n.t("AI models")));
        col.getChildAt(col.getChildCount() - 1).setOnClickListener(v -> {
            toggleDrawer(false);
            startActivity(new Intent(this, ModelActivity.class));
        });
        col.addView(toolItem(R.drawable.ic_globe, i18n.t("Grabber")));
        col.getChildAt(col.getChildCount() - 1).setOnClickListener(v -> {
            toggleDrawer(false);
            startActivity(new Intent(this, GrabberActivity.class));
        });
        col.addView(toolItem(R.drawable.ic_list_plus, i18n.t("Batch download")));
        col.getChildAt(col.getChildCount() - 1).setOnClickListener(v -> {
            toggleDrawer(false);
            startActivity(new Intent(this, BatchActivity.class));
        });
        col.addView(toolItem(R.drawable.ic_link, i18n.t("Add all links")));
        col.getChildAt(col.getChildCount() - 1).setOnClickListener(v -> {
            toggleDrawer(false);
            openAllLinks(null);
        });
        col.addView(toolItem(R.drawable.ic_clock, i18n.t("Scheduler")));
        col.getChildAt(col.getChildCount() - 1).setOnClickListener(v -> {
            toggleDrawer(false);
            startActivity(new Intent(this, SchedulerActivity.class));
        });
        col.addView(toolItem(R.drawable.ic_send, i18n.t("Prism Send") + " · " + i18n.t("Beta")));
        col.getChildAt(col.getChildCount() - 1).setOnClickListener(v -> {
            toggleDrawer(false);
            startActivity(new Intent(this, SendActivity.class));
        });

        col.addView(sidebarItem(R.drawable.ic_trash_2, i18n.t("Trash"), "trash", trashed, v -> {
            new AlertDialog.Builder(this)
                    .setTitle(i18n.t("Empty trash"))
                    .setPositiveButton(i18n.t("Delete"), (d, w) -> {
                        for (DownloadItem item : manager.db().downloads())
                            if (item.status.equals("trashed")) manager.deleteForever(item.id, true);
                        refresh();
                    })
                    .setNegativeButton(i18n.t("Cancel"), null).show();
        }));

        sidebar.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        LinearLayout footer = Ui.column(this, 12);
        TextView speed = Ui.text(this, th, i18n.t("Total speed") + ": " + Format.speedOrZero(manager.totalSpeed()),
                Theme.TEXT_SM, th.textSecondary, false);
        footer.addView(speed);
        LinearLayout footRow = Ui.row(this);
        Button themeBtn = Ui.ghostButton(this, th, th.dark ? i18n.t("Light") : i18n.t("Dark"),
                th.dark ? R.drawable.ic_sun : R.drawable.ic_moon);
        themeBtn.setOnClickListener(v -> {
            manager.settings().put("appearance.theme", th.dark ? "light" : "dark");
            recreate();
        });
        footRow.addView(themeBtn, Ui.weight(1));
        footRow.addView(Ui.gap(this, 8));
        Button settingsBtn = Ui.ghostButton(this, th, i18n.t("Settings"), R.drawable.ic_settings);
        settingsBtn.setOnClickListener(v -> {
            toggleDrawer(false);
            startActivity(new Intent(this, SettingsActivity.class));
        });
        footRow.addView(settingsBtn, Ui.weight(1));
        footer.addView(Ui.spacer(this, 8));
        footer.addView(footRow, Ui.matchWrap());
        sidebar.addView(footer, Ui.matchWrap());
    }

    private View toolItem(int icon, String label) {
        View v = sidebarItem(icon, label, "tool:" + label, 0, null);
        v.setOnClickListener(x -> Toast.makeText(this,
                label + " — " + i18n.t("Coming in a later phase"), Toast.LENGTH_SHORT).show());
        return v;
    }

    private void showCategoryMenu(View anchor, Category c) {
        PopupMenu menu = Ui.popupMenu(this, th, anchor);
        Ui.menuItem(menu, th, i18n.t("Edit category…"), R.drawable.ic_pencil);
        if (!c.builtin) Ui.menuItem(menu, th, i18n.t("Delete category"), R.drawable.ic_trash_2);
        menu.setOnMenuItemClickListener(item -> {
            if (item.getTitle().toString().startsWith(i18n.t("Edit")))
                Dialogs.editCategory(this, th, c, this::refresh);
            else { manager.db().deleteCategory(c.id); refresh(); }
            return true;
        });
        menu.show();
    }

    private void showQueueMenu(View anchor, DownloadQueue q) {
        PopupMenu menu = Ui.popupMenu(this, th, anchor);
        Ui.menuItem(menu, th, i18n.t(q.running ? "Stop queue" : "Start queue"),
                q.running ? R.drawable.ic_square : R.drawable.ic_play);
        Ui.menuItem(menu, th, i18n.t("Edit queue"), R.drawable.ic_pencil);
        Ui.menuItem(menu, th, i18n.t("Move up"), R.drawable.ic_arrow_up);
        Ui.menuItem(menu, th, i18n.t("Move down"), R.drawable.ic_arrow_down);
        Ui.menuItem(menu, th, i18n.t("Delete queue"), R.drawable.ic_trash_2);
        menu.setOnMenuItemClickListener(item -> {
            String t = item.getTitle().toString();
            if (t.equals(i18n.t("Stop queue")) || t.equals(i18n.t("Start queue"))) {
                q.running = !q.running; manager.db().updateQueue(q); manager.pump();
            } else if (t.equals(i18n.t("Edit queue"))) {
                Dialogs.editQueue(this, th, q, this::refresh);
            } else if (t.equals(i18n.t("Delete queue"))) {
                manager.db().deleteQueue(q.id);
            } else {
                List<DownloadQueue> qs = manager.db().queues();
                int idx = -1;
                for (int i = 0; i < qs.size(); i++) if (qs.get(i).id == q.id) idx = i;
                int swap = t.equals(i18n.t("Move up")) ? idx - 1 : idx + 1;
                if (idx >= 0 && swap >= 0 && swap < qs.size()) {
                    DownloadQueue other = qs.get(swap);
                    int tmp = q.position; q.position = other.position; other.position = tmp;
                    manager.db().updateQueue(q); manager.db().updateQueue(other);
                }
            }
            refresh();
            return true;
        });
        menu.show();
    }

    private void showOverflow(View anchor) {
        PopupMenu menu = Ui.popupMenu(this, th, anchor);
        Ui.menuItem(menu, th, i18n.t("Start all"), R.drawable.ic_play);
        Ui.menuItem(menu, th, i18n.t("Stop all"), R.drawable.ic_square);
        Ui.menuItem(menu, th, i18n.t("Remove completed from the list"), R.drawable.ic_check_check);
        Ui.menuItem(menu, th, i18n.t("Sort by"), R.drawable.ic_arrow_down_wide_narrow);
        Ui.menuItem(menu, th, i18n.t("Download video"), R.drawable.ic_clapperboard);
        Ui.menuItem(menu, th, i18n.t("AI models"), R.drawable.ic_cpu);
        Ui.menuItem(menu, th, i18n.t("Prism Send"), R.drawable.ic_send);
        Ui.menuItem(menu, th, i18n.t("Tools"), R.drawable.ic_wrench);
        Ui.menuItem(menu, th, i18n.t("Add torrent"), R.drawable.ic_magnet);
        Ui.menuItem(menu, th, i18n.t("Add all links"), R.drawable.ic_link);
        Ui.menuItem(menu, th, i18n.t("Batch download"), R.drawable.ic_list_plus);
        Ui.menuItem(menu, th, i18n.t("Site grabber"), R.drawable.ic_globe);
        Ui.menuItem(menu, th, i18n.t("Scheduler"), R.drawable.ic_clock);
        if (filter.equals("trash")) {
            Ui.menuItem(menu, th, i18n.t("Restore all"), R.drawable.ic_rotate_ccw);
            Ui.menuItem(menu, th, i18n.t("Empty trash"), R.drawable.ic_trash_2);
        }
        Ui.menuItem(menu, th, i18n.t("Clear history"), R.drawable.ic_eraser);
        Ui.menuItem(menu, th, i18n.t("Settings"), R.drawable.ic_settings);
        menu.setOnMenuItemClickListener(item -> {
            String t = item.getTitle().toString();
            if (t.equals(i18n.t("Start all"))) manager.startAll();
            else if (t.equals(i18n.t("Stop all"))) manager.stopAll();
            else if (t.equals(i18n.t("Remove completed from the list"))) {
                for (DownloadItem d : manager.db().downloads())
                    if (d.isFinished()) manager.trash(d.id);
            } else if (t.equals(i18n.t("Sort by"))) showSortMenu(anchor);
            else if (t.equals(i18n.t("Download video")))
                VideoDialog.show(this, th, null);
            else if (t.equals(i18n.t("AI models")))
                startActivity(new Intent(this, ModelActivity.class));
            else if (t.equals(i18n.t("Prism Send")))
                startActivity(new Intent(this, SendActivity.class));
            else if (t.equals(i18n.t("Restore all"))) {
                for (DownloadItem d : manager.db().downloads())
                    if (d.status.equals("trashed")) manager.restore(d.id);
            } else if (t.equals(i18n.t("Empty trash"))) confirmEmptyTrash();
            else if (t.equals(i18n.t("Clear history"))) showClearHistory();
            else if (t.equals(i18n.t("Tools")))
                startActivity(new Intent(this, ToolsActivity.class));
            else if (t.equals(i18n.t("Add torrent"))) pickTorrentFile();
            else if (t.equals(i18n.t("Add all links"))) openAllLinks(null);
            else if (t.equals(i18n.t("Batch download")))
                startActivity(new Intent(this, BatchActivity.class));
            else if (t.equals(i18n.t("Site grabber")))
                startActivity(new Intent(this, GrabberActivity.class));
            else if (t.equals(i18n.t("Scheduler")))
                startActivity(new Intent(this, SchedulerActivity.class));
            else if (t.equals(i18n.t("Settings")))
                startActivity(new Intent(this, SettingsActivity.class));
            else Toast.makeText(this, t + " — " + i18n.t("Coming in a later phase"),
                    Toast.LENGTH_SHORT).show();
            refresh();
            return true;
        });
        menu.show();
    }

    private void confirmEmptyTrash() {
        new AlertDialog.Builder(this)
                .setTitle(i18n.t("Empty trash"))
                .setMessage(i18n.t("Also delete the downloaded files from disk"))
                .setPositiveButton(i18n.t("Delete file too"), (d, w) -> {
                    manager.emptyTrash(true); refresh();
                })
                .setNeutralButton(i18n.t("Remove from list only"), (d, w) -> {
                    manager.emptyTrash(false); refresh();
                })
                .setNegativeButton(i18n.t("Cancel"), null).show();
    }

    private void showClearHistory() {
        String[] labels = {i18n.t("Remove completed from the list"),
                i18n.t("Clear failed downloads"), i18n.t("Clear history")};
        String[] modes = {"completed", "failed", "finished"};
        new AlertDialog.Builder(this)
                .setTitle(i18n.t("Clear history"))
                .setItems(labels, (d, which) -> {
                    manager.clearHistory(modes[which], false, false);
                    refresh();
                })
                .setNegativeButton(i18n.t("Cancel"), null).show();
    }

    private void showSortMenu(View anchor) {
        String[] keys = {"added", "name", "size", "status", "progress", "speed"};
        String[] labels = {i18n.t("Added"), i18n.t("Name"), i18n.t("Size"),
                i18n.t("Status"), i18n.t("Progress"), i18n.t("Speed")};
        PopupMenu menu = Ui.popupMenu(this, th, anchor);
        for (String l : labels) Ui.menuItem(menu, th, l, R.drawable.ic_arrow_down_wide_narrow);
        menu.setOnMenuItemClickListener(item -> {
            for (int i = 0; i < labels.length; i++)
                if (labels[i].equals(item.getTitle().toString()))
                    manager.settings().put("ui.sortBy", keys[i]);
            refresh();
            return true;
        });
        menu.show();
    }

    // ------------------------------------------------------------------ list
    private void updateNotifBanner(List<DownloadItem> all) {
        if (notifBanner == null) return;
        boolean visible = Notify.visible(this)
                && manager.settings().notifications();
        notifBanner.setVisibility(visible ? View.GONE : View.VISIBLE);
        // First active download is the right moment to ask (once per
        // session, and only if the system will still show the dialog).
        if (!visible && !notifAskedThisSession
                && Build.VERSION.SDK_INT >= 33
                && !Notify.permissionGranted(this)) {
            boolean anyActive = false;
            for (DownloadItem d : all) if (d.isActive()) { anyActive = true; break; }
            if (anyActive) {
                notifAskedThisSession = true;
                requestNotificationPermission(false);
            }
        }
    }

    private void requestNotificationPermission(boolean fromBanner) {
        if (Build.VERSION.SDK_INT >= 33 && !Notify.permissionGranted(this)) {
            boolean askedBefore = "true".equals(
                    manager.db().setting("general.notifAsked", "false"));
            if (!askedBefore || shouldShowRequestPermissionRationale(
                    Manifest.permission.POST_NOTIFICATIONS)) {
                manager.settings().put("general.notifAsked", true);
                requestPermissions(new String[]{
                        Manifest.permission.POST_NOTIFICATIONS}, 7);
                return;
            }
            // Permanently denied: the dialog will not show again.
            if (fromBanner) {
                try { startActivity(Notify.notificationSettingsIntent(this)); }
                catch (Exception ignored) {}
            }
        } else if (fromBanner) {
            // Permission granted but channel/app toggle off (MIUI).
            try { startActivity(Notify.notificationSettingsIntent(this)); }
            catch (Exception ignored) {}
        }
    }

    @Override public void onRequestPermissionsResult(int requestCode,
            String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == 7) refresh();
    }

    private void refresh() {
        refreshPending = false;
        // Single source of truth shared with notifications.
        List<DownloadItem> all = manager.liveItems();
        updateNotifBanner(all);
        visible = ListPrep.visible(all, filter, query,
                manager.settings().sortBy());
        // Emulator QA: notifyDataSetChanged on every progress tick rebound
        // cards ~3x/second and ate taps (Pause/card click lost, list would
        // not scroll). Only rebind when something visible actually changed:
        // id, status, whole percent, or speed bucket.
        StringBuilder sig = new StringBuilder(filter).append('|').append(query);
        for (DownloadItem d : visible) {
            sig.append('|').append(d.id).append(':').append(d.status).append(':')
               .append(d.totalSize > 0 ? (d.downloaded * 100 / d.totalSize) : -1)
               .append(':').append(d.speedBps / 65536);
        }
        if (!sig.toString().equals(lastListSignature)) {
            lastListSignature = sig.toString();
            adapter.notifyDataSetChanged();
        }
        if (emptyBox != null) {
            emptyBox.setVisibility(visible.isEmpty() ? View.VISIBLE : View.GONE);
            emptyView.setText(emptyText());
        }
        long speed = manager.totalSpeed();
        totalSpeedView.setText(Format.speedOrZero(speed));
        activeView.setText(String.valueOf(manager.activeCount()));
        int finishedCount = 0, unfinishedCount = 0, trashCount = 0, pausedCount = 0;
        for (DownloadItem d : all) {
            if (d.status.equals("trashed")) trashCount++;
            else if (d.isFinished()) finishedCount++;
            else unfinishedCount++;
            if (d.status.equals("paused")) pausedCount++;
        }
        if (pausedCount > 0 && manager.activeCount() == 0) {
            finishedView.setText(pausedCount + " " + i18n.t("Paused")
                    + " · " + i18n.t("Start all"));
            finishedView.setTextColor(th.accent);
            Ui.setLeadingIcon(finishedView, R.drawable.ic_play, th.accent, 16);
            activeCard.setContentDescription(i18n.t("Start all"));
        } else {
            finishedView.setText(finishedCount + " " + i18n.t("Finished"));
            finishedView.setTextColor(th.textSecondary);
            Ui.clearLeadingIcon(finishedView);
            activeCard.setContentDescription(i18n.t("Downloading"));
        }
        countView.setText((visible.size() + " " + i18n.t("Downloads"))
                .toUpperCase(Locale.ROOT));
        long now = System.currentTimeMillis();
        if (now - lastSparkPush >= 1000) { lastSparkPush = now; spark.push(speed); }
        int[] chipCounts = {unfinishedCount + finishedCount, unfinishedCount,
                finishedCount, trashCount};
        // Chip colours/icons/background only depend on the selected
        // filter; re-applying them on every progress tick is wasted work
        // (and resets the leading drawable). Counts still update always.
        boolean filterChanged = !filter.equals(lastFilterRendered);
        lastFilterRendered = filter;
        for (int i = 0; i < chipViews.size(); i++) {
            boolean selected = chipKeys.get(i).equals(filter);
            TextView chip = chipViews.get(i);
            chip.setText(i18n.t(CHIP_LABELS[i]) + "  " + chipCounts[i]);
            if (filterChanged) {
                chip.setTextColor(selected ? th.chipSelectedText : th.textPrimary);
                Ui.setLeadingIcon(chip, CHIP_ICONS[i],
                        selected ? th.chipSelectedText : th.textPrimary, 18);
                chip.setBackground(th.pill(selected ? th.chipSelectedBg : th.controlBg,
                        Ui.density(this)));
            }
        }
    }

    private String emptyText() {
        if (!query.isEmpty()) return i18n.t("No downloads match your search.");
        switch (filter) {
            case "unfinished": return i18n.t("Nothing unfinished. Add a download to get started.");
            case "finished": return i18n.t("No finished downloads yet.");
            case "trash": return i18n.t("Trash is empty.");
            default:
                if (filter.startsWith("cat:"))
                    return i18n.t("No downloads in this category yet.");
                if (filter.startsWith("queue:"))
                    return i18n.t("This queue is empty.");
                return i18n.t("No downloads yet. Tap Add URL to start one.");
        }
    }

    /** ViewHolder-recycled cards: large lists stay smooth (Phase 5). */
    private final class DownloadAdapter extends BaseAdapter {
        @Override public int getCount() { return visible.size(); }
        @Override public Object getItem(int i) { return visible.get(i); }
        @Override public long getItemId(int i) { return visible.get(i).id; }
        @Override public boolean hasStableIds() { return true; }

        private final class Holder {
            TextView tile, name, status, meta;
            Button action, more;
            Visuals.ProgressBarView bar;
        }

        @Override public View getView(int pos, View convert, ViewGroup parent) {
            Holder h;
            LinearLayout card;
            if (convert instanceof LinearLayout
                    && convert.getTag() instanceof Holder) {
                card = (LinearLayout) convert;
                h = (Holder) convert.getTag();
            } else {
                h = new Holder();
                card = Ui.column(MainActivity.this, 20);
                card.setBackground(th.solid(th.surfaceBase, Theme.R_XL,
                        Ui.density(MainActivity.this)));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.bottomMargin = Ui.dp(MainActivity.this, 14);
                card.setLayoutParams(lp);
                LinearLayout top = Ui.row(MainActivity.this);
                h.tile = Ui.iconChip(MainActivity.this, th, R.drawable.ic_file, th.textPrimary,
                        th.controlBg, 52);
                top.addView(h.tile);
                top.addView(Ui.gap(MainActivity.this, 14));
                LinearLayout nameCol = new LinearLayout(MainActivity.this);
                nameCol.setOrientation(LinearLayout.VERTICAL);
                h.name = Ui.text(MainActivity.this, th, "", 17, th.textPrimary, true);
                h.name.setMaxLines(1);
                h.name.setEllipsize(android.text.TextUtils.TruncateAt.END);
                nameCol.addView(h.name);
                h.status = Ui.text(MainActivity.this, th, "", Theme.TEXT_SM, th.textSecondary, false);
                Ui.singleLine(h.status);
                h.status.setPadding(0, Ui.dp(MainActivity.this, 3), 0, 0);
                nameCol.addView(h.status);
                top.addView(nameCol, Ui.weight(1));
                top.addView(Ui.gap(MainActivity.this, 8));
                h.more = iconButton(R.drawable.ic_ellipsis_vertical, i18n.t("More options"));
                top.addView(h.more);
                card.addView(top, Ui.matchWrap());
                card.addView(Ui.spacer(MainActivity.this, 16));
                h.bar = new Visuals.ProgressBarView(MainActivity.this, th);
                card.addView(h.bar, Ui.matchWrap());
                card.addView(Ui.spacer(MainActivity.this, 12));
                LinearLayout bottom = Ui.row(MainActivity.this);
                h.meta = Ui.text(MainActivity.this, th, "", Theme.TEXT_SM, th.textSecondary, false);
                h.meta.setMaxLines(2);
                h.meta.setEllipsize(android.text.TextUtils.TruncateAt.END);
                bottom.addView(h.meta, Ui.weight(1));
                bottom.addView(Ui.gap(MainActivity.this, 10));
                h.action = Ui.ghostButton(MainActivity.this, th, "");
                h.action.setMinHeight(Ui.dp(MainActivity.this, 48));
                bottom.addView(h.action);
                card.addView(bottom, Ui.matchWrap());
                card.setTag(h);
            }
            final DownloadItem d = visible.get(pos);
            int catIdx = categoryIndex(d.categoryId);
            int color = th.typeColors[Math.min(catIdx, th.typeColors.length - 1)];
            Ui.setChipIcon(h.tile, categoryIcon(catIdx), color, 52);
            h.tile.setBackground(th.pill(Theme.withAlpha(color, 0.18f),
                    Ui.density(MainActivity.this)));
            h.name.setText(Format.displayName(d.fileName == null ? d.url : d.fileName, 34));
            h.status.setText(statusLine(d));
            h.status.setTextColor(th.statusColor(d.status));
            card.setContentDescription((d.fileName == null ? d.url : d.fileName)
                    + ", " + statusLine(d));
            if (d.status.equals("trashed")) {
                h.action.setText(i18n.t("Restore"));
                Ui.setLeadingIcon(h.action, R.drawable.ic_rotate_ccw, th.textPrimary);
                h.action.setContentDescription(i18n.t("Restore"));
                h.action.setOnClickListener(v -> { manager.restore(d.id); refresh(); });
            } else if (d.isActive() || d.status.equals("queued")) {
                h.action.setText(i18n.t("Pause"));
                Ui.setLeadingIcon(h.action, R.drawable.ic_pause, th.textPrimary);
                h.action.setContentDescription(i18n.t("Pause"));
                h.action.setOnClickListener(v -> { manager.pause(d.id); refresh(); });
            } else if (!d.isFinished()) {
                h.action.setText(i18n.t("Resume"));
                Ui.setLeadingIcon(h.action, R.drawable.ic_play, th.textPrimary);
                h.action.setContentDescription(i18n.t("Resume"));
                h.action.setOnClickListener(v -> { manager.resume(d.id); refresh(); });
            } else {
                h.action.setText(i18n.t("Open"));
                Ui.setLeadingIcon(h.action, R.drawable.ic_external_link, th.textPrimary);
                h.action.setContentDescription(i18n.t("Open"));
                h.action.setOnClickListener(v -> openFile(d));
            }
            h.more.setOnClickListener(v -> showItemMenu(v, d));
            // Focusable children (Pause/more) block ListView item clicks;
            // bind the card itself so tapping it always opens details.
            card.setOnClickListener(v -> openDetails(d));
            card.setOnLongClickListener(v -> { showItemMenu(v, d); return true; });
            h.bar.setFraction(d.totalSize > 0 ? (double) d.downloaded / d.totalSize : 0,
                    th.statusColor(d.status));
            h.meta.setText(metaLine(d));
            return card;
        }
    }

    private int categoryIndex(String key) {
        String[] keys = {"video", "music", "documents", "programs", "compressed", "images", "other"};
        for (int i = 0; i < keys.length; i++) if (keys[i].equals(key)) return i;
        return 6;
    }
    private int categoryIcon(int idx) {
        return new int[]{R.drawable.ic_clapperboard, R.drawable.ic_music,
                R.drawable.ic_file_text, R.drawable.ic_app_window,
                R.drawable.ic_archive, R.drawable.ic_image,
                R.drawable.ic_folder}[Math.min(idx, 6)];
    }

    private String statusLine(DownloadItem d) {
        switch (d.status) {
            case "downloading": return i18n.t("Downloading")
                    + (d.totalSize > 0 ? " · " + String.format(Locale.US, "%.1f%%", d.percent()) : "");
            case "connecting": return i18n.t("Connecting");
            case "queued": return i18n.t("Queued");
            case "paused": return i18n.t("Paused")
                    + (d.totalSize > 0 ? " · " + String.format(Locale.US, "%.1f%%", d.percent()) : "");
            case "completed": return i18n.t("Completed");
            case "failed": return i18n.t("Failed") + (d.error.isEmpty() ? "" : ": " + d.error);
            case "trashed": return i18n.t("Trash");
            default: return d.status;
        }
    }

    private String metaLine(DownloadItem d) {
        StringBuilder b = new StringBuilder();
        b.append(Format.bytes(d.downloaded));
        if (d.totalSize > 0) b.append(" / ").append(Format.bytes(d.totalSize));
        if (d.isActive() && d.speedBps > 0) {
            b.append(" · ").append(Format.speed(d.speedBps));
            if (d.totalSize > 0) b.append(" · ").append(Format.eta(d.totalSize - d.downloaded, d.speedBps));
            if (d.activeConnections > 0) b.append(" · ").append(d.activeConnections)
                    .append(" ").append(i18n.t("Connections"));
        }
        b.append(" · ").append(Format.date(d.addedAt, i18n.code().equals("fa"), i18n.t("Today"), i18n.t("Yesterday")));
        return b.toString();
    }

    private void showItemMenu(View anchor, DownloadItem d) {
        PopupMenu menu = Ui.popupMenu(this, th, anchor);
        if (d.isFinished()) Ui.menuItem(menu, th, i18n.t("Open"), R.drawable.ic_external_link);
        boolean seeding = manager.torrentEngine(d.id) != null
                && manager.torrentEngine(d.id).isSeeding();
        if (d.isActive() || d.status.equals("queued") || seeding)
            Ui.menuItem(menu, th, i18n.t("Pause"), R.drawable.ic_pause);
        if (!d.isFinished() && !d.isActive() && !d.status.equals("trashed"))
            Ui.menuItem(menu, th, i18n.t("Resume"), R.drawable.ic_play);
        if (d.isFinished() && "torrent".equals(d.kind) && !seeding
                && !d.status.equals("trashed"))
            Ui.menuItem(menu, th, i18n.t("Resume"), R.drawable.ic_play); // resume seeding
        if ("torrent".equals(d.kind) && !d.status.equals("trashed"))
            Ui.menuItem(menu, th, i18n.t("Choose files"), R.drawable.ic_list_checks);
        Ui.menuItem(menu, th, i18n.t("Details"), R.drawable.ic_info);
        if (!d.status.equals("trashed")) {
            Ui.menuItem(menu, th, i18n.t("Properties"), R.drawable.ic_sliders_horizontal);
            if (!d.isFinished()) Ui.menuItem(menu, th, i18n.t("Refresh download address"), R.drawable.ic_refresh_cw);
            if (d.isFinished() && !d.checksum.isEmpty())
                Ui.menuItem(menu, th, i18n.t("Verify checksum"), R.drawable.ic_shield_check);
        }
        Ui.menuItem(menu, th, i18n.t("Copy link"), R.drawable.ic_copy);
        if (d.isFinished()) Ui.menuItem(menu, th, i18n.t("Share"), R.drawable.ic_share_2);
        if (d.isFinished()
                && com.sepehr.prism.media.Archive.isArchiveName(d.fileName))
            Ui.menuItem(menu, th, i18n.t("Extract here"), R.drawable.ic_package_open);
        if (d.isFinished() && !d.status.equals("trashed"))
            Ui.menuItem(menu, th, i18n.t("Convert"), R.drawable.ic_arrow_right_left);
        if (d.status.equals("trashed")) {
            Ui.menuItem(menu, th, i18n.t("Restore"), R.drawable.ic_rotate_ccw);
            Ui.menuItem(menu, th, i18n.t("Delete"), R.drawable.ic_trash_2);
        } else Ui.menuItem(menu, th, i18n.t("Delete"), R.drawable.ic_trash_2);
        menu.setOnMenuItemClickListener(item -> {
            String t = item.getTitle().toString();
            if (t.equals(i18n.t("Open"))) openFile(d);
            else if (t.equals(i18n.t("Pause"))) manager.pause(d.id);
            else if (t.equals(i18n.t("Resume"))) manager.resume(d.id);
            else if (t.equals(i18n.t("Details"))) openDetails(d);
            else if (t.equals(i18n.t("Choose files")))
                Dialogs.chooseTorrentFiles(this, th, d, this::refresh);
            else if (t.equals(i18n.t("Properties")))
                Dialogs.editDownload(this, th, d, this::refresh);
            else if (t.equals(i18n.t("Refresh download address")))
                Dialogs.changeUrl(this, th, d, this::refresh);
            else if (t.equals(i18n.t("Verify checksum")))
                manager.verifyChecksum(d.id, (ok, detail) -> runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    Toast.makeText(this, i18n.t(ok
                            ? "Checksum verified" : "Checksum mismatch")
                            + " · " + detail, Toast.LENGTH_LONG).show();
                }));
            else if (t.equals(i18n.t("Share"))) shareFile(d);
            else if (t.equals(i18n.t("Extract here"))) extractItem(d);
            else if (t.equals(i18n.t("Convert")))
                startActivity(new Intent(this, ToolsActivity.class));
            else if (t.equals(i18n.t("Restore"))) manager.restore(d.id);
            else if (t.equals(i18n.t("Copy link"))) {
                ClipboardManager cm = getSystemService(ClipboardManager.class);
                if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("url", d.url));
                Toast.makeText(this, i18n.t("Copy link"), Toast.LENGTH_SHORT).show();
            } else if (t.equals(i18n.t("Delete"))) confirmDelete(d);
            refresh();
            return true;
        });
        menu.show();
    }

    private void extractItem(DownloadItem d) {
        com.sepehr.prism.media.Archive.Detected detected =
                com.sepehr.prism.media.Archive.detect(d.fileName);
        if (detected == null || !detected.supported()) {
            Toast.makeText(this, d.fileName + " — " + i18n.t(
                    "not supported on Android yet (zip, tar and tar.gz are)"),
                    Toast.LENGTH_LONG).show();
            return;
        }
        java.util.Map<String, Object> state = new java.util.LinkedHashMap<>();
        state.put("op", "extract");
        state.put("inputName", d.fileName);
        state.put("outputName", detected.stem);
        DownloadItem job = new DownloadItem();
        job.url = d.targetUri;
        job.fileName = detected.stem;
        job.categoryId = "compressed";
        job.queueId = d.queueId;
        job.protoState = com.sepehr.prism.core.Json.write(state);
        manager.addMediaJob(job);
        Toast.makeText(this, i18n.t("Extract archive"), Toast.LENGTH_SHORT).show();
    }

    private void confirmDelete(DownloadItem d) {
        if (d.status.equals("trashed")) {
            new AlertDialog.Builder(this)
                    .setTitle(i18n.t("Delete"))
                    .setMessage(d.fileName)
                    .setPositiveButton(i18n.t("Delete file too"), (dlg, w) -> {
                        manager.deleteForever(d.id, true); refresh();
                    })
                    .setNeutralButton(i18n.t("Remove from list only"), (dlg, w) -> {
                        manager.deleteForever(d.id, false); refresh();
                    })
                    .setNegativeButton(i18n.t("Cancel"), null).show();
            return;
        }
        if (!manager.settings().confirmDelete()) { manager.trash(d.id); refresh(); return; }
        new AlertDialog.Builder(this)
                .setTitle(i18n.t("Delete"))
                .setMessage(d.fileName)
                .setPositiveButton(i18n.t("Delete file too"), (dlg, w) -> {
                    manager.deleteForever(d.id, true); refresh();
                })
                .setNeutralButton(i18n.t("Remove from list only"), (dlg, w) -> {
                    manager.trash(d.id); refresh();
                })
                .setNegativeButton(i18n.t("Cancel"), null).show();
    }

    // ---------------------------------------------------------------- actions
    private void openDetails(DownloadItem d) {
        Intent i = new Intent(this, DetailsActivity.class);
        i.putExtra("id", d.id);
        startActivity(i);
    }

    public void openFile(DownloadItem d) {
        if (d.targetUri == null) return;
        Intent i = new Intent(Intent.ACTION_VIEW);
        i.setDataAndType(Uri.parse(d.targetUri), Storage.mimeOf(d.fileName));
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try { startActivity(i); }
        catch (Exception e) { Toast.makeText(this, String.valueOf(e.getMessage()), Toast.LENGTH_SHORT).show(); }
    }

    public void shareFile(DownloadItem d) {
        if (d.targetUri == null) return;
        Intent i = new Intent(Intent.ACTION_SEND);
        i.setType(Storage.mimeOf(d.fileName));
        i.putExtra(Intent.EXTRA_STREAM, Uri.parse(d.targetUri));
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(Intent.createChooser(i, i18n.t("Share")));
    }

    private void pickFolder() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(i, REQ_FOLDER);
    }

    private void pickTorrentFile() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                "application/x-bittorrent", "application/octet-stream"});
        startActivityForResult(i, REQ_TORRENT);
    }

    private void openTorrentUri(Uri uri) {
        new Thread(() -> {
            try (java.io.InputStream in = getContentResolver().openInputStream(uri)) {
                if (in == null)
                    throw new java.io.IOException("Cannot open input stream");
                // Cap the read: a .torrent is metadata (engine cap is
                // 16 MiB); never load an unbounded file into memory.
                java.io.ByteArrayOutputStream out =
                        new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int n, total = 0;
                while ((n = in.read(buf)) >= 0) {
                    if (n == 0) continue;
                    total += n;
                    if (total > 16 * 1024 * 1024)
                        throw new java.io.IOException("File too large");
                    out.write(buf, 0, n);
                }
                byte[] bytes = out.toByteArray();
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    Dialogs.addTorrent(this, th, null, bytes, this::pickFolder);
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    Toast.makeText(this, i18n.t("Could not open the torrent")
                            + ": " + e.getMessage(), Toast.LENGTH_LONG).show();
                });
            }
        }).start();
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        if (request == REQ_TORRENT && result == RESULT_OK && data != null
                && data.getData() != null) {
            openTorrentUri(data.getData());
            return;
        }
        super.onActivityResult(request, result, data);
        if (request == REQ_FOLDER && result == RESULT_OK && data != null && data.getData() != null) {
            Uri tree = data.getData();
            try {
                getContentResolver().takePersistableUriPermission(tree,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            } catch (Exception ignored) {}
            manager.settings().put("downloads.customFolderUri", tree.toString());
            manager.settings().put("downloads.customFolderName",
                    android.provider.DocumentsContract.getTreeDocumentId(tree));
            Toast.makeText(this, i18n.t("Download folder") + ": "
                    + android.provider.DocumentsContract.getTreeDocumentId(tree), Toast.LENGTH_LONG).show();
        }
    }

    private void handleIntent(Intent intent) {
        if (intent == null) return;
        long completedId = intent.getLongExtra("completedId", -1);
        if (completedId >= 0 && manager.settings().showCompletionDialog()) {
            DownloadItem d = manager.db().download(completedId);
            if (d != null) Dialogs.completion(this, th, d, () -> openFile(d), () -> shareFile(d));
        }
        String url = intent.getStringExtra("url");
        if (Intent.ACTION_SEND.equals(intent.getAction())) {
            String text = intent.getStringExtra(Intent.EXTRA_TEXT);
            if (text != null
                    && com.sepehr.prism.core.AllLinks.extract(text).size() > 1) {
                new Handler(Looper.getMainLooper()).post(
                        () -> openAllLinks(text));
                return;
            }
            if (text != null) url = extractUrl(text);
            if (url == null && text != null
                    && HuggingFace.looksLikeRepo(text.trim())) {
                String source = text.trim();
                new Handler(Looper.getMainLooper()).post(() -> {
                    Intent model = new Intent(this, ModelActivity.class);
                    model.putExtra("source", source);
                    startActivity(model);
                });
                return;
            }
            Uri stream = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (url == null && stream != null) {
                new Handler(Looper.getMainLooper()).post(
                        () -> openTorrentUri(stream));
                return;
            }
        } else if (Intent.ACTION_VIEW.equals(intent.getAction()) && intent.getData() != null) {
            String type = intent.getType();
            String data = intent.getData().toString();
            if ("application/x-bittorrent".equals(type)
                    || data.toLowerCase(Locale.ROOT).endsWith(".torrent")
                    || data.startsWith("content:")) {
                Uri uri = intent.getData();
                new Handler(Looper.getMainLooper()).post(
                        () -> openTorrentUri(uri));
                return;
            }
            url = data;
        }
        if (url != null && (url.startsWith("http://") || url.startsWith("https://")
                || url.startsWith("ftp://") || url.startsWith("ftps://")
                || url.startsWith("magnet:"))) {
            String u = url;
            new Handler(Looper.getMainLooper()).post(() -> {
                HuggingFace.Link hf = HuggingFace.parse(u,
                        manager.settings().hfEndpoint());
                if (hf != null && hf.isRepo()) {
                    Intent model = new Intent(this, ModelActivity.class);
                    model.putExtra("source", u);
                    startActivity(model);
                } else if (hf != null && hf.filePageUrl != null)
                    Dialogs.addDownload(this, th, hf.filePageUrl, null, null,
                            this::pickFolder);
                else if (u.startsWith("magnet:"))
                    Dialogs.addTorrent(this, th, u, null, this::pickFolder);
                else if (isVideoPage(u))
                    VideoDialog.show(this, th, u);
                else
                    Dialogs.addDownload(this, th, u, null, null, this::pickFolder);
            });
        }
    }

    /** Known video-page hosts route Share/Open/clipboard to the video
     *  window (yt-dlp probe) instead of the plain file dialog. */
    static boolean isVideoPage(String url) {
        String u = url.toLowerCase(Locale.ROOT);
        for (String host : new String[]{"youtube.com", "youtu.be",
                "vimeo.com", "twitch.tv", "instagram.com", "tiktok.com",
                "twitter.com", "x.com", "facebook.com", "dailymotion.com",
                "soundcloud.com", "aparat.com", "bilibili.com",
                "reddit.com", "streamable.com"})
            if (u.contains("://" + host) || u.contains("." + host)
                    || u.contains("//" + host))
                return true;
        return false;
    }

    static String extractUrl(String text) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?:https?|ftps?)://[^\\s]+|magnet:\\?[^\\s]+")
                .matcher(text);
        return m.find() ? m.group() : null;
    }

    private void checkClipboard() {
        if (clipboardChecked) return;
        clipboardChecked = true;
        try {
            ClipboardManager cm = getSystemService(ClipboardManager.class);
            if (cm == null || !cm.hasPrimaryClip()) return;
            CharSequence text = cm.getPrimaryClip().getItemAt(0).coerceToText(this);
            if (text == null) return;
            java.util.List<String> clipboardLinks =
                    com.sepehr.prism.core.AllLinks.extract(text.toString());
            if (clipboardLinks.size() > 1) {
                String allText = text.toString();
                new AlertDialog.Builder(this)
                        .setTitle(i18n.t("Clipboard link found"))
                        .setMessage(i18n.t("{count} links found",
                                "count", clipboardLinks.size()))
                        .setPositiveButton(i18n.t("Add all links"),
                                (dlg, w) -> openAllLinks(allText))
                        .setNegativeButton(i18n.t("Cancel"), null).show();
                return;
            }
            String url = extractUrl(text.toString());
            if (url == null && HuggingFace.looksLikeRepo(text.toString().trim())) {
                String source = text.toString().trim();
                new AlertDialog.Builder(this)
                        .setTitle(i18n.t("Clipboard link found"))
                        .setMessage(source)
                        .setPositiveButton(i18n.t("Download a model"), (dlg, w) -> {
                            Intent model = new Intent(this, ModelActivity.class);
                            model.putExtra("source", source);
                            startActivity(model);
                        })
                        .setNegativeButton(i18n.t("Cancel"), null).show();
                return;
            }
            if (url == null) return;
            final String foundUrl = url;
            for (DownloadItem d : manager.db().downloads())
                if (d.url.equals(url) && !d.status.equals("trashed")) return;
            new AlertDialog.Builder(this)
                    .setTitle(i18n.t("Clipboard link found"))
                    .setMessage(url)
                    .setPositiveButton(i18n.t("Add URL"), (dlg, w) -> {
                        HuggingFace.Link hf = HuggingFace.parse(foundUrl,
                                manager.settings().hfEndpoint());
                        if (hf != null && hf.isRepo()) {
                            Intent model = new Intent(this, ModelActivity.class);
                            model.putExtra("source", foundUrl);
                            startActivity(model);
                        } else if (foundUrl.startsWith("magnet:"))
                            Dialogs.addTorrent(this, th, foundUrl, null,
                                    this::pickFolder);
                        else if (isVideoPage(foundUrl))
                            VideoDialog.show(this, th, foundUrl);
                        else
                            Dialogs.addDownload(this, th, foundUrl, null, null,
                                    this::pickFolder);
                    })
                    .setNegativeButton(i18n.t("Cancel"), null).show();
        } catch (Exception ignored) {}
    }

    // --------------------------------------------------------------- observer
    @Override public void onChanged() {
        // Progress ticks arrive often; coalesce to ~3 refreshes/second
        // with a trailing update so the list never lags behind.
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed() || refreshPending) return;
            refreshPending = true;
            refreshHandler.postDelayed(() -> {
                if (!isFinishing() && !isDestroyed()) refresh();
            }, 300);
        });
    }
    @Override public void onCompleted(DownloadItem item) {
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) return;
            refresh();
            if (item.openWhenFinished) openFile(item);
            else if (manager.settings().showCompletionDialog())
                Dialogs.completion(this, th, item, () -> openFile(item), () -> shareFile(item));
        });
    }
    @Override public void onFailed(DownloadItem item) {
        runOnUiThread(() -> {
            if (!isFinishing() && !isDestroyed()) refresh();
        });
    }

    @Override public void onBackPressed() {
        if (drawerWrap.getVisibility() == View.VISIBLE) toggleDrawer(false);
        else super.onBackPressed();
    }
}
