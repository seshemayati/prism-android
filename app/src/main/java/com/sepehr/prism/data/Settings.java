package com.sepehr.prism.data;

import android.content.Context;

/**
 * Settings with upstream prism-core defaults (settings.rs):
 * theme=system, accent=prism, density=comfortable, defaultConnections=8,
 * maxConnections=32, maxRetries=20, maxSimultaneous=3 (0=unlimited if user sets it),
 * speedLimit=5 MiB/s but limiter disabled, notifications/confirmDelete/
 * showCompletionDialog/useCategoryFolders/autoStart/verifyChecksums=true,
 * conflict=ask, language="" (system), continueOnStart=false.
 */
public final class Settings {
    private final Db db;
    public Settings(Context ctx) { db = Db.get(ctx); }

    private String s(String k, String def) { return db.setting(k, def); }
    private boolean b(String k, boolean def) { return Boolean.parseBoolean(db.setting(k, String.valueOf(def))); }
    private int i(String k, int def) { try { return Integer.parseInt(db.setting(k, String.valueOf(def))); } catch (Exception e) { return def; } }
    private long l(String k, long def) { try { return Long.parseLong(db.setting(k, String.valueOf(def))); } catch (Exception e) { return def; } }
    public void put(String k, Object v) { db.putSetting(k, String.valueOf(v)); }

    public String theme() { return s("appearance.theme", "system"); }
    public String accent() { return s("appearance.accent", "prism"); }
    public String density() { return s("appearance.density", "comfortable"); }
    public String language() { return s("general.language", ""); }
    public boolean notifications() { return b("general.notifications", true); }
    /** Xiaomi HyperIsland focus-notification payload (Xiaomi devices). */
    public boolean hyperIsland() { return b("general.hyperIsland", true); }
    public boolean confirmDelete() { return b("general.confirmDelete", true); }
    public boolean showCompletionDialog() { return b("general.showCompletionDialog", true); }
    public boolean useCategoryFolders() { return b("downloads.useCategoryFolders", true); }
    public boolean autoStart() { return b("downloads.autoStart", true); }
    public boolean continueOnStart() { return b("downloads.continueOnStart", false); }
    public boolean verifyChecksums() { return b("downloads.verifyChecksums", true); }
    public boolean openWhenFinished() { return b("downloads.openWhenFinished", false); }
    public String conflict() { return s("downloads.conflict", "ask"); } // ask|rename|overwrite
    public int defaultConnections() { return i("downloads.defaultConnections", 8); }
    public int maxConnections() { return i("downloads.maxConnections", 32); }
    public int maxRetries() { return i("downloads.maxRetries", 20); }
    public int maxSimultaneous() { return i("downloads.maxSimultaneous", 3); }
    public long speedLimit() { return l("downloads.speedLimit", 5L * 1024 * 1024); }
    public boolean speedLimiterEnabled() { return b("downloads.speedLimiterEnabled", false); }
    public String customFolderUri() { return s("downloads.customFolderUri", ""); }
    public String customFolderName() { return s("downloads.customFolderName", ""); }
    public String sortBy() { return s("ui.sortBy", "added"); }

