package com.sepehr.prism.data;

import android.content.*;
import android.database.Cursor;
import android.database.sqlite.*;
import com.sepehr.prism.data.Models.*;
import java.util.*;

/** SQLite store (upstream prism-core db.rs): downloads, categories, queues, settings. */
public final class Db extends SQLiteOpenHelper {
    private static Db instance;
    public static synchronized Db get(Context ctx) {
        if (instance == null) instance = new Db(ctx.getApplicationContext());
        return instance;
    }

    private Db(Context ctx) { super(ctx, "prism.db", null, 4); }

    @Override public void onConfigure(SQLiteDatabase db) {
        super.onConfigure(db);
        try { db.enableWriteAheadLogging(); } catch (Exception ignored) {}
    }

    public void runInTransaction(Runnable work) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            work.run();
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE downloads(id INTEGER PRIMARY KEY AUTOINCREMENT,url TEXT,final_url TEXT," +
            "file_name TEXT,description TEXT,status TEXT,total_size INTEGER,downloaded INTEGER," +
            "category_id TEXT,queue_id INTEGER,connections INTEGER,speed_limit INTEGER,target_uri TEXT," +
            "save_path TEXT,etag TEXT,last_modified TEXT,segments TEXT,resumable INTEGER," +
            "open_when_finished INTEGER,error TEXT,added_at INTEGER,finished_at INTEGER)");
        db.execSQL("CREATE TABLE categories(id INTEGER PRIMARY KEY AUTOINCREMENT,key TEXT UNIQUE,name TEXT," +
            "icon TEXT,extensions TEXT,save_dir TEXT,builtin INTEGER,position INTEGER)");
        db.execSQL("CREATE TABLE queues(id INTEGER PRIMARY KEY AUTOINCREMENT,name TEXT," +
            "max_concurrent INTEGER,speed_limit INTEGER,position INTEGER,running INTEGER)");
        db.execSQL("CREATE TABLE settings(key TEXT PRIMARY KEY,value TEXT)");
        for (int i = 0; i < Models.BUILTIN_CATEGORIES.length; i++) {
            String[] c = Models.BUILTIN_CATEGORIES[i];
            ContentValues v = new ContentValues();
            v.put("key", c[0]); v.put("name", c[1]); v.put("icon", c[2]);
            v.put("extensions", c[3]); v.put("builtin", 1); v.put("position", i);
            db.insert("categories", null, v);
        }
        ContentValues q = new ContentValues();
        q.put("name", "Main queue"); q.put("max_concurrent", 0);
        q.put("speed_limit", 0); q.put("position", 0); q.put("running", 1);
        db.insert("queues", null, q);
        upgrade1to2(db); // fresh install: converge on the latest schema
        upgrade2to3(db);
        upgrade3to4(db);
        ensureIndexes(db);
    }

    private void ensureIndexes(SQLiteDatabase db) {
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_downloads_added_at ON downloads(added_at DESC)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_downloads_status ON downloads(status)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_downloads_queue_id ON downloads(queue_id)");
    }

    /** v1 -> v2 (Phase 2): additive columns/tables only, Phase 1 rows and
     *  settings are preserved. Fresh installs run onCreate (v1 schema)
     *  then this same upgrade, so both paths converge. */
    @Override public void onDowngrade(SQLiteDatabase db, int o, int n) {
        // Older APK over newer DB: additive schema, keep data, don't crash.
    }

    @Override public void onUpgrade(SQLiteDatabase db, int o, int n) {
        if (o < 2) upgrade1to2(db);
        if (o < 3) upgrade2to3(db);
        if (o < 4) upgrade3to4(db);
        ensureIndexes(db);
    }

    @Override public void onOpen(SQLiteDatabase db) {
        super.onOpen(db);
        if (!db.isReadOnly()) ensureIndexes(db);
    }

    /** v2 -> v3 (Phase 3 protocols): additive columns only. */
    private void upgrade2to3(SQLiteDatabase db) {
        String[] cols = {
            "kind TEXT DEFAULT 'http'", "proto_state TEXT DEFAULT ''",
            "extra_uri TEXT DEFAULT ''", "info_hash TEXT DEFAULT ''",
            "uploaded INTEGER DEFAULT 0",
        };
        for (String c : cols) addColumnIfMissing(db, "downloads", c);
    }

    /** v3 -> v4 (Phase 5 HF/Send): additive columns only. */
    private void upgrade3to4(SQLiteDatabase db) {
        String[] cols = {
            "save_subdir TEXT DEFAULT ''", "conflict_mode TEXT DEFAULT ''",
        };
        for (String c : cols) addColumnIfMissing(db, "downloads", c);
    }

    private void upgrade1to2(SQLiteDatabase db) {
        String[] cols = {
            "referer TEXT DEFAULT ''", "user_agent TEXT DEFAULT ''",
            "cookies TEXT DEFAULT ''", "headers TEXT DEFAULT ''",
            "checksum TEXT DEFAULT ''", "checksum_status TEXT DEFAULT ''",
            "mirrors TEXT DEFAULT ''", "username TEXT DEFAULT ''",
            "password_enc TEXT DEFAULT ''", "auth_mode TEXT DEFAULT 'auto'",
            "domain TEXT DEFAULT ''", "proxy_mode TEXT DEFAULT ''",
            "proxy_host TEXT DEFAULT ''", "proxy_port INTEGER DEFAULT 0",
            "proxy_username TEXT DEFAULT ''", "proxy_password_enc TEXT DEFAULT ''",
            "grabber_project_id INTEGER DEFAULT 0",
        };
        for (String c : cols) addColumnIfMissing(db, "downloads", c);
        String[] qcols = {
            "sched_enabled INTEGER DEFAULT 0", "sched_start TEXT",
            "sched_stop TEXT", "sched_days TEXT DEFAULT ''",
            "sched_once TEXT", "sched_retry INTEGER DEFAULT 0",
            "sched_on_complete TEXT DEFAULT 'none'",
        };
        for (String c : qcols) addColumnIfMissing(db, "queues", c);
        db.execSQL("CREATE TABLE IF NOT EXISTS grabber_projects(" +
            "id INTEGER PRIMARY KEY AUTOINCREMENT,name TEXT,config_json TEXT," +
            "results_json TEXT,created_at INTEGER,updated_at INTEGER)");
    }

    /** Idempotent ADD COLUMN: a partially-applied schema must not crash-loop. */
    private void addColumnIfMissing(SQLiteDatabase db, String table, String colDef) {
        String name = colDef.split(" ")[0];
        try (Cursor c = db.rawQuery("PRAGMA table_info(" + table + ")", null)) {
            while (c.moveToNext())
                if (name.equals(c.getString(1))) return;
        }
        db.execSQL("ALTER TABLE " + table + " ADD COLUMN " + colDef);
    }

    // ------------------------------------------------------------- downloads
    private ContentValues values(DownloadItem d) {
        ContentValues v = new ContentValues();
        v.put("url", d.url); v.put("final_url", d.finalUrl); v.put("file_name", d.fileName);
        v.put("description", d.description); v.put("status", d.status);
        v.put("total_size", d.totalSize); v.put("downloaded", d.downloaded);
        v.put("category_id", d.categoryId); v.put("queue_id", d.queueId);
        v.put("connections", d.connections); v.put("speed_limit", d.speedLimit);
        v.put("target_uri", d.targetUri); v.put("save_path", d.savePath);
        v.put("etag", d.etag); v.put("last_modified", d.lastModified);
        v.put("segments", d.segments); v.put("resumable", d.resumable ? 1 : 0);
        v.put("open_when_finished", d.openWhenFinished ? 1 : 0);
        v.put("error", d.error); v.put("added_at", d.addedAt); v.put("finished_at", d.finishedAt);
        v.put("referer", d.referer); v.put("user_agent", d.userAgent);
        v.put("cookies", d.cookies); v.put("headers", d.headers);
        v.put("checksum", d.checksum); v.put("checksum_status", d.checksumStatus);
        v.put("mirrors", d.mirrors); v.put("username", d.username);
        v.put("password_enc", d.passwordEnc); v.put("auth_mode", d.authMode);
        v.put("domain", d.domain); v.put("proxy_mode", d.proxyMode);
        v.put("proxy_host", d.proxyHost); v.put("proxy_port", d.proxyPort);
        v.put("proxy_username", d.proxyUsername);
        v.put("proxy_password_enc", d.proxyPasswordEnc);
        v.put("grabber_project_id", d.grabberProjectId);
        v.put("kind", d.kind); v.put("proto_state", d.protoState);
        v.put("extra_uri", d.extraUri); v.put("info_hash", d.infoHash);
        v.put("uploaded", d.uploaded);
        v.put("save_subdir", d.saveSubdir); v.put("conflict_mode", d.conflictMode);
        return v;
    }

    public long insert(DownloadItem d) {
        d.id = getWritableDatabase().insert("downloads", null, values(d));
        return d.id;
    }
    public void update(DownloadItem d) {
        getWritableDatabase().update("downloads", values(d), "id=?", new String[]{String.valueOf(d.id)});
    }
    public void updateStatus(long id, String status) {
        ContentValues v = new ContentValues(1);
        v.put("status", status);
        getWritableDatabase().update("downloads", v, "id=?", new String[]{String.valueOf(id)});
    }
    public void updateStatusAndError(long id, String status, String error) {
        ContentValues v = new ContentValues(2);
        v.put("status", status);
        v.put("error", error == null ? "" : error);
        getWritableDatabase().update("downloads", v, "id=?", new String[]{String.valueOf(id)});
    }
    public void updateCheckpoint(long id, String finalUrl, String etag, String lastModified,
                                 long totalSize, boolean resumable, String segments, long downloaded) {
        ContentValues v = new ContentValues(7);
        v.put("final_url", finalUrl);
        v.put("etag", etag);
        v.put("last_modified", lastModified);
        v.put("total_size", totalSize);
        v.put("resumable", resumable ? 1 : 0);
        v.put("segments", segments == null ? "" : segments);
        v.put("downloaded", downloaded);
        getWritableDatabase().update("downloads", v, "id=?", new String[]{String.valueOf(id)});
    }
    public void updateProtoCheckpoint(long id, String protoState, long downloaded, long totalSize) {
        ContentValues v = new ContentValues(3);
        v.put("proto_state", protoState == null ? "" : protoState);
        v.put("downloaded", downloaded);
        if (totalSize > 0) v.put("total_size", totalSize);
        getWritableDatabase().update("downloads", v, "id=?", new String[]{String.valueOf(id)});
    }
    public void updateProgress(long id, long downloaded, long totalSize) {
        ContentValues v = new ContentValues(2);
        v.put("downloaded", downloaded);
        if (totalSize > 0) v.put("total_size", totalSize);
        getWritableDatabase().update("downloads", v, "id=?", new String[]{String.valueOf(id)});
    }
    public void updateUploaded(long id, long uploaded) {
        ContentValues v = new ContentValues(1);
        v.put("uploaded", uploaded);
        getWritableDatabase().update("downloads", v, "id=?", new String[]{String.valueOf(id)});
    }
    public void updateChecksumStatus(long id, String checksumStatus) {
        ContentValues v = new ContentValues(1);
        v.put("checksum_status", checksumStatus == null ? "" : checksumStatus);
        getWritableDatabase().update("downloads", v, "id=?", new String[]{String.valueOf(id)});
    }
    public void updateTarget(long id, String targetUri, String savePath) {
        ContentValues v = new ContentValues(2);
        v.put("target_uri", targetUri);
        v.put("save_path", savePath == null ? "" : savePath);
        getWritableDatabase().update("downloads", v, "id=?", new String[]{String.valueOf(id)});
    }
    public void deleteDownload(long id) {
        getWritableDatabase().delete("downloads", "id=?", new String[]{String.valueOf(id)});
    }

    private static final class DownloadCols {
        final int id, url, finalUrl, fileName, description, status, totalSize, downloaded,
                categoryId, queueId, connections, speedLimit, targetUri, savePath, etag,
                lastModified, segments, resumable, openWhenFinished, error, addedAt, finishedAt,
                referer, userAgent, cookies, headers, checksum, checksumStatus, mirrors, username,
                passwordEnc, authMode, domain, proxyMode, proxyHost, proxyPort, proxyUsername,
                proxyPasswordEnc, grabberProjectId, kind, protoState, extraUri, infoHash,
                uploaded, saveSubdir, conflictMode;
        DownloadCols(Cursor c) {
            id = c.getColumnIndexOrThrow("id");
            url = c.getColumnIndexOrThrow("url");
            finalUrl = c.getColumnIndexOrThrow("final_url");
            fileName = c.getColumnIndexOrThrow("file_name");
            description = c.getColumnIndexOrThrow("description");
            status = c.getColumnIndexOrThrow("status");
            totalSize = c.getColumnIndexOrThrow("total_size");
            downloaded = c.getColumnIndexOrThrow("downloaded");
            categoryId = c.getColumnIndexOrThrow("category_id");
            queueId = c.getColumnIndexOrThrow("queue_id");
            connections = c.getColumnIndexOrThrow("connections");
            speedLimit = c.getColumnIndexOrThrow("speed_limit");
            targetUri = c.getColumnIndexOrThrow("target_uri");
            savePath = c.getColumnIndexOrThrow("save_path");
            etag = c.getColumnIndexOrThrow("etag");
            lastModified = c.getColumnIndexOrThrow("last_modified");
            segments = c.getColumnIndexOrThrow("segments");
            resumable = c.getColumnIndexOrThrow("resumable");
            openWhenFinished = c.getColumnIndexOrThrow("open_when_finished");
            error = c.getColumnIndexOrThrow("error");
            addedAt = c.getColumnIndexOrThrow("added_at");
            finishedAt = c.getColumnIndexOrThrow("finished_at");
            referer = c.getColumnIndex("referer");
            userAgent = c.getColumnIndex("user_agent");
            cookies = c.getColumnIndex("cookies");
            headers = c.getColumnIndex("headers");
            checksum = c.getColumnIndex("checksum");
            checksumStatus = c.getColumnIndex("checksum_status");
            mirrors = c.getColumnIndex("mirrors");
            username = c.getColumnIndex("username");
            passwordEnc = c.getColumnIndex("password_enc");
            authMode = c.getColumnIndex("auth_mode");
            domain = c.getColumnIndex("domain");
            proxyMode = c.getColumnIndex("proxy_mode");
            proxyHost = c.getColumnIndex("proxy_host");
            proxyPort = c.getColumnIndex("proxy_port");
            proxyUsername = c.getColumnIndex("proxy_username");
            proxyPasswordEnc = c.getColumnIndex("proxy_password_enc");
            grabberProjectId = c.getColumnIndex("grabber_project_id");
            kind = c.getColumnIndex("kind");
            protoState = c.getColumnIndex("proto_state");
            extraUri = c.getColumnIndex("extra_uri");
            infoHash = c.getColumnIndex("info_hash");
            uploaded = c.getColumnIndex("uploaded");
            saveSubdir = c.getColumnIndex("save_subdir");
            conflictMode = c.getColumnIndex("conflict_mode");
        }
    }

    private DownloadItem read(Cursor c, DownloadCols k) {
        DownloadItem d = new DownloadItem();
        d.id = c.getLong(k.id);
        d.url = orEmpty(c.getString(k.url));
        d.finalUrl = orEmpty(c.getString(k.finalUrl));
        d.fileName = orEmpty(c.getString(k.fileName));
        d.description = orEmpty(c.getString(k.description));
        d.status = orEmpty(c.getString(k.status));
        if (d.status.isEmpty()) d.status = "paused";
        d.totalSize = c.getLong(k.totalSize);
        d.downloaded = c.getLong(k.downloaded);
        d.categoryId = orEmpty(c.getString(k.categoryId));
        if (d.categoryId.isEmpty()) d.categoryId = "other";
        d.queueId = c.getLong(k.queueId);
        d.connections = c.getInt(k.connections);
        d.speedLimit = c.getLong(k.speedLimit);
        d.targetUri = orEmpty(c.getString(k.targetUri));
        d.savePath = orEmpty(c.getString(k.savePath));
        d.etag = orEmpty(c.getString(k.etag));
        d.lastModified = orEmpty(c.getString(k.lastModified));
        d.segments = orEmpty(c.getString(k.segments));
        d.resumable = c.getInt(k.resumable) != 0;
        d.openWhenFinished = c.getInt(k.openWhenFinished) != 0;
        d.error = orEmpty(c.getString(k.error));
        d.addedAt = c.getLong(k.addedAt);
        d.finishedAt = c.getLong(k.finishedAt);
        d.referer = strAt(c, k.referer); d.userAgent = strAt(c, k.userAgent);
        d.cookies = strAt(c, k.cookies); d.headers = strAt(c, k.headers);
        d.checksum = strAt(c, k.checksum); d.checksumStatus = strAt(c, k.checksumStatus);
        d.mirrors = strAt(c, k.mirrors); d.username = strAt(c, k.username);
        d.passwordEnc = strAt(c, k.passwordEnc);
        d.authMode = strAt(c, k.authMode); if (d.authMode.isEmpty()) d.authMode = "auto";
        d.domain = strAt(c, k.domain); d.proxyMode = strAt(c, k.proxyMode);
        d.proxyHost = strAt(c, k.proxyHost);
        d.proxyPort = k.proxyPort >= 0 ? c.getInt(k.proxyPort) : 0;
        d.proxyUsername = strAt(c, k.proxyUsername);
        d.proxyPasswordEnc = strAt(c, k.proxyPasswordEnc);
        d.grabberProjectId = k.grabberProjectId >= 0 ? c.getLong(k.grabberProjectId) : 0;
        d.kind = strAt(c, k.kind); if (d.kind.isEmpty()) d.kind = "http";
        d.protoState = strAt(c, k.protoState);
        d.extraUri = strAt(c, k.extraUri);
        d.infoHash = strAt(c, k.infoHash);
        d.uploaded = k.uploaded >= 0 ? c.getLong(k.uploaded) : 0;
        d.saveSubdir = strAt(c, k.saveSubdir);
        d.conflictMode = strAt(c, k.conflictMode);
        return d;
    }
    private static String orEmpty(String s) { return s == null ? "" : s; }
    private static String strAt(Cursor c, int idx) {
        return idx >= 0 ? orEmpty(c.getString(idx)) : "";
    }

    public List<DownloadItem> downloads() {
        List<DownloadItem> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().query("downloads", null, null, null, null, null, "added_at DESC")) {
            if (c.moveToFirst()) {
                DownloadCols cols = new DownloadCols(c);
                do { out.add(read(c, cols)); } while (c.moveToNext());
            }
        }
        return out;
    }
    public DownloadItem download(long id) {
        try (Cursor c = getReadableDatabase().query("downloads", null, "id=?",
                new String[]{String.valueOf(id)}, null, null, null)) {
            return c.moveToFirst() ? read(c, new DownloadCols(c)) : null;
        }
    }
    /** Process death recovery: anything mid-flight becomes paused/resumable. */
    public void recoverInterrupted() {
        ContentValues v = new ContentValues(); v.put("status", "paused");
        getWritableDatabase().update("downloads", v, "status IN ('downloading','connecting')", null);
    }

    // ------------------------------------------------------------ categories
    public List<Category> categories() {
        List<Category> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().query("categories", null, null, null, null, null, "position ASC")) {
            while (c.moveToNext()) {
                Category cat = new Category();
                cat.id = c.getLong(0); cat.key = c.getString(1); cat.name = c.getString(2);
                cat.icon = c.getString(3); cat.extensions = c.getString(4);
                cat.saveDir = c.getString(5); cat.builtin = c.getInt(6) != 0; cat.position = c.getInt(7);
                out.add(cat);
            }
        }
        return out;
    }
    public long insertCategory(Category cat) {
        ContentValues v = new ContentValues();
        v.put("key", cat.key); v.put("name", cat.name); v.put("icon", cat.icon);
        v.put("extensions", cat.extensions); v.put("save_dir", cat.saveDir);
        v.put("builtin", cat.builtin ? 1 : 0); v.put("position", cat.position);
        cat.id = getWritableDatabase().insert("categories", null, v);
        return cat.id;
    }
    public void updateCategory(Category cat) {
        ContentValues v = new ContentValues();
        v.put("name", cat.name); v.put("extensions", cat.extensions); v.put("save_dir", cat.saveDir);
        getWritableDatabase().update("categories", v, "id=?", new String[]{String.valueOf(cat.id)});
    }
    public void deleteCategory(long id) {
        getWritableDatabase().delete("categories", "id=? AND builtin=0", new String[]{String.valueOf(id)});
    }

    // ---------------------------------------------------------------- queues
    public List<DownloadQueue> queues() {
        List<DownloadQueue> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().query("queues", null, null, null, null, null, "position ASC")) {
            if (c.moveToFirst()) {
                int iEn = c.getColumnIndex("sched_enabled");
                int iSt = c.getColumnIndex("sched_start");
                int iSp = c.getColumnIndex("sched_stop");
                int iDy = c.getColumnIndex("sched_days");
                int iOn = c.getColumnIndex("sched_once");
                int iRt = c.getColumnIndex("sched_retry");
                int iOc = c.getColumnIndex("sched_on_complete");
                do {
                    DownloadQueue q = new DownloadQueue();
                    q.id = c.getLong(0); q.name = c.getString(1); q.maxConcurrent = c.getInt(2);
                    q.speedLimit = c.getLong(3); q.position = c.getInt(4); q.running = c.getInt(5) != 0;
                    com.sepehr.prism.core.Schedule sc = q.schedule;
                    if (iEn >= 0) sc.enabled = c.getInt(iEn) != 0;
                    if (iSt >= 0) sc.startTime = c.getString(iSt);
                    if (iSp >= 0) sc.stopTime = c.getString(iSp);
                    if (iDy >= 0) sc.days = com.sepehr.prism.core.Schedule.parseDays(c.getString(iDy));
                    if (iOn >= 0) sc.onceDate = c.getString(iOn);
                    if (iRt >= 0) sc.retryFailed = c.getInt(iRt) != 0;
                    if (iOc >= 0) {
                        String oc = c.getString(iOc);
                        sc.onComplete = oc == null || oc.isEmpty() ? "none" : oc;
                    }
                    out.add(q);
                } while (c.moveToNext());
            }
        }
        return out;
    }
    private ContentValues queueValues(DownloadQueue q) {
        ContentValues v = new ContentValues();
        v.put("name", q.name); v.put("max_concurrent", q.maxConcurrent);
        v.put("speed_limit", q.speedLimit); v.put("position", q.position);
        v.put("running", q.running ? 1 : 0);
        com.sepehr.prism.core.Schedule sc = q.schedule;
        v.put("sched_enabled", sc.enabled ? 1 : 0);
        v.put("sched_start", sc.startTime); v.put("sched_stop", sc.stopTime);
        v.put("sched_days", sc.daysCsv()); v.put("sched_once", sc.onceDate);
        v.put("sched_retry", sc.retryFailed ? 1 : 0);
        v.put("sched_on_complete", sc.onComplete);
        return v;
    }
    public long insertQueue(DownloadQueue q) {
        ContentValues v = queueValues(q);
        q.id = getWritableDatabase().insert("queues", null, v);
        return q.id;
    }
    public void updateQueue(DownloadQueue q) {
        ContentValues v = queueValues(q);
        getWritableDatabase().update("queues", v, "id=?", new String[]{String.valueOf(q.id)});
    }
    public void deleteQueue(long id) {
        getWritableDatabase().delete("queues", "id=?", new String[]{String.valueOf(id)});
    }

    // -------------------------------------------------------------- settings
    public String setting(String key, String def) {
        try (Cursor c = getReadableDatabase().query("settings", new String[]{"value"},
                "key=?", new String[]{key}, null, null, null)) {
            if (!c.moveToFirst()) return def;
            String v = c.getString(0);
            return v == null ? def : v;
        }
    }
    public Map<String, String> allSettings() {
        Map<String, String> out = new LinkedHashMap<>();
        try (Cursor c = getReadableDatabase().query("settings",
                new String[]{"key", "value"}, null, null, null, null, "key ASC")) {
            while (c.moveToNext()) out.put(c.getString(0), c.getString(1));
        }
        return out;
    }
    public void deleteSetting(String key) {
        getWritableDatabase().delete("settings", "key=?", new String[]{key});
    }
    public void putSetting(String key, String value) {
        ContentValues v = new ContentValues();
        v.put("key", key); v.put("value", value);
        getWritableDatabase().insertWithOnConflict("settings", null, v, SQLiteDatabase.CONFLICT_REPLACE);
    }

    // ------------------------------------------------------- grabber projects
    public List<GrabberProject> grabberProjects() {
        List<GrabberProject> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().query("grabber_projects", null,
                null, null, null, null, "updated_at DESC")) {
            while (c.moveToNext()) {
                GrabberProject p = new GrabberProject();
                p.id = c.getLong(0); p.name = orEmpty(c.getString(1));
                p.configJson = orEmpty(c.getString(2));
                p.resultsJson = orEmpty(c.getString(3));
                p.createdAt = c.getLong(4); p.updatedAt = c.getLong(5);
                out.add(p);
            }
        }
        return out;
    }
    public long saveGrabberProject(GrabberProject p) {
        ContentValues v = new ContentValues();
        v.put("name", p.name); v.put("config_json", p.configJson);
        v.put("results_json", p.resultsJson);
        v.put("created_at", p.createdAt); v.put("updated_at", p.updatedAt);
        if (p.id > 0) {
            getWritableDatabase().update("grabber_projects", v, "id=?",
                    new String[]{String.valueOf(p.id)});
        } else {
            p.id = getWritableDatabase().insert("grabber_projects", null, v);
        }
        return p.id;
    }
    public void deleteGrabberProject(long id) {
        getWritableDatabase().delete("grabber_projects", "id=?",
                new String[]{String.valueOf(id)});
    }
}
