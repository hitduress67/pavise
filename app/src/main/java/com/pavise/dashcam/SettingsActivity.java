package com.pavise.dashcam;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/** Everything that is not "start recording". */
public class SettingsActivity extends Activity {

    private static final int REQ_TREE = 42;

    private SharedPreferences prefs;
    private TextView retentionBtn, batchBtn, autoDeleteBtn, batteryBtn, pinBtn, thermalRow, keepBtn;
    private TextView powerHint;
    private TextView locName, locPath, locPath2, locFree, filesCount, filesNewest;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences(Storage.PREFS, MODE_PRIVATE);
        setContentView(build());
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
        TextView title = Ui.text(this, "Settings", 22f, Ui.TEXT);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(title, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        TextView back = Ui.text(this, "Done", 13f, Ui.ACCENT);
        back.setPadding(Ui.dp(this, 12), Ui.dp(this, 8), Ui.dp(this, 4), Ui.dp(this, 8));
        back.setOnClickListener(v -> finish());
        header.addView(back);
        root.addView(header);
        root.addView(new View(this), new LinearLayout.LayoutParams(1, Ui.dp(this, 16)));

        // ---------- recording
        root.addView(Ui.sectionLabel(this, "RECORDING"));
        LinearLayout rec = Ui.card(this);

        retentionBtn = Ui.button(this, "", Ui.ACCENT);
        retentionBtn.setOnClickListener(v -> editRetention());
        rec.addView(labelled("Keep last", retentionBtn));

        TextView camLabel = Ui.fieldLabel(this, "Cameras");
        camLabel.setPadding(0, Ui.dp(this, 14), 0, 0);
        rec.addView(camLabel);
        Ui.Segmented segMode = new Ui.Segmented(this, new String[]{"Back", "Both", "Front"},
                segIndex(prefs.getString("mode", "back"), new String[]{"back", "both", "front"}),
                i -> {
                    prefs.edit().putString("mode",
                            new String[]{"back", "both", "front"}[i]).apply();
                    Toast.makeText(this, "Applies to the next recording",
                            Toast.LENGTH_SHORT).show();
                });
        addTop(rec, segMode, 8);

        TextView lensLabel = Ui.fieldLabel(this, "Rear lens");
        lensLabel.setPadding(0, Ui.dp(this, 14), 0, 0);
        rec.addView(lensLabel);
        Ui.Segmented segLens = new Ui.Segmented(this, new String[]{"Normal", "Wide"},
                segIndex(prefs.getString("lens", "normal"), new String[]{"normal", "wide"}),
                i -> prefs.edit().putString("lens",
                        new String[]{"normal", "wide"}[i]).apply());
        addTop(rec, segLens, 8);

        TextView audioLabel = Ui.fieldLabel(this, "Sound");
        audioLabel.setPadding(0, Ui.dp(this, 14), 0, 0);
        rec.addView(audioLabel);
        Ui.Segmented segAudio = new Ui.Segmented(this, new String[]{"On", "Off"},
                prefs.getBoolean("audio", true) ? 0 : 1,
                i -> prefs.edit().putBoolean("audio", i == 0).apply());
        addTop(rec, segAudio, 8);

        TextView tsLabel = Ui.fieldLabel(this, "Timestamp on video");
        tsLabel.setPadding(0, Ui.dp(this, 14), 0, 0);
        rec.addView(tsLabel);
        Ui.Segmented segTs = new Ui.Segmented(this, new String[]{"Off", "On"},
                prefs.getBoolean("timestamp_overlay", false) ? 1 : 0,
                i -> prefs.edit().putBoolean("timestamp_overlay", i == 1).apply());
        addTop(rec, segTs, 8);
        TextView tsHint = Ui.text(this,
                "Burns the date and time into the video once the compositing pass lands. Off by default; takes effect on the next recording.",
                10f, Ui.DIM);
        tsHint.setPadding(0, Ui.dp(this, 8), 0, 0);
        rec.addView(tsHint);

        batchBtn = Ui.button(this, "", Ui.TEXT);
        batchBtn.setOnClickListener(v -> cycleBatch());
        addTop(rec, labelled("Batch duration", batchBtn), 14);

        // The one lever that actually changes how hard the phone works. 1080p30 costs
        // roughly three times the encoder effort of 720p24, and the encoder is what drains
        // the battery — the retention window only decides how long the files are kept.
        TextView powerLabel = Ui.fieldLabel(this, "Power and quality");
        powerLabel.setPadding(0, Ui.dp(this, 16), 0, 0);
        rec.addView(powerLabel);
        int powerIdx = prefs.getString("profile", "balanced").equals("efficient") ? 0
                : prefs.getString("profile", "balanced").equals("maximum") ? 2 : 1;
        Ui.Segmented segPower = new Ui.Segmented(this,
                new String[]{"Efficient", "Balanced", "Maximum"}, powerIdx, i -> {
                    prefs.edit().putString("profile",
                            i == 0 ? "efficient" : i == 2 ? "maximum" : "balanced").apply();
                    Toast.makeText(this, "Takes effect next time recording starts",
                            Toast.LENGTH_SHORT).show();
                    render();
                });
        addTop(rec, segPower, 8);
        TextView powerHint = Ui.text(this, "", 10f, Ui.DIM);
        powerHint.setPadding(0, Ui.dp(this, 8), 0, 0);
        rec.addView(powerHint);
        this.powerHint = powerHint;

        TextView previewLabel = Ui.fieldLabel(this, "Live preview");
        previewLabel.setPadding(0, Ui.dp(this, 16), 0, 0);
        rec.addView(previewLabel);
        int previewIdx = "software".equals(prefs.getString("preview_mode", "auto")) ? 1 : 0;
        Ui.Segmented segPreview = new Ui.Segmented(this,
                new String[]{"Automatic", "On-screen"}, previewIdx, i -> {
                    prefs.edit().putString("preview_mode", i == 1 ? "software" : "auto").apply();
                    render();
                });
        addTop(rec, segPreview, 8);
        TextView previewHint = Ui.text(this,
                "Automatic uses the camera's own surface. If your phone shows a blank preview, "
                        + "On-screen paints the frames instead — it always shows, but uses more CPU.",
                10f, Ui.DIM);
        previewHint.setPadding(0, Ui.dp(this, 8), 0, 0);
        rec.addView(previewHint);

        autoDeleteBtn = Ui.button(this, "", Ui.TEXT);
        autoDeleteBtn.setOnClickListener(v -> editMaxAge());
        addTop(rec, labelled("Auto-delete after", autoDeleteBtn), 10);

        TextView impactLabel = Ui.fieldLabel(this, "Impact lock");
        impactLabel.setPadding(0, Ui.dp(this, 14), 0, 0);
        rec.addView(impactLabel);
        Ui.Segmented segImpact = new Ui.Segmented(this, ImpactMonitor.LABELS,
                Math.max(0, Math.min(3, prefs.getInt("impact", 0))),
                i -> prefs.edit().putInt("impact", i).apply());
        addTop(rec, segImpact, 8);

        TextView impactHint = Ui.text(this,
                "Detects a jolt and keeps that clip even after the loop would have "
                        + "overwritten it. Off by default.", 10f, Ui.DIM);
        impactHint.setPadding(0, Ui.dp(this, 8), 0, 0);
        rec.addView(impactHint);

        TextView parkingLabel = Ui.fieldLabel(this, "Parking mode");
        parkingLabel.setPadding(0, Ui.dp(this, 14), 0, 0);
        rec.addView(parkingLabel);
        Ui.Segmented segParking = new Ui.Segmented(this, new String[]{"Off", "On"},
                prefs.getBoolean("parking_mode", false) ? 1 : 0,
                i -> {
                    prefs.edit().putBoolean("parking_mode", i == 1).apply();
                    Toast.makeText(this, i == 1
                            ? "Parking mode on — it slows a recording that is already running"
                            : "Parking mode off", Toast.LENGTH_SHORT).show();
                });
        addTop(rec, segParking, 8);
        TextView parkingHint = Ui.text(this,
                "When the phone is still for a minute, plugged in to charge and the screen "
                        + "is off, Pavise records at 5 fps instead of full speed to save battery. "
                        + "It never starts recording on its own. Unplug it, move it or turn the "
                        + "screen on and it returns to full speed.",
                10f, Ui.DIM);
        parkingHint.setPadding(0, Ui.dp(this, 8), 0, 0);
        rec.addView(parkingHint);
        root.addView(rec);

        // ---------- storage
        root.addView(Ui.sectionLabel(this, "STORAGE"));
        LinearLayout store = Ui.card(this);
        store.addView(Ui.fieldLabel(this, "Saving to"));
        locName = Ui.text(this, "", 15f, Ui.TEXT);
        locName.setTypeface(Typeface.DEFAULT_BOLD);
        locName.setPadding(0, Ui.dp(this, 4), 0, 0);
        store.addView(locName);
        locPath = Ui.mono(this, "", 9f);
        locPath.setPadding(0, Ui.dp(this, 7), 0, 0);
        store.addView(locPath);
        locPath2 = Ui.mono(this, "", 9f);
        store.addView(locPath2);
        locFree = Ui.text(this, "", 11f, Ui.DIM);
        locFree.setPadding(0, Ui.dp(this, 9), 0, 0);
        store.addView(locFree);
        TextView change = Ui.button(this, "Change location", Ui.ACCENT);
        change.setOnClickListener(v -> pickLocation());
        addTop(store, change, 13);
        root.addView(store);

        // ---------- recordings
        root.addView(Ui.sectionLabel(this, "RECORDINGS"));
        LinearLayout files = Ui.card(this);
        filesCount = Ui.text(this, "", 14f, Ui.TEXT);
        filesCount.setTypeface(Typeface.DEFAULT_BOLD);
        files.addView(filesCount);
        filesNewest = Ui.mono(this, "", 9f);
        filesNewest.setPadding(0, Ui.dp(this, 7), 0, 0);
        files.addView(filesNewest);

        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        TextView browse = Ui.button(this, "Browse files", Ui.ACCENT);
        browse.setOnClickListener(v -> showFiles());
        TextView copy = Ui.button(this, "Copy path", Ui.TEXT);
        copy.setOnClickListener(v -> copyPath());
        row1.addView(browse, half(14, 5, 0));
        row1.addView(copy, half(14, 0, 5));
        files.addView(row1);

        TextView export = Ui.button(this, "Export merged movie", Ui.TEXT);
        export.setOnClickListener(v -> exportMerged());
        addTop(files, export, 10);

        keepBtn = Ui.button(this, "", Ui.ACCENT);
        keepBtn.setOnClickListener(v -> keepRecent());
        addTop(files, keepBtn, 10);
        TextView keepHint = Ui.text(this,
                "Moves that footage out of the loop buffer into a Saved folder, where "
                        + "neither the ring buffer nor auto-delete can touch it. The rest "
                        + "of the recording keeps rolling as usual.", 10f, Ui.DIM);
        keepHint.setPadding(0, Ui.dp(this, 8), 0, 0);
        files.addView(keepHint);
        root.addView(files);

        // ---------- background
        root.addView(Ui.sectionLabel(this, "BACKGROUND"));
        LinearLayout bg = Ui.card(this);
        batteryBtn = Ui.button(this, "", Ui.ACCENT);
        batteryBtn.setOnClickListener(v -> Battery.requestExemption(this));
        bg.addView(batteryBtn);
        TextView bgHint = Ui.text(this,
                "Android may kill background apps to save power. Exempting Pavise is what "
                        + "keeps recording alive with the screen off.", 10f, Ui.DIM);
        bgHint.setPadding(0, Ui.dp(this, 10), 0, 0);
        bg.addView(bgHint);

        TextView autoLabel = Ui.fieldLabel(this, "Resume after reboot");
        autoLabel.setPadding(0, Ui.dp(this, 16), 0, 0);
        bg.addView(autoLabel);
        Ui.Segmented segAuto = new Ui.Segmented(this, new String[]{"Off", "On"},
                prefs.getBoolean("autostart", false) ? 1 : 0,
                i -> prefs.edit().putBoolean("autostart", i == 1).apply());
        addTop(bg, segAuto, 8);
        thermalRow = Ui.text(this, "", 10f, Ui.DIM);
        thermalRow.setPadding(0, Ui.dp(this, 10), 0, 0);
        bg.addView(thermalRow);
        root.addView(bg);

        // ---------- security
        root.addView(Ui.sectionLabel(this, "SECURITY"));
        LinearLayout sec = Ui.card(this);
        pinBtn = Ui.button(this, "", Ui.ACCENT);
        pinBtn.setOnClickListener(v -> AppLock.changeDialog(this, this::render));
        sec.addView(pinBtn);
        TextView pinHint = Ui.text(this,
                "A PIN stops anyone who picks the phone up from browsing or deleting your "
                        + "recordings. Recording keeps running while the app is locked.",
                10f, Ui.DIM);
        pinHint.setPadding(0, Ui.dp(this, 10), 0, 0);
        sec.addView(pinHint);

        TextView remove = Ui.button(this, "Remove PIN", Ui.TEXT);
        remove.setOnClickListener(v -> {
            if (!AppLock.isSet(this)) {
                Toast.makeText(this, "No PIN set", Toast.LENGTH_SHORT).show();
                return;
            }
            AppLock.askExistingPin(this, () -> {
                AppLock.clear(this);
                Toast.makeText(this, "PIN removed", Toast.LENGTH_SHORT).show();
                render();
            });
        });
        addTop(sec, remove, 10);
        root.addView(sec);

        // ---------- icon
        root.addView(Ui.sectionLabel(this, "APP ICON"));
        LinearLayout look = Ui.card(this);
        look.addView(Ui.fieldLabel(this, "Launcher icon"));
        Ui.Segmented segIcon = new Ui.Segmented(this, IconSwitcher.LABELS,
                IconSwitcher.current(this), i -> {
            String msg = IconSwitcher.applyAndDescribe(this, i);
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
        });
        addTop(look, segIcon, 8);
        TextView iconHint = Ui.text(this, IconSwitcher.HINT, 10f, Ui.DIM);
        iconHint.setPadding(0, Ui.dp(this, 10), 0, 0);
        look.addView(iconHint);
        root.addView(look);

        // ---------- diagnostics
        root.addView(Ui.sectionLabel(this, "ABOUT"));
        LinearLayout about = Ui.card(this);
        TextView aboutBtn = Ui.button(this, "About Pavise", Ui.TEXT);
        aboutBtn.setOnClickListener(v -> {
            try {
                startActivity(new Intent(this, AboutActivity.class));
            } catch (Throwable ignored) {
            }
        });
        addTop(about, aboutBtn, 0);
        final TextView updateBtn = Ui.button(this, "Check for updates", Ui.ACCENT);
        updateBtn.setBackground(Ui.round(Ui.SURF2, Ui.dp(this, 14)));
        updateBtn.setOnClickListener(v -> checkForUpdates(updateBtn));
        addTop(about, updateBtn, 8);
        TextView aboutHint = Ui.text(this,
                "Pavise updates itself through Obtainium. This button only asks GitHub what the"
                        + " latest release is.", 10f, Ui.DIM);
        aboutHint.setPadding(0, Ui.dp(this, 8), 0, 0);
        about.addView(aboutHint);
        root.addView(about);

        root.addView(Ui.sectionLabel(this, "DIAGNOSTICS"));
        LinearLayout diag = Ui.card(this);
        TextView diagBtn = Ui.button(this, "Run diagnostics", Ui.ACCENT);
        diagBtn.setOnClickListener(v -> showDiagnostics());
        diag.addView(diagBtn);
        TextView diagHint = Ui.text(this,
                "Permissions, battery state, engine status and the recording log in one place."
                        + " If something does not work, this is what to send.",
                10f, Ui.DIM);
        diagHint.setPadding(0, Ui.dp(this, 10), 0, 0);
        diag.addView(diagHint);
        root.addView(diag);

        TextView ver = Ui.text(this, "Pavise " + version(), 10f, Ui.DIM);
        ver.setGravity(Gravity.CENTER);
        ver.setPadding(0, Ui.dp(this, 18), 0, 0);
        root.addView(ver);

        scroll.addView(root);
        return scroll;
    }

