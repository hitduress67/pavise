package com.pavise.dashcam;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import android.util.Log;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Gallery export: save a copy of a clip where gallery apps can see it.
 *
 * Recordings live in app-private storage, which gallery apps cannot see
 * and which is wiped when the app is uninstalled. Export writes a copy
 * into the shared {@code Movies/Pavise} collection, so the clip shows up
 * in the gallery and survives uninstall. The loop keeps managing the
 * original — exporting never moves or renames it, and the exported copy
 * is never swept, because it lives outside the recordings folder.
 *
 * Scoped storage (targetSdk 36): on Android 10+ an app can insert its own
 * entries into MediaStore without any storage permission — the insert
 * below asks for none, and the manifest declares none. On Android 9 and
 * older there is no {@code RELATIVE_PATH}, so export falls back to the
 * system save picker ({@code ACTION_CREATE_DOCUMENT}), which also needs
 * no permission: the user picks the destination and the system grants
 * write access to that one file.
 *
 * The copy runs on a background thread: a clip can be hundreds of MB, and
 * copying it on the UI thread would stall the app (the ANR fix in PR #15
 * exists for exactly this kind of work).
 */
public final class GalleryExport {

    private static final String TAG = "Pavise";

    /** Shared collection the exported copies land in. */
    public static final String RELATIVE_PATH = "Movies/Pavise";

    /** Request code for the pre-Android-10 save picker. */
    public static final int REQUEST_EXPORT = 9001;

    private GalleryExport() {}

    /**
     * Export a clip from an Activity. On Android 10+ the copy runs in the
     * background and the user gets a toast when it lands; on older Android
     * the system save picker opens, and the caller must forward its result
     * to {@link #onActivityResult(Activity, File, int, int, Intent)}.
     * Returns false only when export cannot start at all.
     */
    public static boolean startExport(Activity activity, File clip) {
        if (activity == null || clip == null || !clip.isFile()) {
            return false;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Toast.makeText(activity, "Exporting…", Toast.LENGTH_SHORT).show();
            new Thread(() -> {
                Uri uri = exportToMediaStore(activity, clip);
                activity.runOnUiThread(() -> {
                    if (uri != null) {
                        Toast.makeText(activity, "Saved to Movies/Pavise",
                                Toast.LENGTH_LONG).show();
                    } else {
                        Toast.makeText(activity, "Export failed — try sharing the clip",
                                Toast.LENGTH_LONG).show();
                    }
                });
            }, "pavise-export").start();
            return true;
        }
        // Android 9 and older: no RELATIVE_PATH, so let the user pick the
        // destination with the system picker instead.
        try {
            Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("video/mp4");
            i.putExtra(Intent.EXTRA_TITLE, clip.getName());
            activity.startActivityForResult(i, REQUEST_EXPORT);
            return true;
        } catch (Throwable t) {
            Toast.makeText(activity, "No save picker on this phone", Toast.LENGTH_SHORT).show();
            return false;
        }
    }

    /**
     * Finish a pre-Android-10 export: copy the pending clip to the URI the
     * user picked. Call from the Activity's onActivityResult when
     * {@code requestCode == REQUEST_EXPORT}.
     */
    public static void onActivityResult(Activity activity, File clip,
            int requestCode, int resultCode, Intent data) {
        if (requestCode != REQUEST_EXPORT || resultCode != Activity.RESULT_OK
                || data == null || data.getData() == null || clip == null) {
            return;
        }
        Uri uri = data.getData();
        Toast.makeText(activity, "Exporting…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            boolean ok = copyToUri(activity, clip, uri);
            activity.runOnUiThread(() -> Toast.makeText(activity,
                    ok ? "Saved" : "Export failed — try sharing the clip",
                    Toast.LENGTH_LONG).show());
        }, "pavise-export").start();
    }

    /**
     * Insert a copy of the clip into MediaStore (Android 10+). Returns the
     * new entry's URI, or null on failure. Re-exporting a clip that is
     * already there returns the existing entry instead of a duplicate.
     */
    static Uri exportToMediaStore(Activity activity, File clip) {
        ContentResolver cr = activity.getContentResolver();
        Uri existing = findExisting(cr, clip.getName());
        if (existing != null) {
            Log.i(TAG, "already exported " + clip.getName());
            return existing;
        }
        ContentValues values = new ContentValues();
        values.put(MediaStore.Video.Media.DISPLAY_NAME, clip.getName());
        values.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
        values.put(MediaStore.Video.Media.RELATIVE_PATH, RELATIVE_PATH);
        values.put(MediaStore.Video.Media.DATE_TAKEN, takenAt(clip));
        // IS_PENDING hides the half-written file from the gallery until
        // the copy is done; without it a gallery scan mid-copy shows a
        // broken clip.
        values.put(MediaStore.Video.Media.IS_PENDING, 1);
        Uri uri;
        try {
            uri = cr.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values);
        } catch (Throwable t) {
            Log.w(TAG, "MediaStore insert failed for " + clip.getName(), t);
            return null;
        }
        if (uri == null) {
            return null;
        }
        if (!copyToUri(activity, clip, uri)) {
            try {
                cr.delete(uri, null, null);
            } catch (Throwable ignored) {
            }
            return null;
        }
        ContentValues done = new ContentValues();
        done.put(MediaStore.Video.Media.IS_PENDING, 0);
        try {
            cr.update(uri, done, null, null);
        } catch (Throwable t) {
            Log.w(TAG, "could not clear IS_PENDING for " + clip.getName(), t);
        }
        Log.i(TAG, "exported " + clip.getName() + " to " + RELATIVE_PATH);
        return uri;
    }

    /** The MediaStore entry for a clip already exported under this name, if any. */
    private static Uri findExisting(ContentResolver cr, String name) {
        Cursor c = null;
        try {
            c = cr.query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    new String[]{MediaStore.Video.Media._ID},
                    MediaStore.Video.Media.DISPLAY_NAME + "=? AND "
                            + MediaStore.Video.Media.RELATIVE_PATH + "=?",
                    new String[]{name, RELATIVE_PATH + "/"}, null);
            if (c != null && c.moveToFirst()) {
                long id = c.getLong(0);
                return Uri.withAppendedPath(
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI, String.valueOf(id));
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) {
                c.close();
            }
        }
        return null;
    }

    /** Copy the clip's bytes to a content URI. False when anything fails. */
    private static boolean copyToUri(Activity activity, File clip, Uri uri) {
        InputStream in = null;
        OutputStream out = null;
        try {
            in = new FileInputStream(clip);
            out = activity.getContentResolver().openOutputStream(uri);
            if (out == null) {
                return false;
            }
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            out.flush();
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "export copy failed for " + clip.getName(), t);
            return false;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
            if (out != null) {
                try {
                    out.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** When the clip was recorded, from its filename, else its mtime. */
    private static long takenAt(File clip) {
        try {
            String n = clip.getName();
            int at = n.indexOf("PAVISE_");
            if (at >= 0 && n.length() >= at + 22) {
                Date d = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                        .parse(n.substring(at + 7, at + 22));
                if (d != null) {
                    return d.getTime();
                }
            }
        } catch (Throwable ignored) {
        }
        return clip.lastModified();
    }
}
