package com.sepehr.prism.ui;

import com.sepehr.prism.R;

import android.app.Activity;
import android.content.*;
import android.net.Uri;
import android.os.*;
import android.view.*;
import android.widget.*;
import com.sepehr.prism.data.*;
import com.sepehr.prism.data.Models.*;
import com.sepehr.prism.engine.*;
import com.sepehr.prism.proto.*;
import com.sepehr.prism.i18n.I18n;
import com.sepehr.prism.service.Manager;
import com.sepehr.prism.util.Format;
import java.util.*;

/** Download details mirroring upstream DetailsWindow/BottomPane: segment map,
 *  speed graph (last 60 s), Now/Average/Peak, connections, file facts. */
public final class DetailsActivity extends Activity {
    private Theme th;
    private I18n i18n;
    private Manager manager;
    private long id;
    private Visuals.SegmentMapView map;
    private Visuals.SpeedGraphView graph;
    private TextView title, stats, facts, statusView, protoFacts;
    private Button pauseResume;
    private Button openButton;
    private List<Category> cachedCats = Collections.emptyList();
    private List<DownloadQueue> cachedQueues = Collections.emptyList();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean tickActive;
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (isFinishing() || isDestroyed()) return;
            boolean active = update();
            if (active) handler.postDelayed(this, 500);
            else tickActive = false;
        }
    };
    private void ensureTick() {
        if (!tickActive && !isFinishing() && !isDestroyed()) {
            tickActive = true;
            handler.postDelayed(tick, 500);
        }
    }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        th = Theme.from(this);
        i18n = I18n.get(this);
        manager = Manager.get(this);
        cachedCats = manager.db().categories();
        cachedQueues = manager.db().queues();
        id = getIntent().getLongExtra("id", -1);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackground(th.ambientBackground());
        if (i18n.isRtl()) scroll.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        LinearLayout root = Ui.column(this, 20);

        LinearLayout top = Ui.row(this);
        Button back = Ui.iconButton(this, th, R.drawable.ic_chevron_left, i18n.t("Back"));
        back.setContentDescription(i18n.t("Back"));
        back.setOnClickListener(v -> finish());
        top.addView(back);
        top.addView(Ui.gap(this, 8));
        top.addView(Ui.bigTitle(this, th, i18n.t("Download details")), Ui.weight(1));
        root.addView(top, Ui.matchWrap());
        root.addView(Ui.spacer(this, 12));

        title = Ui.text(this, th, "", 20, th.textPrimary, true);
        root.addView(title, Ui.matchWrap());
        statusView = Ui.text(this, th, "", 15, th.accent, true);
        root.addView(statusView, Ui.matchWrap());
        root.addView(Ui.spacer(this, 12));

        root.addView(section(i18n.t("File map")));
        LinearLayout mapCard = Ui.card(this);
        map = new Visuals.SegmentMapView(this, th);
        mapCard.addView(map, Ui.matchWrap());
        root.addView(mapCard, Ui.matchWrap());
        root.addView(Ui.spacer(this, 14));

        root.addView(section(i18n.t("Speed") + " · last 60 s"));
        LinearLayout speedCard = Ui.card(this);
        TextView speedLabel = Ui.sectionLabel(this, th, i18n.t("Speed"));
        Ui.setLeadingIcon(speedLabel, R.drawable.ic_gauge, th.textTertiary, 16);
        speedCard.addView(speedLabel);
        graph = new Visuals.SpeedGraphView(this, th);
        speedCard.addView(graph, Ui.matchWrap());
        stats = Ui.text(this, th, "", Theme.TEXT_SM, th.textSecondary, false);
        speedCard.addView(Ui.spacer(this, 8));
        speedCard.addView(stats, Ui.matchWrap());
        root.addView(speedCard, Ui.matchWrap());
        root.addView(Ui.spacer(this, 12));

        facts = Ui.text(this, th, "", Theme.TEXT_BASE, th.textSecondary, false);
        facts.setLineSpacing(0, 1.5f);
        LinearLayout factsCard = Ui.column(this, 20);
        factsCard.setBackground(th.glass(Theme.R_LG, Ui.density(this)));
        factsCard.addView(facts, Ui.matchWrap());
        root.addView(factsCard, Ui.matchWrap());
        root.addView(Ui.spacer(this, 12));
        protoFacts = Ui.text(this, th, "", Theme.TEXT_BASE, th.textSecondary, false);
        protoFacts.setLineSpacing(0, 1.5f);
        LinearLayout protoCard = Ui.column(this, 20);
        protoCard.setBackground(th.glass(Theme.R_LG, Ui.density(this)));
        protoCard.addView(protoFacts, Ui.matchWrap());
        root.addView(protoCard, Ui.matchWrap());
        root.addView(Ui.spacer(this, 16));

        LinearLayout buttons = Ui.row(this);
        pauseResume = Ui.primaryButton(this, th, i18n.t("Pause"), R.drawable.ic_pause);
        pauseResume.setOnClickListener(v -> {
            DownloadItem d = manager.db().download(id);
            if (d == null) return;
            boolean seeding = manager.torrentEngine(id) != null
                    && manager.torrentEngine(id).isSeeding();
            if (d.isActive() || d.status.equals("queued") || seeding)
                manager.pause(id);
            else manager.resume(id);
            update();
            ensureTick();
        });
        buttons.addView(pauseResume, Ui.weight(1));
        buttons.addView(Ui.gap(this, 8));
        Button open = Ui.ghostButton(this, th, i18n.t("Open"), R.drawable.ic_external_link);
        openButton = open;
        open.setOnClickListener(v -> {
            DownloadItem d = manager.db().download(id);
            if (d != null && d.targetUri != null) {
                Intent i = new Intent(Intent.ACTION_VIEW);
                i.setDataAndType(Uri.parse(d.targetUri), Storage.mimeOf(d.fileName));
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                try { startActivity(i); } catch (Exception e) {
                    Toast.makeText(this, String.valueOf(e.getMessage()), Toast.LENGTH_SHORT).show();
                }
            }
        });
        buttons.addView(open, Ui.weight(1));
        buttons.addView(Ui.gap(this, 8));
        Button copy = Ui.ghostButton(this, th, i18n.t("Copy address"), R.drawable.ic_copy);
        copy.setOnClickListener(v -> {
            DownloadItem d = manager.db().download(id);
            if (d != null) {
                ClipboardManager cm = getSystemService(ClipboardManager.class);
                if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("url", d.url));
                Toast.makeText(this, i18n.t("Copy address"), Toast.LENGTH_SHORT).show();
            }
        });
        buttons.addView(copy, Ui.weight(1));
        // Three equal pills: keep labels on one line (no "Resu/me" wrap).
        for (Button b : new Button[]{pauseResume, open, copy}) {
            b.setSingleLine(true);
            b.setTextSize(14);
            b.setPadding(Ui.dp(this, 10), Ui.dp(this, 10),
                    Ui.dp(this, 12), Ui.dp(this, 10));
        }
        root.addView(buttons, Ui.matchWrap());
        root.addView(Ui.spacer(this, 12));

        // Speed limit for this download (upstream Limit speed)
        root.addView(section(i18n.t("Speed limit") + " (KB/s, 0 = " + i18n.t("Unlimited") + ")"));
        LinearLayout limitRow = Ui.row(this);
        EditText limitIn = Ui.input(this, th, "0");
        limitIn.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        DownloadItem d0 = manager.db().download(id);
        if (d0 != null) limitIn.setText(String.valueOf(d0.speedLimit / 1024));
        limitRow.addView(limitIn, Ui.weight(1));
        limitRow.addView(Ui.spacer(this, 8));
        Button apply = Ui.ghostButton(this, th, i18n.t("Save"), R.drawable.ic_gauge);
        apply.setOnClickListener(v -> {
            long kb = Dialogs.parseInt(limitIn.getText().toString());
            manager.setSpeedLimit(id, kb * 1024);
            Toast.makeText(this, i18n.t("Speed limit"), Toast.LENGTH_SHORT).show();
        });
        limitRow.addView(apply);
        root.addView(limitRow, Ui.matchWrap());

        Button chooseFiles = Ui.ghostButton(this, th, i18n.t("Choose files"), R.drawable.ic_list_checks);
        chooseFiles.setOnClickListener(v -> {
            DownloadItem d = manager.db().download(id);
            if (d != null) Dialogs.chooseTorrentFiles(this, th, d, this::update);
        });
        DownloadItem initial = manager.db().download(id);
        if (initial != null && "torrent".equals(initial.kind)) {
            root.addView(chooseFiles, Ui.matchWrap());
            root.addView(Ui.spacer(this, 12));
        }

        Button verify = Ui.ghostButton(this, th, i18n.t("Verify checksum"), R.drawable.ic_shield_check);
        verify.setOnClickListener(v -> manager.verifyChecksum(id, (ok, detail) ->
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    Toast.makeText(this, i18n.t(ok
                            ? "Checksum verified" : "Checksum mismatch")
                            + " · " + detail, Toast.LENGTH_LONG).show();
                    update();
                })));
        root.addView(Ui.spacer(this, 12));
        root.addView(verify, Ui.matchWrap());

        scroll.addView(root);
        Ui.applyInsets(scroll);
        setContentView(scroll);
        if (update()) ensureTick();
    }

    private TextView section(String s) {
        TextView t = Ui.text(this, th, s.toUpperCase(Locale.ROOT),
                Theme.TEXT_XS, th.textTertiary, true);
        t.setPadding(0, 0, 0, Ui.dp(this, 6));
        return t;
    }

    private boolean update() {
        DownloadItem d = manager.db().download(id);
        if (d == null) { finish(); return false; }
        Runner e = manager.engine(id);
        long speed = 0;
        List<Segment> segs = new ArrayList<>();
        if (e != null) {
            speed = e.speedBps();
            d.downloaded = e.downloaded();
            d.activeConnections = e.activeConnections();
        }
        if (e instanceof DownloadEngine) {
            segs = ((DownloadEngine) e).segmentsSnapshot();
        } else if (e instanceof Ftp.Runner) {
            segs = ((Ftp.Runner) e).segmentsSnapshot();
        } else if ("torrent".equals(d.kind)) {
            segs = torrentPieceSegments(d);
        } else if ("ftp".equals(d.kind)) {
            Map<String, String> state = Proto.decodeState(d.protoState);
            segs = DownloadEngine.ResumeState.parseSegments(
                    state.getOrDefault("segments", ""));
        } else if (Proto.isStreamKind(d.kind) && d.totalSize > 0) {
            segs.add(new Segment(0, d.downloaded, d.totalSize));
        } else if (e == null) {
            segs = DownloadEngine.ResumeState.parseSegments(d.segments);
        }
        graph.push(speed);
        map.setData(segs, d.totalSize);
        title.setText(d.fileName);
        String statusLabel;
        switch (d.status) {
            case "downloading": statusLabel = i18n.t("Downloading"); break;
            case "connecting": statusLabel = i18n.t("Connecting"); break;
            case "queued": statusLabel = i18n.t("Queued"); break;
            case "paused": statusLabel = i18n.t("Paused"); break;
            case "completed": statusLabel = i18n.t("Completed"); break;
            case "failed": statusLabel = i18n.t("Failed"); break;
            case "trashed": statusLabel = i18n.t("Trash"); break;
            default: statusLabel = d.status;
        }
        statusView.setText(statusLabel
                + (d.totalSize > 0 ? " · " + String.format(Locale.US, "%.1f%%", d.percent()) : "")
                + " · " + Format.bytes(d.downloaded)
                + (d.totalSize > 0 ? " / " + Format.bytes(d.totalSize) : ""));
        statusView.setTextColor(th.statusColor(d.status));
        stats.setText(i18n.t("Now") + " " + Format.speed(speed)
                + " · " + i18n.t("Average") + " " + Format.speed(graph.average())
                + " · " + i18n.t("Peak") + " " + Format.speed(graph.peak())
                + " · " + i18n.t("Time left") + " "
                + (d.totalSize > 0 ? Format.eta(d.totalSize - d.downloaded, speed) : "—"));
        boolean seeding = manager.torrentEngine(id) != null
                && manager.torrentEngine(id).isSeeding();
        boolean pausable = d.isActive() || d.status.equals("queued") || seeding;
        pauseResume.setText(pausable ? i18n.t("Pause") : i18n.t("Resume"));
        Ui.setLeadingIcon(pauseResume,
                pausable ? R.drawable.ic_pause : R.drawable.ic_play,
                th.accentContrast);
        pauseResume.setVisibility(d.isFinished() && !"torrent".equals(d.kind)
                ? View.GONE : View.VISIBLE);
        if (openButton != null) {
            openButton.setEnabled(d.isFinished());
            openButton.setAlpha(d.isFinished() ? 1f : 0.45f);
        }

        String catName = d.categoryId;
        for (Category c : cachedCats)
            if (c.key.equals(d.categoryId)) catName = i18n.t(c.name);
        String queueName = "—";
        for (DownloadQueue q : cachedQueues) if (q.id == d.queueId) queueName = q.name;
        boolean jalali = i18n.code().equals("fa");
        facts.setText(
                i18n.t("Size") + ": " + Format.bytes(d.downloaded)
                        + (d.totalSize > 0 ? " / " + Format.bytes(d.totalSize) : "") + "\n"
                + i18n.t("Connections") + ": " + d.activeConnections + " / " + d.connections + "\n"
                + i18n.t("Resumable") + ": " + i18n.t(d.resumable ? "Yes" : "No") + "\n"
                + i18n.t("Category") + ": " + catName + "\n"
                + i18n.t("Queue") + ": " + queueName + "\n"
                + i18n.t("Speed limit") + ": " + (d.speedLimit > 0 ? Format.speed(d.speedLimit) : i18n.t("Unlimited")) + "\n"
                + i18n.t("Added") + ": " + Format.date(d.addedAt, jalali, i18n.t("Today"), i18n.t("Yesterday")) + "\n"
                + i18n.t("Finished") + ": " + Format.date(d.finishedAt, jalali, i18n.t("Today"), i18n.t("Yesterday")) + "\n"
                + i18n.t("Saved to") + ": " + d.savePath + "\n"
                + i18n.t("Address") + ": " + d.url
                + (d.description.isEmpty() ? "" : "\n" + i18n.t("Description") + ": " + d.description)
                + (d.checksum.isEmpty() ? "" : "\n" + i18n.t("Checksum") + ": "
                        + d.checksum + (d.checksumStatus.isEmpty() ? ""
                            : " (" + i18n.t(d.checksumStatus.equals("ok")
                                ? "Checksum verified" : d.checksumStatus) + ")"))
                + (d.mirrors.isEmpty() ? "" : "\n" + i18n.t("Mirrors") + ": "
                        + d.mirrorList().size())
                + (d.referer.isEmpty() ? "" : "\n" + i18n.t("Referer") + ": " + d.referer)
                + (d.error.isEmpty() ? "" : "\n" + i18n.t("Failed") + ": " + d.error));
        protoFacts.setText(protoFactsText(d));
        return d.isActive() || d.status.equals("queued") || seeding
                || (e != null && e.isRunning());
    }

    /** Pieces as map segments (runs of verified pieces). */
    private List<Segment> torrentPieceSegments(DownloadItem d) {
        List<Segment> segs = new ArrayList<>();
        Torrent.Meta meta = manager.torrentMeta(d);
        if (meta == null || meta.pieceCount() == 0) return segs;
        TorrentEngine engine = manager.torrentEngine(d.id);
        byte[] have;
        if (engine != null) {
            have = engine.haveBitfield();
        } else {
            Map<String, String> state = Proto.decodeState(d.protoState);
            have = Proto.unb64(state.getOrDefault("bitfield", ""));
        }
        int runStart = -1;
        for (int piece = 0; piece <= meta.pieceCount(); piece++) {
            boolean has = piece < meta.pieceCount()
                    && Torrent.hasPiece(have, piece);
            if (has && runStart < 0) runStart = piece;
            if (!has && runStart >= 0) {
                long start = runStart * meta.pieceLength;
                long end = Math.min(meta.totalSize, piece * meta.pieceLength);
                segs.add(new Segment(start, end, end));
                runStart = -1;
            }
        }
        if (segs.isEmpty())
            segs.add(new Segment(0, 0, meta.totalSize));
        return segs;
    }

    private String protoFactsText(DownloadItem d) {
        StringBuilder b = new StringBuilder();
        b.append(i18n.t("Type")).append(": ")
                .append(d.kind.toUpperCase(Locale.ROOT));
        Map<String, String> state = Proto.decodeState(d.protoState);
        if ("hls".equals(d.kind) || "dash".equals(d.kind)) {
            if ("1".equals(state.getOrDefault("live", "")))
                b.append("\n").append(i18n.t("Live stream"));
            if (d.extraUri != null && !d.extraUri.isEmpty())
                b.append("\n").append(i18n.t("Audio file")).append(": ")
                        .append(d.extraUri);
            b.append("\n").append(i18n.t(
                    "Separate audio is muxed into MP4 in a later phase."));
        } else if ("ftp".equals(d.kind)) {
            String mdtm = state.getOrDefault("mdtm", "");
            if (!mdtm.isEmpty())
                b.append("\nMDTM: ").append(mdtm);
        } else if ("torrent".equals(d.kind)) {
            Torrent.Meta meta = manager.torrentMeta(d);
            TorrentEngine engine = manager.torrentEngine(d.id);
            if (!d.infoHash.isEmpty())
                b.append("\n").append(i18n.t("Info hash")).append(": ")
                        .append(d.infoHash);
            b.append("\n").append(i18n.t("Uploaded")).append(": ")
                    .append(Format.bytes(d.uploaded));
            if (d.totalSize > 0)
                b.append(" · ").append(i18n.t("Ratio")).append(" ")
                        .append(String.format(Locale.US, "%.2f",
                                (double) d.uploaded / d.totalSize));
            if (engine != null && engine.isSeeding())
                b.append("\n").append(i18n.t("Seeding"));
            if (meta != null) {
                int haveCount = 0;
                byte[] have = engine != null ? engine.haveBitfield()
                        : Proto.unb64(state.getOrDefault("bitfield", ""));
                haveCount = Torrent.countPieces(have, meta.pieceCount());
                b.append("\n").append(i18n.t("Pieces")).append(": ")
                        .append(haveCount).append(" / ")
                        .append(meta.pieceCount());
                b.append("\n\n").append(i18n.t("Files"));
                for (Torrent.FileEntry file : meta.files) {
                    long done = engine != null
                            ? engine.fileDownloaded(file.index) : 0;
                    b.append("\n").append(file.path).append(" · ")
                            .append(Format.bytes(done)).append(" / ")
                            .append(Format.bytes(file.length));
                }
            }
            if (engine != null) {
                b.append("\n\n").append(i18n.t("Peers"));
                List<TorrentEngine.PeerInfo> peers = engine.peerInfos();
                if (peers.isEmpty())
                    b.append("\n").append(i18n.t("No peers connected yet."));
                for (TorrentEngine.PeerInfo peer : peers) {
                    b.append("\n").append(peer.address)
                            .append(" · ").append(peer.progressPercent)
                            .append("% · ").append(i18n.t("Download")).append(" ")
                            .append(Format.speed(peer.downSpeed))
                            .append(" · ").append(i18n.t("Upload")).append(" ")
                            .append(Format.speed(peer.upSpeed));
                    if (!peer.client.isEmpty())
                        b.append(" · ").append(peer.client);
                }
                b.append("\n\n").append(i18n.t("Trackers"));
                for (TorrentEngine.TrackerInfo tracker : engine.trackers()) {
                    b.append("\n").append(tracker.url);
                    if (tracker.seeds >= 0)
                        b.append(" · ").append(tracker.seeds).append(" ")
                                .append(i18n.t("Seeds")).append(" · ")
                                .append(tracker.leechers).append(" ")
                                .append(i18n.t("Peers"));
                    if (!tracker.error.isEmpty())
                        b.append(" · ").append(tracker.error);
                }
            }
        }
        return b.toString();
    }

    @Override protected void onResume() {
        super.onResume();
        if (update()) ensureTick();
    }

    @Override protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        tickActive = false;
        super.onDestroy();
    }
}
