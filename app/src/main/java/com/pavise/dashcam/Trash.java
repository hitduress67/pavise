package com.pavise.dashcam;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The Trash: where deleted clips go instead of disappearing.
 *
 * Deleting a clip used to remove the file on the spot, which is the wrong
 * default for a dashcam — the clip you delete in a hurry is often the one
 * that mattered. Delete now moves the file into {@code Trash/} inside the
 * recordings folder, where it stays restorable for {@link #KEEP_DAYS} days
 * and is then purged. Restore puts it back where it came from (the ring
 * buffer or {@code Saved/}); emptying the Trash deletes it for good.
 *
 * Why the retention loop can never undo this: the Rust sweep only ever
 * looks at the top-level recordings directory (see the
 * {@code sweep_never_touches_trash_or_saved} host test), and the SAF
 * migrator only moves segments the engine just closed, so a trashed clip
 * is invisible to both. Delete-all and the loop therefore never touch
 * Trash, Saved, or kept clips.
 */
public final class Trash {

    private static final String TAG = "Pavise";

    /** A deleted clip stays restorable for this long, then it is purged. */
    public static final int KEEP_DAYS = 30;

    static final String DIR_NAME = "Trash";
    private static final String ORIGIN_SUFFIX = ".origin";
    private static final String ORIGIN_SAVED = "Saved";
    private static final String ORIGIN_RING = "ring";

    private Trash() {}

    /** The Trash folder inside the recordings directory, created on demand. */
    public static File dir(Context c) {
        File d = new File(Storage.writeDir(c), DIR_NAME);
        if (!d.exists()) {
            //noinspection ResultOfMethodCallIgnored
            d.mkdirs();
        }
        return d;
    }

    public static boolean isTrashed(File f) {
        return f.getParentFile() != null && DIR_NAME.equals(f.getParentFile().getName());
    }

    /** Trashed clips, newest first. Sidecar files are not clips. */
    public static List<File> list(Context c) {
        List<File> out = new ArrayList<>();
        File[] files = dir(c).listFiles();
        if (files != null) {
            for (File f : files) {
                String n = f.getName().toLowerCase(Locale.US);
                if (f.isFile() && n.endsWith(".mp4")) {
                    out.add(f);
                }
            }
        }
        out.sort((a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        return out;
    }

    /**
     * Move a finished clip into the Trash. A sidecar next to it records
     * where it came from, so Restore can put it back in the ring buffer or
     * in Saved/ instead of guessing. Returns the trashed file, or null
     * when the move failed (or the file is already in the Trash).
     */
    public static File trash(Context c, File clip) {
        if (clip == null || !clip.isFile() || isTrashed(clip)) {
            return null;
        }
        String origin = "Saved".equals(
                clip.getParentFile() != null ? clip.getParentFile().getName() : "")
                ? ORIGIN_SAVED : ORIGIN_RING;
        File target = unique(dir(c), clip.getName());
        if (!clip.renameTo(target)) {
            Log.w(TAG, "could not trash " + clip.getName());
            return null;
        }
        writeOrigin(target, origin);
        Log.i(TAG, "trashed " + clip.getName() + " (from " + origin + ")");
        return target;
    }

    /**
     * Move a trashed clip back to where it came from. Returns the restored
     * file, or null when the move failed.
     */
    public static File restore(Context c, File trashed) {
        if (trashed == null || !trashed.isFile() || !isTrashed(trashed)) {
            return null;
        }
        String origin = readOrigin(trashed);
        File destDir = ORIGIN_SAVED.equals(origin)
                ? new File(Storage.writeDir(c), "Saved") : Storage.writeDir(c);
        if (!destDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            destDir.mkdirs();
        }
        File target = unique(destDir, trashed.getName());
        if (!trashed.renameTo(target)) {
            Log.w(TAG, "could not restore " + trashed.getName());
            return null;
        }
        deleteSidecar(trashed);
        Log.i(TAG, "restored " + trashed.getName() + " to " + origin);
        return target;
    }

    /** Delete a trashed clip for good, sidecar included. */
    public static boolean deleteForever(File trashed) {
        if (trashed == null || !trashed.isFile() || !isTrashed(trashed)) {
            return false;
        }
        deleteSidecar(trashed);
        boolean gone = trashed.delete();
        if (gone) {
            Log.i(TAG, "deleted forever " + trashed.getName());
        }
        return gone;
    }

    /**
     * Delete trashed clips older than {@link #KEEP_DAYS}, plus any sidecar
     * whose clip is already gone. Returns how many clips were purged.
     * Cheap enough to run whenever the recordings list renders and whenever
     * a recording starts, so the Trash stays bounded even if the user never
     * opens it.
     */
    public static int purgeOld(Context c) {
        File d = dir(c);
        File[] files = d.listFiles();
        if (files == null) {
            return 0;
        }
        long cutoff = System.currentTimeMillis() - (long) KEEP_DAYS * 24 * 3600 * 1000;
        int purged = 0;
        for (File f : files) {
            String n = f.getName();
            if (f.isFile() && n.toLowerCase(Locale.US).endsWith(".mp4")) {
                if (f.lastModified() < cutoff && deleteForever(f)) {
                    purged++;
                }
            } else if (f.isFile() && n.endsWith(ORIGIN_SUFFIX)) {
                // A sidecar with no clip next to it is a leftover of a
                // delete that already happened; drop it.
                String clipName = n.substring(0, n.length() - ORIGIN_SUFFIX.length());
                if (!new File(d, clipName).exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            }
        }
        if (purged > 0) {
            Log.i(TAG, "purged " + purged + " trashed clip(s) older than "
                    + KEEP_DAYS + " days");
        }
        return purged;
    }

    /** Delete every trashed clip for good. Returns how many were removed. */
    public static int empty(Context c) {
        int gone = 0;
        for (File f : list(c)) {
            if (deleteForever(f)) {
                gone++;
            }
        }
        // Sidecars whose clips were already gone.
        File[] files = dir(c).listFiles();
        if (files != null) {
            for (File f : files) {
                if (f.isFile() && f.getName().endsWith(ORIGIN_SUFFIX)) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            }
        }
        return gone;
    }

    // --- helpers ----------------------------------------------------------

    private static File sidecar(File trashed) {
        return new File(trashed.getParentFile(), trashed.getName() + ORIGIN_SUFFIX);
    }

    private static void writeOrigin(File trashed, String origin) {
        FileOutputStream out = null;
        try {
            out = new FileOutputStream(sidecar(trashed));
            out.write(origin.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
            // Restore then defaults to the ring buffer; the clip itself
            // is already safe in the Trash, which is what matters.
        } finally {
            if (out != null) {
                try {
                    out.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static String readOrigin(File trashed) {
        FileInputStream in = null;
        try {
            in = new FileInputStream(sidecar(trashed));
            byte[] buf = new byte[16];
            int n = in.read(buf);
            if (n > 0) {
                return new String(buf, 0, n, java.nio.charset.StandardCharsets.UTF_8).trim();
            }
        } catch (Throwable ignored) {
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return ORIGIN_RING;
    }

    private static void deleteSidecar(File trashed) {
        File s = sidecar(trashed);
        if (s.isFile()) {
            //noinspection ResultOfMethodCallIgnored
            s.delete();
        }
    }

    /** A target name that does not already exist in the directory. */
    private static File unique(File dir, String name) {
        File f = new File(dir, name);
        if (!f.exists()) {
            return f;
        }
        String base = name.endsWith(".mp4") ? name.substring(0, name.length() - 4) : name;
        for (int i = 2; ; i++) {
            File alt = new File(dir, base + " (" + i + ").mp4");
            if (!alt.exists()) {
                return alt;
            }
        }
    }
}
