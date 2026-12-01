package com.pavise.dashcam;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/**
 * What this app is, where it comes from, and how it gets updated.
 *
 * Kept deliberately plain: the repository, the release page, the licence, and the version the
 * user is actually running — including the version code, because that is what Obtainium and
 * `adb` report and it is the difference between "it did not update" and "it updated and did not
 * change".
 */
public class AboutActivity extends Activity {

    static final String REPO = "https://github.com/hitduress67/pavise";
    static final String RELEASES = REPO + "/releases/latest";
    static final String OBTAINIUM_PKG = "dev.imranr.obtainium";
    static final String OBTAINIUM_FDROID = "https://f-droid.org/packages/dev.imranr.obtainium/";
    static final String OBTAINIUM_GITHUB = "https://github.com/ImranR98/Obtainium/releases";

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        View content = build();
        setContentView(content);
        // API 35+ enforces edge-to-edge: draw behind the bars, pad by the insets.
        Ui.edgeToEdge(this, content);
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
        back.setOnClickListener(v -> finish());
        header.addView(back);
        TextView title = Ui.text(this, "About", 20f, Ui.TEXT);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(title, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(header);

        LinearLayout brand = Ui.card(this);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        blp.topMargin = Ui.dp(this, 14);
        brand.setLayoutParams(blp);
        TextView name = Ui.text(this, "PAVISE", 26f, Ui.ACCENT);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        brand.addView(name);
        TextView what = Ui.text(this, "A dashcam that keeps the last stretch of your drive and "
                + "throws the rest away, so you always have the minutes that matter.", 12f, Ui.DIM);
        what.setPadding(0, Ui.dp(this, 6), 0, 0);
        brand.addView(what);
        TextView version = Ui.text(this, versionLine(), 11f, Ui.TEXT);
        version.setPadding(0, Ui.dp(this, 12), 0, 0);
        brand.addView(version);
        root.addView(brand);

        LinearLayout links = Ui.card(this);
        links.addView(sectionTitle("Source"));
        links.addView(link("Repository — github.com/hitduress67/pavise", REPO));
        links.addView(link("Latest release", RELEASES));
        links.addView(link("Report a problem", REPO + "/issues"));
        root.addView(links);

        // ---- how to install it and how it gets updated, in the order a new user needs it
        LinearLayout updates = Ui.card(this);
        updates.addView(sectionTitle("Install and update"));

        boolean haveObtainium = obtainiumInstalled();
        TextView status = Ui.text(this, haveObtainium
                ? "Obtainium is installed. Add Pavise once and it will keep itself up to date."
                : "Obtainium is not installed. It is a small, free app store for updates from "
                + "GitHub — it is how Pavise updates itself without the Play Store.",
                11f, haveObtainium ? Ui.TEXT : Ui.AMBER);
        status.setPadding(0, 0, 0, Ui.dp(this, 12));
        updates.addView(status);

        if (haveObtainium) {
            TextView add = pill("Add Pavise to Obtainium", Ui.ACCENT);
            add.setOnClickListener(v -> addToObtainium(true));
            updates.addView(add);

            TextView copy = Ui.text(this, "Copy the repository address instead", 11f, Ui.ACCENT);
            copy.setPadding(0, Ui.dp(this, 12), 0, 0);
            copy.setOnClickListener(v -> copyRepo());
            updates.addView(copy);
        } else {
            updates.addView(steps(new String[]{
                    "1.  Install Obtainium from F-Droid or from its GitHub releases (buttons below).",
                    "2.  Come back here and tap \"Add Pavise to Obtainium\" — the address has to be"
                            + " added once.",
                    "3.  From then on, each new Pavise release arrives on its own. Obtainium picks"
                            + " the right APK for your phone.",
            }));

            TextView getFdroid = pill("Get Obtainium (F-Droid)", Ui.ACCENT);
            getFdroid.setOnClickListener(v -> openUrl(OBTAINIUM_FDROID));
            LinearLayout.LayoutParams fdLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            fdLp.topMargin = Ui.dp(this, 4);
            updates.addView(getFdroid, fdLp);

            TextView getGithub = Ui.text(this, "Get Obtainium from GitHub instead", 11f, Ui.ACCENT);
            getGithub.setPadding(0, Ui.dp(this, 12), 0, 0);
            getGithub.setOnClickListener(v -> openUrl(OBTAINIUM_GITHUB));
            updates.addView(getGithub);

            TextView tryAdd = Ui.text(this, "Already have it? Add Pavise now", 11f, Ui.ACCENT);
            tryAdd.setPadding(0, Ui.dp(this, 12), 0, 0);
            tryAdd.setOnClickListener(v -> addToObtainium(false));
            updates.addView(tryAdd);
        }

        TextView manualTitle = Ui.text(this, "No Obtainium at all", 11f, Ui.TEXT);
        manualTitle.setTypeface(Typeface.DEFAULT_BOLD);
        manualTitle.setPadding(0, Ui.dp(this, 16), 0, Ui.dp(this, 4));
        updates.addView(manualTitle);
        updates.addView(steps(new String[]{
                "You can also download the APK yourself from the releases page and install it. "
                        + "Nothing breaks — you just have to come back and do it again for each "
                        + "new version.",
                "Android will warn that the file is from outside the Play Store. That is expected "
                        + "for a sideloaded app: allow it for your browser or file manager once.",
        }));
        TextView apk = pill("Download the latest APK", Ui.SURF2);
        apk.setTextColor(Ui.TEXT);
        apk.setOnClickListener(v -> openUrl(RELEASES));
        LinearLayout.LayoutParams apkLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        apkLp.topMargin = Ui.dp(this, 6);
        updates.addView(apk, apkLp);
        root.addView(updates);

        LinearLayout legal = Ui.card(this);
        legal.addView(sectionTitle("Licence"));
        TextView lic = Ui.text(this, "Free software under the GNU General Public Licence, "
                + "version 3. You may use, study, share and modify it under those terms.", 11f,
                Ui.DIM);
        lic.setPadding(0, Ui.dp(this, 6), 0, 0);
        legal.addView(lic);
        legal.addView(link("GNU GPL v3", "https://www.gnu.org/licenses/gpl-3.0.html"));
        root.addView(legal);

        LinearLayout tools = Ui.card(this);
        tools.addView(sectionTitle("This device"));
        TextView diag = pill("Diagnostics and logs", Ui.TEXT);
        diag.setOnClickListener(v -> {
            try {
                startActivity(new Intent(this, SettingsActivity.class));
                Toast.makeText(this, "Diagnostics are at the bottom of Settings",
                        Toast.LENGTH_LONG).show();
            } catch (Throwable ignored) {
            }
        });
        tools.addView(diag);
        root.addView(tools);

        scroll.addView(root);
        return scroll;
    }

