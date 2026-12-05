package com.pavise.dashcam;

import android.content.Context;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Why recording refused to start, kept where the user can find it.
 *
 * The first version wrapped the service start in `catch (Throwable ignored)`, so a device
 * that refused the foreground service looked exactly like a device where the button did
 * nothing: no error on screen, no engine log, nothing. Every start failure now lands here,
 * is appended to a file, and is shown in the app and in Diagnostics.
 */
final class StartFailure {

    private static final String FILE = "start-errors.log";
    private static final Object LOCK = new Object();

    /** Most recent failure, for the main screen. */
    static volatile String last = "";

    private StartFailure() {}

    static void record(Context c, String what, Throwable t) {
        String msg = what + ": " + (t == null ? "unknown" : t.getClass().getSimpleName()
                + (t.getMessage() == null ? "" : " — " + t.getMessage()));
        last = msg;
        try {
            synchronized (LOCK) {
                File f = new File(c.getFilesDir(), FILE);
                // Keep it small: this is a note, not a journal.
                if (f.length() > 32 * 1024) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
                FileWriter w = new FileWriter(f, true);
                try {
                    String stamp = new SimpleDateFormat("dd MMM HH:mm:ss", Locale.US)
                            .format(new Date());
                    w.write(stamp + "  " + msg + "\n");
                } finally {
                    w.close();
                }
            }
        } catch (IOException ignored) {
        }
    }

    static void note(Context c, String what) {
        last = what;
        try {
            synchronized (LOCK) {
                File f = new File(c.getFilesDir(), FILE);
                // Keep it small: this is a note, not a journal.
                if (f.length() > 32 * 1024) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
                FileWriter w = new FileWriter(f, true);
                try {
                    String stamp = new SimpleDateFormat("dd MMM HH:mm:ss", Locale.US)
                            .format(new Date());
                    w.write(stamp + "  " + what + "\n");
                } finally {
                    w.close();
                }
            }
        } catch (IOException ignored) {
        }
    }

    static String text(Context c) {
        StringBuilder sb = new StringBuilder();
        if (!last.isEmpty()) {
            sb.append("Last start failure: ").append(last).append('\n');
        }
        try {
            File f = new File(c.getFilesDir(), FILE);
            if (f.isFile()) {
                java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(f));
                try {
                    String line;
                    int lines = 0;
                    java.util.List<String> keep = new java.util.ArrayList<>();
                    while ((line = r.readLine()) != null) {
                        keep.add(line);
                        if (keep.size() > 20) {
                            keep.remove(0);
                        }
                        lines++;
                    }
                    if (lines > 0) {
                        sb.append("--- start-errors.log (last ").append(keep.size())
                                .append(") ---\n");
                        for (String l : keep) {
                            sb.append(l).append('\n');
                        }
                    }
                } finally {
                    r.close();
                }
            }
        } catch (Throwable ignored) {
        }
        return sb.toString();
    }
}
