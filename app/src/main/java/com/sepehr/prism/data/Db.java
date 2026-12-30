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
    public void deleteDownload(long id) {
        getWritableDatabase().delete("downloads", "id=?", new String[]{String.valueOf(id)});
    }

    private DownloadItem read(Cursor c) {
        DownloadItem d = new DownloadItem();
        d.id = c.getLong(c.getColumnIndexOrThrow("id"));
        d.url = orEmpty(c.getString(c.getColumnIndexOrThrow("url")));
        d.finalUrl = orEmpty(c.getString(c.getColumnIndexOrThrow("final_url")));
        d.fileName = orEmpty(c.getString(c.getColumnIndexOrThrow("file_name")));
        d.description = orEmpty(c.getString(c.getColumnIndexOrThrow("description")));
        d.status = orEmpty(c.getString(c.getColumnIndexOrThrow("status")));
        if (d.status.isEmpty()) d.status = "paused";
        d.totalSize = c.getLong(c.getColumnIndexOrThrow("total_size"));
        d.downloaded = c.getLong(c.getColumnIndexOrThrow("downloaded"));
        d.categoryId = orEmpty(c.getString(c.getColumnIndexOrThrow("category_id")));
        if (d.categoryId.isEmpty()) d.categoryId = "other";
        d.queueId = c.getLong(c.getColumnIndexOrThrow("queue_id"));
        d.connections = c.getInt(c.getColumnIndexOrThrow("connections"));
        d.speedLimit = c.getLong(c.getColumnIndexOrThrow("speed_limit"));
        d.targetUri = orEmpty(c.getString(c.getColumnIndexOrThrow("target_uri")));
        d.savePath = orEmpty(c.getString(c.getColumnIndexOrThrow("save_path")));
        d.etag = orEmpty(c.getString(c.getColumnIndexOrThrow("etag")));
        d.lastModified = orEmpty(c.getString(c.getColumnIndexOrThrow("last_modified")));
        d.segments = orEmpty(c.getString(c.getColumnIndexOrThrow("segments")));
        d.resumable = c.getInt(c.getColumnIndexOrThrow("resumable")) != 0;
        d.openWhenFinished = c.getInt(c.getColumnIndexOrThrow("open_when_finished")) != 0;
        d.error = orEmpty(c.getString(c.getColumnIndexOrThrow("error")));
        d.addedAt = c.getLong(c.getColumnIndexOrThrow("added_at"));
        d.finishedAt = c.getLong(c.getColumnIndexOrThrow("finished_at"));
        d.referer = col(c, "referer"); d.userAgent = col(c, "user_agent");
        d.cookies = col(c, "cookies"); d.headers = col(c, "headers");
        d.checksum = col(c, "checksum"); d.checksumStatus = col(c, "checksum_status");
        d.mirrors = col(c, "mirrors"); d.username = col(c, "username");
        d.passwordEnc = col(c, "password_enc");
        d.authMode = col(c, "auth_mode"); if (d.authMode.isEmpty()) d.authMode = "auto";
        d.domain = col(c, "domain"); d.proxyMode = col(c, "proxy_mode");
        d.proxyHost = col(c, "proxy_host");
        int pp = c.getColumnIndex("proxy_port");
        d.proxyPort = pp >= 0 ? c.getInt(pp) : 0;
        d.proxyUsername = col(c, "proxy_username");
        d.proxyPasswordEnc = col(c, "proxy_password_enc");
        int gp = c.getColumnIndex("grabber_project_id");
        d.grabberProjectId = gp >= 0 ? c.getLong(gp) : 0;
        d.kind = col(c, "kind"); if (d.kind.isEmpty()) d.kind = "http";
        d.protoState = col(c, "proto_state");
        d.extraUri = col(c, "extra_uri");
        d.infoHash = col(c, "info_hash");
        int up = c.getColumnIndex("uploaded");
        d.uploaded = up >= 0 ? c.getLong(up) : 0;
        d.saveSubdir = col(c, "save_subdir");
        d.conflictMode = col(c, "conflict_mode");
        return d;
    }
    private static String orEmpty(String s) { return s == null ? "" : s; }
    private static String col(Cursor c, String name) {
        int i = c.getColumnIndex(name);
        return i >= 0 ? orEmpty(c.getString(i)) : "";
    }

    public List<DownloadItem> downloads() {
        List<DownloadItem> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().query("downloads", null, null, null, null, null, "added_at DESC")) {
            while (c.moveToNext()) out.add(read(c));
        }
        return out;
    }
    public DownloadItem download(long id) {
        try (Cursor c = getReadableDatabase().query("downloads", null, "id=?",
                new String[]{String.valueOf(id)}, null, null, null)) {
            return c.moveToFirst() ? read(c) : null;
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
            while (c.moveToNext()) {
                DownloadQueue q = new DownloadQueue();
                q.id = c.getLong(0); q.name = c.getString(1); q.maxConcurrent = c.getInt(2);
                q.speedLimit = c.getLong(3); q.position = c.getInt(4); q.running = c.getInt(5) != 0;
                com.sepehr.prism.core.Schedule sc = q.schedule;
                int i;
                if ((i = c.getColumnIndex("sched_enabled")) >= 0) sc.enabled = c.getInt(i) != 0;
                if ((i = c.getColumnIndex("sched_start")) >= 0) sc.startTime = c.getString(i);
                if ((i = c.getColumnIndex("sched_stop")) >= 0) sc.stopTime = c.getString(i);
                if ((i = c.getColumnIndex("sched_days")) >= 0)
                    sc.days = com.sepehr.prism.core.Schedule.parseDays(c.getString(i));
                if ((i = c.getColumnIndex("sched_once")) >= 0) sc.onceDate = c.getString(i);
                if ((i = c.getColumnIndex("sched_retry")) >= 0) sc.retryFailed = c.getInt(i) != 0;
                if ((i = c.getColumnIndex("sched_on_complete")) >= 0) {
                    String oc = c.getString(i);
                    sc.onComplete = oc == null || oc.isEmpty() ? "none" : oc;
                }
                out.add(q);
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
