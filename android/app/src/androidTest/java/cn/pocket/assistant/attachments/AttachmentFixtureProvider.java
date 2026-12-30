package cn.pocket.assistant.attachments;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Framework-only fixture: the standalone test APK process has no application Kotlin runtime. */
public final class AttachmentFixtureProvider extends ContentProvider {
    @Override public boolean onCreate() { return true; }
    private String name(Uri uri) {
        String name = uri.getLastPathSegment();
        if (!Arrays.asList("sample.png", "notes.md", "broken.png", "binary.txt", "oversized.txt", "document.pdf").contains(name))
            throw new IllegalArgumentException("Unknown synthetic fixture");
        return name;
    }
    @Override public String getType(Uri uri) {
        String name = name(uri);
        return name.endsWith(".png") ? "image/png" : name.endsWith(".pdf") ? "application/pdf" : "text/plain";
    }
    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) {
        String[] columns = projection == null ? new String[]{OpenableColumns.DISPLAY_NAME} : projection;
        Object[] values = new Object[columns.length];
        for (int i = 0; i < columns.length; i++) if (OpenableColumns.DISPLAY_NAME.equals(columns[i])) values[i] = name(uri);
        MatrixCursor cursor = new MatrixCursor(columns); cursor.addRow(values); return cursor;
    }
    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new IllegalArgumentException("Read-only fixture");
        String name = name(uri);
        File fixture = new File(getContext().getCacheDir(), "attachment-fixture-" + name);
        try (FileOutputStream output = new FileOutputStream(fixture)) {
            if ("sample.png".equals(name)) {
                Bitmap bitmap = Bitmap.createBitmap(3000, 2000, Bitmap.Config.ARGB_8888);
                try { bitmap.eraseColor(Color.rgb(65, 145, 220)); if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) throw new IOException("Encoding fixture failed"); }
                finally { bitmap.recycle(); }
            } else {
                byte[] bytes;
                switch (name) {
                    case "notes.md": bytes = "# 附件测试\n测试奶茶 🧋\n仅为自动化生成内容。".getBytes(StandardCharsets.UTF_8); break;
                    case "broken.png": bytes = new byte[]{(byte)0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0}; break;
                    case "binary.txt": bytes = new byte[]{65, 0, 66}; break;
                    case "oversized.txt": bytes = new byte[128 * 1024 + 1]; Arrays.fill(bytes, (byte)65); break;
                    default: bytes = "%PDF-1.7\nsynthetic-test-document".getBytes(StandardCharsets.UTF_8);
                }
                output.write(bytes);
            }
        } catch (IOException e) { throw new FileNotFoundException("Cannot create test fixture: " + e.getClass().getSimpleName()); }
        return ParcelFileDescriptor.open(fixture, ParcelFileDescriptor.MODE_READ_ONLY);
    }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { throw new UnsupportedOperationException(); }
}
