package com.sepehr.prism.ui;

import com.sepehr.prism.R;

import android.Manifest;
import android.app.Activity;
import android.app.AlarmManager;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.PowerManager;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.*;
import android.widget.*;
import com.sepehr.prism.core.HuggingFace;
import com.sepehr.prism.data.SecretBox;
import com.sepehr.prism.data.Settings;
import com.sepehr.prism.data.Storage;
import com.sepehr.prism.send.LocalSend;
import com.sepehr.prism.send.SendEngine;
import com.sepehr.prism.service.HfApi;
import com.sepehr.prism.i18n.I18n;
import com.sepehr.prism.service.HyperIsland;
import com.sepehr.prism.service.Manager;
import com.sepehr.prism.service.Notify;
import java.util.*;

/**
 * Settings mirroring upstream SettingsSheet sections (General / Appearance /
 * Downloads / Connection) and prism-core defaults. Desktop-only options
 * (tray, autostart, browser integration, antivirus, MCP) are dropped.
 */
public final class SettingsActivity extends Activity {
    private Theme th;
    private I18n i18n;
    private Manager manager;
    private Settings settings;
    private LinearLayout root;      // current group card (Noir grouped settings)
    private LinearLayout pageRoot;  // whole page column
    private static final int REQ_FOLDER = 43;
    private static final int REQ_EXPORT_SETTINGS = 61;
    private static final int REQ_IMPORT_SETTINGS = 62;
    private static final int REQ_EXPORT_LIST = 63;
    private static final int REQ_IMPORT_LIST = 64;
    private static final int REQ_HF_FOLDER = 65;
    private static final int REQ_SEND_FOLDER = 66;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        th = Theme.from(this);
        i18n = I18n.get(this);
        manager = Manager.get(this);
        settings = manager.settings();
        build();
    }

    private void build() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackground(th.ambientBackground());
        if (i18n.isRtl()) scroll.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        pageRoot = Ui.column(this, 20);
        root = pageRoot;

        LinearLayout top = Ui.row(this);
        Button back = Ui.iconButton(this, th, R.drawable.ic_chevron_left, i18n.t("Back"));
        back.setContentDescription(i18n.t("Back"));
        back.setOnClickListener(v -> finish());
        top.addView(back);
        top.addView(Ui.gap(this, 8));
        top.addView(Ui.bigTitle(this, th, i18n.t("Settings")), Ui.weight(1));
        root.addView(top, Ui.matchWrap());

        // ---------------------------------------------------------- General
        section(i18n.t("General"));
        spinnerRow(i18n.t("Language"), languageNames(), languageIndex(), idx -> {
            settings.put("general.language", I18n.LANGUAGES[idx][0]);
            i18n.reload();
            recreate();
        });
        switchRow(i18n.t("Notifications"), settings.notifications(),
                v -> settings.put("general.notifications", v));
        switchRow(i18n.t("Confirm before deleting"), settings.confirmDelete(),
                v -> settings.put("general.confirmDelete", v));
        switchRow(i18n.t("Show completion dialog"), settings.showCompletionDialog(),
                v -> settings.put("general.showCompletionDialog", v));

        // ------------------------------------------------------- Appearance
        section(i18n.t("Appearance"));
        spinnerRow(i18n.t("Theme"),
                Arrays.asList(i18n.t("System"), i18n.t("Dark"), i18n.t("Light")),
                Arrays.asList("system", "dark", "light").indexOf(settings.theme()),
                idx -> {
                    settings.put("appearance.theme", new String[]{"system", "dark", "light"}[idx]);
                    recreate();
                });
        root.addView(label(i18n.t("Accent")));
        LinearLayout swatches = Ui.row(this);
        for (String accent : Theme.ACCENTS) {
            Button b = new Button(this);
            b.setText("");
            // swatch colour = that accent's solid in current theme;
            // preview via withAccent, never by temporarily saving
            Theme t2 = th.withAccent(accent);
            boolean chosen = settings.accent().equals(accent);
            b.setBackground(th.pill(chosen ? t2.accentSolid : th.controlBg,
                    Ui.density(this)));
            Ui.setCenterIcon(b, chosen ? R.drawable.ic_check : R.drawable.ic_circle,
                    chosen ? t2.accentContrast : t2.accentSolid, 22);
            Ui.fixButton(this, b);
            b.setPadding(0, 0, 0, 0);
            b.setLayoutParams(new LinearLayout.LayoutParams(
                    Ui.dp(this, 48), Ui.dp(this, 48)));
            b.setContentDescription(accent);
            b.setOnClickListener(v -> {
                if (settings.accent().equals(accent)) return;
                settings.put("appearance.accent", accent);
                recreate();
            });
            swatches.addView(b);
            swatches.addView(Ui.gap(this, 8));
        }
        root.addView(swatches, Ui.matchWrap());
        spinnerRow(i18n.t("Density"),
                Arrays.asList(i18n.t("Comfortable"), i18n.t("Compact")),
                settings.density().equals("compact") ? 1 : 0,
                idx -> settings.put("appearance.density", idx == 1 ? "compact" : "comfortable"));

        // -------------------------------------------------------- Downloads
        section(i18n.t("Downloads"));
        root.addView(label(i18n.t("Download folder")));
        LinearLayout folderRow = Ui.row(this);
        TextView folderLabel = Ui.text(this, th,
                settings.customFolderUri().isEmpty() ? "Download/Prism"
                        : (settings.customFolderName().isEmpty()
                            ? i18n.t("Custom folder") : settings.customFolderName()),
                Theme.TEXT_MD, th.textPrimary, false);
        folderRow.addView(folderLabel, Ui.weight(1));
        Button browse = Ui.ghostButton(this, th, i18n.t("Browse…"), R.drawable.ic_folder_open);
        browse.setOnClickListener(v -> {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            startActivityForResult(i, REQ_FOLDER);
        });
        folderRow.addView(browse);
        if (!settings.customFolderUri().isEmpty()) {
            Button reset = Ui.ghostButton(this, th, i18n.t("Default folder"), R.drawable.ic_rotate_ccw);
            reset.setOnClickListener(v -> {
                settings.put("downloads.customFolderUri", "");
                settings.put("downloads.customFolderName", "");
                recreate();
            });
            folderRow.addView(Ui.gap(this, 8));
            folderRow.addView(reset);
        }
        root.addView(folderRow, Ui.matchWrap());
        switchRow(i18n.t("Use category folders"), settings.useCategoryFolders(),
                v -> settings.put("downloads.useCategoryFolders", v));
        numberRow(i18n.t("Default connections"), settings.defaultConnections(),
                v -> settings.put("downloads.defaultConnections", Math.max(1, Math.min(32, v))));
        numberRow(i18n.t("Max simultaneous downloads") + " (0 = " + i18n.t("Unlimited") + ")",
                settings.maxSimultaneous(),
                v -> { settings.put("downloads.maxSimultaneous", Math.max(0, v)); manager.pump(); });
        numberRow(i18n.t("Max retries"), settings.maxRetries(),
                v -> settings.put("downloads.maxRetries", Math.max(0, v)));
        spinnerRow(i18n.t("When a file exists"),
                Arrays.asList(i18n.t("Ask"), i18n.t("Keep both"), i18n.t("Overwrite")),
                Arrays.asList("ask", "rename", "overwrite").indexOf(settings.conflict()),
                idx -> settings.put("downloads.conflict",
                        new String[]{"ask", "rename", "overwrite"}[idx]));
        switchRow(i18n.t("Continue downloads on start"), settings.continueOnStart(),
                v -> settings.put("downloads.continueOnStart", v));
        switchRow(i18n.t("Open when finished"), settings.openWhenFinished(),
                v -> settings.put("downloads.openWhenFinished", v));

        // ------------------------------------------------------- Connection
        section(i18n.t("Connection"));
        switchRow(i18n.t("Speed limiter"), settings.speedLimiterEnabled(), v -> {
            settings.put("downloads.speedLimiterEnabled", v);
            manager.refreshGlobalLimiter();
        });
        numberRow(i18n.t("Global speed limit") + " (KB/s)",
                (int) (settings.speedLimit() / 1024),
                v -> {
                    settings.put("downloads.speedLimit", Math.max(0, v) * 1024L);
                    manager.refreshGlobalLimiter();
                });

        // Proxy (upstream Settings > Connection > Proxy)
        root.addView(label(i18n.t("Proxy")));
        String[] proxyModes = {"none", "system", "http", "https", "socks5"};
        spinnerRow(i18n.t("Proxy mode"),
                Arrays.asList(i18n.t("No proxy"), i18n.t("System proxy"),
                        "HTTP", "HTTPS", "SOCKS5"),
                Math.max(0, Arrays.asList(proxyModes).indexOf(settings.proxyMode())),
                idx -> settings.put("connection.proxy.mode", proxyModes[idx]));
        textRow(i18n.t("Proxy host"), settings.proxyHost(),
                v -> settings.put("connection.proxy.host", v));
        numberRow(i18n.t("Port"), settings.proxyPort(),
                v -> settings.put("connection.proxy.port", Math.max(0, Math.min(65535, v))));
        textRow(i18n.t("User name"), settings.proxyUsername(),
                v -> settings.put("connection.proxy.username", v));
        textRow(i18n.t("Password"), "",
                v -> settings.put("connection.proxy.passwordEnc",
                        com.sepehr.prism.data.SecretBox.encrypt(v)));
        textRow(i18n.t("Bypass proxy for"), settings.proxyBypass(),
                v -> settings.put("connection.proxy.bypass", v));
        switchRow(i18n.t("Only use proxy for listed hosts"), settings.proxyOnlyListed(),
                v -> settings.put("connection.proxy.onlyListed", v));
        textRow(i18n.t("Proxy only for"), settings.proxyOnlyFor(),
                v -> settings.put("connection.proxy.onlyFor", v));
        textRow(i18n.t("User-Agent"), settings.userAgent(),
                v -> settings.put("connection.userAgent", v));


        // ------------------------------------------- Video & streams
        section(i18n.t("Video & streams"));
        int[] heights = {0, 2160, 1440, 1080, 720, 480, 360};
        List<String> heightLabels = new ArrayList<>();
        heightLabels.add(i18n.t("Best quality"));
        for (int i = 1; i < heights.length; i++)
            heightLabels.add(heights[i] + "p");
        int heightIndex = 0;
        for (int i = 0; i < heights.length; i++)
            if (heights[i] == settings.preferredHeight()) heightIndex = i;
        spinnerRow(i18n.t("Preferred quality"), heightLabels, heightIndex,
                idx -> settings.put("video.preferredHeight", heights[idx]));
        switchRow(i18n.t("Audio only by default"), settings.audioOnlyDefault(),
                v -> settings.put("video.audioOnly", v));
        // Phase 4 video defaults (upstream SettingsSheet > Video)
        String[] containers = {"mp4", "mkv", "webm"};
        spinnerRow(i18n.t("Container"),
                java.util.Arrays.asList("MP4", "MKV", "WebM"),
                java.util.Arrays.asList(containers)
                        .indexOf(settings.videoContainer()),
                idx -> settings.put("video.container", containers[idx]));
        String[] audioFormats = {"mp3", "m4a", "opus", "flac"};
        spinnerRow(i18n.t("Audio format"),
                java.util.Arrays.asList("MP3", "M4A", "Opus", "FLAC"),
                java.util.Arrays.asList(audioFormats)
                        .indexOf(settings.videoAudioFormat()),
                idx -> settings.put("video.audioFormat", audioFormats[idx]));
        String[] codecs = {"", "av1", "vp9", "h264"};
        spinnerRow(i18n.t("Preferred codec"),
                java.util.Arrays.asList(i18n.t("Automatic"), "AV1", "VP9", "H.264"),
                java.util.Arrays.asList(codecs)
                        .indexOf(settings.videoPreferredCodec()),
                idx -> settings.put("video.preferredCodec", codecs[idx]));
        switchRow(i18n.t("Embed subtitles"), settings.videoEmbedSubtitles(),
                v -> settings.put("video.embedSubtitles", v));
        switchRow(i18n.t("Save subtitles as files"),
                settings.videoWriteSubtitles(),
                v -> settings.put("video.writeSubtitles", v));
        String[] subFormats = {"srt", "original"};
        spinnerRow(i18n.t("Subtitle files"),
                java.util.Arrays.asList("SRT", i18n.t("Original")),
                java.util.Arrays.asList(subFormats)
                        .indexOf(settings.videoSubtitleFormat()),
                idx -> settings.put("video.subtitleFormat", subFormats[idx]));
        textRow(i18n.t("Subtitle languages"), settings.videoSubtitleLangs(),
                v -> settings.put("video.subtitleLangs", v));
        switchRow(i18n.t("Auto-generated subtitles"),
                settings.videoAutoSubtitles(),
                v -> settings.put("video.autoSubtitles", v));
        switchRow(i18n.t("Embed thumbnail"), settings.videoEmbedThumbnail(),
                v -> settings.put("video.embedThumbnail", v));
        switchRow(i18n.t("Embed metadata"), settings.videoEmbedMetadata(),
                v -> settings.put("video.embedMetadata", v));
        switchRow(i18n.t("Embed chapters"), settings.videoEmbedChapters(),
                v -> settings.put("video.embedChapters", v));
        String[] sponsorModes = {"off", "mark", "remove"};
        spinnerRow("SponsorBlock",
                java.util.Arrays.asList(i18n.t("Off"),
                        i18n.t("Mark chapters"), i18n.t("Remove")),
                java.util.Arrays.asList(sponsorModes)
                        .indexOf(settings.videoSponsorblock()),
                idx -> settings.put("video.sponsorblock", sponsorModes[idx]));
        textRow(i18n.t("SponsorBlock categories"),
                settings.videoSponsorCategories(),
                v -> settings.put("video.sponsorCategories", v));
        switchRow(i18n.t("Accelerate with Prism’s engine"),
                settings.videoAccelerate(),
                v -> settings.put("video.accelerate", v));
        textRow(i18n.t("File name template"), settings.videoFileTemplate(),
                v -> settings.put("video.fileTemplate", v));
        switchRow(i18n.t("Number playlist videos"),
                settings.videoNumberPlaylist(),
                v -> settings.put("video.numberPlaylistVideos", v));
        switchRow(i18n.t("Put playlists in their own folder"),
                settings.videoPlaylistFolder(),
                v -> settings.put("video.playlistFolder", v));
        switchRow(i18n.t("Save TS, MKV downloads as MP4"),
                settings.videoRemuxToMp4(),
                v -> settings.put("video.remuxToMp4", v));
        switchRow(i18n.t("Permanently delete the original after verifying the MP4"),
                settings.videoRemoveAfterRemux(),
                v -> settings.put("video.removeAfterRemux", v));
        root.addView(Ui.text(this, th, i18n.t(
                "yt-dlp and ffmpeg are bundled in the app (arm64). The first video or conversion unpacks them once."),
                Theme.TEXT_XS, th.textTertiary, false), Ui.matchWrap());

        // ------------------------------------------------------ Torrents
        section(i18n.t("Torrents"));
        numberRow(i18n.t("Port for other peers") + " (0 = 4240)",
                settings.torrentPort(),
                v -> settings.put("connection.torrentPort",
                        Math.max(0, Math.min(65535, v))));
        textRow(i18n.t("Extra trackers"), settings.torrentTrackers(),
                v -> settings.put("connection.torrentTrackers", v));
        switchRow(i18n.t("Use DHT"), settings.torrentDht(),
                v -> settings.put("torrent.dht", v));
        switchRow(i18n.t("Peer exchange (PEX)"), settings.torrentPex(),
                v -> settings.put("torrent.pex", v));
        switchRow(i18n.t("Map port with UPnP / NAT-PMP"),
                settings.torrentPortMap(),
                v -> settings.put("torrent.portMap", v));
        numberRow(i18n.t("Maximum peers"), settings.torrentMaxPeers(),
                v -> settings.put("torrent.maxPeers", Math.max(1, Math.min(500, v))));
        numberRow(i18n.t("Upload speed limit") + " (KB/s, 0 = "
                        + i18n.t("Unlimited") + ")",
                (int) (settings.torrentUploadLimit() / 1024),
                v -> settings.put("torrent.uploadLimit",
                        Math.max(0, v) * 1024L));
        numberRow(i18n.t("Stop seeding at ratio") + " (×100, 0 = "
                        + i18n.t("Never") + ")",
                (int) Math.round(settings.torrentSeedRatio() * 100),
                v -> settings.put("torrent.seedRatio",
                        String.valueOf(Math.max(0, v) / 100.0)));
        numberRow(i18n.t("Stop seeding after (minutes)") + " (0 = "
                        + i18n.t("Never") + ")",
                (int) settings.torrentSeedMinutes(),
                v -> settings.put("torrent.seedMinutes", Math.max(0, v)));
        switchRow(i18n.t("Torrents straight into your folder"),
                settings.torrentNoFolder(),
                v -> settings.put("connection.torrentNoFolder", v));
        switchRow(i18n.t("Use it for torrents too"), settings.torrentProxy(),
                v -> settings.put("connection.proxy.torrents", v));
        root.addView(Ui.text(this, th, i18n.t(
                "Torrent files are saved in the app folder (Android/data/com.sepehr.prism/files/Prism) so seeding can read them back. Behind carrier NAT, incoming peers may not reach you; outgoing connections still work."),
                Theme.TEXT_XS, th.textTertiary, false), Ui.matchWrap());

        // --------------------------------------------------------- Grabber
        section(i18n.t("Site grabber defaults"));
        numberRow(i18n.t("Link depth"), settings.grabberDepth(),
                v -> settings.put("grabber.defaultDepth", Math.max(0, Math.min(10, v))));
        numberRow(i18n.t("Maximum pages"), settings.grabberMaxPages(),
                v -> settings.put("grabber.maxPages", Math.max(1, v)));
        numberRow(i18n.t("Parallel requests"), settings.grabberConcurrency(),
                v -> settings.put("grabber.concurrentRequests", Math.max(1, Math.min(32, v))));


        // ------------------------------------------------------- AI models
        section(i18n.t("AI models"));
        buttonRow(i18n.t("Download a model"), R.drawable.ic_cpu, () ->
                startActivity(new Intent(this, ModelActivity.class)));
        String endpoint = settings.hfEndpoint();
        int serverIdx = endpoint.isEmpty() ? 0
                : endpoint.equals(HuggingFace.MIRROR_ENDPOINT) ? 1 : 2;
        spinnerRow(i18n.t("Server"), Arrays.asList(
                "huggingface.co", "hf-mirror.com", i18n.t("Other…")),
                serverIdx, idx -> {
                    if (idx == 0) settings.setHfEndpoint("");
                    else if (idx == 1)
                        settings.setHfEndpoint(HuggingFace.MIRROR_ENDPOINT);
                    recreate();
                });
        if (serverIdx == 2)
            textRow(i18n.t("Server address"), endpoint,
                    v -> settings.setHfEndpoint(v));
        note(i18n.t("A mirror can help where huggingface.co is slow "
                + "or blocked."));
        passwordRow(i18n.t("Access token"),
                HfApi.hasToken(this) ? i18n.t("A token is saved")
                        : "hf_…", v -> {
                    HfApi.saveToken(this, HuggingFace.cleanToken(v));
                    recreate();
                });
        note(i18n.t("Needed for gated and private models. It is sent only "
                + "to the Hugging Face server, never stored with a download."));
        buttonRow(i18n.t("Create a token"), R.drawable.ic_key_round, () -> openUrl(
                "https://huggingface.co/settings/tokens"));
        root.addView(label(i18n.t("Models folder")));
        note(settings.hfFolderUri().isEmpty()
                ? "Download/Prism/Models"
                : settings.hfFolderName());
        LinearLayout hfFolderRow = Ui.row(this);
        Button hfBrowse = Ui.ghostButton(this, th, i18n.t("Browse…"), R.drawable.ic_folder_open);
        hfBrowse.setOnClickListener(v -> pickTree(REQ_HF_FOLDER));
        hfFolderRow.addView(hfBrowse, Ui.weight(1));
        if (!settings.hfFolderUri().isEmpty()) {
            hfFolderRow.addView(Ui.spacer(this, 8));
            Button hfReset = Ui.ghostButton(this, th,
                    i18n.t("Use default folder"), R.drawable.ic_rotate_ccw);
            hfReset.setOnClickListener(v -> {
                settings.setHfFolder(null, null);
                recreate();
            });
            hfFolderRow.addView(hfReset, Ui.weight(1));
        }
        root.addView(hfFolderRow, Ui.matchWrap());
        note(i18n.t("Pick LM Studio's models folder to download straight "
                + "into it — models keep the owner/name layout."));

        // ------------------------------------------------------ Prism Send
        section(i18n.t("Prism Send"));
        buttonRow(i18n.t("Open Prism Send"), R.drawable.ic_send, () ->
                startActivity(new Intent(this, SendActivity.class)));
        textRow(i18n.t("Device name"), settings.sendAlias(), v -> {
            String alias = LocalSend.cleanAlias(v);
            if (!alias.isEmpty()) {
                settings.setSendAlias(alias);
                SendEngine.get(this).applySettings();
            }
        });
        passwordRow(i18n.t("Ask senders for a PIN"),
                settings.sendPinEnc().isEmpty() ? "PIN"
                        : i18n.t("A PIN is set"), v -> {
                    String pin = LocalSend.cleanPin(v);
                    settings.put("send.pinEnc", pin == null || pin.isEmpty() ? ""
                            : SecretBox.encrypt(pin));
                    SendEngine.get(this).applySettings();
                    recreate();
                });
        note(i18n.t("Leave empty for no PIN."));
        root.addView(label(i18n.t("Received files go to")));
        note(settings.sendFolderUri().isEmpty()
                ? "Download/Prism/Prism Send" : settings.sendFolderName());
        LinearLayout sendFolderRow = Ui.row(this);
        Button sendBrowse = Ui.ghostButton(this, th, i18n.t("Browse…"), R.drawable.ic_folder_open);
        sendBrowse.setOnClickListener(v -> pickTree(REQ_SEND_FOLDER));
        sendFolderRow.addView(sendBrowse, Ui.weight(1));
        if (!settings.sendFolderUri().isEmpty()) {
            sendFolderRow.addView(Ui.spacer(this, 8));
            Button sendReset = Ui.ghostButton(this, th,
                    i18n.t("Use default folder"), R.drawable.ic_rotate_ccw);
            sendReset.setOnClickListener(v -> {
                settings.setSendFolder(null, null);
                recreate();
            });
            sendFolderRow.addView(sendReset, Ui.weight(1));
        }
        root.addView(sendFolderRow, Ui.matchWrap());
        switchRow(i18n.t("Show received files in the download list"),
                settings.sendAddToList(), settings::setSendAddToList);
        switchRow(i18n.t("Several connections between Prisms (faster)"),
                settings.sendFast(), v -> {
                    settings.setSendFast(v);
                    SendEngine.get(this).applySettings();
                });
        switchRow(i18n.t("Encrypt transfers (HTTPS)"),
                settings.sendHttps(), v -> {
                    settings.setSendHttps(v);
                    SendEngine.get(this).applySettings();
                });
        note(i18n.t("Off speaks plain HTTP, like LocalSend with encryption "
                + "off. Changing this restarts Prism Send."));
        numberRow(i18n.t("Port"), settings.sendPort(), v -> {
            if (v >= 1024 && v <= 65535) {
                settings.setSendPort(v);
                SendEngine.get(this).applySettings();
            } else Toast.makeText(this, i18n.t(
                    "Port must be between 1024 and 65535"),
                    Toast.LENGTH_SHORT).show();
        });
        note(i18n.t("LocalSend uses 53317. Changing this restarts Prism Send."));

        // ------------------------------------------- Background & permissions
        section(i18n.t("Background & permissions"));
        boolean notifGranted = Build.VERSION.SDK_INT < 33
                || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                        == PackageManager.PERMISSION_GRANTED;
        root.addView(label(i18n.t("Notifications")));
        note(notifGranted ? i18n.t("Allowed")
                : i18n.t("Not allowed — downloads still run, but progress "
                        + "and completion notices are hidden."));
        if (!notifGranted)
            buttonRow(i18n.t("Allow notifications"), R.drawable.ic_bell, () -> {
                if (Build.VERSION.SDK_INT >= 33)
                    requestPermissions(new String[]{
                            Manifest.permission.POST_NOTIFICATIONS}, 7);
            });
        buttonRow(i18n.t("Notification settings"), R.drawable.ic_bell, () -> {
            try { startActivity(Notify.notificationSettingsIntent(this)); }
            catch (Exception ignored) {}
        });
        // Xiaomi HyperIsland (focus notifications): payload is always
        // sent on Xiaomi devices; rendering needs Xiaomi's per-app
        // focus permission, so show the real status + deep link.
        switchRow(i18n.t("HyperIsland (Xiaomi)"), settings.hyperIsland(),
                v -> settings.put("general.hyperIsland", v));
        HyperIsland.Status island = HyperIsland.status(this);
        String islandNote;
        switch (island) {
            case SUPPORTED:
                islandNote = i18n.t("Supported on this device")
                        + (HyperIsland.hyperOsVersion().isEmpty() ? ""
                                : " · HyperOS " + HyperIsland.hyperOsVersion());
                break;
            case PERMISSION_OFF:
                islandNote = i18n.t("Focus notifications are off for Prism "
                        + "— allow them in Xiaomi settings to see the island.");
                break;
            case NO_ISLAND:
                islandNote = i18n.t("This Xiaomi device does not report "
                        + "island support; the normal notification is used.");
                break;
            default:
                islandNote = i18n.t("Only on Xiaomi / Redmi / POCO phones "
                        + "with HyperOS.");
        }
        note(islandNote);
        if (HyperIsland.isXiaomi())
            buttonRow(i18n.t("Xiaomi notification settings"),
                    R.drawable.ic_sparkles, () -> {
                        try { startActivity(HyperIsland.settingsIntent(this)); }
                        catch (Exception ignored) {}
                    });
        if (HyperIsland.isXiaomi())
            buttonRow(i18n.t("Xiaomi autostart"), R.drawable.ic_zap, () -> {
                try { startActivity(Notify.autostartIntent(this)); }
                catch (Exception ignored) {}
            });
        PowerManager pm = getSystemService(PowerManager.class);
        boolean batteryOk = pm == null
                || pm.isIgnoringBatteryOptimizations(getPackageName());
        root.addView(label(i18n.t("Battery optimization")));
        note(batteryOk ? i18n.t("Prism can run in the background")
                : i18n.t("Android may stop long downloads and Prism Send "
                        + "in the background. Some manufacturers (Xiaomi, "
                        + "Samsung, Huawei…) also need Prism allowed in "
                        + "their own battery/autostart settings."));
        if (!batteryOk)
            buttonRow(i18n.t("Allow background running"), R.drawable.ic_battery_charging, () -> {
                try {
                    Intent i = new Intent(
                            android.provider.Settings
                                    .ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:" + getPackageName()));
                    startActivity(i);
                } catch (Exception e) {
                    try {
                        startActivity(new Intent(android.provider.Settings
                                .ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                    } catch (Exception ignored) {}
                }
            });
        if (Build.VERSION.SDK_INT >= 31) {
            AlarmManager am = getSystemService(AlarmManager.class);
            boolean exactOk = am != null && am.canScheduleExactAlarms();
            root.addView(label(i18n.t("Exact alarms")));
            note(exactOk ? i18n.t("Allowed — scheduled downloads start on time")
                    : i18n.t("Not allowed — scheduled downloads may start "
                            + "a little late."));
            if (!exactOk)
                buttonRow(i18n.t("Allow exact alarms"), R.drawable.ic_alarm_clock, () -> {
                    try {
                        startActivity(new Intent(android.provider.Settings
                                .ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                                Uri.parse("package:" + getPackageName())));
                    } catch (Exception ignored) {}
                });
        }
        root.addView(label(i18n.t("Folder access")));
        note(i18n.t("If a picked folder stops working (card removed, "
                + "permission revoked), pick it again here or in the "
                + "download dialog."));

        // ---------------------------------------------------------- Backup
        section(i18n.t("Backup"));
        backupRow(i18n.t("Download list"), REQ_EXPORT_LIST, REQ_IMPORT_LIST);
        backupRow(i18n.t("Settings"), REQ_EXPORT_SETTINGS, REQ_IMPORT_SETTINGS);

        // --------------------------------------------------------- History
        section(i18n.t("History"));
        historyRow(i18n.t("Remove completed from the list"), "completed");
        historyRow(i18n.t("Clear failed downloads"), "failed");
        historyRow(i18n.t("Clear history"), "finished");

        root.addView(Ui.spacer(this, 24));
        root.addView(Ui.text(this, th,
                "Prism for Android · personal port of FortoGraphy/prism-download-manager (MIT)",
                Theme.TEXT_XS, th.textTertiary, false), Ui.matchWrap());

        scroll.addView(pageRoot);
        Ui.applyInsets(scroll);
        setContentView(scroll);
    }

    private List<String> languageNames() {
        List<String> names = new ArrayList<>();
        for (String[] l : I18n.LANGUAGES) names.add(l[0].isEmpty() ? i18n.t("System") : l[1]);
        return names;
    }
    private int languageIndex() {
        for (int i = 0; i < I18n.LANGUAGES.length; i++)
            if (I18n.LANGUAGES[i][0].equals(settings.language())) return i;
        return 0;
    }

    private void section(String title) {
        TextView t = Ui.sectionLabel(this, th, title);
        LinearLayout.LayoutParams lp = Ui.matchWrap();
        lp.topMargin = Ui.dp(this, 26);
        lp.bottomMargin = Ui.dp(this, 10);
        lp.setMarginStart(Ui.dp(this, 4));
        pageRoot.addView(t, lp);
        LinearLayout group = new LinearLayout(this);
        group.setOrientation(LinearLayout.VERTICAL);
        group.setBackground(th.solid(th.surfaceBase, Theme.R_XL, Ui.density(this)));
        group.setPadding(Ui.dp(this, 20), Ui.dp(this, 8),
                Ui.dp(this, 20), Ui.dp(this, 16));
        pageRoot.addView(group, Ui.matchWrap());
        root = group;
    }

    private TextView rowChip(String label) {
        int icon = R.drawable.ic_sliders_horizontal;
        String l = label.toLowerCase(Locale.ROOT);
        if (l.contains("language")) icon = R.drawable.ic_languages;
        else if (l.contains("theme") || l.contains("accent")
                || l.contains("density") || l.contains("interface")
                || l.contains("appearance")) icon = R.drawable.ic_contrast;
        else if (l.contains("notif") || l.contains("alarm")) icon = R.drawable.ic_bell;
        else if (l.contains("folder")) icon = R.drawable.ic_folder;
        else if (l.contains("speed") || l.contains("accelerat")) icon = R.drawable.ic_gauge;
        else if (l.contains("connection") || l.contains("proxy")
                || l.contains("retry") || l.contains("retries")
                || l.contains("network")) icon = R.drawable.ic_wifi;
        else if (l.contains("password") || l.contains("token")
                || l.contains("pin")) icon = R.drawable.ic_key_round;
        else if (l.contains("confirm") || l.contains("permission")
                || l.contains("background") || l.contains("security"))
            icon = R.drawable.ic_shield;
        else if (l.contains("export")) icon = R.drawable.ic_file_up;
        else if (l.contains("import")) icon = R.drawable.ic_file_down;
        else if (l.contains("backup") || l.contains("history"))
            icon = R.drawable.ic_history;
        else if (l.contains("model") || l.contains("hugging")) icon = R.drawable.ic_cpu;
        else if (l.contains("send")) icon = R.drawable.ic_send;
        else if (l.contains("video") || l.contains("stream")
                || l.contains("subtitle")) icon = R.drawable.ic_clapperboard;
        else if (l.contains("torrent") || l.contains("seed")) icon = R.drawable.ic_magnet;
        else if (l.contains("grabber") || l.contains("site")) icon = R.drawable.ic_globe;
        else if (l.contains("download")) icon = R.drawable.ic_download;
        else if (l.contains("delete") || l.contains("trash")) icon = R.drawable.ic_trash_2;
        else if (l.contains("schedule") || l.contains("time")) icon = R.drawable.ic_clock;
        TextView chip = Ui.iconChip(this, th, icon, th.accent,
                Theme.withAlpha(th.accentSolid, 0.18f), 44);
        return chip;
    }

    private TextView label(String s) {
        TextView t = Ui.text(this, th, s, 16, th.textPrimary, true);
        t.setPadding(0, Ui.dp(this, 14), 0, Ui.dp(this, 8));
        return t;
    }

    private interface OnPick { void pick(int idx); }
    private void spinnerRow(String label, List<String> items, int selected, OnPick onPick) {
        root.addView(label(label));
        Spinner sp = new Spinner(this);
        sp.setAdapter(Ui.adapter(this, th, items));
        Ui.styleSpinner(this, th, sp);
        sp.setSelection(Math.max(0, selected));
        // Spinner fires onItemSelected for the initial selection (sometimes
        // more than once); only a real change may act — otherwise language/
        // theme picks recreate() in a loop (StackOverflow in QA).
        final int[] current = {Math.max(0, selected)};
        sp.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                if (pos == current[0]) return;
                current[0] = pos;
                onPick.pick(pos);
            }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });
        root.addView(sp, Ui.matchWrap());
    }

    private interface OnToggle { void toggle(boolean v); }
    private void switchRow(String label, boolean value, OnToggle onToggle) {
        LinearLayout row = Ui.row(this);
        row.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 8));
        row.addView(rowChip(label));
        row.addView(Ui.gap(this, 14));
        row.addView(Ui.text(this, th, label, 16, th.textPrimary, true), Ui.weight(1));
        Switch sw = new Switch(this);
        Ui.styleSwitch(th, sw);
        sw.setChecked(value);
        sw.setContentDescription(label);
        sw.setOnCheckedChangeListener((b, v) -> onToggle.toggle(v));
        row.addView(sw);
        root.addView(row, Ui.matchWrap());
    }

    private interface OnNumber { void set(int v); }
    private void numberRow(String label, int value, OnNumber onNumber) {
        root.addView(label(label));
        LinearLayout row = Ui.row(this);
        EditText in = Ui.input(this, th, String.valueOf(value));
        in.setText(String.valueOf(value));
        in.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        row.addView(in, Ui.weight(1));
        row.addView(Ui.gap(this, 8));
        Button save = Ui.ghostButton(this, th, i18n.t("Save"), R.drawable.ic_check);
        save.setOnClickListener(v -> {
            onNumber.set(Dialogs.parseInt(in.getText().toString()));
            Toast.makeText(this, i18n.t("Save"), Toast.LENGTH_SHORT).show();
        });
        row.addView(save);
        root.addView(row, Ui.matchWrap());
    }

    private interface OnText { void set(String v); }
    private void textRow(String label, String value, OnText onText) {
        root.addView(label(label));
        LinearLayout row = Ui.row(this);
        EditText in = Ui.input(this, th, label);
        in.setText(value);
        row.addView(in, Ui.weight(1));
        row.addView(Ui.gap(this, 8));
        Button save = Ui.ghostButton(this, th, i18n.t("Save"), R.drawable.ic_check);
        save.setOnClickListener(v -> {
            onText.set(in.getText().toString().trim());
            Toast.makeText(this, i18n.t("Save"), Toast.LENGTH_SHORT).show();
        });
        row.addView(save);
        root.addView(row, Ui.matchWrap());
    }


    private void note(String s) {
        TextView t = Ui.text(this, th, s, Theme.TEXT_SM, th.textTertiary, false);
        t.setPadding(0, Ui.dp(this, 2), 0, Ui.dp(this, 6));
        root.addView(t, Ui.matchWrap());
    }

    private void buttonRow(String label, int iconRes, Runnable action) {
        Button b = Ui.ghostButton(this, th, label, iconRes);
        b.setOnClickListener(v -> action.run());
        root.addView(Ui.spacer(this, 6));
        root.addView(b, Ui.matchWrap());
    }

    private void passwordRow(String label, String hint, OnText onText) {
        root.addView(label(label));
        LinearLayout row = Ui.row(this);
        EditText in = Ui.input(this, th, hint);
        in.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        in.setSingleLine(true);
        row.addView(in, Ui.weight(1));
        row.addView(Ui.gap(this, 8));
        Button save = Ui.ghostButton(this, th, i18n.t("Save"), R.drawable.ic_check);
        save.setOnClickListener(v -> onText.set(in.getText().toString()));
        row.addView(save);
        root.addView(row, Ui.matchWrap());
    }

    private void pickTree(int request) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            startActivityForResult(i, request);
        } catch (Exception e) {
            Toast.makeText(this, i18n.t("No file picker available"),
                    Toast.LENGTH_SHORT).show();
        }
    }

    private void openUrl(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Exception e) {
            Toast.makeText(this, url, Toast.LENGTH_LONG).show();
        }
    }

    private void backupRow(String label, int exportReq, int importReq) {
        root.addView(label(label));
        LinearLayout row = Ui.row(this);
        Button exp = Ui.ghostButton(this, th, i18n.t("Export…"), R.drawable.ic_file_up);
        exp.setOnClickListener(v -> {
            String date = new java.text.SimpleDateFormat("yyyy-MM-dd",
                    java.util.Locale.ROOT).format(new java.util.Date());
            Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("application/json");
            i.putExtra(Intent.EXTRA_TITLE, exportReq == REQ_EXPORT_LIST
                    ? "prism-downloads-" + date + ".json"
                    : "prism-settings-" + date + ".json");
            startActivityForResult(i, exportReq);
        });
        row.addView(exp, Ui.weight(1));
        row.addView(Ui.gap(this, 8));
        Button imp = Ui.ghostButton(this, th, i18n.t("Import…"), R.drawable.ic_file_down);
        imp.setOnClickListener(v -> {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            startActivityForResult(i, importReq);
        });
        row.addView(imp, Ui.weight(1));
        root.addView(row, Ui.matchWrap());
    }

    private void historyRow(String label, String mode) {
        Button b = Ui.ghostButton(this, th, label,
                mode.equals("completed") ? R.drawable.ic_check_check
                        : R.drawable.ic_eraser);
        b.setOnClickListener(v -> {
            int n = manager.clearHistory(mode, false, false);
            Toast.makeText(this, label + ": " + n, Toast.LENGTH_SHORT).show();
        });
        root.addView(Ui.spacer(this, 8));
        root.addView(b, Ui.matchWrap());
    }

    private void writeTo(Uri uri, String text) {
        new Thread(() -> {
            try (java.io.OutputStream out = getContentResolver().openOutputStream(uri)) {
                if (out == null)
                    throw new java.io.IOException("Cannot open output stream");
                out.write(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    Toast.makeText(this, i18n.t("Exported"),
                            Toast.LENGTH_SHORT).show();
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    Toast.makeText(this,
                            i18n.t("Export failed") + ": " + e.getMessage(),
                            Toast.LENGTH_LONG).show();
                });
            }
        }).start();
    }

    private void readFrom(Uri uri, java.util.function.Consumer<String> done) {
        new Thread(() -> {
            try (java.io.InputStream in = getContentResolver().openInputStream(uri)) {
                if (in == null)
                    throw new java.io.IOException("Cannot open input stream");
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int n;
                int total = 0;
                while ((n = in.read(buf)) >= 0) {
                    if (n == 0) continue;
                    total += n;
                    if (total > 16 * 1024 * 1024)
                        throw new java.io.IOException("File too large");
                    out.write(buf, 0, n);
                }
                String text = new String(out.toByteArray(),
                        java.nio.charset.StandardCharsets.UTF_8);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    done.accept(text);
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    Toast.makeText(this,
                            i18n.t("Import failed") + ": " + e.getMessage(),
                            Toast.LENGTH_LONG).show();
                });
            }
        }).start();
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result == RESULT_OK && data != null && data.getData() != null) {
            Uri uri = data.getData();
            if (request == REQ_EXPORT_SETTINGS) writeTo(uri, manager.exportSettingsJson());
            else if (request == REQ_EXPORT_LIST) writeTo(uri, manager.exportListJson());
            else if (request == REQ_IMPORT_SETTINGS) readFrom(uri, text -> {
                try {
                    manager.importSettingsJson(text);
                    Toast.makeText(this, i18n.t("Settings imported"),
                            Toast.LENGTH_SHORT).show();
                    recreate();
                } catch (Exception e) {
                    Toast.makeText(this, i18n.t("Import failed") + ": " + e.getMessage(),
                            Toast.LENGTH_LONG).show();
                }
            });
            else if (request == REQ_IMPORT_LIST) readFrom(uri, text -> {
                try {
                    int n = manager.importList(text);
                    Toast.makeText(this,
                            i18n.plural("{count} downloads imported", n),
                            Toast.LENGTH_SHORT).show();
                } catch (Exception e) {
                    Toast.makeText(this, i18n.t("Import failed") + ": " + e.getMessage(),
                            Toast.LENGTH_LONG).show();
                }
            });
        }
        if ((request == REQ_HF_FOLDER || request == REQ_SEND_FOLDER)
                && result == RESULT_OK && data != null && data.getData() != null) {
            Uri tree = data.getData();
            try {
                getContentResolver().takePersistableUriPermission(tree,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            } catch (Exception ignored) {}
            String name = Storage.safDisplayName(this, tree);
            if (request == REQ_HF_FOLDER)
                settings.setHfFolder(tree.toString(), name);
            else settings.setSendFolder(tree.toString(), name);
            recreate();
            return;
        }
        if (request == REQ_FOLDER && result == RESULT_OK && data != null && data.getData() != null) {
            Uri tree = data.getData();
            try {
                getContentResolver().takePersistableUriPermission(tree,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            } catch (Exception ignored) {}
            settings.put("downloads.customFolderUri", tree.toString());
            settings.put("downloads.customFolderName",
                    android.provider.DocumentsContract.getTreeDocumentId(tree));
            recreate();
        }
    }
}