    /**
     * One screen with everything needed to answer "why doesn't it work?".
     *
     * The native engine mirrors its log to a file in the recording directory, so the
     * camera/encoder reasons travel with the report instead of needing adb.
     */
    /**
     * Ask GitHub for the latest release tag and compare it with what is installed.
     *
     * Deliberately a button and not a background poll: a dashcam that phones home unasked is
     * not a dashcam anyone should install. Nothing is uploaded, and the only request carries no
     * identity beyond a User-Agent.
     */
    private void checkForUpdates(final TextView button) {
        final String installed = installedVersion();
        button.setText("Checking…");
        button.setEnabled(false);
        new Thread(() -> {
            String latest = null;
            String apk = "";
            String url = AboutActivity.RELEASES;
            String error = null;
            java.net.HttpURLConnection c = null;
            try {
                c = (java.net.HttpURLConnection) new java.net.URL(
                        "https://api.github.com/repos/hitduress67/pavise/releases/latest")
                        .openConnection();
                c.setRequestProperty("User-Agent", "Pavise/" + installed);
                c.setRequestProperty("Accept", "application/vnd.github+json");
                c.setConnectTimeout(8000);
                c.setReadTimeout(8000);
                int code = c.getResponseCode();
                if (code != 200) {
                    error = "GitHub answered " + code;
                } else {
                    java.io.InputStream in = c.getInputStream();
                    java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
                    byte[] chunk = new byte[4096];
                    int n;
                    while ((n = in.read(chunk)) > 0) {
                        buf.write(chunk, 0, n);
                    }
                    in.close();
                    org.json.JSONObject o = new org.json.JSONObject(buf.toString("UTF-8"));
                    latest = o.optString("tag_name", "");
                    // Pick the APK for this phone's ABI when the release ships more than one.
                    String abi = android.os.Build.SUPPORTED_ABIS.length > 0
                            ? android.os.Build.SUPPORTED_ABIS[0] : "";
                    org.json.JSONArray assets = o.optJSONArray("assets");
                    if (assets != null) {
                        for (int i = 0; i < assets.length(); i++) {
                            org.json.JSONObject a = assets.optJSONObject(i);
                            if (a == null) {
                                continue;
                            }
                            String assetName = a.optString("name", "");
                            String assetUrl = a.optString("browser_download_url", "");
                            if (!assetName.endsWith(".apk") || assetUrl.isEmpty()) {
                                continue;
                            }
                            if (apk.isEmpty()) {
                                apk = assetUrl;
                            }
                            if (!abi.isEmpty() && assetName.contains(abi)) {
                                apk = assetUrl;
                                break;
                            }
                        }
                    }
                    if (latest.startsWith("v")) {
                        latest = latest.substring(1);
                    }
                    String html = o.optString("html_url", "");
                    if (!html.isEmpty()) {
                        url = html;
                    }
                }
            } catch (Throwable t) {
                error = t.getClass().getSimpleName() + (t.getMessage() == null
                        ? "" : ": " + t.getMessage());
            } finally {
                if (c != null) {
                    try {
                        c.disconnect();
                    } catch (Throwable ignored) {
                    }
                }
            }
            final String found = latest;
            final String err = error;
            final String page = url;
            final String apkUrl = apk;
            runOnUiThread(() -> {
                button.setText("Check for updates");
                button.setEnabled(true);
                if (err != null) {
                    new AlertDialog.Builder(this)
                            .setTitle("Could not check")
                            .setMessage(err + "\n\nNo internet, or GitHub is unreachable. "
                                    + "Obtainium will still pick updates up on its own.")
                            .setPositiveButton("OK", null)
                            .show();
                    return;
                }
                if (found == null || found.isEmpty()) {
                    new AlertDialog.Builder(this)
                            .setTitle("Could not read the release")
                            .setMessage("GitHub answered but reported no release tag.")
                            .setPositiveButton("OK", null)
                            .show();
                    return;
                }
                boolean newer = compareVersions(found, installed) > 0;
                new AlertDialog.Builder(this)
                        .setTitle(newer ? "Version " + found + " is available"
                                : "You are up to date")
                        .setMessage("Installed: " + installed + "\nLatest release: " + found
                                + (newer ? "\n\nObtainium installs it for you. To install it "
                                + "now, open the release page." : ""))
                        .setPositiveButton(newer ? "Open release" : "OK",
                                newer ? (d, w) -> {
                                    try {
                                        startActivity(new Intent(Intent.ACTION_VIEW,
                                                android.net.Uri.parse(page)));
                                    } catch (Throwable ignored) {
                                    }
                                } : null)
                        .setNegativeButton(newer ? "Later" : null, null)
                        .setNeutralButton(newer && !apkUrl.isEmpty() ? "Download APK" : null,
                                newer && !apkUrl.isEmpty() ? (d, w) -> {
                                    try {
                                        startActivity(new Intent(Intent.ACTION_VIEW,
                                                android.net.Uri.parse(apkUrl)));
                                    } catch (Throwable ignored) {
                                    }
                                } : null)
                        .show();
            });
        }, "pavise-update-check").start();
    }

