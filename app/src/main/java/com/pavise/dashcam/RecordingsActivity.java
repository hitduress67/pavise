package com.pavise.dashcam;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Typeface;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Browse, play, share and delete recordings — the part of a dashcam app people actually
 * use after something happened. Without it the files are only reachable through a file
 * manager, which is not a feature a normal person will find.
 */
public class RecordingsActivity extends Activity {

    private LinearLayout list;
    private TextView summary, empty;
    private File dir;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        dir = Storage.writeDir(this);
        setContentView(build());
        render();
    }

    private View build() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Ui.BG);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int m = Ui.dp(this, Ui.MARGIN);
        root.setPadding(m, Ui.dp(this, 22), m, Ui.dp(this, 24));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        TextView back = Ui.text(this, "‹ Back", 13f, Ui.DIM);
        back.setPadding(0, Ui.dp(this, 8), Ui.dp(this, 14), Ui.dp(this, 8));
        back.setOnClickListener(v -> finish());
        header.addView(back);

        TextView title = Ui.text(this, "Recordings", 20f, Ui.TEXT);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(title, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView refresh = Ui.text(this, "Refresh", 12f, Ui.ACCENT);
        refresh.setPadding(Ui.dp(this, 10), Ui.dp(this, 8), 0, Ui.dp(this, 8));
        refresh.setOnClickListener(v -> render());
        header.addView(refresh);
        root.addView(header);

        summary = Ui.text(this, "", 11f, Ui.DIM);
        summary.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 12));
        root.addView(summary);

        empty = Ui.text(this, "Nothing recorded yet.\n\nStart recording from the main screen and"
                + " the clips will appear here.", 12f, Ui.DIM);
        empty.setPadding(0, Ui.dp(this, 30), 0, 0);
        root.addView(empty);

        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        root.addView(list);

        scroll.addView(root);
        return scroll;
    }

    /** Recording files, newest first, ignoring in-flight `.part` files. */
    private List<File> clips() {
        List<File> out = new ArrayList<>();
        List<File> dirs = new ArrayList<>();
        dirs.add(dir);
        dirs.add(new File(dir, "Saved"));
        for (File d : dirs) {
            File[] files = d.listFiles();
            if (files == null) {
                continue;
            }
            for (File f : files) {
                String n = f.getName().toLowerCase(Locale.US);
                if (f.isFile() && n.endsWith(".mp4") && !n.endsWith(".part")) {
                    out.add(f);
                }
            }
        }
        out.sort(new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                return Long.compare(b.lastModified(), a.lastModified());
            }
        });
        return out;
    }

    private void render() {
        list.removeAllViews();
        List<File> files = clips();

        long total = 0;
        for (File f : files) {
            total += f.length();
        }
        long freeMb = 0;
        try {
            android.os.StatFs st = new android.os.StatFs(dir.getAbsolutePath());
            freeMb = st.getAvailableBytes() / (1024 * 1024);
        } catch (Throwable ignored) {
        }
        summary.setText(files.size() + (files.size() == 1 ? " clip · " : " clips · ")
                + human(total) + "  ·  " + freeMb + " MB free");
        empty.setVisibility(files.isEmpty() ? View.VISIBLE : View.GONE);

        for (File f : files) {
            list.addView(row(f));
        }
    }

    private View row(final File f) {
        LinearLayout card = Ui.card(this);

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        TextView when = Ui.text(this, when(f), 13f, Ui.TEXT);
        when.setTypeface(Typeface.DEFAULT_BOLD);
        top.addView(when, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        if (isProtected(f)) {
            TextView badge = Ui.text(this, "PROTECTED", 9f, Ui.ACCENT);
            badge.setTypeface(Typeface.DEFAULT_BOLD);
            badge.setPadding(Ui.dp(this, 7), Ui.dp(this, 3), Ui.dp(this, 7), Ui.dp(this, 3));
            badge.setBackground(Ui.round(Ui.ACCENT_DK, Ui.dp(this, 9)));
            top.addView(badge);
        }
        card.addView(top);

        TextView meta = Ui.text(this, human(f.length()) + "  ·  " + duration(f)
                + (f.getParentFile() != null && "Saved".equals(f.getParentFile().getName())
                    ? "  ·  saved" : ""), 11f, Ui.DIM);
        meta.setPadding(0, Ui.dp(this, 5), 0, 0);
        card.addView(meta);

        card.setOnClickListener(v -> actions(f));

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Ui.dp(this, 9);
        card.setLayoutParams(lp);
        return card;
    }

    private void actions(final File f) {
        final String[] options = new String[]{"Play", "Share", "Delete"};
        new AlertDialog.Builder(this)
                .setTitle(when(f))
                .setItems(options, (d, which) -> {
                    if (which == 0) {
                        startActivity(new Intent(this, PlayerActivity.class)
                                .setData(RecordingProvider.uriFor(f))
                                .putExtra(PlayerActivity.EXTRA_TITLE, when(f)));
                    } else if (which == 1) {
                        share(f);
                    } else {
                        confirmDelete(f);
                    }
                })
                .show();
    }

    private void share(File f) {
        try {
            Uri u = RecordingProvider.uriFor(f);
            Intent i = new Intent(Intent.ACTION_SEND);
            i.setType("video/mp4");
            i.putExtra(Intent.EXTRA_STREAM, u);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(i, "Share clip"));
        } catch (Throwable t) {
            Toast.makeText(this, "No app can share this", Toast.LENGTH_SHORT).show();
        }
    }

    private void confirmDelete(final File f) {
        new AlertDialog.Builder(this)
                .setTitle("Delete this clip?")
                .setMessage(when(f) + " — " + human(f.length()))
                .setPositiveButton("Delete", (d, w) -> {
                    if (f.delete()) {
                        Toast.makeText(this, "Deleted", Toast.LENGTH_SHORT).show();
                        render();
                    } else {
                        Toast.makeText(this, "Could not delete it", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    // --- helpers ----------------------------------------------------------

    private static boolean isProtected(File f) {
        return f.getName().contains("_lock");
    }

    /** `PAVISE_20261130_221500_back.mp4` -> "30 Nov, 22:15 · rear". */
    private static String when(File f) {
        String n = f.getName();
        try {
            int at = n.indexOf("PAVISE_");
            if (at >= 0 && n.length() >= at + 22) {
                String stamp = n.substring(at + 7, at + 22); // YYYYMMDD_HHMMSS
                Date d = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).parse(stamp);
                String tag = n.substring(at + 23);
                int dot = tag.lastIndexOf('.');
                if (dot > 0) tag = tag.substring(0, dot);
                String cam = tag.startsWith("back") ? "rear"
                        : tag.startsWith("front") ? "front" : tag;
                return new SimpleDateFormat("d MMM, HH:mm", Locale.US).format(d) + " · " + cam;
            }
        } catch (Throwable ignored) {
        }
        return new SimpleDateFormat("d MMM, HH:mm", Locale.US)
                .format(new Date(f.lastModified()));
    }

    private static String duration(File f) {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(f.getAbsolutePath());
            String ms = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (!TextUtils.isEmpty(ms)) {
                long s = Long.parseLong(ms) / 1000;
                return String.format(Locale.US, "%d:%02d", s / 60, s % 60);
            }
        } catch (Throwable ignored) {
        } finally {
            try {
                r.release();
            } catch (Throwable ignored) {
            }
        }
        return "—";
    }

    private static String human(long bytes) {
        if (bytes >= 1024L * 1024 * 1024) {
            return String.format(Locale.US, "%.1f GB", bytes / (1024.0 * 1024 * 1024));
        }
        if (bytes >= 1024L * 1024) {
            return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024));
        }
        return Math.max(1, bytes / 1024) + " kB";
    }

    @Override
    protected void onResume() {
        super.onResume();
        render();
    }
}
