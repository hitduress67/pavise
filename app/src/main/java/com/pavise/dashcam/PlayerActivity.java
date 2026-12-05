package com.pavise.dashcam;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.VideoView;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Plays one recorded clip inside the app.
 *
 * RecordingProvider hands out a content:// URI, so this needs no file access and no
 * storage permission — the same URI is what Share hands to other apps.
 *
 * The controls are built here instead of the stock MediaController: a seek bar with
 * current/total time, play/pause, fullscreen, and previous/next clip, all in the
 * app's own palette. The player also pauses when it loses the foreground — the
 * old version kept decoding (and playing sound) after the user left it.
 */
public class PlayerActivity extends Activity {

    public static final String EXTRA_TITLE = "title";
    /** Absolute paths of the clips to step through, newest first. */
    public static final String EXTRA_CLIPS = "clips";
    /** Display titles, one per clip in EXTRA_CLIPS. */
    public static final String EXTRA_TITLES = "titles";
    /** Index into EXTRA_CLIPS of the clip to open. */
    public static final String EXTRA_INDEX = "index";

    private VideoView video;
    private FrameLayout videoBox;
    private LinearLayout root;
    private SeekBar seek;
    private TextView timeCur, timeTotal, playBtn, titleView, keepBtn, exportBtn;
    private TextView prevBtn, nextBtn, fsBtn;
    private LinearLayout header, controlsRow, navRow;
    private final Handler ui = new Handler(Looper.getMainLooper());
    /** Width / height of the clip being played; 16:9 until onPrepared says otherwise. */
    private float videoAspect = 16f / 9f;

    /** Clips to step through; a single entry when opened from outside the list. */
    private final List<File> clipFiles = new ArrayList<>();
    private final List<String> clipTitles = new ArrayList<>();
    private Uri singleUri;
    private int index;
    private boolean wasPlaying;
    private boolean userSeeking;
    private boolean fullscreen;
    private boolean controlsVisible = true;
    /** Clip waiting on the pre-Android-10 save picker (see onActivityResult). */
    private File pendingExport;
    /** The first load keeps the restored position; later loads start at 0. */
    private boolean firstLoad = true;
    /** Set by loadClip before setVideoURI; read when the player is prepared. */
    private boolean pendingAutoplay;
    private int pendingSeek;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (b != null) {
            index = b.getInt(EXTRA_INDEX, 0);
            fullscreen = b.getBoolean("fullscreen", false);
            pendingSeek = b.getInt("pos", 0);
            pendingAutoplay = b.getBoolean("playing", false);
        } else {
            index = getIntent().getIntExtra(EXTRA_INDEX, 0);
            pendingAutoplay = true;   // first open plays, as before
        }

