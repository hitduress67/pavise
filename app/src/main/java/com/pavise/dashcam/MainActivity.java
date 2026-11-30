package com.pavise.dashcam;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Recording screen: live preview, state, and the one button that matters. */
public class MainActivity extends Activity {

    private static final int REQ_PERMS = 41;

    private SharedPreferences prefs;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private TextView stateText, timerText, subText, errorText, primaryBtn, sensorsText, lockBtn;
    private View dot;
    private LinearLayout previewRow;
    private SurfaceView previewBack, previewFront;
    private boolean lastRunning;
    private boolean previewOn;
    private boolean resumed;
    private boolean locked;
    /** Set between pressing Start and the service reporting running — no preview may
     *  open the camera in that window, or the HAL disconnects the loser. */
    private boolean startRequested;
    private long startRequestedAt;
    private long lastPreviewAttempt;
    private String previewError = "";

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences(Storage.PREFS, MODE_PRIVATE);
        IconSwitcher.heal(this);
        setContentView(build());
        requestPerms();
        render();
        ui.post(tick);
    }

    private View build() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Ui.BG);
        scroll.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int m = Ui.dp(this, Ui.MARGIN);
        root.setPadding(m, Ui.dp(this, 22), m, Ui.dp(this, 24));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView mark = Ui.text(this, "PAVISE", 24f, Ui.ACCENT);
        mark.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(mark, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView settingsLink = Ui.text(this, "Settings", 12f, Ui.DIM);
        settingsLink.setPadding(Ui.dp(this, 12), Ui.dp(this, 8), Ui.dp(this, 4), Ui.dp(this, 8));
        settingsLink.setOnClickListener(v ->
                startActivity(new Intent(this, SettingsActivity.class)));
        header.addView(settingsLink);
        root.addView(header, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        root.addView(new View(this), new LinearLayout.LayoutParams(1, Ui.dp(this, 14)));

        // ---- live preview (rear + front)
        previewRow = new LinearLayout(this);
        previewRow.setOrientation(LinearLayout.HORIZONTAL);
        previewBack = makePreview(0);
        previewFront = makePreview(1);

        LinearLayout.LayoutParams left =
                new LinearLayout.LayoutParams(0, Ui.dp(this, 132), 1f);
        left.rightMargin = Ui.dp(this, 4);
        previewRow.addView(previewBack, left);
        LinearLayout.LayoutParams right =
                new LinearLayout.LayoutParams(0, Ui.dp(this, 132), 1f);
        right.leftMargin = Ui.dp(this, 4);
        previewRow.addView(previewFront, right);
        root.addView(previewRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        TextView hint = Ui.text(this, "Live view — rear and front", 9f, Ui.DIM);
        hint.setPadding(Ui.dp(this, 2), Ui.dp(this, 6), 0, 0);
        root.addView(hint);

        root.addView(new View(this), new LinearLayout.LayoutParams(1, Ui.dp(this, 16)));

        // ---- status
        LinearLayout status = Ui.card(this);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        dot = new View(this);
        row.addView(dot, new LinearLayout.LayoutParams(Ui.dp(this, 12), Ui.dp(this, 12)));
        stateText = Ui.text(this, "IDLE", 11f, Ui.DIM);
        stateText.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.leftMargin = Ui.dp(this, 10);
        row.addView(stateText, slp);

        timerText = Ui.text(this, "", 13f, Ui.TEXT);
        timerText.setGravity(Gravity.END);
        timerText.setTypeface(Typeface.MONOSPACE);
        row.addView(timerText, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        status.addView(row);

        subText = Ui.text(this, "", 12f, Ui.DIM);
        subText.setPadding(0, Ui.dp(this, 10), 0, 0);
        status.addView(subText);

        sensorsText = Ui.text(this, "", 10f, Ui.DIM);
        sensorsText.setPadding(0, Ui.dp(this, 5), 0, 0);
        status.addView(sensorsText);

        errorText = Ui.text(this, "", 11f, Ui.AMBER);
        errorText.setPadding(0, Ui.dp(this, 8), 0, 0);
        errorText.setVisibility(View.GONE);
        status.addView(errorText);
        root.addView(status);

        // ---- primary action
        primaryBtn = Ui.text(this, "", 17f, 0xFFFFFFFF);
        primaryBtn.setTypeface(Typeface.DEFAULT_BOLD);
        primaryBtn.setGravity(Gravity.CENTER);
        primaryBtn.setOnClickListener(v -> toggle());
        root.addView(primaryBtn, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(this, 62)));

        // Keep the clip that is being written — the manual version of the impact lock.
        lockBtn = Ui.text(this, "Lock the current clip", 12f, Ui.ACCENT);
        lockBtn.setGravity(Gravity.CENTER);
        lockBtn.setOnClickListener(v -> lockNow());
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(this, 40));
        llp.topMargin = Ui.dp(this, 8);
        root.addView(lockBtn, llp);

        TextView foot = Ui.text(this, "Battery, storage, icon and timings live in Settings",
                10f, Ui.DIM);
        foot.setGravity(Gravity.CENTER);
        foot.setPadding(0, Ui.dp(this, 12), 0, 0);
        root.addView(foot);

        scroll.addView(root);
        return scroll;
    }

    private SurfaceView makePreview(final int slot) {
        SurfaceView v = new SurfaceView(this);
        v.setBackgroundColor(0xFF15120F);
        // Camera2 only accepts supported stream sizes. Leave the surface at its
        // layout size (e.g. 540x330) and createCaptureSession fails; 720p is a size
        // every Android camera supports, and SurfaceView scales it to the view.
        v.getHolder().setFixedSize(1280, 720);
        v.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(SurfaceHolder h) {
                attachPreview(slot, h.getSurface());
                startPreviewEngine();
            }

            @Override
            public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) {
                attachPreview(slot, h.getSurface());
            }

            @Override
            public void surfaceDestroyed(SurfaceHolder h) {
                // Detach so the engine rebuilds its session without a preview
                // output instead of writing into a destroyed buffer queue.
                attachPreview(slot, null);
            }
        });
        return v;
    }

    private void attachPreview(int slot, Surface s) {
        try {
            NativeBridge.nativeSetPreview(slot, s);
        } catch (Throwable ignored) {
        }
    }

    /**
     * Live view while idle. Recording owns the cameras, so a preview-only engine
     * runs whenever nothing is being recorded — otherwise the previews would just
     * be two black rectangles until the user hits Start.
     */
    private void startPreviewEngine() {
        if (previewOn || startRequested || DashcamService.isRunning || !resumed || !hasCamera()) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastPreviewAttempt < 4000) return;   // don't hammer the camera
        lastPreviewAttempt = now;
        try {
            JSONObject cfg = new JSONObject();
            cfg.put("mode", prefs.getString("mode", "back"));
            cfg.put("lens", prefs.getString("lens", "normal"));
            cfg.put("preview_only", true);
            cfg.put("width", 1920);
            cfg.put("height", 1080);
            cfg.put("bitrate", 16000000);
            cfg.put("fps", 30);
            JSONObject r = new JSONObject(NativeBridge.nativeStartPreview(cfg.toString()));
            previewOn = r.optBoolean("ok", false);
            previewError = previewOn ? "" : r.optString("error", "preview failed");
        } catch (Throwable t) {
            previewOn = false;
            previewError = "preview: " + t;
        }
    }

    private void stopPreviewEngine() {
        if (!previewOn) return;
        previewOn = false;
        // Joining the engine's threads can take as long as closing the camera does. On the
        // UI thread that is an input-dispatch timeout waiting to happen, so hand it off.
        final Thread t = new Thread(() -> {
            try {
                NativeBridge.nativeStopPreview();
            } catch (Throwable ignored) {
            }
        }, "pavise-preview-stop");
        t.start();
        try {
            t.join(1500); // give it a moment when called from the Start path
        } catch (InterruptedException ignored) {
        }
    }

    private void applyPreviewVisibility() {
        String mode = prefs.getString("mode", "back");
        boolean back = !mode.equals("front");
        boolean front = !mode.equals("back");
        previewBack.setVisibility(back ? View.VISIBLE : View.GONE);
        previewFront.setVisibility(front ? View.VISIBLE : View.GONE);
        if (!back) attachPreview(0, null);
        if (!front) attachPreview(1, null);
    }

    private void requestPerms() {
        List<String> need = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.CAMERA);
        }
        if (prefs.getBoolean("audio", true)
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.RECORD_AUDIO);
        }
        if (android.os.Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                != PackageManager.PERMISSION_GRANTED) {
            need.add("android.permission.POST_NOTIFICATIONS");
        }
        if (!need.isEmpty()) requestPermissions(need.toArray(new String[0]), REQ_PERMS);
    }

    private boolean hasCamera() {
        return checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    private void toggle() {
        if (locked) return;
        if (!DashcamService.isRunning && !hasCamera()) {
            requestPerms();
            Toast.makeText(this, "Camera permission is required", Toast.LENGTH_SHORT).show();
            return;
        }
        Intent svc = new Intent(this, DashcamService.class);
        if (DashcamService.isRunning) {
            svc.setAction(DashcamService.ACTION_STOP);
            startRequested = false;
            startForegroundService(svc);
        } else {
            svc.setAction(DashcamService.ACTION_START);
            svc.putExtra("retention", prefs.getInt("retention", 15));
            svc.putExtra("mode", prefs.getString("mode", "back"));
            svc.putExtra("lens", prefs.getString("lens", "normal"));
            svc.putExtra("audio", prefs.getBoolean("audio", true));
            svc.putExtra("segment", prefs.getInt("segment", 60));
            svc.putExtra("max_age_days", prefs.getInt("max_age_days", 0));
            primaryBtn.setText("Starting…");
            startRequested = true;
            startRequestedAt = System.currentTimeMillis();
            // Release the cameras from the preview engine first, or the recorder
            // opens them and gets "in use".
            stopPreviewEngine();
            ui.postDelayed(() -> {
                try {
                    startForegroundService(svc);
                } catch (Throwable ignored) {
                }
            }, 350);
        }
        ui.postDelayed(this::render, 900);
    }

    /** Keep the segment being written plus the ones just before it. */
    private void lockNow() {
        if (!DashcamService.isRunning) {
            Toast.makeText(this, "Nothing is recording yet", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            NativeBridge.nativeProtectCurrent();
            Toast.makeText(this, "Locked — this clip now survives the loop buffer",
                    Toast.LENGTH_LONG).show();
        } catch (Throwable t) {
            Toast.makeText(this, "Could not lock the clip", Toast.LENGTH_SHORT).show();
        }
    }

    private void render() {
        boolean rec = DashcamService.isRunning;
        lastRunning = rec;
        applyPreviewVisibility();

        dot.setBackground(Ui.round(rec ? Ui.ACCENT : Ui.STROKE, Ui.dp(this, 6)));
        stateText.setText(rec ? "RECORDING" : "IDLE");
        stateText.setTextColor(rec ? Ui.ACCENT : Ui.DIM);
        primaryBtn.setText(rec ? "Stop recording" : "Start recording");
        primaryBtn.setBackground(Ui.round(rec ? Ui.ACCENT_DK : Ui.ACCENT, Ui.dp(this, 18)));
        lockBtn.setAlpha(rec ? 1f : 0.4f);

        String thermal = DashcamService.thermalNote;
        subText.setText("Keeping the last " + prefs.getInt("retention", 15) + " min"
                + (prefs.getBoolean("audio", true) ? "  ·  sound on" : "")
                + (thermal.isEmpty() ? "" : "  ·  " + thermal));
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (locked) {
                ui.postDelayed(this, 1000);
                return;
            }
            boolean rec = DashcamService.isRunning;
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
            } else {
                timerText.setText("");
            }

            try {
                JSONObject st = new JSONObject(NativeBridge.nativeStatus());
                long mb = st.optLong("bytes", 0) / (1024 * 1024);
                long lockedClips = st.optLong("locked", 0);
                subText.setText("Keeping the last " + prefs.getInt("retention", 15) + " min  ·  "
                        + st.optLong("segments", 0) + " batches  ·  " + mb + " MB"
                        + (lockedClips > 0 ? "  ·  " + lockedClips + " locked" : ""));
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
                } else {
                    errorText.setVisibility(View.GONE);
                }
            } catch (Throwable ignored) {
            }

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
        attachPreview(0, null);
        attachPreview(1, null);
        super.onDestroy();
    }
}