    /** Whether Obtainium is installed, so the screen can tell the truth instead of assuming. */
    private boolean obtainiumInstalled() {
        try {
            getPackageManager().getPackageInfo(OBTAINIUM_PKG, 0);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Hand Pavise to Obtainium.
     *
     * Obtainium registers the `obtainium://` scheme: `obtainium://app/<json>` shows its own
     * confirmation dialog with the config, which is one tap plus one confirm — much better than
     * asking someone to open Obtainium, remember a URL and paste it. When it is not installed the
     * scheme throws, so the redirect page is used instead: it tries the app link and falls back to
     * a "get Obtainium" prompt.
     */
    private void addToObtainium(boolean installed) {
        String json = "{\"id\":\"com.pavise.dashcam\",\"url\":\"" + REPO
                + "\",\"author\":\"hitduress67\",\"name\":\"Pavise\"}";
        String deep = "obtainium://app/" + Uri.encode(json);
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(deep)));
            return;
        } catch (Throwable ignored) {
        }
        if (installed) {
            // Installed but the scheme was refused: fall back to a share, which Obtainium
            // rewrites into the same "add" flow.
            try {
                Intent share = new Intent(Intent.ACTION_SEND);
                share.setType("text/plain");
                share.putExtra(Intent.EXTRA_TEXT, REPO);
                share.setPackage(OBTAINIUM_PKG);
                startActivity(share);
                return;
            } catch (Throwable ignored) {
            }
        }
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(
                    "https://apps.obtainium.imranr.dev/redirect?r=" + Uri.encode(deep))));
            return;
        } catch (Throwable ignored) {
        }
        copyRepo();
        Toast.makeText(this, "Copied the address — paste it into Obtainium", Toast.LENGTH_LONG)
                .show();
    }

    private void copyRepo() {
        try {
            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                    getSystemService(CLIPBOARD_SERVICE);
            cm.setPrimaryClip(android.content.ClipData.newPlainText("Pavise repository", REPO));
            Toast.makeText(this, "Repository address copied", Toast.LENGTH_SHORT).show();
        } catch (Throwable t) {
            Toast.makeText(this, REPO, Toast.LENGTH_LONG).show();
        }
    }

    private void openUrl(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Throwable t) {
            Toast.makeText(this, url, Toast.LENGTH_LONG).show();
        }
    }

    /** A numbered block of small print, so instructions are not one dense paragraph. */
    private LinearLayout steps(String[] lines) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        for (String line : lines) {
            TextView t = Ui.text(this, line, 11f, Ui.DIM);
            t.setPadding(0, 0, 0, Ui.dp(this, 8));
            box.addView(t);
        }
        return box;
    }

    private String versionLine() {
        String name = "?";
        long code = 0;
        try {
            android.content.pm.PackageInfo p = getPackageManager()
                    .getPackageInfo(getPackageName(), 0);
            name = p.versionName;
            code = Build.VERSION.SDK_INT >= 28 ? p.getLongVersionCode() : p.versionCode;
        } catch (Throwable ignored) {
        }
        return "Version " + name + "  ·  build " + code + "  ·  " + getPackageName();
    }

    private TextView sectionTitle(String s) {
        TextView t = Ui.text(this, s.toUpperCase(java.util.Locale.US), 10f, Ui.DIM);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, 0, 0, Ui.dp(this, 8));
        return t;
    }

    private TextView link(String label, final String url) {
        TextView t = Ui.text(this, label, 12f, Ui.ACCENT);
        t.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 8));
        t.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
            } catch (Throwable e) {
                Toast.makeText(this, url, Toast.LENGTH_LONG).show();
            }
        });
        return t;
    }

    private TextView pill(String label, int color) {
        TextView t = Ui.text(this, label, 12f, Ui.BG);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setGravity(Gravity.CENTER);
        t.setBackground(Ui.round(color, Ui.dp(this, 14)));
        t.setPadding(Ui.dp(this, 16), Ui.dp(this, 12), Ui.dp(this, 16), Ui.dp(this, 12));
        return t;
    }

    private void openObtainium() {
        // Obtainium's package is dev.imranr.obtainium; anything else opens the repository page,
        // which Obtainium can then be pointed at by hand.
        try {
            Intent i = getPackageManager().getLaunchIntentForPackage("dev.imranr.obtainium");
            if (i != null) {
                startActivity(i);
                return;
            }
        } catch (Throwable ignored) {
        }
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(REPO)));
        } catch (ActivityNotFoundException e) {
            new AlertDialog.Builder(this)
                    .setTitle("No browser found")
                    .setMessage("Open this address in Obtainium:\n\n" + REPO)
                    .setPositiveButton("Close", null)
                    .show();
        }
    }
}
