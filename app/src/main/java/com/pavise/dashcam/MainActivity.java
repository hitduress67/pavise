package com.pavise.dashcam;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.Surface;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.view.TextureView;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Recording screen: live preview, state, and the one button that matters. */
public class MainActivity extends Activity {

    private static final int REQ_PERMS = 41;

    private SharedPreferences prefs;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private TextView stateText, timerText, subText, errorText, primaryBtn, sensorsText;
    private TextView setupText, setupBtn, protectTitle, protectSub;
    private LinearLayout setupCard;
    private View dot;
    private LinearLayout previewRow, recentStrip;
    /** LIVE VIEW label row; hidden in landscape so the picture keeps the height. */
    private LinearLayout liveRow;
    /** The page ScrollView; its measured height minus padding is the viewport
     *  the preview boxes are budgeted against (see layoutPreviewBoxes). */
    private ScrollView scrollView;
    /** LayoutParams of the two preview boxes, so rotation can resize them. */
    private LinearLayout.LayoutParams previewLeftLp, previewRightLp;
    private TextView recTile, clipsTile, freeTile, camsLabel;
    private TextureView previewBack, previewFront;
    /** Wrappers: a TextureView cannot carry a background, so the placeholder colour lives here. */
    private View previewBackBox, previewFrontBox;
    /** Bitmap-painted preview for devices where the camera's own surface shows nothing. */
    private ImageView softBack, softFront;
    private SoftPreview softPreview, softPreviewFront;
    private Bitmap lastSoftBitmap, lastSoftBitmapFront;
    private boolean useSoftPreview;
    /** Disk counts from refreshRecent's own file list — what the tiles show
     *  when idle, so they agree with RECENT. -1 until the first refresh. */
    private long diskClips = -1, diskBytes = -1;
    /** Kept so the NativeBridge reference can be handed back when the view goes away. */
    private Surface backSurface, frontSurface;
    private boolean lastRunning;
    private boolean previewOn;
    private boolean resumed;
    private boolean locked;
    /** Set between pressing Start and the service reporting running — no preview may
     *  open the camera in that window, or the HAL disconnects the loser. */
    private boolean startRequested;
    private long startRequestedAt;
    private long lastPreviewAttempt;
    /** A preview start is running on its background thread; don't launch another. */
    private boolean previewStarting;
    private String previewError = "";
    /** Last-resort recording inside this Activity, when no foreground service will start. */
    private boolean inProcess;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        initLogging();
        prefs = getSharedPreferences(Storage.PREFS, MODE_PRIVATE);
        // Test hook: lets CI drive the on-screen preview path without tapping through Settings.
        if (getIntent() != null && getIntent().getBooleanExtra("software_preview", false)) {
            useSoftPreview = true;
        }
        // Test hook: lets CI start recording through the same code path the button uses when
        // tapping by coordinates is not reliable on a headless emulator.
        if (getIntent() != null && getIntent().getBooleanExtra("autostart", false)) {
            ui.postDelayed(this::toggle, 1200);
        }
        IconSwitcher.heal(this);
        View content = build();
        setContentView(content);
        // API 35+ enforces edge-to-edge: draw behind the bars, pad by the insets.
        Ui.edgeToEdge(this, content);
        Setup.request(this, prefs.getBoolean("audio", true));
        render();
        ui.post(tick);
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] results) {
        super.onRequestPermissionsResult(req, perms, results);
        if (req == Setup.REQ_PERMS) {
            render();
            // Only pester for the battery exemption once the camera is usable — asking
            // before permissions exist reads as noise and gets dismissed.
            if (Setup.camera(this)) {
                ui.postDelayed(() -> Setup.maybeAskBattery(this), 600);
                ui.postDelayed(this::startPreviewEngine, 800);
            }
        }
    }

    private View build() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Ui.BG);
        scroll.setFillViewport(true);
        scrollView = scroll;

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int m = Ui.dp(this, Ui.MARGIN);
        root.setPadding(m, Ui.dp(this, 20), m, Ui.dp(this, 26));

        // ---- header: the name, and the two places worth going
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView mark = Ui.text(this, "PAVISE", 20f, Ui.ACCENT);
        mark.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(mark, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView recordingsLink = Ui.text(this, "Recordings", 12f, Ui.DIM);
        recordingsLink.setPadding(Ui.dp(this, 14), Ui.dp(this, 14), Ui.dp(this, 14), Ui.dp(this, 14));
        recordingsLink.setMinimumHeight(Ui.dp(this, 48));
        recordingsLink.setMinimumWidth(Ui.dp(this, 48));
        recordingsLink.setOnClickListener(v -> openRecordings());
        header.addView(recordingsLink);

        TextView settingsLink = Ui.text(this, "Settings", 12f, Ui.DIM);
        settingsLink.setPadding(Ui.dp(this, 14), Ui.dp(this, 14), 0, Ui.dp(this, 14));
        settingsLink.setMinimumHeight(Ui.dp(this, 48));
        settingsLink.setMinimumWidth(Ui.dp(this, 48));
        settingsLink.setOnClickListener(v ->
                startActivity(new Intent(this, SettingsActivity.class)));
        header.addView(settingsLink);
        root.addView(header);

        // ---- live view label
        liveRow = new LinearLayout(this);
        liveRow.setOrientation(LinearLayout.HORIZONTAL);
        liveRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView liveLabel = Ui.text(this, "LIVE VIEW", 9f, Ui.DIM);
        liveLabel.setTypeface(Typeface.DEFAULT_BOLD);
        liveRow.addView(liveLabel, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        camsLabel = Ui.text(this, "", 9f, Ui.DIM);
        liveRow.addView(camsLabel);
        LinearLayout.LayoutParams liveLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        liveLp.topMargin = Ui.dp(this, 16);
        liveLp.bottomMargin = Ui.dp(this, 8);
        root.addView(liveRow, liveLp);

        // ---- the picture, as large as the phone allows
        previewRow = new LinearLayout(this);
        previewRow.setOrientation(LinearLayout.HORIZONTAL);
        View backBox = makePreview(0);
        View frontBox = makePreview(1);

        LinearLayout.LayoutParams left =
                new LinearLayout.LayoutParams(0, 0, 1f);
        previewRow.addView(backBox, left);
        previewLeftLp = left;
        LinearLayout.LayoutParams right =
                new LinearLayout.LayoutParams(0, 0, 1f);
        previewRow.addView(frontBox, right);
        previewRightLp = right;
        root.addView(previewRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        layoutPreviewBoxes();
        // The first call above runs before layout, on the DisplayMetrics
        // fallback; re-run once measured so the budget uses the real
        // viewport (insets included). The change cache makes it a no-op
        // unless the geometry actually differs.
        previewRow.post(this::layoutPreviewBoxes);

        // ---- state line: dot, word, timer
        LinearLayout status = new LinearLayout(this);
        status.setOrientation(LinearLayout.HORIZONTAL);
        status.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        stLp.topMargin = Ui.dp(this, 14);
        root.addView(status, stLp);

        dot = new View(this);
        status.addView(dot, new LinearLayout.LayoutParams(Ui.dp(this, 14), Ui.dp(this, 14)));
        stateText = Ui.text(this, "IDLE", 14f, Ui.DIM);
        stateText.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        slp.leftMargin = Ui.dp(this, 10);
        status.addView(stateText, slp);
        timerText = Ui.text(this, "", 22f, Ui.TEXT);
        timerText.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        status.addView(timerText);

        subText = Ui.text(this, "", 11f, Ui.DIM);
        subText.setPadding(0, Ui.dp(this, 6), 0, 0);
        root.addView(subText);

        // ---- the one control that matters
        primaryBtn = Ui.text(this, "Start recording", 18f, 0xFFFFFFFF);
        primaryBtn.setTypeface(Typeface.DEFAULT_BOLD);
        primaryBtn.setGravity(Gravity.CENTER);
        primaryBtn.setOnClickListener(v -> toggle());
        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(this, 64));
        pLp.topMargin = Ui.dp(this, 16);
        root.addView(primaryBtn, pLp);

        // ---- the two things people do while driving
        LinearLayout quick = new LinearLayout(this);
        quick.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams qLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        qLp.topMargin = Ui.dp(this, 10);
        root.addView(quick, qLp);

        protectTitle = quickButton("Keep this clip", "Protects the file being recorded now");
        protectTitle.setOnClickListener(v -> lockNow());
        LinearLayout.LayoutParams plp1 = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        plp1.rightMargin = Ui.dp(this, 5);
        quick.addView(protectTitle, plp1);

        protectSub = quickButton("Save last 5 min", "Copies the last five minutes to Saved");
        protectSub.setOnClickListener(v -> snapshotRecent());
        LinearLayout.LayoutParams plp2 = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        plp2.leftMargin = Ui.dp(this, 5);
        quick.addView(protectSub, plp2);

        // ---- three numbers, no hunting
        LinearLayout tiles = new LinearLayout(this);
        tiles.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tLp.topMargin = Ui.dp(this, 14);
        root.addView(tiles, tLp);
        recTile = addTile(tiles, "SESSION", 0, 2f);
        clipsTile = addTile(tiles, "CLIPS", 1, 2f);
        freeTile = addTile(tiles, "FREE", 2, 2f);

        // ---- newest clips, with their frames
        LinearLayout recentRow = new LinearLayout(this);
        recentRow.setOrientation(LinearLayout.HORIZONTAL);
        recentRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rLp.topMargin = Ui.dp(this, 18);
        rLp.bottomMargin = Ui.dp(this, 8);
        root.addView(recentRow, rLp);
        TextView recentLabel = Ui.text(this, "RECENT", 9f, Ui.DIM);
        recentLabel.setTypeface(Typeface.DEFAULT_BOLD);
        recentRow.addView(recentLabel, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        TextView allClips = Ui.text(this, "All recordings", 11f, Ui.ACCENT);
        allClips.setOnClickListener(v -> openRecordings());
        recentRow.addView(allClips);

        android.widget.HorizontalScrollView recentScroll =
                new android.widget.HorizontalScrollView(this);
        recentScroll.setHorizontalScrollBarEnabled(false);
        recentStrip = new LinearLayout(this);
        recentStrip.setOrientation(LinearLayout.HORIZONTAL);
        recentScroll.addView(recentStrip);
        root.addView(recentScroll);

        sensorsText = Ui.text(this, "", 10f, Ui.DIM);
        sensorsText.setPadding(0, Ui.dp(this, 12), 0, 0);
        root.addView(sensorsText);

        errorText = Ui.text(this, "", 11f, Ui.AMBER);
        errorText.setPadding(0, Ui.dp(this, 8), 0, 0);
        errorText.setVisibility(View.GONE);
        root.addView(errorText);

        // ---- first-run setup, only when something is actually wrong
        setupCard = Ui.card(this);
        setupText = Ui.text(this, "", 11f, Ui.AMBER);
        setupCard.addView(setupText);
        setupBtn = Ui.button(this, "Fix it", Ui.BG);
        setupBtn.setBackground(Ui.round(Ui.AMBER, Ui.dp(this, 14)));
        setupBtn.setOnClickListener(v -> Setup.request(this, prefs.getBoolean("audio", true)));
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(this, 42));
        sbLp.topMargin = Ui.dp(this, 10);
        setupCard.addView(setupBtn, sbLp);
        setupCard.setVisibility(View.GONE);
        root.addView(setupCard);

        TextView foot = Ui.text(this, "Recording runs in the background and keeps only the last "
                + prefs.getInt("retention", 15) + " minutes.", 10f, Ui.DIM);
        foot.setGravity(Gravity.CENTER);
        foot.setPadding(0, Ui.dp(this, 14), 0, 0);
        root.addView(foot);

        scroll.addView(root);
        return scroll;
    }

    private TextView quickButton(String title, String hint) {
        TextView t = Ui.text(this, title, 14f, Ui.TEXT);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setGravity(Gravity.CENTER);
        t.setBackground(Ui.round(Ui.SURFACE, Ui.dp(this, 14), Ui.STROKE,
                Math.max(1, Ui.dp(this, 0.7f))));
        t.setPadding(Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 8), Ui.dp(this, 16));
        t.setMinimumHeight(Ui.dp(this, 48));
        t.setContentDescription(hint);
        return t;
    }

    /** One tile in the numbers row; returns the value view so the tick can update it. */
    private TextView addTile(LinearLayout row, String label, int index, float weight) {
        LinearLayout tile = new LinearLayout(this);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setGravity(Gravity.CENTER);
        tile.setBackground(Ui.round(Ui.SURFACE, Ui.dp(this, 16), Ui.STROKE,
                Math.max(1, Ui.dp(this, 0.7f))));
        tile.setPadding(Ui.dp(this, 6), Ui.dp(this, 12), Ui.dp(this, 6), Ui.dp(this, 12));

        TextView value = Ui.text(this, "—", 15f, Ui.TEXT);
        value.setTypeface(Typeface.DEFAULT_BOLD);
        value.setGravity(Gravity.CENTER);
        tile.addView(value);

        TextView name = Ui.text(this, label, 8f, Ui.DIM);
        name.setGravity(Gravity.CENTER);
        name.setPadding(0, Ui.dp(this, 4), 0, 0);
        tile.addView(name);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, weight);
        if (index > 0) {
            lp.leftMargin = Ui.dp(this, 8);
        }
        row.addView(tile, lp);
        return value;
    }

    private void openRecordings() {
        try {
            startActivity(new Intent(this, RecordingsActivity.class));
        } catch (Throwable ignored) {
        }
    }

    /** Newest four clips, as frames, so the app opens on something recognisable. */
    private boolean recentRefreshRunning;
    private void refreshRecent() {
        if (recentStrip == null || recentRefreshRunning) {
            return;
        }
        recentRefreshRunning = true;
        // Thumbnails come from MediaMetadataRetriever: disk reads plus a video
        // frame decode per clip. On the UI thread that stalls input for seconds
        // — right after a kill, while the repair sweep is still writing the very
        // files being read (ANR in MainActivity, emulator 2026-12-02). Load them
        // off the UI thread and only build the views once they are ready.
        new Thread(() -> {
            List<File> clips = new ArrayList<>();
            File dir = Storage.writeDir(this);
            File[] roots = new File[]{dir, new File(dir, "Saved")};
            for (File folder : roots) {
                File[] files = folder == null ? null : folder.listFiles();
                if (files == null) {
                    continue;
                }
                for (File f : files) {
                    String n = f.getName().toLowerCase(Locale.US);
                    if (f.isFile() && n.endsWith(".mp4") && !n.endsWith(".part")) {
                        clips.add(f);
                    }
                }
            }
            clips.sort((a, b) -> Long.compare(b.lastModified(), a.lastModified()));
            // The same file list the tiles must agree with: stash its count
            // and size so the idle tiles show what is on disk, not the live
            // engine counters (which reset when the engine stops).
            long totalBytes = 0;
            for (File f : clips) {
                totalBytes += f.length();
            }
            final long diskCount = clips.size();
            final long diskSize = totalBytes;
            final List<Bitmap> frames = new ArrayList<>();
            for (final File f : clips) {
                if (frames.size() >= 4) {
                    break;
                }
                Bitmap b;
                try {
                    b = Thumbs.get(this, f);
                } catch (Throwable t) {
                    continue;
                }
                if (b == null) {
                    continue;
                }
                frames.add(b);
            }
            ui.post(() -> {
                recentRefreshRunning = false;
                diskClips = diskCount;
                diskBytes = diskSize;
                if (recentStrip == null || isFinishing()) {
                    return;
                }
                recentStrip.removeAllViews();
                int shown = 0;
                for (Bitmap b : frames) {
                    ImageView iv = new ImageView(this);
                    iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                    iv.setImageBitmap(b);
                    iv.setBackground(Ui.round(Ui.SURF2, Ui.dp(this, 12)));
                    iv.setOnClickListener(v -> openRecordings());
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(Ui.dp(this, 104),
                            Ui.dp(this, 59));
                    if (shown > 0) {
                        lp.leftMargin = Ui.dp(this, 8);
                    }
                    recentStrip.addView(iv, lp);
                    shown++;
                }
                if (shown == 0) {
                    TextView none = Ui.text(this, "No clips yet — press Start and the first batch "
                            + "appears within a minute.", 10f, Ui.DIM);
                    recentStrip.addView(none);
                }
            });
        }, "pavise-recent-thumbs").start();
    }

    /**
     * A TextureView, not a SurfaceView.
     *
     * A SurfaceView lives in its own window layer, which is why the preview could report a
     * running engine and delivered frames while the user saw the view's background colour: the
     * camera was drawing into a layer that never made it to the screen. A TextureView is
     * composited inside the normal view hierarchy, works inside the scroller, and — the part
     * that matters most — can be read back as a bitmap, so the app can check its own preview
     * instead of assuming it works.
     */
    private View makePreview(final int slot) {
        // TextureView throws on setBackgroundDrawable ("doesn't support displaying a background
        // drawable"), so the placeholder colour goes on a frame behind it.
        android.widget.FrameLayout box = new android.widget.FrameLayout(this);
        box.setBackground(Ui.round(Ui.BG, Ui.dp(this, 16)));
        box.setClipToOutline(true);
        // The box is the thing layoutPreviewBoxes sizes. Re-assert the
        // transforms whenever IT changes size, not only when the TextureView
        // does: the TextureView listener alone proved insufficient (S23 FE,
        // 2026-12-06 — the picture kept a matrix computed for a smaller
        // view after the box reached its final size). setTransform does not
        // change layout, so this cannot loop.
        box.addOnLayoutChangeListener((view, l, t, r, b, ol, ot, orr, ob) -> {
            if (r - l != orr - ol || b - t != ob - ot) applyPreviewTransforms();
        });
        TextureView v = new TextureView(this);
        v.setOpaque(true);
        // The transform is computed from the view's size: re-assert it on
        // every size change, or a resize leaves a stale matrix behind and
        // the picture no longer fills the box (S23 FE, 2026-12-05: a
        // 347x195 picture in a 374x211 box, top-left aligned, showing the
        // box rounding on the top-left corner only). setTransform does not
        // change the view size, so this cannot loop (same pattern as
        // PlayerActivity, which re-fits its video box on layout change).
        v.addOnLayoutChangeListener((view, l, t, r, b, ol, ot, orr, ob) -> {
            if (r - l != orr - ol || b - t != ob - ot) applyPreviewTransform(v);
        });
        v.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
                // Camera2 only accepts stream sizes the camera advertises; 720p is universal.
                st.setDefaultBufferSize(1280, 720);
                if (softPreviewActive()) {
                    // The on-screen path draws through an ImageReader, not this
                    // TextureView. Attaching this surface would overwrite the
                    // reader in PreviewCtl; the running preview engine rebuilds
                    // on the dirty flag and the reader then starves — the probe
                    // sees no frames at all. The surface becomes available
                    // asynchronously, so on a slow emulator it lands after the
                    // 300 ms onResume delay, i.e. after the soft engine has
                    // already started (API 36, PR #10).
                    return;
                }
                attachPreview(slot, new Surface(st));
                startPreviewEngine();
                schedulePreviewPixelCheck();
                applyPreviewTransform(v);
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {
                st.setDefaultBufferSize(1280, 720);
                applyPreviewTransform(v);
            }

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                if (softPreviewActive()) {
                    // See above: in the on-screen path PreviewCtl holds the
                    // ImageReader surface, not this TextureView's — detaching
                    // here would clear the reader out from under the engine.
                    return true;
                }
                attachPreview(slot, null);
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture st) {
            }
        });
        box.addView(v, new android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT));
        ImageView soft = new ImageView(this);
        soft.setScaleType(ImageView.ScaleType.CENTER_CROP);
        soft.setVisibility(View.GONE);
        box.addView(soft, new android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT));
        if (slot == 0) {
            previewBack = v;
            previewBackBox = box;
            softBack = soft;
        } else {
            previewFront = v;
            previewFrontBox = box;
            softFront = soft;
        }
        return box;
    }

    private void initLogging() {
        try {
            PaviseLog.init(this);
        } catch (Throwable ignored) {
        }
    }

    private void attachPreview(int slot, Surface s) {
        try {
            NativeBridge.nativeSetPreview(slot, s);
        } catch (Throwable ignored) {
        }
        if (slot == 0) {
            backSurface = s;
        } else {
            frontSurface = s;
        }
    }

    private static boolean surfaceReady(TextureView v) {
        return v != null && v.getVisibility() == View.VISIBLE && v.isAvailable()
                && v.getSurfaceTexture() != null;
    }

    /**
     * Read the preview back and say whether it is actually showing anything.
     *
     * This is the check that was missing all along: the engine can log "frames delivered"
     * while the user stares at a flat rectangle, because a frame that reaches a buffer is not
     * a frame that reaches a screen. A blank view has ~zero variance; a camera image does not.
     */
    private void schedulePreviewPixelCheck() {
        ui.removeCallbacks(pixelCheck);
        pixelTries = 0;
        flatSamples = 0;
        ui.postDelayed(pixelCheck, 2000);
    }

    private int pixelTries;
    private int flatSamples;

    private final Runnable pixelCheck = new Runnable() {
        @Override
        public void run() {
            // A flat reading during a recording start/stop handover — or
            // while recording, when the preview engine is stopped and the
            // recording session owns the cameras — is an empty surface, not
            // a broken one. The handover leaves the TextureView with no new
            // frames for seconds (preview engine stop, probe, compositor
            // switch, session rebuild), so counting those samples flips the
            // preview to the on-screen path and restarts the engine for
            // nothing (S23 FE, 2026-12-04). Wait it out instead: reset the
            // count and retry, bounded like the not-ready path.
            if (isRecording() || startRequested || previewStarting
                    || DashcamService.wantRecording) {
                flatSamples = 0;
                if (++pixelTries < 6) {
                    ui.postDelayed(this, 2000);
                }
                return;
            }
            String report = previewPixelReport();
            if (report == null) {
                // The view is not ready yet; that is not a verdict.
                if (++pixelTries < 6) {
                    ui.postDelayed(this, 2000);
                }
                return;
            }
            android.util.Log.i("Pavise", "preview pixels: " + report);
            boolean flat = report.contains("flat");
            if (flat) {
                flatSamples++;
                if (flatSamples >= 3) {
                    // Only switch when the preview engine is actually up:
                    // a flat surface with no engine running means the
                    // engine has not delivered a frame yet (starting up,
                    // or just stopped for a handover), not that the
                    // surface is broken — and the tick will retry the
                    // start. Switching then changes the preview for
                    // nothing and restarts the engine (S23 FE, 2026-12-04).
                    if (!useSoftPreview
                            && "auto".equals(prefs.getString("preview_mode", "auto"))
                            && previewOn) {
                        // The camera works, the surface does not reach the screen. Paint the
                        // frames instead of waiting for a fix the user cannot make.
                        useSoftPreview = true;
                        try {
                            PaviseLog.note("preview pixels: " + report
                                    + " — switching to the on-screen path");
                        } catch (Throwable ignored) {
                        }
                        previewError = "";
                        new Thread(() -> {
                            stopPreviewEngine();
                            ui.postDelayed(MainActivity.this::startPreviewEngine, 400);
                        }, "pavise-preview-switch").start();
                        render();
                        return;
                    }
                    previewError = "the preview engine is running but the view is blank";
                    try {
                        PaviseLog.note("preview pixels: " + report + " (after " + flatSamples
                                + " samples)");
                    } catch (Throwable ignored) {
                    }
                    render();
                }
                if (++pixelTries < 6) {
                    ui.postDelayed(this, 2000);
                }
            } else {
                flatSamples = 0;
                if (previewError.startsWith("the preview engine is running")) {
                    previewError = "";
                }
                try {
                    PaviseLog.note("preview pixels: " + report);
                } catch (Throwable ignored) {
                }
                render();
            }
        }
    };

    /** Mean and variance of what the preview views are actually showing, or null if unreadable. */
    private String previewPixelReport() {
        String mode = prefs.getString("mode", "back");
        boolean needBack = !"front".equals(mode);
        boolean needFront = !"back".equals(mode);
        boolean soft = useSoftPreview || softPreview != null || softPreviewFront != null;
        // In both mode report the WORSE of the two views: a black front
        // preview must count as flat even when the back is fine (S23 FE,
        // 2026-12-05 — the front went black while the back kept working,
        // and the old code only ever sampled the back).
        double[] worst = null;
        if (soft) {
            if (needBack) {
                double[] s = pixelStats(lastSoftBitmap, false);
                if (s == null) return null;
                if (worst == null || s[1] < worst[1]) worst = s;
            }
            if (needFront) {
                double[] s = pixelStats(lastSoftBitmapFront, false);
                if (s == null) return null;
                if (worst == null || s[1] < worst[1]) worst = s;
            }
        } else {
            if (needBack) {
                double[] s = textureStats(previewBack);
                if (s == null) return null;
                if (worst == null || s[1] < worst[1]) worst = s;
            }
            if (needFront) {
                double[] s = textureStats(previewFront);
                if (s == null) return null;
                if (worst == null || s[1] < worst[1]) worst = s;
            }
        }
        if (worst == null) return null;
        return String.format(java.util.Locale.US,
                "mean=%.1f variance=%.1f %s", worst[0], worst[1],
                worst[1] < 25.0 ? "flat — nothing is being displayed" : "camera image present");
    }

    /** [mean, variance] of a bitmap, or null if there is nothing to read. */
    private double[] pixelStats(Bitmap b, boolean recycle) {
        if (b == null || b.isRecycled()) return null;
        double sum = 0, sum2 = 0;
        int n = 0;
        try {
            for (int y = 0; y < b.getHeight(); y++) {
                for (int x = 0; x < b.getWidth(); x++) {
                    int c = b.getPixel(x, y);
                    double lum = 0.299 * ((c >> 16) & 0xFF) + 0.587 * ((c >> 8) & 0xFF)
                            + 0.114 * (c & 0xFF);
                    sum += lum;
                    sum2 += lum * lum;
                    n++;
                }
            }
        } finally {
            // Only the TextureView copy is ours to free: a soft bitmap is
            // the exact object the soft-preview ImageView is displaying, and
            // recycling it crashes the next draw ("trying to use a recycled
            // bitmap"). Soft bitmaps are reclaimed by GC when onFrame
            // replaces the reference.
            if (recycle) b.recycle();
        }
        if (n == 0) return null;
        double mean = sum / n;
        return new double[]{mean, sum2 / n - mean * mean};
    }

    /** [mean, variance] of what a TextureView is showing, or null if unreadable. */
    private double[] textureStats(TextureView v) {
        if (!surfaceReady(v)) return null;
        Bitmap b;
        try {
            b = v.getBitmap(160, 90);
        } catch (Throwable t) {
            return null;
        }
        if (b == null) return null;
        return pixelStats(b, true);
    }

    /**
     * Is the on-screen (ImageReader) preview path in use — via the
     * software_preview test hook or the Settings preview_mode? The
     * TextureView listener must not steal the preview surface while this
     * is true; see onSurfaceTextureAvailable.
     */
    private boolean softPreviewActive() {
        return useSoftPreview || "software".equals(prefs.getString("preview_mode", "auto"));
    }

    /**
     * Live view while idle. Recording owns the cameras, so a preview-only engine
     * runs whenever nothing is being recorded — otherwise the previews would just
     * be two black rectangles until the user hits Start.
     */
    private void startPreviewEngine() {
        if (previewOn || previewStarting || startRequested || DashcamService.isRunning || !resumed || !hasCamera()) {
            return;
        }
        // Recovery in progress: the service is trying to get the camera back, and a preview
        // engine that grabs it first makes every restart fail.
        if (DashcamService.wantRecording || DashcamService.waiting) {
            return;
        }
        boolean soft = softPreviewActive();
        // Opening a camera with no surface to draw on fails and then sits behind the
        // throttle for four seconds of black rectangles. Wait for the view to exist.
        if (!soft && !surfaceReady(previewBack) && !surfaceReady(previewFront)) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastPreviewAttempt < 4000) return;   // don't hammer the camera
        lastPreviewAttempt = now;
        previewStarting = true;
        if (soft) {
            startSoftPreviewEngine();
            return;
        }
        final String cfgJson;
        try {
            JSONObject cfg = new JSONObject();
            cfg.put("mode", prefs.getString("mode", "back"));
            cfg.put("lens", prefs.getString("lens", "normal"));
            cfg.put("preview_only", true);
            // Match the SurfaceView's fixed buffer size. A capture session whose streams
            // do not match the buffers behind them is rejected outright by real HALs.
            cfg.put("width", 1280);
            cfg.put("height", 720);
            cfg.put("bitrate", 8_000_000);
            cfg.put("fps", 30);
            cfgJson = cfg.toString();
        } catch (Throwable t) {
            previewOn = false;
            previewError = "preview: " + t;
            return;
        }
        // Recorder::start opens the cameras and waits for their sessions — seconds
        // on a slow HAL, and longer when the recording service is opening the same
        // cameras. On the UI thread that is an input-dispatch timeout: an ANR in
        // MainActivity on the emulator (2026-12-02) left the tap on Stop recording
        // doing nothing for 40 s after a kill + relaunch. Start it off the UI thread.
        new Thread(() -> {
            boolean ok = false;
            String err = "";
            try {
                // Recording may have started while this thread was queued; the
                // preview must not steal the cameras from the recorder.
                if (DashcamService.isRunning || DashcamService.wantRecording
                        || DashcamService.waiting || !resumed) {
                    return;
                }
                JSONObject r = new JSONObject(NativeBridge.nativeStartPreview(cfgJson));
                ok = r.optBoolean("ok", false);
                err = ok ? "" : r.optString("error", "preview failed");
            } catch (Throwable t) {
                err = "preview: " + t;
            } finally {
                final boolean started = ok;
                final String why = err;
                ui.post(() -> {
                    previewStarting = false;
                    previewOn = started;
                    previewError = why;
                    render();
                });
            }
        }, "pavise-preview-start").start();
    }

    /**
     * Preview through an ImageReader and an ImageView.
     *
     * Same native engine, different destination: instead of a camera surface that this device
     * may refuse to display, frames land in a reader that Java turns into a bitmap. Costs CPU,
     * so it is the fallback — but a fallback that is actually visible.
     */
    private void startSoftPreviewEngine() {
        String mode = prefs.getString("mode", "back");
        boolean needBack = !"front".equals(mode);
        boolean needFront = !"back".equals(mode);
        releaseSoftPreview();
        // One reader per camera the mode requires, each with its own sink
        // and its own slot. The old code attached a single reader to slot 0
        // (back) in both mode, so softFront never received a frame and the
        // front box went black once the pixel check flipped to this path —
        // and the flip is one-way, so it stayed black for the session
        // (S23 FE, 2026-12-05). Two readers cost ~2x one at ~5 fps each;
        // acceptable for a fallback path.
        if (needBack && softBack != null) {
            startSoftSlot(0, softBack);
        }
        if (needFront && softFront != null) {
            startSoftSlot(1, softFront);
        }
        if (softPreview == null && softPreviewFront == null) {
            previewError = "preview: the view is missing";
            render();
            return;
        }
        final SoftPreview first = softPreview != null ? softPreview : softPreviewFront;
        final String cfgJson;
        try {
            JSONObject cfg = new JSONObject();
            cfg.put("mode", prefs.getString("mode", "back"));
            cfg.put("lens", prefs.getString("lens", "normal"));
            cfg.put("preview_only", true);
            cfg.put("width", 1280);
            cfg.put("height", 720);
            cfg.put("bitrate", 8_000_000);
            cfg.put("fps", 30);
            cfgJson = cfg.toString();
        } catch (Throwable t) {
            previewStarting = false;
            previewOn = false;
            previewError = "preview: " + t;
            render();
            return;
        }
        // Same as the TextureView path: Recorder::start waits on the cameras,
        // which on a slow HAL — and while the recording service is opening the
        // same cameras — blocks the UI thread past the input-dispatch timeout
        // (ANR in MainActivity, emulator 2026-12-02). Start it off the UI thread.
        new Thread(() -> {
            boolean ok = false;
            String err = "";
            try {
                if (DashcamService.isRunning || DashcamService.wantRecording
                        || DashcamService.waiting || !resumed) {
                    return;
                }
                JSONObject r = new JSONObject(NativeBridge.nativeStartPreview(cfgJson));
                ok = r.optBoolean("ok", false);
                err = ok ? "" : r.optString("error", "preview failed");
            } catch (Throwable t) {
                err = "preview: " + t;
            } finally {
                final boolean started = ok;
                final String why = err;
                ui.post(() -> {
                    previewStarting = false;
                    previewOn = started;
                    previewError = why;
                    try {
                        PaviseLog.note("preview: on-screen path (ImageReader " + first.width()
                                + "x" + first.height() + "), engine ok=" + started);
                    } catch (Throwable ignored) {
                    }
                    schedulePreviewPixelCheck();
                    render();
                });
            }
        }, "pavise-preview-start").start();
    }

    /** One soft-preview reader for one camera slot, with its own sink and bitmap. */
    private void startSoftSlot(final int slot, final ImageView target) {
        SoftPreview sp = new SoftPreview(1280, 720, new SoftPreview.Sink() {
            @Override
            public void onFrame(final Bitmap b) {
                if (slot == 0) {
                    lastSoftBitmap = b;
                } else {
                    lastSoftBitmapFront = b;
                }
                ui.post(() -> {
                    target.setImageBitmap(b);
                    if (target.getVisibility() != View.VISIBLE) {
                        target.setVisibility(View.VISIBLE);
                    }
                });
            }

            @Override
            public void onGap(String why) {
                android.util.Log.w("Pavise", "on-screen preview gap: " + why);
            }
        });
        if (slot == 0) {
            softPreview = sp;
        } else {
            softPreviewFront = sp;
        }
        attachPreview(slot, sp.surface());
    }

    private void releaseSoftPreview() {
        boolean hadBack = softPreview != null;
        boolean hadFront = softPreviewFront != null;
        if (!hadBack && !hadFront) {
            // Nothing to release — and no detach: detaching an already
            // empty slot marked the recording session dirty and rebuilt
            // it once a second (S23 FE, 2026-12-02).
            return;
        }
        if (hadBack) {
            try {
                softPreview.release();
            } catch (Throwable ignored) {
            }
            softPreview = null;
            lastSoftBitmap = null;
        }
        if (hadFront) {
            try {
                softPreviewFront.release();
            } catch (Throwable ignored) {
            }
            softPreviewFront = null;
            lastSoftBitmapFront = null;
        }
        // Each reader's surface was attached to PreviewCtl when the soft
        // preview started; closing the reader does not detach it. A dead
        // window left in the slot makes the recording session's
        // createCaptureSession fail for that camera (S23 FE, 2026-12-02:
        // back camera rejected x6 after the PR #10 preview fix stopped
        // the TextureView listener overwriting it with a live surface).
        // Detach each slot that had a reader — the reader is really gone
        // — so the next session is built without it. While a reader is
        // alive its surface stays attached, so the recording session feeds
        // the on-screen preview while recording.
        if (hadBack) {
            try {
                attachPreview(0, null);
            } catch (Throwable ignored) {
            }
        }
        if (hadFront) {
            try {
                attachPreview(1, null);
            } catch (Throwable ignored) {
            }
        }
    }

    private void stopPreviewEngine() {
        if (!previewOn) {
            // Nothing running. Do NOT touch the preview surface here: the
            // 1 s UI tick calls this while recording, and detaching the
            // slot marked the recording session dirty and rebuilt it once
            // a second (back camera ~10 fps, bursts with 1.2 s gaps, and
            // the preview frozen on one frame — S23 FE, 2026-12-02).
            return;
        }
        previewOn = false;
        // Flat samples taken before the stop belong to the old engine: a
        // handover leaves the view with no new frames for seconds, and those
        // stale samples must not combine with post-handover ones to flip the
        // preview path (S23 FE, 2026-12-04).
        flatSamples = 0;
        // The 4 s start throttle must not punish a deliberate stop: this
        // engine was running fine and was stopped so recording could take
        // the cameras. Without the reset, stopping a short recording
        // (< 4 s) left the preview frozen until the throttle expired
        // (S23 FE, 2026-12-03).
        lastPreviewAttempt = 0;
        // Stop the native preview engine so the recorder can open the
        // cameras. The SoftPreview readers are deliberately left in place:
        // their surfaces stay attached in PreviewCtl, so the recording
        // session feeds the on-screen previews while recording instead of
        // freezing them — both cameras in both mode, not just the back.
        // They are released when a new soft preview starts or the Activity
        // is destroyed.
        // The stop runs off the UI thread and is NOT joined here. Joining
        // waited up to 1.5 s on the UI thread on every tick while recording,
        // and the Start path already waits 350 ms before beginning recording
        // while the recorder retries a busy camera — the join bought nothing
        // and was an input-dispatch timeout waiting to happen.
        new Thread(() -> {
            try {
                NativeBridge.nativeStopPreview();
            } catch (Throwable ignored) {
            }
        }, "pavise-preview-stop").start();
    }

    private void applyPreviewVisibility() {
        String mode = prefs.getString("mode", "back");
        boolean back = !mode.equals("front");
        boolean front = !mode.equals("back");
        if (previewBackBox != null) {
            previewBackBox.setVisibility(back ? View.VISIBLE : View.GONE);
        }
        if (previewFrontBox != null) {
            previewFrontBox.setVisibility(front ? View.VISIBLE : View.GONE);
        }
        if (!back) attachPreview(0, null);
        if (!front) attachPreview(1, null);
        // The box sizes follow the mode (see layoutPreviewBoxes): a mode
        // change that leaves the heights stale would crop or stretch the
        // picture again.
        layoutPreviewBoxes();
        // A box that just became visible needs its aspect transform; a hidden
        // one has no size to transform against.
        applyPreviewTransforms();
    }

    /** The camera image is 16:9 (1280x720 buffer); the boxes must be too. */
    private static final float PREVIEW_ASPECT = 16f / 9f;

    private boolean bothPreviewsVisible() {
        return "both".equals(prefs.getString("mode", "back"));
    }

    private boolean isLandscape() {
        return getResources().getConfiguration().orientation
                == Configuration.ORIENTATION_LANDSCAPE;
    }

    // Last geometry layoutPreviewBoxes applied. The 1 s render tick calls it
    // through applyPreviewVisibility, so it must be a no-op unless the
    // orientation, the mode or the box size actually changed.
    private int lastPreviewW = -1, lastPreviewH = -1;
    private boolean lastPreviewStacked, lastPreviewNarrow, lastPreviewLandscape;

    /**
     * Size the preview boxes to the camera image AND to the space the screen
     * actually has. A fixed height with a centre-crop transform threw the
     * picture away: 40% of the width in portrait both-mode, 19% of the height
     * in portrait single-mode, 50% of the height in landscape single-mode
     * (numbers in hidden_files/visual-fix-diagnosis-2026-12-04.md). PR #24
     * fixed the aspect; this fixes the fit: sizing from the width alone
     * pushed the Start button ~140 dp below the fold in both landscape modes
     * (S23 FE, 2026-12-04), because a 423 dp-wide box is 238 dp tall in a
     * 325 dp viewport.
     *
     * <p>The boxes are budgeted against the measured viewport — the
     * ScrollView's height minus its padding, which already includes the
     * system-bars insets (edgeToEdge) — minus the chrome that has to stay
     * visible without scrolling. When the budget binds, the boxes narrow
     * (keeping 16:9) and centre instead of overflowing. In landscape the
     * viewport is ~325 dp tall, so the label rows (LIVE VIEW, subText) are
     * hidden and their height goes to the picture instead; a 97 dp-tall
     * preview with the labels kept would be unreadable.
     *
     * <ul>
     * <li>Portrait, both cameras: stack the boxes full-width. Two 16:9 boxes
     * side by side would be 103dp strips — correct but unreadable as a live
     * view. The page scrolls and the Start button stays above the fold.</li>
     * <li>Portrait, one camera: one full-width 16:9 box.</li>
     * <li>Landscape, both cameras: side by side, height from the budget.</li>
     * <li>Landscape, one camera: height from the budget, narrowed to 16:9
     * and centred in the row.</li>
     * </ul>
     */
    private void layoutPreviewBoxes() {
        if (previewRow == null || previewLeftLp == null || previewRightLp == null) return;
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        int screenW = dm.widthPixels, screenH = dm.heightPixels;
        boolean landscape = isLandscape();
        boolean both = bothPreviewsVisible();
        boolean stacked = !landscape && both;

        // Label rows are not controls: hide them in landscape so the picture
        // keeps the height. Restored in portrait.
        if (liveRow != null) liveRow.setVisibility(landscape ? View.GONE : View.VISIBLE);
        if (subText != null) subText.setVisibility(landscape ? View.GONE : View.VISIBLE);

        // Row width from the row's own measured width when it has been laid
        // out — that is the ground truth: it already accounts for the
        // ScrollView padding AND the root's page padding. The old code took
        // it from the measured ScrollView width minus only the ScrollView's
        // padding, forgetting the root's 36 dp, so it overstated the row by
        // 94 px and the box flip-flopped between the fallback (986 px) and
        // the measured value (1080 px) depending on which path ran last —
        // and a resize the transform did not follow left the picture
        // smaller than its box (S23 FE, 2026-12-06: a 912x514 picture in a
        // 986x554 box, top-left aligned, rounding on one corner only).
        // Before first layout fall back to the display size minus the page
        // padding and ~44 dp of bars; the post-layout re-run corrects it,
        // and both paths now agree (986 px on this phone).
        int rowW, viewportH;
        if (previewRow != null && previewRow.getWidth() > 0) {
            rowW = previewRow.getWidth();
        } else {
            rowW = screenW - 2 * Ui.dp(this, Ui.MARGIN);
        }
        if (scrollView != null && scrollView.getWidth() > 0 && scrollView.getHeight() > 0) {
            viewportH = scrollView.getHeight() - scrollView.getPaddingTop()
                    - scrollView.getPaddingBottom();
        } else {
            viewportH = screenH - Ui.dp(this, 20 + 26 + 44);
        }
        int gapPx = Ui.dp(this, 8);

        // Fixed chrome that must stay visible without scrolling (dp). Each is
        // the view's fixed height + its margins from build(): header 48 (link
        // touch height), status 14+29 (22sp timer), Start 16+64, liveRow
        // 16+12+8, subText 6+15, quick 10+51, tiles 14+59. In landscape the
        // quick buttons and tiles scroll — the viewport is too short for them
        // as well as the picture — but Start must not.
        int mustFit = Ui.dp(this, 48 + 43 + 80); // header + status + Start
        if (!landscape) {
            mustFit += Ui.dp(this, 36 + 21 + 61 + 73); // liveRow + subText + quick + tiles
        }
        int maxPreviewH = Math.max(0, viewportH - mustFit);
        int boxCapH = stacked ? Math.max(0, (maxPreviewH - gapPx) / 2) : maxPreviewH;
        // A viewport that cannot fit the chrome at all must not collapse the
        // picture to nothing: keep a visible preview and let the page scroll.
        boxCapH = Math.max(boxCapH, Ui.dp(this, 96));

        int boxW = (both && !stacked) ? (rowW - gapPx) / 2 : rowW;
        int boxH = Math.round(boxW / PREVIEW_ASPECT);
        boolean narrow = false;
        if (boxH > boxCapH) {
            boxH = boxCapH;
            boxW = Math.round(boxH * PREVIEW_ASPECT);
            narrow = true;
        }
        if (boxW == lastPreviewW && boxH == lastPreviewH && stacked == lastPreviewStacked
                && narrow == lastPreviewNarrow && landscape == lastPreviewLandscape) {
            return;
        }
        lastPreviewW = boxW;
        lastPreviewH = boxH;
        lastPreviewStacked = stacked;
        lastPreviewNarrow = narrow;
        lastPreviewLandscape = landscape;
        previewRow.setOrientation(stacked ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        previewRow.setGravity(narrow ? Gravity.CENTER_HORIZONTAL : Gravity.NO_GRAVITY);
        applyBoxLp(previewLeftLp, stacked, narrow, boxW, boxH, true);
        applyBoxLp(previewRightLp, stacked, narrow, boxW, boxH, false);
        previewRow.requestLayout();
        // The boxes just changed size: re-assert the transforms after this
        // layout pass, or the picture keeps the matrix computed for the old
        // size and no longer fills the box (same pairing
        // onConfigurationChanged already uses).
        previewRow.post(this::applyPreviewTransforms);
    }

    private void applyBoxLp(LinearLayout.LayoutParams lp, boolean stacked, boolean narrow,
                             int boxW, int boxH, boolean left) {
        // Absolute width AND height in every case. A weight-based width is
        // decided at measure time by the row, while the height is the
        // absolute computed boxH — if the row width at measure time differs
        // from the row width at compute time (rotation: layoutPreviewBoxes
        // runs on the old measurements, then posts a re-run; a mode change;
        // first layout), the view is not 16:9, and the camera squeezes its
        // 16:9 image into the buffer TextureView sizes from it (S23 FE,
        // 2026-12-05: a 967x608 preview target — 1.590, not 16:9 — stretched
        // footage). A stale computation still yields a 16:9 box with
        // absolute sizes, just sized for the old orientation until the
        // posted re-run corrects it. The widths still add up: side by side
        // boxW is (rowW - gap) / 2 with a 4 dp inner margin each, stacked
        // boxW is the row width, and a narrowed box is centred by the row
        // gravity (set with narrow in layoutPreviewBoxes).
        lp.width = boxW;
        lp.weight = 0;
        lp.height = boxH;
        if (stacked) {
            lp.leftMargin = 0;
            lp.rightMargin = 0;
            lp.topMargin = left ? 0 : Ui.dp(this, 4);
            lp.bottomMargin = left ? Ui.dp(this, 4) : 0;
        } else if (narrow) {
            lp.leftMargin = 0;
            lp.rightMargin = 0;
            lp.topMargin = 0;
            lp.bottomMargin = 0;
        } else {
            lp.leftMargin = left ? 0 : Ui.dp(this, 4);
            lp.rightMargin = left ? Ui.dp(this, 4) : 0;
            lp.topMargin = 0;
            lp.bottomMargin = 0;
        }
    }

    /**
     * A TextureView stretches its buffer to fill the view by default. The boxes
     * are sized 16:9 by layoutPreviewBoxes and the buffer is fixed at 1280x720
     * (native geometry set at session build, re-asserted here), so this is the
     * identity up to a pixel of rounding — it stays as a guard, so a box that
     * is not exactly 16:9 still shows the picture undistorted (centre-crop)
     * instead of squeezed.
     */
    private void applyPreviewTransform(TextureView v) {
        if (v == null) return;
        if (v.getVisibility() != View.VISIBLE) {
            // Hidden now — retry once it appears, so a resize that landed
            // while the box was hidden does not leave a stale matrix
            // behind. One shot only: re-posting would loop while the box
            // stays hidden (single-camera mode).
            if (v.isAttachedToWindow()) v.post(() -> {
                if (v.getVisibility() == View.VISIBLE) applyPreviewTransform(v);
            });
            return;
        }
        // Re-assert the buffer size after every layout: TextureView resets
        // its SurfaceTexture's default buffer size to the view size on every
        // size change, and the native side fixes the geometry at session
        // build — but a layout pass between the two leaves the buffer at the
        // view size, and the camera then squeezes its 16:9 image into it
        // (S23 FE, 2026-12-05: a 967x608 preview target stretched the
        // footage). Same size is a no-op; a changed size is restored before
        // the camera allocates more buffers at it.
        SurfaceTexture st = v.getSurfaceTexture();
        if (st != null) {
            st.setDefaultBufferSize(1280, 720);
        }
        int vw = v.getWidth(), vh = v.getHeight();
        if (vw <= 0 || vh <= 0) {
            // Not laid out yet — retry once it has a size. A detached view
            // gets its transform from the surface listener when it appears.
            if (v.isAttachedToWindow()) v.post(() -> applyPreviewTransform(v));
            return;
        }
        float s = Math.max(vw / 1280f, vh / 720f);
        Matrix m = new Matrix();
        m.setScale(s, s);
        m.postTranslate((vw - 1280f * s) / 2f, (vh - 720f * s) / 2f);
        v.setTransform(m);
    }

    private void applyPreviewTransforms() {
        // Only a view whose box is visible: a hidden box's TextureView is
        // never laid out, so it stays 0-size, and applyPreviewTransform
        // would post an unbounded retry chain for it (the vw <= 0 branch
        // re-posts on every run). A hidden view has no picture to fix, and
        // it is transformed when its box becomes visible again (see
        // applyPreviewVisibility).
        if (previewBackBox != null && previewBackBox.getVisibility() == View.VISIBLE) {
            applyPreviewTransform(previewBack);
        }
        if (previewFrontBox != null && previewFrontBox.getVisibility() == View.VISIBLE) {
            applyPreviewTransform(previewFront);
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // The activity is not destroyed on rotation (configChanges in the
        // manifest): the preview engine and any recording keep running, and
        // only the layout adapts. The transform needs the new sizes, so it
        // runs after this layout pass.
        layoutPreviewBoxes();
        // The call above runs before the new layout pass, on the old
        // measurements; re-run once laid out so the budget uses the real
        // viewport for this orientation.
        if (previewRow != null) previewRow.post(this::layoutPreviewBoxes);
        if (previewRow != null) previewRow.post(this::applyPreviewTransforms);
    }

    private void requestPerms() {
        Setup.request(this, prefs.getBoolean("audio", true));
    }

    private boolean hasCamera() {
        return Setup.camera(this);
    }

    private void toggle() {
        if (locked) return;
        if (!isRecording() && !hasCamera()) {
            Setup.request(this, prefs.getBoolean("audio", true));
            Toast.makeText(this, "Camera permission is required", Toast.LENGTH_SHORT).show();
            return;
        }
        if (isRecording()) {
            if (inProcess) {
                stopInProcess();
            } else {
                Intent svc = new Intent(this, DashcamService.class);
                svc.setAction(DashcamService.ACTION_STOP);
                startRequested = false;
                try {
                    startForegroundService(svc);
                } catch (Throwable t) {
                    StartFailure.record(this, "stopRecording service", t);
                    try {
                        startService(svc);
                    } catch (Throwable ignored) {
                    }
                }
            }
            ui.postDelayed(this::render, 900);
            return;
        }

        final Intent svc = new Intent(this, DashcamService.class);
        svc.setAction(DashcamService.ACTION_START);
        svc.putExtra("retention", prefs.getInt("retention", 15));
        svc.putExtra("mode", prefs.getString("mode", "back"));
        // App shortcuts can override the camera for one start without
        // changing the saved preference (shortcuts.xml, mode_override).
        // Applies to starts in this launch session; the saved mode is
        // untouched, so the next normal start uses the preference again.
        if (getIntent() != null && getIntent().getStringExtra("mode_override") != null) {
            svc.putExtra("mode", getIntent().getStringExtra("mode_override"));
        }
        svc.putExtra("lens", prefs.getString("lens", "normal"));
        svc.putExtra("audio", prefs.getBoolean("audio", true));
        svc.putExtra("segment", prefs.getInt("segment", 60));
        svc.putExtra("max_age_days", prefs.getInt("max_age_days", 0));
        primaryBtn.setText("Starting…");
        startRequested = true;
        startRequestedAt = System.currentTimeMillis();
        // Release the cameras from the preview engine first, or the recorder opens them
        // and gets "in use".
        stopPreviewEngine();
        ui.postDelayed(() -> beginRecording(svc), 350);
        ui.postDelayed(this::render, 900);
    }

    /**
     * Start the recorder, and keep trying to start *something*.
     *
     * A Samsung on Android 16 can refuse the foreground service outright — and the old code
     * caught that in `catch (Throwable ignored)`, so the app looked like a dead button with
     * no error anywhere. Now each failure is recorded, and if no service will start we
     * record inside the app process instead: that stops when the app is killed, but a
     * working recorder beats a silent failure.
     */
    private void beginRecording(Intent svc) {
        try {
            startForegroundService(svc);
            return;
        } catch (Throwable t) {
            StartFailure.record(this, "startForegroundService", t);
        }
        try {
            // While the app is visible a plain start is allowed on every version.
            startService(svc);
            return;
        } catch (Throwable t) {
            StartFailure.record(this, "startService", t);
        }
        startInProcess();
    }

    private JSONObject recordingConfig() throws Exception {
        String profile = prefs.getString("profile", "balanced");
        int w = 1920, h = 1080, fps = 30, br = 16_000_000;
        if ("efficient".equals(profile)) {
            w = 1280;
            h = 720;
            fps = 24;
            br = 6_000_000;
        } else if ("maximum".equals(profile)) {
            br = 24_000_000;
        }
        JSONObject cfg = new JSONObject();
        cfg.put("retention_minutes", prefs.getInt("retention", 15));
        cfg.put("segment_seconds", prefs.getInt("segment", 60));
        cfg.put("mode", prefs.getString("mode", "back"));
        cfg.put("lens", prefs.getString("lens", "normal"));
        cfg.put("width", w);
        cfg.put("height", h);
        cfg.put("bitrate", br);
        cfg.put("fps", fps);
        cfg.put("audio", prefs.getBoolean("audio", true));
        cfg.put("dual_audio", prefs.getBoolean("dual_audio", false));
        cfg.put("timestamp_overlay", prefs.getBoolean("timestamp_overlay", false));
        cfg.put("max_age_days", prefs.getInt("max_age_days", 0));
        return cfg;
    }

    private void startInProcess() {
        if (inProcess) return;
        final File dir = Storage.writeDir(this);
        new Thread(() -> {
            boolean ok = false;
            String why = "";
            try {
                ok = NativeBridge.nativeStart(recordingConfig().toString(), dir.getAbsolutePath());
                boolean gpsOn = prefs.getBoolean("gps_stamp", false);
                if (ok && gpsOn) {
                    GpsTracker.start(this);
                }
                if (ok && (prefs.getBoolean("timestamp_overlay", false) || gpsOn)) {
                    // The overlay bitmap is rendered by Java; the native
                    // compositor samples it once a second. Nothing ever
                    // called start() before, so no stamp was ever drawn
                    // even with the setting on (S23 FE, 2026-12-02).
                    TimestampOverlay.start(gpsOn);
                }
                if (!ok) {
                    why = NativeBridge.nativeStatus();
                }
            } catch (Throwable t) {
                why = String.valueOf(t);
            }
            final boolean started = ok;
            final String reason = why;
            ui.post(() -> {
                inProcess = started;
                if (started) {
                    StartFailure.note(this,
                            "recording in-app — the background service could not start");
                    Toast.makeText(this,
                            "Recording inside the app: it stops if you leave Pavise",
                            Toast.LENGTH_LONG).show();
                } else {
                    StartFailure.note(this, "in-app recording refused: " + reason);
                    Toast.makeText(this, "Could not start the camera", Toast.LENGTH_LONG).show();
                }
                render();
            });
        }, "pavise-inapp-start").start();
    }

    private void stopInProcess() {
        inProcess = false;
        TimestampOverlay.stop();
        GpsTracker.stop();
        new Thread(() -> {
            try {
                NativeBridge.nativeStop();
            } catch (Throwable ignored) {
            }
        }, "pavise-inapp-stop").start();
        render();
    }

    /** True when anything is recording — the service, or the in-app fallback. */
    private boolean isRecording() {
        return DashcamService.isRunning || DashcamService.waiting || inProcess;
    }

    /** Keep the segment being written plus the ones just before it. */
    private void lockNow() {
        if (!isRecording()) {
            Toast.makeText(this, "Start recording first — then you can protect a video",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            NativeBridge.nativeProtectCurrent();
            Toast.makeText(this,
                    "Protected — this video will not be deleted automatically",
                    Toast.LENGTH_LONG).show();
        } catch (Throwable t) {
            Toast.makeText(this, "Could not protect the video", Toast.LENGTH_SHORT).show();
        }
    }

    private void snapshotRecent() {
        try {
            int n = NativeBridge.nativeSnapshot(5);
            String where = Storage.current(this).saf ? "your chosen folder"
                    : "Saved, inside the recordings folder";
            if (n <= 0) {
                Toast.makeText(this, "Nothing to save yet", Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(this, "Saved " + n + (n == 1 ? " clip to " : " clips to ") + where,
                        Toast.LENGTH_LONG).show();
            }
        } catch (Throwable t) {
            Toast.makeText(this, "Could not save: " + t, Toast.LENGTH_SHORT).show();
        }
    }

    private void render() {
        boolean rec = isRecording();
        lastRunning = rec;
        refreshRecent();
        applyPreviewVisibility();

        boolean wantSound = prefs.getBoolean("audio", true);
        String setupIssue = Setup.summary(this, wantSound);
        if (setupIssue.isEmpty()) {
            setupCard.setVisibility(View.GONE);
        } else {
            setupText.setText(setupIssue);
            setupCard.setVisibility(View.VISIBLE);
        }

        dot.setBackground(Ui.round(rec ? Ui.ACCENT : Ui.STROKE, Ui.dp(this, 7)));
        stateText.setText(rec ? "RECORDING" : "IDLE");
        stateText.setTextColor(rec ? Ui.ACCENT : Ui.DIM);
        primaryBtn.setText(rec ? "Stop recording" : "Start recording");
        primaryBtn.setBackground(Ui.round(rec ? Ui.ACCENT_DK : Ui.ACCENT_FILL, Ui.dp(this, 18)));
        protectTitle.setAlpha(rec ? 1f : 0.45f);
        protectSub.setAlpha(rec ? 1f : 0.45f);

        String thermal = DashcamService.thermalNote;
        String audioNote = DashcamService.audioNote;
        String recovered = DashcamService.recoveredNote;
        subText.setText("Keeping the last " + prefs.getInt("retention", 15) + " min"
                + (prefs.getBoolean("audio", true) ? "  ·  sound on" : "")
                + (audioNote.isEmpty() ? "" : "  ·  " + audioNote)
                + (thermal.isEmpty() ? "" : "  ·  " + thermal)
                + (recovered.isEmpty() ? "" : "  ·  " + recovered));
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (locked) {
                ui.postDelayed(this, 1000);
                return;
            }
            boolean rec = isRecording();
            if (rec) {
                startRequested = false;
            } else if (startRequested
                    && System.currentTimeMillis() - startRequestedAt > 20_000) {
                // The service never came up; let the preview come back.
                startRequested = false;
            }
            if (rec != lastRunning) render();

            // Recording owns the cameras; idle means the preview engine should own them.
            if (rec) {
                stopPreviewEngine();
            } else {
                startPreviewEngine();
            }

            if (rec) {
                long s = Math.max(0, (System.currentTimeMillis() - DashcamService.startedAt) / 1000);
                timerText.setText(String.format(Locale.US, "%02d:%02d:%02d",
                        s / 3600, (s % 3600) / 60, s % 60));
                if (recTile != null) {
                    recTile.setText(String.format(Locale.US, "%d:%02d", s / 60, s % 60));
                }
            } else {
                timerText.setText("");
                if (recTile != null) {
                    recTile.setText("—");
                }
            }
            if (camsLabel != null) {
                String mode = prefs.getString("mode", "back");
                camsLabel.setText("both".equals(mode) ? "rear + front"
                        : "front".equals(mode) ? "front camera" : "rear camera");
            }

            try {
                JSONObject st = new JSONObject(NativeBridge.nativeStatus());
                // The engine counters are the live session: they reset when
                // the engine stops, so idle they read 0 while RECENT lists
                // clips on disk. When idle show the disk counts
                // refreshRecent cached from the same file list RECENT
                // shows, so the tiles and RECENT can never disagree
                // (S23 FE, 2026-12-05: "0 batches · 0 MB" / "0 CLIPS"
                // next to three thumbnails). While recording the live
                // session is the truth. Before the first refresh
                // completes, fall back to the engine stats.
                long segments = st.optLong("segments", 0);
                long mb = st.optLong("bytes", 0) / (1024 * 1024);
                if (!rec && diskClips >= 0) {
                    segments = diskClips;
                    mb = diskBytes / (1024 * 1024);
                }
                long lockedClips = st.optLong("locked", 0);
                String recovered = DashcamService.recoveredNote;
                subText.setText("Keeping the last " + prefs.getInt("retention", 15) + " min  ·  "
                        + segments + " batches  ·  " + mb + " MB"
                        + (lockedClips > 0 ? "  ·  " + lockedClips + " locked" : "")
                        + (recovered.isEmpty() ? "" : "  ·  " + recovered));
                if (clipsTile != null) {
                    clipsTile.setText(String.valueOf(segments));
                }
                if (freeTile != null) {
                    try {
                        android.os.StatFs fs = new android.os.StatFs(
                                Storage.writeDir(MainActivity.this).getAbsolutePath());
                        long gb = fs.getAvailableBytes() / (1024L * 1024 * 1024);
                        freeTile.setText(gb >= 1 ? gb + " GB"
                                : (fs.getAvailableBytes() / (1024 * 1024)) + " MB");
                    } catch (Throwable ignored) {
                    }
                }
                String err = st.optString("error", "");
                boolean low = st.optBoolean("low_space", false);
                if (!err.isEmpty()) {
                    errorText.setText("⚠ " + err);
                    errorText.setVisibility(View.VISIBLE);
                } else if (low) {
                    errorText.setText("⚠ Storage almost full — the oldest clips are being deleted"
                            + " to keep recording");
                    errorText.setVisibility(View.VISIBLE);
                } else if (!rec && !previewError.isEmpty()) {
                    errorText.setText("⚠ " + previewError);
                    errorText.setVisibility(View.VISIBLE);
                } else if (!rec && !StartFailure.last.isEmpty()) {
                    // A start that failed used to be invisible: the service refused, the
                    // exception was swallowed, and the button simply did nothing.
                    errorText.setText("⚠ Recording could not start — " + StartFailure.last);
                    errorText.setVisibility(View.VISIBLE);
                } else {
                    errorText.setVisibility(View.GONE);
                }
            } catch (Throwable ignored) {
            }

            // The transform is computed from the view's size: re-assert it
            // every second, whatever path left it stale. The tick used to
            // only re-render on a recording-state change, so a matrix that
            // went stale after first layout was never healed (S23 FE,
            // 2026-12-06: a 912x514 picture in a 986x554 box, top-left
            // aligned, rounding on one corner only). Two setTransform calls
            // a second are negligible, and applyPreviewTransforms skips
            // hidden boxes.
            applyPreviewTransforms();

            ui.postDelayed(this, 1000);
        }
    };

    private String summarise(String json) {
        try {
            JSONArray arr = new JSONArray(json);
            int back = 0, front = 0;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject c = arr.getJSONObject(i);
                if (c.optInt("facing", -1) == 1) back++;
                else front++;
            }
            return back + " rear / " + front + " front sensors";
        } catch (Throwable t) {
            return "";
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // A locked app must not open the camera behind a PIN prompt.
        if (AppLock.gate(this)) {
            locked = true;
            stopPreviewEngine();
            return;
        }
        locked = false;
        resumed = true;
        try {
            sensorsText.setText(summarise(NativeBridge.nativeListCameras()));
        } catch (Throwable ignored) {
        }
        render();
        // Surfaces may already exist; if not, surfaceCreated() will start it.
        ui.postDelayed(this::startPreviewEngine, 300);
    }

    @Override
    protected void onPause() {
        resumed = false;
        stopPreviewEngine();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacks(tick);
        if (inProcess) {
            try {
                NativeBridge.nativeStop();
            } catch (Throwable ignored) {
            }
            inProcess = false;
        }
        releaseSoftPreview();
        attachPreview(0, null);
        attachPreview(1, null);
        super.onDestroy();
    }
}
