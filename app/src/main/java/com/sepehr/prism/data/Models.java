package com.sepehr.prism.data;

import java.util.*;

/** Data model mirroring upstream prism-core model.rs / categories.rs. */
public final class Models {
    private Models() {}

    public static final class DownloadItem {
        public long id;
        public String url, finalUrl, fileName, description = "";
        public String status = "queued"; // queued|connecting|downloading|paused|completed|failed|trashed
        public long totalSize = -1, downloaded = 0;
        public String categoryId = "other";
        public long queueId = 0;
        public int connections = 8;
        public long speedLimit = 0;
        public String targetUri;        // MediaStore or SAF document URI
        public String savePath = "";    // human-readable path for details
        public String etag, lastModified, segments = "";
        public boolean resumable;
        public boolean openWhenFinished;
        public String error = "";
        public long addedAt, finishedAt;
        // Phase 2 (upstream model.rs referer/checksum/mirrors/grabberProject
        // + per-download proxy/auth/headers). Passwords are stored encrypted
        // (SecretBox) in passwordEnc/proxyPasswordEnc, never in plain text.
        public String referer = "", userAgent = "", cookies = "", headers = "";
        public String checksum = "";        // "algo:hex" or bare hex
        public String checksumStatus = "";  // ""|ok|mismatch|error
        public String mirrors = "";         // one URL per line
        public String username = "", passwordEnc = "", authMode = "auto", domain = "";
        public String proxyMode = "";       // "" = use global setting
        public String proxyHost = "", proxyUsername = "", proxyPasswordEnc = "";
        public int proxyPort = 0;
        public long grabberProjectId = 0;
        // Phase 3 protocols: kind http|hls|dash|ftp|torrent; protoState is
        // the runner's persisted resume state (segment/piece progress,
        // chosen variant/representation, file priorities); extraUri is the
        // separate audio file for HLS/DASH; uploaded is torrent seeding.
        public String kind = "http";
        public String protoState = "";
        public String extraUri = "";
        public String infoHash = "";
        public long uploaded = 0;
        // Phase 5: explicit save subfolder (Hugging Face model folder,
        // Prism Send receive folder) overriding the category folder, and
        // per-download conflict mode ("" = setting, "overwrite" = upstream
        // HF behaviour inside the model's own folder).
        public String saveSubdir = "";
        public String conflictMode = "";
        public List<String> mirrorList() {
            List<String> out = new ArrayList<>();
            if (mirrors != null) for (String m : mirrors.split("\n"))
                if (!m.trim().isEmpty()) out.add(m.trim());
            return out;
        }
        public transient long speedBps;
        public transient int activeConnections;
        public double percent() { return totalSize > 0 ? Math.max(0, Math.min(100, downloaded * 100.0 / totalSize)) : 0; }
        public boolean isActive() { return "downloading".equals(status) || "connecting".equals(status); }
        public boolean isFinished() { return "completed".equals(status); }
    }

    public static final class Category {
        public long id; public String key, name, icon, extensions, saveDir;
        public boolean builtin; public int position;
        public List<String> extensionList() {
            List<String> out = new ArrayList<>();
            if (extensions != null) for (String e : extensions.split("[,\\s]+"))
                if (!e.trim().isEmpty()) out.add(e.trim().toLowerCase(Locale.ROOT).replace(".", ""));
            return out;
        }
        public boolean matchesExtension(String ext) {
            if (extensions == null || ext == null || ext.isEmpty()) return false;
            String s = extensions;
            int len = s.length();
            int i = 0;
            while (i < len) {
                while (i < len && (s.charAt(i) == ',' || Character.isWhitespace(s.charAt(i)) || s.charAt(i) == '.')) i++;
                int start = i;
                while (i < len && s.charAt(i) != ',' && !Character.isWhitespace(s.charAt(i))) i++;
                if (i - start == ext.length() && s.regionMatches(true, start, ext, 0, ext.length()))
                    return true;
            }
            return false;
        }
    }

    public static final class DownloadQueue {
        public long id; public String name;
        public int maxConcurrent = 0;   // 0 = unlimited
        public long speedLimit = 0;
        public int position;
        public boolean running = true;
        public com.sepehr.prism.core.Schedule schedule =
                new com.sepehr.prism.core.Schedule();
    }

    /** Saved Site Grabber project (upstream GrabberProject). Config/results
     *  are JSON; passwords/cookies are stripped before persisting. */
    public static final class GrabberProject {
        public long id;
        public String name = "", configJson = "{}", resultsJson = "[]";
        public long createdAt, updatedAt;
    }

    /** Built-in categories, exact ids/names/order/extensions from upstream categories.rs. */
    public static final String[][] BUILTIN_CATEGORIES = {
        {"video", "Video", "cat-video", "3gp,asf,avi,flv,m2ts,m4v,mkv,mov,mp4,mpe,mpeg,mpg,ogv,qt,rm,rmvb,ts,vob,webm,wmv"},
        {"music", "Music", "cat-music", "aac,aif,aiff,alac,ape,flac,m4a,mid,mp3,mpa,oga,ogg,opus,ra,wav,wma"},
        {"documents", "Documents", "cat-documents", "csv,doc,docx,epub,md,odp,ods,odt,pdf,pps,ppt,pptx,rtf,txt,xls,xlsx,xps"},
        {"programs", "Programs", "cat-programs", "apk,appimage,bin,deb,dmg,exe,flatpak,jar,msi,msix,msu,pkg,rpm,run,snap"},
        {"compressed", "Compressed", "cat-compressed", "7z,ace,arj,bz2,cab,gz,gzip,img,iso,lz,lzh,lzma,r00,r01,rar,sit,sitx,tar,tbz,tgz,txz,xz,z,zip,zst"},
        {"images", "Images", "cat-images", "avif,bmp,gif,heic,ico,jpeg,jpg,png,psd,raw,svg,tif,tiff,webp"},
        {"other", "Other", "cat-other", ""},
    };

    public static String extensionOf(String fileName) {
        if (fileName == null) return "";
        int i = fileName.lastIndexOf('.');
        return i > 0 && i < fileName.length() - 1
            ? fileName.substring(i + 1).toLowerCase(Locale.ROOT) : "";
    }

    /** Custom categories win over built-ins (upstream classify()). */
    public static String classify(List<Category> categories, String fileName) {
        String ext = extensionOf(fileName);
        if (ext.isEmpty()) return "other";
        for (Category c : categories) if (!c.builtin && c.matchesExtension(ext)) return c.key;
        for (Category c : categories) if (c.builtin && c.matchesExtension(ext)) return c.key;
        return "other";
    }
}
