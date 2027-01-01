package com.sepehr.prism.data;

import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.os.*;
import android.provider.*;
import android.webkit.MimeTypeMap;
import com.sepehr.prism.engine.Sink;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.Locale;

/**
 * Storage: default Download/Prism[/Category] via MediaStore (IS_PENDING while
 * downloading), or a user-picked SAF tree (custom folder / SD card) where the
 * partial file is "<name>.prismpart" renamed on completion — upstream model.
 * Both expose seekable positioned writes through a FileChannel.
 */
public final class Storage {
    private Storage() {}

    public static final class Target {
        public Uri uri; public String displayPath; public boolean mediaStore;
    }

    public static String mimeOf(String fileName) {
        String ext = Models.extensionOf(fileName);
        String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
        return mime != null ? mime : "application/octet-stream";
    }

    /** Free space on the primary volume, for the capture-dialog sanity check. */
    public static long freeSpace() {
        try {
            StatFs fs = new StatFs(Environment.getExternalStorageDirectory().getPath());
            return fs.getAvailableBytes();
        } catch (Exception e) { return -1; }
    }

    // ------------------------------------------------------------ MediaStore
    public static boolean mediaStoreExists(Context ctx, String relPath, String name) {
        Uri col = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
        try (Cursor c = ctx.getContentResolver().query(col, new String[]{MediaStore.Downloads._ID},
                MediaStore.Downloads.RELATIVE_PATH + "=? AND " + MediaStore.Downloads.DISPLAY_NAME + "=?",
                new String[]{relPath.endsWith("/") ? relPath : relPath + "/", name}, null)) {
            return c != null && c.moveToFirst();
        } catch (Exception e) { return false; }
    }

    public static Target createMediaStore(Context ctx, String categoryFolder, String fileName) {
        String rel = "Download/Prism" + (categoryFolder != null && !categoryFolder.isEmpty()
                ? "/" + categoryFolder : "");
        ContentValues v = new ContentValues();
        v.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
        v.put(MediaStore.Downloads.MIME_TYPE, mimeOf(fileName));
        v.put(MediaStore.Downloads.RELATIVE_PATH, rel);
        v.put(MediaStore.Downloads.IS_PENDING, 1);
        Uri uri = ctx.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
        if (uri == null) return null;
        Target t = new Target();
        t.uri = uri; t.mediaStore = true; t.displayPath = rel + "/" + actualDisplayName(ctx, uri, fileName);
        return t;
    }

