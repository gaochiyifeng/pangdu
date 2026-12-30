package cn.pocket.assistant.background;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Bundle;

/** Synthetic observations only; never present in the production APK. Shares the fixture's process. */
public final class BackgroundFixtureProvider extends ContentProvider {
    static volatile int displayId = -1, clicks, backs, buttonX, buttonY, inputReady;
    static volatile int scrollY, scrollHeight, scrollContentHeight, windowFocused, animationComplete;
    static volatile String typed = "";
    @Override public boolean onCreate() { return true; }
    @Override public Bundle call(String method, String arg, Bundle extras) {
        if (!"reset".equals(method)) return null;
        displayId = -1; clicks = 0; backs = 0; buttonX = 0; buttonY = 0; typed = ""; inputReady = 0;
        scrollY = 0; scrollHeight = 0; scrollContentHeight = 0; windowFocused = 0; animationComplete = 0;
        return Bundle.EMPTY;
    }
    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        MatrixCursor cursor = new MatrixCursor(new String[]{"display_id", "clicks", "backs", "button_x", "button_y", "typed", "input_ready",
                "scroll_y", "scroll_height", "scroll_content_height", "window_focused", "animation_complete"});
        cursor.addRow(new Object[]{displayId, clicks, backs, buttonX, buttonY, typed, inputReady,
                scrollY, scrollHeight, scrollContentHeight, windowFocused, animationComplete}); return cursor;
    }
    @Override public String getType(Uri uri) { return "vnd.android.cursor.item/pangdu-background-fixture"; }
    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int delete(Uri uri, String selection, String[] selectionArgs) { return 0; }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) { return 0; }
}
