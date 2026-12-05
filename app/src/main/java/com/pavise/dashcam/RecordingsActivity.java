package com.pavise.dashcam;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Bundle;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Browse, watch, share, export, rename and delete recordings.
 *
 * Every clip shows a frame from its own video, because a list of timestamps does not tell anyone
 * which file holds the thing that happened. Delete moves a clip to the Trash instead of removing
 * it on the spot — a dashcam clip deleted in a hurry is often the one that mattered — where it
 * stays restorable for 30 days. Export saves a copy into the gallery (Movies/Pavise), so the
 * clip survives uninstall; the loop keeps managing the original.
 */
public class RecordingsActivity extends Activity {

    private LinearLayout list;
    private TextView summary, empty, deleteAll, trashBtn, title;
    private File dir;
    /** Showing the Trash instead of the recordings list. */
    private boolean showingTrash;
    /** Clip waiting on the pre-Android-10 save picker (see onActivityResult). */
    private File pendingExport;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        dir = Storage.writeDir(this);
        View content = build();
        setContentView(content);
        // API 35+ enforces edge-to-edge: draw behind the bars, pad by the insets.
        Ui.edgeToEdge(this, content);
        render();
    }

    private View build() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Ui.BG);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int m = Ui.dp(this, Ui.MARGIN);
        root.setPadding(m, Ui.dp(this, 22), m, Ui.dp(this, 28));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        TextView back = Ui.text(this, "‹ Back", 13f, Ui.DIM);
        back.setPadding(0, Ui.dp(this, 8), Ui.dp(this, 14), Ui.dp(this, 8));
        back.setOnClickListener(v -> {
            if (showingTrash) {
                showingTrash = false;
                render();
            } else {
                finish();
            }
        });
        header.addView(back);

        title = Ui.text(this, "Recordings", 20f, Ui.TEXT);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(title, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        trashBtn = Ui.text(this, "Trash", 12f, Ui.DIM);
        trashBtn.setPadding(Ui.dp(this, 10), Ui.dp(this, 8), Ui.dp(this, 10), Ui.dp(this, 8));
        trashBtn.setOnClickListener(v -> {
            showingTrash = true;
            render();
        });
        header.addView(trashBtn);

        deleteAll = Ui.text(this, "Trash all", 12f, Ui.AMBER);
        deleteAll.setPadding(Ui.dp(this, 10), Ui.dp(this, 8), 0, Ui.dp(this, 8));
        deleteAll.setOnClickListener(v -> {
            if (showingTrash) {
                confirmEmptyTrash();
            } else {
                confirmDeleteAll();
            }
        });
        header.addView(deleteAll);
        root.addView(header);

        summary = Ui.text(this, "", 11f, Ui.DIM);
        summary.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 12));
        root.addView(summary);

        empty = Ui.text(this, "Nothing recorded yet.\n\nStart recording from the main screen and "
                + "the clips will appear here, newest first.", 12f, Ui.DIM);
        empty.setPadding(0, Ui.dp(this, 30), 0, 0);
        empty.setVisibility(View.GONE);
        root.addView(empty);

        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        root.addView(list);

        scroll.addView(root);
        return scroll;
    }

    /** Recording files, newest first, ignoring in-flight `.part` files. */
    private List<File> clips() {
        if (showingTrash) {
            return Trash.list(this);
        }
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
        out.sort(new java.util.Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                return Long.compare(b.lastModified(), a.lastModified());
            }
        });
        return out;
    }

    private void render() {
        // Deleted clips older than 30 days leave the Trash whenever the
        // list renders, so the folder stays bounded without a service.
        Trash.purgeOld(this);
        list.removeAllViews();
        List<File> files = clips();

        long total = 0;
        for (File f : files) {
            total += f.length();
        }
        if (showingTrash) {
            title.setText("Trash");
            trashBtn.setVisibility(View.GONE);
            deleteAll.setText("Empty trash");
            summary.setText(files.size() + (files.size() == 1 ? " clip in Trash · " : " clips in Trash · ")
                    + human(total) + "  ·  deleted clips are kept "
                    + Trash.KEEP_DAYS + " days");
            empty.setText("Trash is empty.\n\nDeleted clips stay here for "
                    + Trash.KEEP_DAYS + " days, so you can change your mind.");
        } else {
            title.setText("Recordings");
            int trashed = Trash.list(this).size();
            trashBtn.setVisibility(View.VISIBLE);
            trashBtn.setText(trashed > 0 ? "Trash (" + trashed + ")" : "Trash");
            deleteAll.setText("Trash all");
            long freeMb = 0;
            try {
                android.os.StatFs st = new android.os.StatFs(dir.getAbsolutePath());
                freeMb = st.getAvailableBytes() / (1024 * 1024);
            } catch (Throwable ignored) {
            }
            summary.setText(files.size() + (files.size() == 1 ? " clip · " : " clips · ")
                    + human(total) + "  ·  " + freeMb + " MB free");
            empty.setText("Nothing recorded yet.\n\nStart recording from the main screen and "
                    + "the clips will appear here, newest first.");
        }
        empty.setVisibility(files.isEmpty() ? View.VISIBLE : View.GONE);
        deleteAll.setVisibility(files.isEmpty() ? View.GONE : View.VISIBLE);

        for (File f : files) {
            list.addView(row(f));
        }
    }

    private View row(final File f) {
        LinearLayout card = Ui.card(this);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Ui.dp(this, 9);
        card.setLayoutParams(lp);

        LinearLayout across = new LinearLayout(this);
        across.setOrientation(LinearLayout.HORIZONTAL);
        across.setGravity(Gravity.CENTER_VERTICAL);

        ImageView thumb = new ImageView(this);
        thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
        thumb.setBackgroundColor(Ui.SURF2);
        Bitmap frame = null;
        try {
            frame = Thumbs.get(this, f);
        } catch (Throwable ignored) {
        }
        if (frame != null) {
            thumb.setImageBitmap(frame);
        }
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(Ui.dp(this, 96),
                Ui.dp(this, 54));
        tlp.rightMargin = Ui.dp(this, 12);
        across.addView(thumb, tlp);

        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView when = Ui.text(this, when(f), 13f, Ui.TEXT);
        when.setTypeface(Typeface.DEFAULT_BOLD);
        titleRow.addView(when, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        if (isProtected(f)) {
            TextView badge = Ui.text(this, "KEPT", 8f, 0xFFFFFFFF);  // white on ACCENT_DK is 8.03:1; ACCENT text on ACCENT_DK was tone-on-tone. No Color import in this file — keep it that way.
            badge.setTypeface(Typeface.DEFAULT_BOLD);
            badge.setPadding(Ui.dp(this, 6), Ui.dp(this, 2), Ui.dp(this, 6), Ui.dp(this, 2));
            badge.setBackground(Ui.round(Ui.ACCENT_DK, Ui.dp(this, 8)));
            titleRow.addView(badge);
        }
        right.addView(titleRow);

        TextView meta = Ui.text(this, human(f.length()) + "  ·  " + duration(f)
                + (f.getParentFile() != null && "Saved".equals(f.getParentFile().getName())
                ? "  ·  saved copy" : ""), 11f, Ui.DIM);
        meta.setPadding(0, Ui.dp(this, 3), 0, Ui.dp(this, 4));
        right.addView(meta);

        across.addView(right, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(across);

        // The buttons get their own row: squeezed beside a thumbnail on a narrow phone the word
        // "Delete" wraps to one letter per line. Export and Rename get a second row of their
        // own: five buttons in one row does not fit a 360dp phone.
        if (showingTrash) {
            LinearLayout buttons = new LinearLayout(this);
            buttons.setOrientation(LinearLayout.HORIZONTAL);
            buttons.setGravity(Gravity.END);
            buttons.setPadding(0, Ui.dp(this, 6), 0, 0);
            buttons.addView(smallButton("Restore", Ui.ACCENT, v -> restore(f)));
            buttons.addView(smallButton("Delete", Ui.AMBER, v -> confirmDeleteForever(f)));
            card.addView(buttons);
        } else {
            LinearLayout buttons = new LinearLayout(this);
            buttons.setOrientation(LinearLayout.HORIZONTAL);
            buttons.setGravity(Gravity.END);
            buttons.setPadding(0, Ui.dp(this, 6), 0, 0);
            buttons.addView(smallButton("Play", Ui.ACCENT, v -> play(f)));
            buttons.addView(smallButton("Share", Ui.DIM, v -> share(f)));
            buttons.addView(smallButton("Delete", Ui.AMBER, v -> confirmDelete(f)));
            card.addView(buttons);
            LinearLayout more = new LinearLayout(this);
            more.setOrientation(LinearLayout.HORIZONTAL);
            more.setGravity(Gravity.END);
            more.setPadding(0, Ui.dp(this, 6), 0, 0);
            more.addView(smallButton("Export", Ui.DIM, v -> exportClip(f)));
            more.addView(smallButton("Rename", Ui.DIM, v -> renameClip(f)));
            card.addView(more);
        }
        card.setOnClickListener(v -> play(f));
        return card;
    }

    private TextView smallButton(String label, int color, View.OnClickListener onClick) {
        TextView t = Ui.text(this, label, 11f, color);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setSingleLine(true);
        t.setPadding(Ui.dp(this, 14), Ui.dp(this, 14), Ui.dp(this, 14), Ui.dp(this, 14));
        t.setMinimumHeight(Ui.dp(this, 48));
        t.setBackground(Ui.round(Ui.SURF2, Ui.dp(this, 11), Ui.STROKE, Math.max(1, Ui.dp(this, 0.7f))));
        t.setOnClickListener(onClick);
        return t;
    }

    private void play(File f) {
        try {
            // Hand the player the whole list, newest first, so it can step
            // to the previous/next clip instead of playing one file blind.
            List<File> files = clips();
            String[] paths = new String[files.size()];
            String[] titles = new String[files.size()];
            int at = 0;
            for (int i = 0; i < files.size(); i++) {
                paths[i] = files.get(i).getAbsolutePath();
                titles[i] = when(files.get(i));
                if (files.get(i).equals(f)) at = i;
            }
            startActivity(new Intent(this, PlayerActivity.class)
                    .setData(RecordingProvider.uriFor(f))
                    .putExtra(PlayerActivity.EXTRA_TITLE, when(f))
                    .putExtra(PlayerActivity.EXTRA_CLIPS, paths)
                    .putExtra(PlayerActivity.EXTRA_TITLES, titles)
                    .putExtra(PlayerActivity.EXTRA_INDEX, at));
        } catch (Throwable t) {
            Toast.makeText(this, "Cannot open this clip", Toast.LENGTH_SHORT).show();
        }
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

    private void exportClip(File f) {
        pendingExport = f;
        if (!GalleryExport.startExport(this, f)) {
            pendingExport = null;
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == GalleryExport.REQUEST_EXPORT && pendingExport != null) {
            GalleryExport.onActivityResult(this, pendingExport, requestCode, resultCode, data);
            pendingExport = null;
        }
    }

    /** Rename a clip, keeping the .mp4 and the kept state. */
    private void renameClip(final File f) {
        String name = f.getName();
        final boolean kept = isProtected(f);
        String base = name.endsWith(".mp4") ? name.substring(0, name.length() - 4) : name;
        if (kept) {
            base = base.replace("_lock", "");
        }
        final EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT);
        // One line: a wrapping field grows the dialog, and on a small
        // screen with the keyboard up the confirm button can end up
        // below the fold. A file name has no business wrapping.
        input.setSingleLine(true);
        input.setText(base);
        input.setSelection(base.length());
        input.setPadding(Ui.dp(this, 16), Ui.dp(this, 12), Ui.dp(this, 16), Ui.dp(this, 12));
        new AlertDialog.Builder(this)
                .setTitle("Rename this clip")
                .setMessage(kept
                        ? "A kept clip stays kept — the loop will still not delete it."
                        : null)
                .setView(input)
                .setPositiveButton("Rename clip", (d, w) -> {
                    String typed = input.getText().toString().trim();
                    if (typed.toLowerCase(Locale.US).endsWith(".mp4")) {
                        typed = typed.substring(0, typed.length() - 4);
                    }
                    if (typed.isEmpty() || typed.contains("/") || typed.contains("\\")
                            || ".".equals(typed) || "..".equals(typed)) {
                        Toast.makeText(this, "That is not a usable name",
                                Toast.LENGTH_SHORT).show();
                        return;
                    }
                    if (kept && !typed.contains("_lock")) {
                        typed += "_lock";
                    }
                    File target = new File(f.getParentFile(), typed + ".mp4");
                    if (target.equals(f)) {
                        return;
                    }
                    if (target.exists()) {
                        Toast.makeText(this, "A clip with that name already exists",
                                Toast.LENGTH_SHORT).show();
                        return;
                    }
                    Thumbs.forget(this, f);
                    if (f.renameTo(target)) {
                        android.util.Log.i("Pavise", "renamed " + f.getName()
                                + " to " + target.getName());
                        Toast.makeText(this, "Renamed", Toast.LENGTH_SHORT).show();
                    } else {
                        Toast.makeText(this, "Could not rename it", Toast.LENGTH_SHORT).show();
                    }
                    render();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void restore(File f) {
        File back = Trash.restore(this, f);
        if (back != null) {
            Toast.makeText(this, "Restored", Toast.LENGTH_SHORT).show();
        } else {
            Toast.makeText(this, "Could not restore it", Toast.LENGTH_SHORT).show();
        }
        render();
    }

    private void confirmDelete(final File f) {
        new AlertDialog.Builder(this)
                .setTitle("Move this clip to Trash?")
                .setMessage(when(f) + " — " + human(f.length())
                        + (isProtected(f) ? "\n\nThis clip is marked as kept." : "")
                        + "\n\nIt stays restorable for " + Trash.KEEP_DAYS + " days.")
                .setPositiveButton("Move to Trash", (d, w) -> {
                    Thumbs.forget(this, f);
                    if (Trash.trash(this, f) != null) {
                        Toast.makeText(this, "Moved to Trash", Toast.LENGTH_SHORT).show();
                    } else {
                        Toast.makeText(this, "Could not move it", Toast.LENGTH_SHORT).show();
                    }
                    render();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void confirmDeleteForever(final File f) {
        new AlertDialog.Builder(this)
                .setTitle("Delete this clip for good?")
                .setMessage(when(f) + " — " + human(f.length())
                        + "\n\nIt cannot be restored.")
                .setPositiveButton("Delete forever", (d, w) -> {
                    Thumbs.forget(this, f);
                    if (Trash.deleteForever(f)) {
                        Toast.makeText(this, "Deleted", Toast.LENGTH_SHORT).show();
                    } else {
                        Toast.makeText(this, "Could not delete it", Toast.LENGTH_SHORT).show();
                    }
                    render();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void confirmEmptyTrash() {
        List<File> files = Trash.list(this);
        if (files.isEmpty()) {
            return;
        }
        long bytes = 0;
        for (File f : files) {
            bytes += f.length();
        }
        new AlertDialog.Builder(this)
                .setTitle("Empty the Trash?")
                .setMessage(files.size() + (files.size() == 1 ? " clip" : " clips")
                        + " (" + human(bytes) + ") will be deleted for good.")
                .setPositiveButton("Empty Trash", (d, w) -> {
                    int gone = Trash.empty(this);
                    Toast.makeText(this, "Deleted " + gone + (gone == 1 ? " clip" : " clips"),
                            Toast.LENGTH_SHORT).show();
                    render();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void confirmDeleteAll() {
        List<File> files = clips();
        final List<File> targets = new ArrayList<>();
        int kept = 0;
        long bytes = 0;
        for (File f : files) {
            if (isProtected(f)) {
                kept++;
            } else {
                targets.add(f);
                bytes += f.length();
            }
        }
        if (targets.isEmpty()) {
            new AlertDialog.Builder(this)
                    .setTitle("Nothing to move")
                    .setMessage("Every clip is marked as kept.")
                    .setPositiveButton("OK", null)
                    .show();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Move " + targets.size()
                        + (targets.size() == 1 ? " clip" : " clips") + " to Trash?")
                .setMessage(human(bytes) + " will move to the Trash, restorable for "
                        + Trash.KEEP_DAYS + " days."
                        + (kept > 0 ? "\n\n" + kept + " kept clip"
                        + (kept == 1 ? " is" : "s are") + " left alone." : ""))
                .setPositiveButton("Move to Trash", (d, w) -> {
                    int gone = 0;
                    for (File f : targets) {
                        Thumbs.forget(this, f);
                        if (Trash.trash(this, f) != null) {
                            gone++;
                        }
                    }
                    Toast.makeText(this, "Moved " + gone + (gone == 1 ? " clip" : " clips")
                            + " to Trash", Toast.LENGTH_SHORT).show();
                    render();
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