    /** Create in an explicit relative path (Phase 4 publish/extract). */
    public static Target createMediaStorePath(Context ctx, String relPath,
                                              String fileName) {
        ContentValues v = new ContentValues();
        v.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
        v.put(MediaStore.Downloads.MIME_TYPE, mimeOf(fileName));
        v.put(MediaStore.Downloads.RELATIVE_PATH, relPath);
        v.put(MediaStore.Downloads.IS_PENDING, 1);
        Uri uri = ctx.getContentResolver().insert(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
        if (uri == null) return null;
        Target t = new Target();
        t.uri = uri; t.mediaStore = true;
        t.displayPath = relPath + "/" + actualDisplayName(ctx, uri, fileName);
        return t;
    }

    private static String actualDisplayName(Context ctx, Uri uri, String fallback) {
        try (Cursor c = ctx.getContentResolver().query(uri,
                new String[]{MediaStore.Downloads.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                if (n != null && !n.isEmpty()) return n;
            }
        } catch (Exception ignored) {}
        return fallback;
    }

    public static void finishMediaStore(Context ctx, Uri uri) {
        ContentValues v = new ContentValues();
        v.put(MediaStore.Downloads.IS_PENDING, 0);
        try { ctx.getContentResolver().update(uri, v, null, null); } catch (Exception ignored) {}
    }


    // ------------------------------------------- Phase 5 nested folders
    /** Size of a MediaStore file at relPath/name, or -1 when absent. */
    public static long mediaStoreLength(Context ctx, String relPath, String name) {
        Uri col = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
        try (Cursor c = ctx.getContentResolver().query(col,
                new String[]{MediaStore.Downloads.SIZE},
                MediaStore.Downloads.RELATIVE_PATH + "=? AND "
                        + MediaStore.Downloads.DISPLAY_NAME + "=?",
                new String[]{relPath.endsWith("/") ? relPath : relPath + "/", name},
                null)) {
            return c != null && c.moveToFirst() ? c.getLong(0) : -1;
        } catch (Exception e) { return -1; }
    }

    /** Delete a MediaStore file at relPath/name (HF overwrite). */
    public static boolean deleteMediaStorePath(Context ctx, String relPath,
                                               String name) {
        try {
            return ctx.getContentResolver().delete(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    MediaStore.Downloads.RELATIVE_PATH + "=? AND "
                            + MediaStore.Downloads.DISPLAY_NAME + "=?",
                    new String[]{relPath.endsWith("/") ? relPath : relPath + "/",
                            name}) > 0;
        } catch (Exception e) { return false; }
    }

    /** Walk/create nested SAF directories ("a/b/c") under a tree root. */
    public static Uri safDirPath(Context ctx, Uri treeUri, String relPath,
                                 boolean create) throws IOException {
        Uri dir = DocumentsContract.buildDocumentUriUsingTree(treeUri,
                DocumentsContract.getTreeDocumentId(treeUri));
        if (relPath == null || relPath.isEmpty()) return dir;
        for (String part : relPath.split("/")) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) continue;
            Uri child = null;
            String docId = DocumentsContract.getDocumentId(dir);
            Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(
                    treeUri, docId);
            try (Cursor c = ctx.getContentResolver().query(children,
                    new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                            DocumentsContract.Document.COLUMN_MIME_TYPE},
                    null, null, null)) {
                if (c != null) while (c.moveToNext())
                    if (part.equals(c.getString(1))
                            && DocumentsContract.Document.MIME_TYPE_DIR
                                    .equals(c.getString(2))) {
                        child = DocumentsContract.buildDocumentUriUsingTree(
                                treeUri, c.getString(0));
                        break;
                    }
            }
            if (child == null) {
                if (!create) return null;
                child = DocumentsContract.createDocument(
                        ctx.getContentResolver(), dir,
                        DocumentsContract.Document.MIME_TYPE_DIR, part);
                if (child == null) return null;
            }
            dir = child;
        }
        return dir;
    }

    /** Child document Uri by name inside a SAF directory, or null. */
    public static Uri safChild(Context ctx, Uri treeUri, Uri dirDocUri,
                               String name) {
        String docId = DocumentsContract.getDocumentId(dirDocUri);
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(
                treeUri, docId);
        try (Cursor c = ctx.getContentResolver().query(children,
                new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME},
                null, null, null)) {
            if (c != null) while (c.moveToNext())
                if (name.equals(c.getString(1)))
                    return DocumentsContract.buildDocumentUriUsingTree(
                            treeUri, c.getString(0));
        } catch (Exception ignored) {}
        return null;
    }

    /** Size of a SAF document, or -1. */
    public static long safLength(Context ctx, Uri docUri) {
        try (ParcelFileDescriptor pfd = ctx.getContentResolver()
                .openFileDescriptor(docUri, "r")) {
            return pfd == null ? -1 : pfd.getStatSize();
        } catch (Exception e) { return -1; }
    }

    /** Size of a file at a nested path inside a SAF tree, or -1. */
    public static long safLength(Context ctx, Uri treeUri, String relPath) {
        try {
            int slash = relPath.lastIndexOf('/');
            String dir = slash >= 0 ? relPath.substring(0, slash) : "";
            String name = slash >= 0 ? relPath.substring(slash + 1) : relPath;
            Uri dirUri = safDirPath(ctx, treeUri, dir, false);
            if (dirUri == null) return -1;
            Uri child = safChild(ctx, treeUri, dirUri, name);
            return child == null ? -1 : safLength(ctx, child);
        } catch (Exception e) { return -1; }
    }

    /** Display name of a SAF tree/document, or "" when unknown. */
    public static String safDisplayName(Context ctx, Uri uri) {
        try {
            Uri doc = DocumentsContract.isTreeUri(uri)
                    ? DocumentsContract.buildDocumentUriUsingTree(uri,
                            DocumentsContract.getTreeDocumentId(uri))
                    : uri;
            try (Cursor c = ctx.getContentResolver().query(doc,
                    new String[]{DocumentsContract.Document
                            .COLUMN_DISPLAY_NAME}, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    String name = c.getString(0);
                    return name == null ? "" : name;
                }
            }
        } catch (Exception ignored) {}
        return "";
    }

    /** Create "<name>.prismpart" in a nested SAF folder ("a/b/c"). */
    public static Target createSafPath(Context ctx, Uri treeUri, String relPath,
                                       String fileName, String folderLabel)
            throws IOException {
        Uri dir = safDirPath(ctx, treeUri, relPath, true);
        if (dir == null) return null;
        return createSafIn(ctx, treeUri, dir, fileName,
                folderLabel + (relPath == null || relPath.isEmpty()
                        ? "" : "/" + relPath));
    }

    /** Create a finished (non-pending) MediaStore file for receiving:
     *  written via openOutputStream, visible when complete. */
    public static Target createMediaStorePending(Context ctx, String relPath,
                                                 String fileName) {
        return createMediaStorePath(ctx, relPath, fileName);
    }

    // ------------------------------------------------------------------- SAF
    /** Finds or creates a child directory inside a SAF tree; returns document Uri. */
    public static Uri safChildDir(Context ctx, Uri treeUri, String name) throws IOException {
        String treeDocId = DocumentsContract.getTreeDocumentId(treeUri);
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeDocId);
        try (Cursor c = ctx.getContentResolver().query(children,
                new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                             DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                             DocumentsContract.Document.COLUMN_MIME_TYPE}, null, null, null)) {
            if (c != null) while (c.moveToNext()) {
                if (name.equals(c.getString(1)) &&
                    DocumentsContract.Document.MIME_TYPE_DIR.equals(c.getString(2)))
                    return DocumentsContract.buildDocumentUriUsingTree(treeUri, c.getString(0));
            }
        }
        Uri parent = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId);
        return DocumentsContract.createDocument(ctx.getContentResolver(), parent,
                DocumentsContract.Document.MIME_TYPE_DIR, name);
    }

    public static boolean safExists(Context ctx, Uri treeUri, Uri dirDocUri, String name) {
        String docId = DocumentsContract.getDocumentId(dirDocUri);
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId);
        try (Cursor c = ctx.getContentResolver().query(children,
                new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
            if (c != null) while (c.moveToNext()) if (name.equals(c.getString(0))) return true;
        } catch (Exception ignored) {}
        return false;
    }

    public static Target createSaf(Context ctx, Uri treeUri, String categoryFolder,
                                   String fileName, String folderLabel) throws IOException {
        Uri dir = DocumentsContract.buildDocumentUriUsingTree(treeUri,
                DocumentsContract.getTreeDocumentId(treeUri));
        String path = folderLabel;
        if (categoryFolder != null && !categoryFolder.isEmpty()) {
            Uri sub = safChildDir(ctx, treeUri, categoryFolder);
            if (sub != null) { dir = sub; path = folderLabel + "/" + categoryFolder; }
        }
        Uri doc = DocumentsContract.createDocument(ctx.getContentResolver(), dir,
                mimeOf(fileName), fileName + ".prismpart");
        if (doc == null) return null;
        Target t = new Target();
        t.uri = doc; t.mediaStore = false; t.displayPath = path + "/" + fileName;
        return t;
    }

    /** Child directory under an explicit SAF parent document. */
    public static Uri safChildDirIn(Context ctx, Uri treeUri, Uri parentDocUri,
                                    String name) throws IOException {
        String parentId = DocumentsContract.getDocumentId(parentDocUri);
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(
                treeUri, parentId);
        try (Cursor c = ctx.getContentResolver().query(children,
                new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                             DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                             DocumentsContract.Document.COLUMN_MIME_TYPE},
                null, null, null)) {
            if (c != null) while (c.moveToNext()) {
                if (name.equals(c.getString(1))
                        && DocumentsContract.Document.MIME_TYPE_DIR
                                .equals(c.getString(2)))
                    return DocumentsContract.buildDocumentUriUsingTree(
                            treeUri, c.getString(0));
            }
        }
        return DocumentsContract.createDocument(ctx.getContentResolver(),
                parentDocUri, DocumentsContract.Document.MIME_TYPE_DIR, name);
    }

    /** Create "<name>.prismpart" under an explicit SAF parent document. */
    public static Target createSafIn(Context ctx, Uri treeUri, Uri dirDocUri,
                                     String fileName, String folderLabel)
            throws IOException {
        Uri doc = DocumentsContract.createDocument(ctx.getContentResolver(),
                dirDocUri, mimeOf(fileName), fileName + ".prismpart");
        if (doc == null) return null;
        Target t = new Target();
        t.uri = doc; t.mediaStore = false;
        t.displayPath = folderLabel + "/" + fileName;
        return t;
    }

    /** Renames "<name>.prismpart" to the final name; returns the new Uri. */
    public static Uri finishSaf(Context ctx, Uri treeUri, Uri docUri, String fileName) {
        try {
            Uri renamed = DocumentsContract.renameDocument(ctx.getContentResolver(), docUri, fileName);
            return renamed != null ? renamed : docUri;
        } catch (Exception e) { return docUri; }
    }

    public static String uniqueName(String name, java.util.function.Predicate<String> exists) {
        if (!exists.test(name)) return name;
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 1; i < 1000; i++) {
            String candidate = stem + " (" + i + ")" + ext;
            if (!exists.test(candidate)) return candidate;
        }
        return name;
    }

    // ------------------------------------------------------------------ sink
    public static Sink openSink(Context ctx, Uri uri) throws IOException {
        ParcelFileDescriptor pfd = ctx.getContentResolver().openFileDescriptor(uri, "rw");
        if (pfd == null) throw new IOException("Cannot open file for writing");
        final FileChannel channel = new FileOutputStream(pfd.getFileDescriptor()).getChannel();
        return new Sink() {
            @Override public void writeAt(long offset, byte[] buf, int off, int len) throws IOException {
                ByteBuffer bb = ByteBuffer.wrap(buf, off, len);
                long pos = offset;
                synchronized (channel) {
                    while (bb.hasRemaining()) pos += channel.write(bb, pos);
                }
            }
            @Override public void setLength(long length) throws IOException {
                synchronized (channel) {
                    if (channel.size() > length) channel.truncate(length);
                    // Preallocate only when short: the engine calls this
                    // on every resume, and writing at length-1 when the
                    // file is already full-size zeroes a downloaded
                    // last byte that no segment will refetch.
                    else if (length > 0 && channel.size() < length)
                        channel.write(ByteBuffer.wrap(new byte[1]), length - 1);
                }
            }
            @Override public long length() throws IOException {
                synchronized (channel) { return channel.size(); }
            }
            @Override public void sync() throws IOException { channel.force(false); }
            @Override public void close() throws IOException {
                try { channel.close(); } finally { pfd.close(); }
            }
        };
    }

    public static boolean delete(Context ctx, String uriString) {
        if (uriString == null || uriString.isEmpty()) return false;
        try {
            Uri uri = Uri.parse(uriString);
            if (DocumentsContract.isDocumentUri(ctx, uri))
                return DocumentsContract.deleteDocument(ctx.getContentResolver(), uri);
            return ctx.getContentResolver().delete(uri, null, null) > 0;
        } catch (Exception e) { return false; }
    }

    public static boolean exists(Context ctx, String uriString) {
        if (uriString == null || uriString.isEmpty()) return false;
        try (ParcelFileDescriptor pfd = ctx.getContentResolver()
                .openFileDescriptor(Uri.parse(uriString), "r")) {
            return pfd != null;
        } catch (Exception e) { return false; }
    }

    public static long length(Context ctx, String uriString) {
        if (uriString == null || uriString.isEmpty()) return -1;
        try (ParcelFileDescriptor pfd = ctx.getContentResolver()
                .openFileDescriptor(Uri.parse(uriString), "r")) {
            return pfd == null ? -1 : pfd.getStatSize();
        } catch (Exception e) { return -1; }
    }

    public static String categoryFolderName(String categoryName) {
        return categoryName == null ? "" : categoryName.replaceAll("[\\\\/:*?\"<>|]", "_");
    }

    public static String humanPath(String rel) {
        return rel == null ? "" : rel;
    }
}
