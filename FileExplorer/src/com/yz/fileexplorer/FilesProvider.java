package com.yz.fileexplorer;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;

/** Minimal FileProvider replacement: content://com.yz.fileexplorer.files/f/<absolute path>. */
public class FilesProvider extends ContentProvider {
    public static final String AUTHORITY = "com.yz.fileexplorer.files";

    public static Uri uriFor(Context ctx, File f) {
        return new Uri.Builder().scheme("content").authority(AUTHORITY)
                .appendPath("f").appendEncodedPath(Uri.encode(f.getAbsolutePath(), "/").replaceFirst("^/", ""))
                .build();
    }

    static File fileFor(Uri uri) throws FileNotFoundException {
        String p = uri.getPath();
        if (p == null || !p.startsWith("/f/")) throw new FileNotFoundException("bad uri");
        File f = new File(p.substring(2));
        try {
            f = f.getCanonicalFile();
        } catch (Exception e) {
            throw new FileNotFoundException(e.toString());
        }
        return f;
    }

    @Override public boolean onCreate() { return true; }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        File f;
        try { f = fileFor(uri); } catch (FileNotFoundException e) { return null; }
        if (projection == null) projection = new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        MatrixCursor c = new MatrixCursor(projection, 1);
        Object[] row = new Object[projection.length];
        for (int i = 0; i < projection.length; i++) {
            if (OpenableColumns.DISPLAY_NAME.equals(projection[i])) row[i] = f.getName();
            else if (OpenableColumns.SIZE.equals(projection[i])) row[i] = f.length();
            else if ("_data".equals(projection[i])) row[i] = f.getAbsolutePath();
            else if ("mime_type".equals(projection[i])) row[i] = FileUtil.mime(f);
        }
        c.addRow(row);
        return c;
    }

    @Override public String getType(Uri uri) {
        try { return FileUtil.mime(fileFor(uri)); } catch (FileNotFoundException e) { return "application/octet-stream"; }
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        File f = fileFor(uri);
        int m = ParcelFileDescriptor.parseMode(mode == null ? "r" : mode);
        return ParcelFileDescriptor.open(f, m);
    }

    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String s, String[] a) { return 0; }
    @Override public int update(Uri uri, ContentValues v, String s, String[] a) { return 0; }
}