    // Phase 2: global proxy (upstream settings.rs Proxy, mode default
    // "system"), custom user agent (connection.userAgent, default ""),
    // grabber defaults (depth 2 / maxPages 2000 / concurrency 6 /
    // respectRobots true).
    public String proxyMode() { return s("connection.proxy.mode", "system"); }
    public String proxyHost() { return s("connection.proxy.host", ""); }
    public int proxyPort() { return i("connection.proxy.port", 0); }
    public String proxyUsername() { return s("connection.proxy.username", ""); }
    public String proxyPasswordEnc() { return s("connection.proxy.passwordEnc", ""); }
    public String proxyBypass() { return s("connection.proxy.bypass", ""); }
    public boolean proxyOnlyListed() { return b("connection.proxy.onlyListed", false); }
    public String proxyOnlyFor() { return s("connection.proxy.onlyFor", ""); }
    public String userAgent() { return s("connection.userAgent", ""); }
    public int grabberDepth() { return i("grabber.defaultDepth", 2); }
    public int grabberMaxPages() { return i("grabber.maxPages", 2000); }
    public int grabberConcurrency() { return i("grabber.concurrentRequests", 6); }
    public boolean grabberRespectRobots() { return b("grabber.respectRobots", true); }
    // Phase 3: video & streams (upstream Video.preferredHeight default
    // 1080; 0 = best) and torrents (upstream Connection.torrentPort
    // default 0 = Prism's choice 4240, extra trackers, torrent folder
    // behaviour; DHT/PEX/seeding limits are Android additions because
    // upstream delegates them to librqbit without settings).
    public int preferredHeight() { return i("video.preferredHeight", 1080); }
    public boolean audioOnlyDefault() { return b("video.audioOnly", false); }
    public int torrentPort() { return i("connection.torrentPort", 0); }
    public String torrentTrackers() { return s("connection.torrentTrackers", ""); }
    public boolean torrentNoFolder() { return b("connection.torrentNoFolder", false); }
    public boolean torrentDht() { return b("torrent.dht", true); }
    public boolean torrentPex() { return b("torrent.pex", true); }
    public boolean torrentPortMap() { return b("torrent.portMap", true); }
    public int torrentMaxPeers() { return i("torrent.maxPeers", 60); }
    public long torrentUploadLimit() { return l("torrent.uploadLimit", 0); }
    public double torrentSeedRatio() {
        try { return Double.parseDouble(s("torrent.seedRatio", "0")); }
        catch (Exception e) { return 0; }
    }
    public long torrentSeedMinutes() { return l("torrent.seedMinutes", 0); }
    public boolean torrentProxy() { return b("connection.proxy.torrents", false); }
    // Phase 4: upstream Video settings (settings.rs Video::default):
    // container mp4, audioFormat m4a, embedSubtitles/writeSubtitles false,
    // subtitleFormat srt, subtitleLangs "en.*", autoSubtitles false,
    // embedThumbnail/embedMetadata/embedChapters true, sponsorblock off,
    // accelerate true, fileTemplate "%(title)s [%(id)s].%(ext)s",
    // numberPlaylistVideos/playlistFolder false, remuxToMp4 false.
    // Android: yt-dlp/ffmpeg are bundled in the APK (no path/auto-update
    // settings; cookies come from the per-download cookie field).
    public String videoContainer() { return s("video.container", "mp4"); }
    public String videoAudioFormat() { return s("video.audioFormat", "m4a"); }
    public String videoPreferredCodec() { return s("video.preferredCodec", ""); }
    public boolean videoEmbedSubtitles() { return b("video.embedSubtitles", false); }
    public boolean videoWriteSubtitles() { return b("video.writeSubtitles", false); }
    public String videoSubtitleFormat() { return s("video.subtitleFormat", "srt"); }
    public String videoSubtitleLangs() { return s("video.subtitleLangs", "en.*"); }
    public boolean videoAutoSubtitles() { return b("video.autoSubtitles", false); }
    public boolean videoEmbedThumbnail() { return b("video.embedThumbnail", true); }
    public boolean videoEmbedMetadata() { return b("video.embedMetadata", true); }
    public boolean videoEmbedChapters() { return b("video.embedChapters", true); }
    public String videoSponsorblock() { return s("video.sponsorblock", "off"); }
    public String videoSponsorCategories() {
        return s("video.sponsorCategories", "sponsor,selfpromo,interaction");
    }
    public boolean videoAccelerate() { return b("video.accelerate", true); }
    public String videoFileTemplate() {
        return s("video.fileTemplate", "%(title)s [%(id)s].%(ext)s");
    }
    public boolean videoNumberPlaylist() { return b("video.numberPlaylistVideos", false); }
    public boolean videoPlaylistFolder() { return b("video.playlistFolder", false); }
    public boolean videoRemuxToMp4() { return b("video.remuxToMp4", false); }
    public boolean videoRemoveAfterRemux() { return b("video.removeAfterRemux", false); }
    public int videoMp3Bitrate() { return i("video.mp3BitrateKbps", 320); }
    // Phase 5: Hugging Face (upstream settings.rs HuggingFace: endpoint ""
    // = huggingface.co, token, folder "" = Models in the download folder).
    // Android: the token is SecretBox-encrypted (huggingFace.tokenEnc) and
    // never exported; the folder is a SAF tree (folderUri/folderName) or ""
    // for Download/Prism/Models. LM Studio's folder is picked the same way.
    public String hfEndpoint() { return s("huggingFace.endpoint", ""); }
    public String hfTokenEnc() { return s("huggingFace.tokenEnc", ""); }
    public String hfFolderUri() { return s("huggingFace.folderUri", ""); }
    public String hfFolderName() { return s("huggingFace.folderName", ""); }
    // Phase 5: Prism Send (upstream SendSettings: alias "" until a
    // ready-made name is picked, folder "" = Prism Send in the download
    // folder, addToList true, favourites, pin "", fast true). Android
    // additions: port (53317, upstream constant) and https (true; upstream
    // is HTTPS-only, plain HTTP is the LocalSend encryption-off mode).
    // The PIN is SecretBox-encrypted (send.pinEnc), never exported.
    public String sendAlias() { return s("send.alias", ""); }
    public String sendFolderUri() { return s("send.folderUri", ""); }
    public String sendFolderName() { return s("send.folderName", ""); }
    public boolean sendAddToList() { return b("send.addToList", true); }
    public String sendPinEnc() { return s("send.pinEnc", ""); }
    public boolean sendFast() { return b("send.fast", true); }
    public int sendPort() { return i("send.port", 53317); }
    public boolean sendHttps() { return b("send.https", true); }
    public void setHfEndpoint(String v) { put("huggingFace.endpoint", v == null ? "" : v); }
    public void setHfFolder(String uri, String name) {
        put("huggingFace.folderUri", uri == null ? "" : uri);
        put("huggingFace.folderName", name == null ? "" : name);
    }
    public void setSendAlias(String v) { put("send.alias", v == null ? "" : v); }
    public void setSendFolder(String uri, String name) {
        put("send.folderUri", uri == null ? "" : uri);
        put("send.folderName", name == null ? "" : name);
    }
    public void setSendAddToList(boolean v) { put("send.addToList", v); }
    public void setSendFast(boolean v) { put("send.fast", v); }
    public void setSendPort(int v) { put("send.port", v); }
    public void setSendHttps(boolean v) { put("send.https", v); }
    public Db db() { return db; }
}
