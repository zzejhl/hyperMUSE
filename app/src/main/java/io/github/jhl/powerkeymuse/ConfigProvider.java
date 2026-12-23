package io.github.jhl.powerkeymuse;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;

/**
 * Read-only provider exposing long-press / double-click selections
 * (path /long_press or /double_click) to the hook in
 * system_server. XSharedPreferences proved unreadable on HyperOS 4
 * (selected pkg=null in LSPosed log, 2.2), so the hook queries this
 * provider instead; system_server can always bind it, starting this
 * app's process if needed. No write methods: other apps can only read
 * which package is selected, nothing sensitive.
 */
public class ConfigProvider extends ContentProvider {

    public static final String AUTHORITY = "io.github.jhl.powerkeymuse.config";
    public static final Uri URI = Uri.parse("content://" + AUTHORITY + "/double_click");
    public static final Uri URI_LONG = Uri.parse("content://" + AUTHORITY + "/long_press");

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        MatrixCursor cursor = new MatrixCursor(new String[]{"pkg", "ts"});
        try {
            SharedPreferences prefs = getContext().getSharedPreferences(
                    MainActivity.PREFS_NAME, android.content.Context.MODE_PRIVATE);
            boolean longPress = uri != null && uri.getPath() != null
                    && uri.getPath().contains("long_press");
            String pkg = prefs.getString(longPress
                    ? MainActivity.KEY_LONG_PACKAGE
                    : MainActivity.KEY_DOUBLE_PACKAGE, "");
            long ts = prefs.getLong(longPress
                    ? MainActivity.KEY_LONG_TS
                    : MainActivity.KEY_DOUBLE_TS, 0L);
            cursor.addRow(new Object[]{pkg == null ? "" : pkg, ts});
        } catch (Throwable ignored) {
        }
        return cursor;
    }

    @Override
    public String getType(Uri uri) {
        return "vnd.android.cursor.item/vnd.io.github.jhl.powerkeymuse.config";
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("read-only");
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("read-only");
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection,
                      String[] selectionArgs) {
        throw new UnsupportedOperationException("read-only");
    }
}
