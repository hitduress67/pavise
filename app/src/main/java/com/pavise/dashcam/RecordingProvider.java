package com.pavise.dashcam;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * Serves recorded files to the system player and to share targets.
 *
 * AndroidX's FileProvider is unavailable without Gradle, so this is a minimal
 * provider restricted to files inside the app's own directories.
 */
public class RecordingProvider extends ContentProvider {

    public static final String AUTHORITY = "com.pavise.dashcam.files";

    public static Uri uriFor(File f) {
        return Uri.parse("content://" + AUTHORITY + "/f?p=" + Uri.encode(f.getAbsolutePath()));
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    /** Only paths inside our own storage are served — never arbitrary filesystem reads. */
    private File resolve(Uri uri) throws FileNotFoundException {
        String p = uri.getQueryParameter("p");
        if (p == null) throw new FileNotFoundException("no path");
        File f = new File(p);
        try {
            String canonical = f.getCanonicalPath();
            String[] roots = new String[]{
                    getContext().getExternalFilesDir(null) != null
                            ? getContext().getExternalFilesDir(null).getCanonicalPath() : null,
                    getContext().getCacheDir().getCanonicalPath(),
                    getContext().getFilesDir().getCanonicalPath(),
            };
            for (String root : roots) {
                if (root != null && canonical.startsWith(root + File.separator)) {
                    if (!f.isFile()) throw new FileNotFoundException("not a file");
                    return f;
                }
            }
        } catch (Exception e) {
            throw new FileNotFoundException("bad path");
        }
        throw new FileNotFoundException("outside app storage");
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        return ParcelFileDescriptor.open(resolve(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public String getType(Uri uri) {
        return "video/mp4";
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        return null;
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
