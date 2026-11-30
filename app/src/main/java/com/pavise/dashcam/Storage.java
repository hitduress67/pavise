package com.pavise.dashcam;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.StatFs;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Where recordings are written.
 *
 * Two kinds of location are supported:
 *  - a plain filesystem directory (app-specific external storage, internal or SD card),
 *    which the Rust engine writes to directly;
 *  - a Storage Access Framework folder chosen by the user, which the engine cannot
 *    write to, so segments are staged in app storage and moved by the service.
 */
public final class Storage {

    public static final String PREFS = "pavise";
    private static final String KEY_MODE = "loc_mode";     // "app" | "saf"
    private static final String KEY_VOLUME = "loc_volume"; // index into volumes()
    private static final String KEY_TREE = "loc_tree";     // persisted tree uri

    public static final String MODE_APP = "app";
    public static final String MODE_SAF = "saf";

    private Storage() {}

    /** A selectable destination. */
    public static final class Loc {
        public final String mode;
        public final int volume;
        public final String label;      // "Internal storage"
        public final String sub;        // human detail, e.g. "SD card"
        public final String path;       // absolute path (app mode) or "" for SAF
        public final String tree;       // tree uri string (saf mode) or ""
        public final boolean saf;

        Loc(String mode, int volume, String label, String sub, String path, String tree) {
            this.mode = mode;
            this.volume = volume;
            this.label = label;
            this.sub = sub;
            this.path = path;
            this.tree = tree;
            this.saf = MODE_SAF.equals(mode);
        }
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** Recording directory the engine writes to (staging dir when a SAF folder is set). */
    public static File writeDir(Context c) {
        Loc l = current(c);
        if (l.saf) return new File(c.getCacheDir(), "staging");
        File f = new File(l.path);
        if (!f.exists()) f.mkdirs();
        return f;
    }

    /** App-specific directory on this volume (no permission needed). */
    private static File appDir(Context c, int volume) {
        File[] dirs = c.getExternalFilesDirs(null);
        if (dirs == null || dirs.length == 0) return new File(c.getFilesDir(), "Dashcam");
        int idx = Math.max(0, Math.min(volume, dirs.length - 1));
        File base = dirs[idx];
        if (base == null) base = dirs[0];
        return new File(base, "Dashcam");
    }

    /** Every volume that can hold recordings. */
    public static List<Loc> volumes(Context c) {
        List<Loc> out = new ArrayList<>();
        File[] dirs = c.getExternalFilesDirs(null);
        int n = dirs == null ? 1 : dirs.length;
        for (int i = 0; i < n; i++) {
            File d = appDir(c, i);
            String label = i == 0 ? "Internal storage" : "SD card";
            out.add(new Loc(MODE_APP, i, label, i == 0 ? "Phone memory" : "Removable",
                    d.getAbsolutePath(), ""));
        }
        return out;
    }

    public static Loc current(Context c) {
        SharedPreferences p = prefs(c);
        if (MODE_SAF.equals(p.getString(KEY_MODE, MODE_APP))) {
            String tree = p.getString(KEY_TREE, "");
            if (!tree.isEmpty()) {
                return new Loc(MODE_SAF, -1, folderName(tree), "Chosen folder", "", tree);
            }
        }
        int vol = p.getInt(KEY_VOLUME, 0);
        for (Loc l : volumes(c)) {
            if (l.volume == vol) return l;
        }
        return volumes(c).get(0);
    }

    public static void setAppVolume(Context c, int volume) {
        prefs(c).edit().putString(KEY_MODE, MODE_APP).putInt(KEY_VOLUME, volume).apply();
    }

    public static void setTree(Context c, Uri tree) {
        prefs(c).edit().putString(KEY_MODE, MODE_SAF)
                .putString(KEY_TREE, tree.toString()).apply();
    }

    /** Grants persist across reboots; the picker result alone does not. */
    public static void persistPermission(Context c, Intent data) {
        try {
            int flags = data.getFlags()
                    & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            c.getContentResolver().takePersistableUriPermission(data.getData(), flags);
        } catch (Throwable ignored) {
            // Some providers refuse; the tree still works for this session.
        }
    }

    public static String folderName(String treeUri) {
        try {
            String s = Uri.parse(treeUri).getLastPathSegment();
            if (s == null) return "Chosen folder";
            int colon = s.indexOf(':');
            if (colon >= 0) s = s.substring(colon + 1);
            if (s.isEmpty()) return "Chosen folder";
            int slash = s.lastIndexOf('/');
            return slash >= 0 ? s.substring(slash + 1) : s;
        } catch (Throwable t) {
            return "Chosen folder";
        }
    }

    /** Free bytes for the current location, or -1 when unknown (SAF). */
    public static long freeBytes(Context c) {
        Loc l = current(c);
        if (l.saf) return -1;
        try {
            StatFs st = new StatFs(l.path);
            return st.getAvailableBytes();
        } catch (Throwable t) {
            return -1;
        }
    }

    public static ContentResolver resolver(Context c) {
        return c.getContentResolver();
    }

    public static String human(long bytes) {
        if (bytes < 0) return "unknown";
        double gb = bytes / (1024.0 * 1024.0 * 1024.0);
        if (gb >= 1) return String.format(java.util.Locale.US, "%.1f GB", gb);
        double mb = bytes / (1024.0 * 1024.0);
        return String.format(java.util.Locale.US, "%.0f MB", mb);
    }
}
