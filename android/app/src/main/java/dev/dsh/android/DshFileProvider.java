package dev.dsh.android;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.webkit.MimeTypeMap;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.Locale;

/**
 * Lightweight zero-dependency ContentProvider exposing workspace/home files to
 * Android viewers without triggering {@code FileUriExposedException} on API 26–35.
 */
public final class DshFileProvider extends ContentProvider {
    public static final String AUTHORITY = "dev.dsh.android.files";

    public static Uri uriForFile(File file) {
        return new Uri.Builder()
                .scheme("content")
                .authority(AUTHORITY)
                .appendQueryParameter("path", file.getAbsolutePath())
                .appendPath(file.getName())
                .build();
    }

    private File resolveAuthorizedFile(Uri uri) throws FileNotFoundException {
        if (uri == null || getContext() == null) {
            throw new FileNotFoundException("Null URI");
        }
        String rawPath = uri.getQueryParameter("path");
        if (rawPath == null || rawPath.isEmpty()) {
            throw new FileNotFoundException("Missing path");
        }
        try {
            File target = new File(rawPath).getCanonicalFile();
            File filesRoot = getContext().getFilesDir().getCanonicalFile();
            File cacheRoot = getContext().getCacheDir().getCanonicalFile();
            File extRoot = Environment.getExternalStorageDirectory().getCanonicalFile();
            String path = target.getPath();
            boolean ok = isUnder(path, filesRoot.getPath())
                    || isUnder(path, cacheRoot.getPath())
                    || isUnder(path, extRoot.getPath());
            if (!ok || !target.isFile()) {
                throw new FileNotFoundException("Access denied or missing: " + rawPath);
            }
            return target;
        } catch (IOException e) {
            throw new FileNotFoundException(e.getMessage());
        }
    }

    private static boolean isUnder(String child, String parent) {
        return child.equals(parent) || child.startsWith(parent + File.separator);
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (mode != null && (mode.contains("w") || mode.contains("t"))) {
            throw new SecurityException("Read-only file provider");
        }
        return ParcelFileDescriptor.open(resolveAuthorizedFile(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public String getType(Uri uri) {
        String name = uri != null ? uri.getLastPathSegment() : null;
        if (name == null) return "application/octet-stream";
        String ext = MimeTypeMap.getFileExtensionFromUrl(name);
        if (ext != null && !ext.isEmpty()) {
            String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext.toLowerCase(Locale.US));
            if (mime != null) return mime;
        }
        return "application/octet-stream";
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        try {
            File f = resolveAuthorizedFile(uri);
            String[] cols = projection != null ? projection
                    : new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
            MatrixCursor cursor = new MatrixCursor(cols, 1);
            Object[] row = new Object[cols.length];
            for (int i = 0; i < cols.length; i++) {
                if (OpenableColumns.DISPLAY_NAME.equals(cols[i])) {
                    row[i] = f.getName();
                } else if (OpenableColumns.SIZE.equals(cols[i])) {
                    row[i] = f.length();
                }
            }
            cursor.addRow(row);
            return cursor;
        } catch (FileNotFoundException e) {
            return new MatrixCursor(new String[0], 0);
        }
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