    private String installedVersion() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Throwable t) {
            return "?";
        }
    }

    /** 1 when {@code a} is newer than {@code b}. Missing parts count as 0. */
    private static int compareVersions(String a, String b) {
        String[] pa = a.split("[.-]");
        String[] pb = b.split("[.-]");
        for (int i = 0; i < Math.max(pa.length, pb.length); i++) {
            int x = 0, y = 0;
            try {
                x = i < pa.length ? Integer.parseInt(pa[i].replaceAll("[^0-9]", "")) : 0;
            } catch (Throwable ignored) {
            }
            try {
                y = i < pb.length ? Integer.parseInt(pb[i].replaceAll("[^0-9]", "")) : 0;
            } catch (Throwable ignored) {
            }
            if (x != y) {
                return x > y ? 1 : -1;
            }
        }
        return 0;
    }

    private void showDiagnostics() {
        final StringBuilder sb = new StringBuilder();
        sb.append("Pavise ").append(version()).append('\n');
        sb.append("Android ").append(android.os.Build.VERSION.RELEASE)
                .append(" (API ").append(android.os.Build.VERSION.SDK_INT).append(")\n");
        sb.append(android.os.Build.MANUFACTURER).append(' ')
                .append(android.os.Build.MODEL).append("\n\n");

        sb.append("Camera permission : ").append(Setup.camera(this) ? "granted" : "DENIED").append('\n');
        sb.append("Microphone        : ").append(Setup.mic(this) ? "granted" : "DENIED").append('\n');
        sb.append("Notifications     : ").append(Setup.notifications(this) ? "granted" : "DENIED").append('\n');
        sb.append("Battery exemption : ").append(Battery.isExempt(this) ? "yes" : "NO").append('\n');
        sb.append("Recording         : ").append(DashcamService.isRunning ? "running" : "idle").append('\n');
        if (!DashcamService.audioNote.isEmpty()) {
            sb.append("Audio note        : ").append(DashcamService.audioNote).append('\n');
        }
        if (!DashcamService.thermalNote.isEmpty()) {
            sb.append("Thermal note      : ").append(DashcamService.thermalNote).append('\n');
        }
        sb.append("Profile           : ").append(prefs.getString("profile", "balanced")).append('\n');
        sb.append("Cameras / lens    : ").append(prefs.getString("mode", "back"))
                .append(" / ").append(prefs.getString("lens", "normal")).append('\n');

        File dir = Storage.writeDir(this);
        long freeMb = 0;
        try {
            android.os.StatFs st = new android.os.StatFs(dir.getAbsolutePath());
            freeMb = st.getAvailableBytes() / (1024 * 1024);
        } catch (Throwable ignored) {
        }
        sb.append("Saving to         : ").append(dir).append(" (").append(freeMb).append(" MB free)\n\n");

        try {
            sb.append("native version: ").append(NativeBridge.nativeVersion()).append('\n');
        } catch (Throwable t) {
            sb.append("native version: unavailable (").append(t).append(")\n");
        }
        try {
            sb.append("engine status : ").append(NativeBridge.nativeStatus()).append("\n\n");
        } catch (Throwable t) {
            sb.append("engine status : unavailable (").append(t).append(")\n\n");
        }

        File log = new File(dir, "pavise.log");
        String startErrors = StartFailure.text(this);
        if (!startErrors.isEmpty()) {
            sb.append("--- why the last start failed ---\n").append(startErrors).append('\n');
        }
        sb.append("--- ui.log (what the app itself saw) ---\n").append(PaviseLog.tail(3000))
                .append('\n');
        sb.append("--- pavise.log ---\n").append(tail(log, 8000));

        ScrollView scroll = new ScrollView(this);
        TextView tv = Ui.mono(this, sb.toString(), 9f);
        tv.setTextIsSelectable(true);
        int p = Ui.dp(this, 14);
        tv.setPadding(p, p, p, p);
        scroll.addView(tv);

        new AlertDialog.Builder(this)
                .setTitle("Diagnostics")
                .setView(scroll)
                .setPositiveButton("Close", null)
                .setNeutralButton("Share", (d, w) -> shareDiagnostics(sb.toString(), log))
                .show();
    }

    private static String tail(File f, int maxBytes) {
        if (f == null || !f.isFile()) {
            return "(no log yet — it is written while recording)\n";
        }
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
            long len = raf.length();
            long from = Math.max(0, len - maxBytes);
            raf.seek(from);
            byte[] buf = new byte[(int) (len - from)];
            raf.readFully(buf);
            return new String(buf, "UTF-8");
        } catch (Throwable t) {
            return "(could not read the log: " + t + ")\n";
        }
    }

    private void shareDiagnostics(String body, File log) {
        try {
            Intent i = new Intent(Intent.ACTION_SEND);
            i.setType("text/plain");
            i.putExtra(Intent.EXTRA_SUBJECT, "Pavise diagnostics");
            i.putExtra(Intent.EXTRA_TEXT, body);
            startActivity(Intent.createChooser(i, "Send diagnostics"));
        } catch (Throwable t) {
            Toast.makeText(this, "Could not share: " + t, Toast.LENGTH_SHORT).show();
        }
    }

    private static int segIndex(String value, String[] order) {
        for (int i = 0; i < order.length; i++) if (order[i].equals(value)) return i;
        return 0;
    }

    private LinearLayout.LayoutParams half(int top, int right, int left) {
        LinearLayout.LayoutParams lp =
                new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.topMargin = Ui.dp(this, top);
        lp.rightMargin = Ui.dp(this, right);
        lp.leftMargin = Ui.dp(this, left);
        return lp;
    }

    private LinearLayout labelled(String label, TextView control) {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.addView(Ui.fieldLabel(this, label));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Ui.dp(this, 8);
        l.addView(control, lp);
        return l;
    }

    private void addTop(LinearLayout parent, View v, int topDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Ui.dp(this, topDp);
        parent.addView(v, lp);
    }

    private String version() {
        try {
            return NativeBridge.nativeVersion();
        } catch (Throwable t) {
            return "0.14.1";
        }
    }

    // ------------------------------------------------------------ editing

    private void editRetention() {
        final EditText in = new EditText(this);
        in.setInputType(InputType.TYPE_CLASS_NUMBER);
        in.setText(String.valueOf(prefs.getInt("retention", 15)));
        in.setHint("minutes (1 – 1440)");
        new AlertDialog.Builder(this)
                .setTitle("Keep recordings for")
                .setMessage("Minutes of continuous loop to keep. Oldest batches are deleted "
                        + "automatically.")
                .setView(in)
                .setPositiveButton("Save", (d, w) -> {
                    try {
                        int v = Integer.parseInt(in.getText().toString().trim());
                        prefs.edit().putInt("retention", Math.max(1, Math.min(1440, v))).apply();
                        render();
                    } catch (Exception e) {
                        Toast.makeText(this, "Enter a whole number", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void cycleBatch() {
        int[] opts = {30, 60, 120, 300};
        int cur = prefs.getInt("segment", 60);
        int i = 0;
        for (int k = 0; k < opts.length; k++) if (opts[k] == cur) i = k;
        prefs.edit().putInt("segment", opts[(i + 1) % opts.length]).apply();
        render();
    }

    private void editMaxAge() {
        final String[] labels = {"Off (ring buffer only)", "1 day", "3 days", "7 days", "30 days"};
        final int[] vals = {0, 1, 3, 7, 30};
        new AlertDialog.Builder(this)
                .setTitle("Auto-delete old recordings")
                .setItems(labels, (d, w) -> {
                    prefs.edit().putInt("max_age_days", vals[w]).apply();
                    render();
                })
                .show();
    }

    private void pickLocation() {
        final List<Storage.Loc> vols = Storage.volumes(this);
        String[] labels = new String[vols.size() + 1];
        for (int i = 0; i < vols.size(); i++) {
            labels[i] = vols.get(i).label + "  ·  " + Storage.human(freeFor(vols.get(i).path));
        }
        labels[vols.size()] = "Choose a folder…";
        new AlertDialog.Builder(this)
                .setTitle("Save recordings to")
                .setItems(labels, (d, which) -> {
                    if (which == vols.size()) {
                        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                        try {
                            startActivityForResult(i, REQ_TREE);
                        } catch (Throwable t) {
                            Toast.makeText(this, "No folder picker", Toast.LENGTH_SHORT).show();
                        }
                    } else {
                        Storage.setAppVolume(this, vols.get(which).volume);
                        render();
                    }
                })
                .show();
    }

    private long freeFor(String path) {
        try {
            return new android.os.StatFs(path).getAvailableBytes();
        } catch (Throwable t) {
            return -1;
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_TREE && res == RESULT_OK && data != null && data.getData() != null) {
            Storage.persistPermission(this, data);
            Storage.setTree(this, data.getData());
            render();
        }
    }

    private void copyPath() {
        Storage.Loc l = Storage.current(this);
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("Pavise",
                    l.saf ? l.tree : l.path));
            Toast.makeText(this, "Path copied", Toast.LENGTH_SHORT).show();
        }
    }

    // -------------------------------------------------------------- files

    static final class Item {
        String name;
        long size;
        File file;
        Uri uri;
        boolean saved;
    }

    private List<Item> items() {
        List<Item> out = new ArrayList<>();
        Storage.Loc l = Storage.current(this);
        if (l.saf) {
            try {
                Uri tree = Uri.parse(l.tree);
                Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(
                        tree, DocumentsContract.getTreeDocumentId(tree));
                android.database.Cursor c = getContentResolver().query(children, new String[]{
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                        DocumentsContract.Document.COLUMN_SIZE}, null, null, null);
                if (c != null) {
                    while (c.moveToNext()) {
                        Item it = new Item();
                        it.uri = DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0));
                        it.name = c.getString(1);
                        it.size = c.getLong(2);
                        out.add(it);
                    }
                    c.close();
                }
            } catch (Throwable ignored) {
            }
            out.sort((a, b) -> b.name.compareTo(a.name));
        } else {
            List<File> files = new ArrayList<>();
            File root = new File(l.path);
            File[] top = root.listFiles();
            if (top != null) {
                for (File f : top) if (f.isFile()) files.add(f);
            }
            // Kept clips live one level down, out of the ring buffer's reach.
            File[] kept = new File(root, "Saved").listFiles();
            if (kept != null) {
                for (File f : kept) if (f.isFile()) files.add(f);
            }
            files.sort((a, b) -> Long.compare(b.lastModified(), a.lastModified()));
            for (File f : files) {
                Item it = new Item();
                it.file = f;
                it.name = f.getName();
                it.size = f.length();
                it.saved = f.getParentFile() != null
                        && "Saved".equals(f.getParentFile().getName());
                out.add(it);
            }
        }
        return out;
    }

    private Uri uriOf(Item it) {
        return it.uri != null ? it.uri : RecordingProvider.uriFor(it.file);
    }

    private void showFiles() {
        final List<Item> list = items();
        if (list.isEmpty()) {
            Toast.makeText(this, "No recordings yet", Toast.LENGTH_SHORT).show();
            return;
        }
        String[] rows = new String[list.size()];
        for (int i = 0; i < list.size(); i++) {
            Item it = list.get(i);
            String mark = it.saved ? "★ " : (it.name.contains("_lock") ? "🔒 " : "");
            rows[i] = mark + it.name + "\n" + Storage.human(it.size);
        }
        new AlertDialog.Builder(this)
                .setTitle(Storage.current(this).label + "  ·  " + list.size() + " files")
                .setItems(rows, (d, w) -> fileActions(list.get(w)))
                .setPositiveButton("Close", null)
                .show();
    }

    private void fileActions(final Item it) {
        new AlertDialog.Builder(this)
                .setTitle(it.name)
                .setItems(new String[]{"Play", "Share", "Delete"}, (d, w) -> {
                    if (w == 0) play(it);
                    else if (w == 1) share(it);
                    else confirmDelete(it);
                })
                .show();
    }

    private void play(Item it) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uriOf(it), "video/mp4");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(i);
        } catch (Throwable t) {
            Toast.makeText(this, "No video player found", Toast.LENGTH_SHORT).show();
        }
    }

    private void share(Item it) {
        try {
            Intent i = new Intent(Intent.ACTION_SEND);
            i.setType("video/mp4");
            i.putExtra(Intent.EXTRA_STREAM, uriOf(it));
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(i, "Share recording"));
        } catch (Throwable t) {
            Toast.makeText(this, "Could not share", Toast.LENGTH_SHORT).show();
        }
    }

    private void confirmDelete(final Item it) {
        new AlertDialog.Builder(this)
                .setTitle("Delete recording?")
                .setMessage(it.name)
                .setPositiveButton("Delete", (d, w) -> {
                    boolean ok;
                    if (it.uri != null) {
                        try {
                            ok = DocumentsContract.deleteDocument(getContentResolver(), it.uri);
                        } catch (Throwable t) {
                            ok = false;
                        }
                    } else {
                        ok = it.file != null && it.file.delete();
                    }
                    Toast.makeText(this, ok ? "Deleted" : "Could not delete",
                            Toast.LENGTH_SHORT).show();
                    render();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** Take the last N minutes out of the loop buffer and keep them permanently. */
    private void keepRecent() {
        if (!DashcamService.isRunning) {
            Toast.makeText(this, "Start recording first — there is nothing in the buffer yet",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        final int mins = prefs.getInt("retention", 15);
        Toast.makeText(this, "Moving the last " + mins + " min out of the buffer…",
                Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            int n;
            try {
                n = NativeBridge.nativeSnapshot(mins);
            } catch (Throwable t) {
                n = -1;
            }
            final int count = n;
            runOnUiThread(() -> {
                if (count > 0) {
                    Toast.makeText(this, count + " clip" + (count == 1 ? "" : "s")
                            + " kept — look for ★ in Browse files", Toast.LENGTH_LONG).show();
                } else if (count == 0) {
                    Toast.makeText(this, "Nothing in the last " + mins
                            + " min yet — record a little longer", Toast.LENGTH_LONG).show();
                } else {
                    Toast.makeText(this, "Could not keep the clips", Toast.LENGTH_SHORT).show();
                }
                render();
            });
        }, "pavise-keep").start();
    }

    private void exportMerged() {
        final List<Item> list = items();
        if (list.isEmpty()) {
            Toast.makeText(this, "Nothing to export", Toast.LENGTH_SHORT).show();
            return;
        }
        Toast.makeText(this, "Merging " + list.size() + " batches…", Toast.LENGTH_SHORT).show();

        new Thread(() -> {
            File work = new File(getCacheDir(), "export");
            if (!work.exists() && !work.mkdirs()) return;
            List<String> paths = new ArrayList<>();
            try {
                for (Item it : list) {
                    if (it.file != null) {
                        paths.add(it.file.getAbsolutePath());
                    } else {
                        File tmp = new File(work, it.name);
                        try (InputStream in = getContentResolver().openInputStream(it.uri);
                             OutputStream out = new java.io.FileOutputStream(tmp)) {
                            if (in == null) continue;
                            byte[] buf = new byte[64 * 1024];
                            int n;
                            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                        }
                        paths.add(tmp.getAbsolutePath());
                    }
                }
                if (paths.isEmpty()) return;
                java.util.Collections.sort(paths);

                File out = new File(work, "PAVISE_merged_" + System.currentTimeMillis() + ".mp4");
                JSONArray arr = new JSONArray();
                for (String p : paths) arr.put(p);

                JSONObject j = new JSONObject(
                        NativeBridge.nativeExport(arr.toString(), out.getAbsolutePath()));
                if (!j.optBoolean("ok", false)) {
                    final String e = j.optString("error", "unknown");
                    runOnUiThread(() -> Toast.makeText(this, "Export failed: " + e,
                            Toast.LENGTH_LONG).show());
                    return;
                }
                final Item merged = new Item();
                merged.file = out;
                merged.name = out.getName();
                merged.size = out.length();
                runOnUiThread(() -> {
                    Toast.makeText(this, "Merged " + Storage.human(merged.size),
                            Toast.LENGTH_LONG).show();
                    fileActions(merged);
                });
            } catch (Throwable t) {
                runOnUiThread(() -> Toast.makeText(this, "Export failed: " + t,
                        Toast.LENGTH_LONG).show());
            }
        }, "pavise-export").start();
    }

    // ------------------------------------------------------------- render

    private static String powerHint(String profile, String mode) {
        String base;
        switch (profile) {
            case "efficient":
                base = "720p / 24 fps / 6 Mbit/s — about a third of the encoder work of Balanced.";
                break;
            case "maximum":
                base = "1080p / 30 fps / 24 Mbit/s — most detail, hottest and thirstiest.";
                break;
            default:
                base = "1080p / 30 fps / 16 Mbit/s — the default balance of detail and battery.";
                break;
        }
        if ("both".equals(mode)) {
            base += " Both cameras roughly doubles the power draw.";
        }
        return base;
    }

    private void render() {
        retentionBtn.setText(prefs.getInt("retention", 15) + " min");
        int seg = prefs.getInt("segment", 60);
        batchBtn.setText(seg < 60 ? seg + " s" : (seg / 60) + " min");
        int age = prefs.getInt("max_age_days", 0);
        autoDeleteBtn.setText(age == 0 ? "Off" : age + " day" + (age == 1 ? "" : "s"));
        batteryBtn.setText(Battery.isExempt(this) ? "Battery: unrestricted ✓"
                : "Allow background recording");
        pinBtn.setText(AppLock.isSet(this) ? "Change PIN" : "Set a PIN");
        keepBtn.setText("Keep the last " + prefs.getInt("retention", 15) + " min");
        if (powerHint != null) {
            powerHint.setText(powerHint(prefs.getString("profile", "balanced"),
                    prefs.getString("mode", "back")));
        }

        int t = Thermal.status(this);
        String tLine = "Device thermal status: " + Thermal.label(t);
        String tAdvice = Thermal.advice(t);
        thermalRow.setText(tAdvice.isEmpty() ? tLine : tLine + " — " + tAdvice);
        thermalRow.setTextColor(Thermal.tooHot(t) ? Ui.AMBER : Ui.DIM);

        Storage.Loc l = Storage.current(this);
        locName.setText(l.label);
        if (l.saf) {
            locPath.setText(l.sub);
            locPath2.setText(shortTree(l.tree));
        } else {
            String p = l.path;
            int cut = p.indexOf("/Android/");
            locPath.setText(cut > 0 ? p.substring(0, cut) : p);
            locPath2.setText(cut > 0 ? p.substring(cut + 1) : "");
        }
        long free = Storage.freeBytes(this);
        locFree.setText(free >= 0 ? Storage.human(free) + " free" : "Free space unknown");

        List<Item> list = items();
        long total = 0;
        for (Item it : list) total += it.size;
        filesCount.setText(list.size() + (list.size() == 1 ? " file" : " files")
                + "  ·  " + Storage.human(total));
        filesNewest.setText(list.isEmpty() ? "No recordings yet" : "Newest: " + list.get(0).name);
    }

    private static String shortTree(String tree) {
        if (tree == null || tree.isEmpty()) return "";
        int i = tree.indexOf("primary:");
        if (i >= 0) return tree.substring(i + 8);
        return tree.length() > 48 ? "…" + tree.substring(tree.length() - 47) : tree;
    }

    @Override
    protected void onResume() {
        super.onResume();
        render();
    }
}
