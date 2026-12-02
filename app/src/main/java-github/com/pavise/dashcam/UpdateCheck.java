package com.pavise.dashcam;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * GitHub-only: the "Check for updates" button in Settings.
 *
 * This whole class lives in the GitHub source set (app/src/main/java-github).
 * The Play flavour compiles the stub in app/src/main/java-play instead, whose
 * attach() is empty — so no network code, no GitHub API URL and no APK
 * download ships in the Play APK. SettingsActivity calls attach() behind a
 * BuildFlavour.IS_GITHUB gate either way.
 *
 * The check itself is unchanged from when it lived in SettingsActivity: a
 * button, not a background poll, asking api.github.com for the latest
 * release tag and comparing it with the installed version.
 */
public final class UpdateCheck {

    private UpdateCheck() {}

    /** Build the update button and hint into the Settings ABOUT card. */
    public static void attach(Activity activity, LinearLayout about) {
        TextView updateBtn = Ui.button(activity, "Check for updates", Ui.ACCENT);
        updateBtn.setBackground(Ui.round(Ui.SURF2, Ui.dp(activity, 14)));
        updateBtn.setOnClickListener(v -> checkForUpdates(activity, updateBtn));
        addTop(activity, about, updateBtn, 8);
        TextView aboutHint = Ui.text(activity,
                "Pavise updates itself through Obtainium. This button only asks GitHub what the"
                        + " latest release is.", 10f, Ui.DIM);
        aboutHint.setPadding(0, Ui.dp(activity, 8), 0, 0);
        about.addView(aboutHint);
    }

    private static void addTop(Activity activity, LinearLayout parent, View v, int topDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Ui.dp(activity, topDp);
        parent.addView(v, lp);
    }

    /**
     * Ask GitHub for the latest release tag and compare it with what is installed.
     *
     * Deliberately a button and not a background poll: a dashcam that phones home unasked is
     * not a dashcam anyone should install. Nothing is uploaded, and the only request carries no
     * identity beyond a User-Agent.
     */
    private static void checkForUpdates(Activity activity, final TextView button) {
        final String installed = installedVersion(activity);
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
            activity.runOnUiThread(() -> {
                button.setText("Check for updates");
                button.setEnabled(true);
                if (err != null) {
                    new AlertDialog.Builder(activity)
                            .setTitle("Could not check")
                            .setMessage(err + "\n\nNo internet, or GitHub is unreachable. "
                                    + "Obtainium will still pick updates up on its own.")
                            .setPositiveButton("OK", null)
                            .show();
                    return;
                }
                if (found == null || found.isEmpty()) {
                    new AlertDialog.Builder(activity)
                            .setTitle("Could not read the release")
                            .setMessage("GitHub answered but reported no release tag.")
                            .setPositiveButton("OK", null)
                            .show();
                    return;
                }
                boolean newer = compareVersions(found, installed) > 0;
                new AlertDialog.Builder(activity)
                        .setTitle(newer ? "Version " + found + " is available"
                                : "You are up to date")
                        .setMessage("Installed: " + installed + "\nLatest release: " + found
                                + (newer ? "\n\nObtainium installs it for you. To install it "
                                + "now, open the release page." : ""))
                        .setPositiveButton(newer ? "Open release" : "OK",
                                newer ? (d, w) -> {
                                    try {
                                        activity.startActivity(new Intent(Intent.ACTION_VIEW,
                                                android.net.Uri.parse(page)));
                                    } catch (Throwable ignored) {
                                    }
                                } : null)
                        .setNegativeButton(newer ? "Later" : null, null)
                        .setNeutralButton(newer && !apkUrl.isEmpty() ? "Download APK" : null,
                                newer && !apkUrl.isEmpty() ? (d, w) -> {
                                    try {
                                        activity.startActivity(new Intent(Intent.ACTION_VIEW,
                                                android.net.Uri.parse(apkUrl)));
                                    } catch (Throwable ignored) {
                                    }
                                } : null)
                        .show();
            });
        }, "pavise-update-check").start();
    }

    private static String installedVersion(Activity activity) {
        try {
            return activity.getPackageManager().getPackageInfo(activity.getPackageName(), 0).versionName;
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
}
