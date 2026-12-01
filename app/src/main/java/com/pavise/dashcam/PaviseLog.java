package com.pavise.dashcam;

import android.content.Context;

import java.io.File;
import java.io.FileWriter;

/**
 * A few lines from the Java side that are worth keeping.
 *
 * The native engine writes `pavise.log`; this is the other half — what the UI observed, e.g.
 * whether the preview view actually showed a picture. Diagnostics shows both.
 */
final class PaviseLog {

    private static File file;
    private static final Object LOCK = new Object();

    private PaviseLog() {}

    static void init(Context c) {
        synchronized (LOCK) {
            file = new File(c.getFilesDir(), "ui.log");
            if (file.length() > 64 * 1024) {
                //noinspection ResultOfMethodCallIgnored
                file.delete();
            }
        }
    }

    static void note(String line) {
        synchronized (LOCK) {
            if (file == null) {
                return;
            }
            try {
                FileWriter w = new FileWriter(file, true);
                try {
                    String stamp = new java.text.SimpleDateFormat("dd MMM HH:mm:ss",
                            java.util.Locale.US).format(new java.util.Date());
                    w.write(stamp + "  " + line + "\n");
                } finally {
                    w.close();
                }
            } catch (Throwable ignored) {
            }
        }
    }

    static String tail(int maxChars) {
        File f;
        synchronized (LOCK) {
            f = file;
        }
        if (f == null || !f.isFile()) {
            return "(nothing yet)";
        }
        try {
            java.io.RandomAccessFile r = new java.io.RandomAccessFile(f, "r");
            try {
                long len = r.length();
                long from = Math.max(0, len - maxChars);
                r.seek(from);
                byte[] buf = new byte[(int) (len - from)];
                r.readFully(buf);
                return new String(buf, "UTF-8");
            } finally {
                r.close();
            }
        } catch (Throwable t) {
            return "(could not read: " + t + ")";
        }
    }
}