        String[] paths = getIntent().getStringArrayExtra(EXTRA_CLIPS);
        String[] titles = getIntent().getStringArrayExtra(EXTRA_TITLES);
        if (paths != null && paths.length > 0) {
            for (int i = 0; i < paths.length; i++) {
                clipFiles.add(new File(paths[i]));
                clipTitles.add(titles != null && i < titles.length && titles[i] != null
                        ? titles[i] : new File(paths[i]).getName());
            }
            if (index < 0 || index >= clipFiles.size()) index = 0;
        } else {
            singleUri = getIntent().getData();
        }

        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF000000);
        int m = Ui.dp(this, Ui.MARGIN);
        root.setPadding(m, Ui.dp(this, 18), m, Ui.dp(this, 18));

        header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        TextView back = Ui.text(this, "‹ Back", 13f, Ui.DIM);
        back.setPadding(0, Ui.dp(this, 8), Ui.dp(this, 14), Ui.dp(this, 8));
        back.setOnClickListener(v -> finish());
        header.addView(back);

        titleView = Ui.text(this, currentTitle(), 15f, Ui.TEXT);
        titleView.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        // A filename is long; without this it wraps to two lines, the header
        // grows, and the video is pushed down.
        titleView.setSingleLine(true);
        titleView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        header.addView(titleView, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView share = actionButton("Share");
        share.setOnClickListener(v -> shareCurrent());
        header.addView(share);

        exportBtn = actionButton("Export");
        exportBtn.setOnClickListener(v -> {
            File f = currentFile();
            if (f == null) return;
            pendingExport = f;
            if (!GalleryExport.startExport(this, f)) {
                pendingExport = null;
            }
        });
        header.addView(exportBtn);

        keepBtn = actionButton("Keep");
        keepBtn.setOnClickListener(v -> toggleKeep());
        header.addView(keepBtn);

        TextView del = actionButton("Delete");
        del.setTextColor(Ui.AMBER);
        del.setOnClickListener(v -> confirmDelete());
        header.addView(del);
        root.addView(header);

        // The video lives in a box sized to the clip (see sizeVideoBox).
        // Before the fix the VideoView itself took the whole space between
        // the header and the controls with a weight, measured itself to the
        // 16:9 video, and left ~490dp of black void below a 211dp strip —
        // and "Full screen" only hid the buttons without enlarging the
        // picture at all.
        videoBox = new FrameLayout(this);
        LinearLayout.LayoutParams vblp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        vblp.topMargin = Ui.dp(this, 12);
        videoBox.setLayoutParams(vblp);
        root.addView(videoBox);

        video = new VideoView(this);
        // The VideoView measures itself to the video aspect inside the box,
        // so in fullscreen — where the box fills the screen — the picture
        // stays centred at the largest size that fits.
        // A clip must not let the screen sleep halfway through it.
        video.setKeepScreenOn(true);
        video.setOnClickListener(v -> onVideoTap());
        FrameLayout.LayoutParams fvlp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
        fvlp.gravity = Gravity.CENTER;
        video.setLayoutParams(fvlp);
        videoBox.addView(video);

        controlsRow = new LinearLayout(this);
        controlsRow.setOrientation(LinearLayout.HORIZONTAL);
        controlsRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        clp.topMargin = Ui.dp(this, 10);
        root.addView(controlsRow, clp);

        playBtn = Ui.text(this, "Pause", 13f, Ui.TEXT);
        playBtn.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        playBtn.setPadding(Ui.dp(this, 6), Ui.dp(this, 10), Ui.dp(this, 12), Ui.dp(this, 10));
        playBtn.setOnClickListener(v -> togglePlay());
        controlsRow.addView(playBtn);

        timeCur = Ui.mono(this, "0:00", 12f);
        controlsRow.addView(timeCur);

        seek = new SeekBar(this);
        seek.setProgressTintList(ColorStateList.valueOf(Ui.ACCENT));
        seek.setProgressBackgroundTintList(ColorStateList.valueOf(Ui.STROKE));
        seek.setThumbTintList(ColorStateList.valueOf(Ui.ACCENT));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        slp.leftMargin = Ui.dp(this, 10);
        slp.rightMargin = Ui.dp(this, 10);
        controlsRow.addView(seek, slp);
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int progress, boolean fromUser) {
                if (fromUser) timeCur.setText(fmt(progress));
            }

            @Override
            public void onStartTrackingTouch(SeekBar s) {
                userSeeking = true;
            }

            @Override
            public void onStopTrackingTouch(SeekBar s) {
                userSeeking = false;
                if (video != null) video.seekTo(s.getProgress());
            }
        });

        timeTotal = Ui.mono(this, "0:00", 12f);
        controlsRow.addView(timeTotal);

        navRow = new LinearLayout(this);
        navRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        nlp.topMargin = Ui.dp(this, 6);
        root.addView(navRow, nlp);
        prevBtn = navButton("‹ Prev", () -> step(-1));
        navRow.addView(prevBtn, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        fsBtn = navButton(fullscreen ? "Exit full screen" : "Full screen",
                () -> setFullscreen(!fullscreen));
        navRow.addView(fsBtn, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        nextBtn = navButton("Next ›", () -> step(1));
        navRow.addView(nextBtn, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        setContentView(root);
        // API 35+ enforces edge-to-edge: draw behind the bars, pad by the insets.
        Ui.edgeToEdge(this, root);
        // The box is sized from the measured chrome (see sizeVideoBox), so it
        // is re-fit after every layout — first open, rotation, and entering
        // or leaving fullscreen.
        root.addOnLayoutChangeListener((v, left, top, right, bottom, ol, ot, orr, ob) -> sizeVideoBox());
        videoBox.post(this::sizeVideoBox);

        video.setOnPreparedListener(mp -> {
            if (mp.getVideoWidth() > 0 && mp.getVideoHeight() > 0) {
                videoAspect = (float) mp.getVideoWidth() / mp.getVideoHeight();
            }
            seek.setMax(mp.getDuration());
            timeTotal.setText(fmt(mp.getDuration()));
            if (pendingSeek > 0 && pendingSeek < mp.getDuration()) {
                video.seekTo(pendingSeek);
            }
            pendingSeek = 0;
            if (pendingAutoplay) {
                video.start();
            }
            pendingAutoplay = false;
            syncPlayButton();
            ui.post(progressTick);
            sizeVideoBox();
        });
        video.setOnCompletionListener(mp -> {
            // A dashcam is reviewed clip by clip: step on when there is a
            // next one, otherwise stop at the end with the controls showing.
            if (step(1)) return;
            playBtn.setText("Play");
            showChrome(true);
        });
        video.setOnErrorListener((mp, what, extra) -> {
            Toast.makeText(this, "This clip cannot be played", Toast.LENGTH_LONG).show();
            return true;
        });

        if (clipFiles.isEmpty() && singleUri == null) {
            Toast.makeText(this, "No clip to play", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        loadClip(index, pendingAutoplay);
        if (fullscreen) setFullscreen(true);
        // Opened while the phone is already landscape and the clip will play:
        // use the screen instead of the 361x203 strip (see
        // onConfigurationChanged). A paused open keeps the chrome, so Share /
        // Keep / Delete stay one tap away.
        else if (pendingAutoplay
                && getResources().getConfiguration().orientation
                        == Configuration.ORIENTATION_LANDSCAPE) {
            setFullscreen(true);
        }
    }

    @Override
    public void onBackPressed() {
        // Back exits fullscreen first; otherwise the gesture finishes the
        // player as usual. (The dispatcher API lives in AndroidX, which
        // this repo does not use, so the classic override is the option.)
        if (fullscreen) {
            setFullscreen(false);
            return;
        }
        super.onBackPressed();
    }

    private TextView actionButton(String label) {
        TextView t = Ui.text(this, label, 11f, Ui.DIM);
        t.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        t.setPadding(Ui.dp(this, 10), Ui.dp(this, 10), Ui.dp(this, 10), Ui.dp(this, 10));
        t.setMinimumHeight(Ui.dp(this, 48));
        return t;
    }

    private TextView navButton(String label, Runnable onClick) {
        TextView t = Ui.text(this, label, 12f, Ui.DIM);
        t.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, Ui.dp(this, 12), 0, Ui.dp(this, 12));
        t.setMinimumHeight(Ui.dp(this, 48));
        t.setOnClickListener(v -> onClick.run());
        return t;
    }

    private String currentTitle() {
        if (!clipTitles.isEmpty() && index >= 0 && index < clipTitles.size()) {
            return clipTitles.get(index);
        }
        String t = getIntent().getStringExtra(EXTRA_TITLE);
        return t == null ? "Recording" : t;
    }

    private File currentFile() {
        if (!clipFiles.isEmpty() && index >= 0 && index < clipFiles.size()) {
            return clipFiles.get(index);
        }
        return null;
    }

    private Uri currentUri() {
        File f = currentFile();
        if (f != null) {
            try {
                return RecordingProvider.uriFor(f);
            } catch (Throwable ignored) {
                return null;
            }
        }
        return singleUri;
    }

    /** Open clip i (autoplay when asked) and update the chrome around it. */
    private void loadClip(int i, boolean autoplay) {
        if (clipFiles.isEmpty()) {
            try {
                video.setVideoURI(singleUri);
            } catch (Throwable t) {
                Toast.makeText(this, "Playback failed: " + t, Toast.LENGTH_LONG).show();
            }
            return;
        }
        index = i;
        pendingAutoplay = autoplay;
        if (!firstLoad) pendingSeek = 0;
        firstLoad = false;
        seek.setProgress(0);
        timeCur.setText("0:00");
        timeTotal.setText("—");
        titleView.setText(currentTitle());
        syncKeepButton();
        syncNav();
        try {
            video.setVideoURI(currentUri());
        } catch (Throwable t) {
            Toast.makeText(this, "Playback failed: " + t, Toast.LENGTH_LONG).show();
        }
    }

    /** Dim the step buttons when there is nowhere to step to. */
    private void syncNav() {
        if (prevBtn == null || nextBtn == null) return;
        boolean multi = clipFiles.size() > 1;
        prevBtn.setAlpha(multi && index > 0 ? 1f : 0.4f);
        nextBtn.setAlpha(multi && index < clipFiles.size() - 1 ? 1f : 0.4f);
    }

    /** Step to the previous/next clip. Returns false when there is none. */
    private boolean step(int delta) {
        if (clipFiles.size() < 2) return false;
        int next = index + delta;
        if (next < 0 || next >= clipFiles.size()) return false;
        loadClip(next, true);
        return true;
    }

    private void togglePlay() {
        if (video.isPlaying()) {
            video.pause();
        } else {
            video.start();
        }
        syncPlayButton();
        ui.post(progressTick);
        armHideChrome();
    }

    private void syncPlayButton() {
        playBtn.setText(video != null && video.isPlaying() ? "Pause" : "Play");
    }

    private void onVideoTap() {
        if (fullscreen) {
            setFullscreen(false);
            return;
        }
        showChrome(!controlsVisible);
    }

    private void showChrome(boolean show) {
        controlsVisible = show;
        int v = show ? View.VISIBLE : View.GONE;
        header.setVisibility(v);
        controlsRow.setVisibility(v);
        navRow.setVisibility(v);
        if (show) armHideChrome();
        else ui.removeCallbacks(hideChrome);
    }

    private final Runnable hideChrome = () -> showChrome(false);

    private void armHideChrome() {
        ui.removeCallbacks(hideChrome);
        if (video != null && video.isPlaying()) {
            ui.postDelayed(hideChrome, 3000);
        }
    }

    // Last box size sizeVideoBox applied; the layout-change listener calls
    // it after every layout, so it must be a no-op unless the size or the
    // mode actually changed, or the layout would loop.
    private int lastVideoBoxW = -1, lastVideoBoxH = -1;
    private boolean lastVideoBoxFs;

    /**
     * Size the video box to the clip, centred, in both modes.
     *
     * <p>Normal mode: the box is exactly the video size for the space the
     * chrome leaves, so the controls sit directly under the picture instead
     * of half a screen of black below a small strip. Fullscreen: the box
     * takes the whole remaining space and the VideoView centres itself
     * inside it at the largest size that fits.
     */
    private void sizeVideoBox() {
        if (videoBox == null || root == null) return;
        int availW = root.getWidth() - root.getPaddingLeft() - root.getPaddingRight();
        int availH = root.getHeight() - root.getPaddingTop() - root.getPaddingBottom();
        if (availW <= 0 || availH <= 0) return;
        if (!fullscreen) {
            availH -= header.getHeight() + controlsRow.getHeight() + navRow.getHeight()
                    + Ui.dp(this, 12) + Ui.dp(this, 10) + Ui.dp(this, 6);
        }
        if (availH <= 0) return;
        float a = videoAspect > 0 ? videoAspect : 16f / 9f;
        int vw, vh;
        if (fullscreen) {
            vw = availW;
            vh = availH;
        } else {
            vw = Math.min(availW, Math.round(availH * a));
            vh = Math.round(vw / a);
        }
        if (vw == lastVideoBoxW && vh == lastVideoBoxH && fullscreen == lastVideoBoxFs) return;
        lastVideoBoxW = vw;
        lastVideoBoxH = vh;
        lastVideoBoxFs = fullscreen;
        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) videoBox.getLayoutParams();
        lp.topMargin = fullscreen ? 0 : Ui.dp(this, 12);
        if (fullscreen) {
            lp.width = LinearLayout.LayoutParams.MATCH_PARENT;
            lp.height = 0;
            lp.weight = 1f;
            lp.gravity = Gravity.NO_GRAVITY;
        } else {
            lp.width = vw;
            lp.height = vh;
            lp.weight = 0;
            lp.gravity = Gravity.CENTER_HORIZONTAL;
        }
        videoBox.setLayoutParams(lp);
    }

    private void setFullscreen(boolean on) {
        fullscreen = on;
        showChrome(!on);
        if (fsBtn != null) fsBtn.setText(on ? "Exit full screen" : "Full screen");
        // A 16:9 clip on a portrait phone is a strip whatever the chrome
        // does; fullscreen has to mean turning the phone. Requesting
        // sensor-landscape rotates the activity (configChanges: no
        // recreation, playback continues at the same position) and the video
        // then fills the wide screen. Leaving fullscreen hands orientation
        // back to the sensor.
        setRequestedOrientation(on
                ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                : ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowInsetsController ic = getWindow().getInsetsController();
            if (ic != null) {
                if (on) {
                    ic.hide(WindowInsets.Type.statusBars()
                            | WindowInsets.Type.navigationBars());
                } else {
                    ic.show(WindowInsets.Type.statusBars()
                            | WindowInsets.Type.navigationBars());
                }
            }
        }
        sizeVideoBox();
    }

    private final Runnable progressTick = new Runnable() {
        @Override
        public void run() {
            if (video == null || !video.isPlaying()) return;
            if (!userSeeking) {
                int pos = video.getCurrentPosition();
                seek.setProgress(pos);
                timeCur.setText(fmt(pos));
            }
            syncPlayButton();
            ui.postDelayed(this, 500);
        }
    };

    private void shareCurrent() {
        Uri u = currentUri();
        if (u == null) return;
        try {
            Intent i = new Intent(Intent.ACTION_SEND);
            i.setType("video/mp4");
            i.putExtra(Intent.EXTRA_STREAM, u);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(i, "Share clip"));
        } catch (Throwable t) {
            Toast.makeText(this, "No app can share this", Toast.LENGTH_SHORT).show();
        }
    }

    private void syncKeepButton() {
        if (keepBtn == null) return;
        File f = currentFile();
        if (f == null) {
            keepBtn.setVisibility(View.GONE);
            // No file in the list means the player was opened on a single
            // URI from outside: nothing to export either.
            if (exportBtn != null) exportBtn.setVisibility(View.GONE);
            return;
        }
        keepBtn.setVisibility(View.VISIBLE);
        if (exportBtn != null) exportBtn.setVisibility(View.VISIBLE);
        boolean kept = f.getName().contains("_lock");
        keepBtn.setText(kept ? "Kept" : "Keep");
        keepBtn.setTextColor(kept ? Ui.ACCENT : Ui.DIM);
    }

    /**
     * Keep / unkeep a finished clip: rename it the way the engine's own
     * lock does (`...mp4` -> `..._lock.mp4`), which the retention sweep
     * skips. There is no JNI for a finished file — nativeProtectCurrent
     * only covers the segment being written right now.
     */
    private void toggleKeep() {
        File f = currentFile();
        if (f == null) return;
        boolean kept = f.getName().contains("_lock");
        String name = f.getName();
        String targetName = kept ? name.replace("_lock", "")
                : name.replace(".mp4", "_lock.mp4");
        File target = new File(f.getParentFile(), targetName);
        Thumbs.forget(this, f);
        if (f.renameTo(target)) {
            clipFiles.set(index, target);
            Toast.makeText(this, kept ? "No longer kept — the loop can delete it"
                    : "Kept — the loop will not delete it", Toast.LENGTH_SHORT).show();
        } else {
            Toast.makeText(this, "Could not change this clip", Toast.LENGTH_SHORT).show();
        }
        syncKeepButton();
    }

    private void confirmDelete() {
        final File f = currentFile();
        if (f == null) return;
        new AlertDialog.Builder(this)
                .setTitle("Move this clip to Trash?")
                .setMessage(currentTitle() + " — " + fmtSize(f.length())
                        + (f.getName().contains("_lock")
                        ? "\n\nThis clip is marked as kept." : "")
                        + "\n\nIt stays restorable for " + Trash.KEEP_DAYS + " days.")
                .setPositiveButton("Move to Trash", (d, w) -> deleteCurrent())
                .setNegativeButton("Cancel", null)
                .show();
    }

    private static String fmtSize(long bytes) {
        if (bytes >= 1024L * 1024) {
            return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024));
        }
        return Math.max(1, bytes / 1024) + " kB";
    }

    private void deleteCurrent() {
        File f = currentFile();
        if (f == null) return;
        Thumbs.forget(this, f);
        if (Trash.trash(this, f) == null) {
            Toast.makeText(this, "Could not move it", Toast.LENGTH_SHORT).show();
            return;
        }
        clipFiles.remove(index);
        clipTitles.remove(index);
        Toast.makeText(this, "Moved to Trash", Toast.LENGTH_SHORT).show();
        if (clipFiles.isEmpty()) {
            finish();
            return;
        }
        if (index >= clipFiles.size()) index = clipFiles.size() - 1;
        loadClip(index, true);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == GalleryExport.REQUEST_EXPORT && pendingExport != null) {
            GalleryExport.onActivityResult(this, pendingExport, requestCode, resultCode, data);
            pendingExport = null;
        }
    }

    private static String fmt(long ms) {
        long s = ms / 1000;
        if (s >= 3600) {
            return String.format(Locale.US, "%d:%02d:%02d",
                    s / 3600, (s % 3600) / 60, s % 60);
        }
        return String.format(Locale.US, "%d:%02d", s / 60, s % 60);
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // The activity is not destroyed on rotation (configChanges in the
        // manifest): the video keeps playing at the same position, and only
        // the layout re-measures.
        //
        // Rotating the phone while playing should use the screen: a 16:9 clip
        // held landscape is a 361x203 strip with the chrome showing (S23 FE,
        // 2026-12-04) unless the user finds "Full screen". Enter fullscreen
        // on the rotation to landscape and leave it on the rotation back to
        // portrait. This only runs on the configuration change itself, so a
        // user who taps "Exit full screen" while holding the phone landscape
        // stays out — no config change fires, nothing re-enters. And only
        // while playing (or about to autoplay): a paused rotation is the
        // user reaching for Share / Keep / Delete, not asking for a bigger
        // picture.
        boolean landscape = newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE;
        boolean playing = (video != null && video.isPlaying()) || pendingAutoplay;
        if (landscape && !fullscreen && playing) {
            setFullscreen(true);
        } else if (!landscape && fullscreen) {
            setFullscreen(false);
        }
        // A fullscreen rotation must not bring the system bars back.
        if (fullscreen) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowInsetsController ic = getWindow().getInsetsController();
                if (ic != null) {
                    ic.hide(WindowInsets.Type.statusBars()
                            | WindowInsets.Type.navigationBars());
                }
            }
        }
        sizeVideoBox();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        if (video != null) {
            out.putInt("pos", video.getCurrentPosition());
            out.putBoolean("playing", video.isPlaying());
        }
        out.putInt(EXTRA_INDEX, index);
        out.putBoolean("fullscreen", fullscreen);
    }

    @Override
    protected void onPause() {
        super.onPause();
        // Leaving the player must stop the sound: the old version kept
        // decoding (and playing audio) in the background.
        wasPlaying = video != null && video.isPlaying();
        if (video != null) video.pause();
        ui.removeCallbacks(progressTick);
        ui.removeCallbacks(hideChrome);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (video != null && wasPlaying) {
            video.start();
            ui.post(progressTick);
            armHideChrome();
        }
        syncPlayButton();
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (video != null) video.pause();
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacks(progressTick);
        ui.removeCallbacks(hideChrome);
        super.onDestroy();
    }
}
