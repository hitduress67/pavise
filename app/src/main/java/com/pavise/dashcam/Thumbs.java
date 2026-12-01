package com.pavise.dashcam;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;

import java.io.File;
import java.io.FileOutputStream;

/**
 * Still frames for the recordings list.
 *
 * A list of file names tells nobody anything — the frame at a glance is what makes a clip
 * recognisable. Frames are pulled from a third of the way into the clip (the first frame is often
 * black) and cached as small JPEGs next to the app's own data, so scrolling the list costs nothing
 * after the first time.
 */
final class Thumbs {

    private static final int WIDTH = 320;

    private Thumbs() {}

    private static File dir(Context c) {
        File d = new File(c.getFilesDir(), "thumbs");
        if (!d.exists()) {
            //noinspection ResultOfMethodCallIgnored
            d.mkdirs();
        }
        return d;
    }

    private static File cached(Context c, File clip) {
        return new File(dir(c), clip.getName() + ".jpg");
    }

    /** Cached thumbnail for a clip, or null when the clip has no readable video track. */
    static Bitmap get(Context c, File clip) {
        File cache = cached(c, clip);
        if (cache.isFile() && cache.lastModified() >= clip.lastModified()) {
            Bitmap b = BitmapFactory.decodeFile(cache.getAbsolutePath());
            if (b != null) {
                return b;
            }
        }
        Bitmap b = grab(clip);
        if (b == null) {
            return null;
        }
        FileOutputStream out = null;
        try {
            out = new FileOutputStream(cache);
            b.compress(Bitmap.CompressFormat.JPEG, 78, out);
        } catch (Throwable ignored) {
        } finally {
            if (out != null) {
                try {
                    out.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return b;
    }

    private static Bitmap grab(File clip) {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(clip.getAbsolutePath());
            long atMs = 1000;
            String d = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (d != null) {
                try {
                    atMs = Math.max(300, Long.parseLong(d) / 3);
                } catch (NumberFormatException ignored) {
                }
            }
            Bitmap full = r.getFrameAtTime(atMs * 1000L,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            if (full == null) {
                return null;
            }
            int w = Math.min(WIDTH, full.getWidth());
            int h = Math.max(1, full.getHeight() * w / Math.max(1, full.getWidth()));
            Bitmap small = Bitmap.createScaledBitmap(full, w, h, true);
            if (small != full) {
                full.recycle();
            }
            return small;
        } catch (Throwable t) {
            return null;
        } finally {
            try {
                r.release();
            } catch (Throwable ignored) {
            }
        }
    }

    static void forget(Context c, File clip) {
        File f = cached(c, clip);
        if (f.isFile()) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }

    static void clear(Context c) {
        File[] all = dir(c).listFiles();
        if (all != null) {
            for (File f : all) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
    }
}
