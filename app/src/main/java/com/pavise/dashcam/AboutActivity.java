package com.pavise.dashcam;

import android.app.Activity;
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
 * user is actually running — including the version code, because that is what `adb` reports
 * and it is the difference between "it did not update" and "it updated and did not change".
 *
 * How updates arrive depends on the flavour: the GitHub build updates through Obtainium
 * (see Obtainium, in the GitHub source set), the Play build through Google Play. This
 * screen shows the card for whichever flavour was built — it never mentions the other
 * one's updater.
 */
public class AboutActivity extends Activity {

    static final String REPO = "https://github.com/hitduress67/pavise";
    static final String RELEASES = REPO + "/releases/latest";
    // Canonical Play listing URL. The listing does not exist yet — this is the
    // URL it will have as package com.pavise.dashcam.play. Until it exists the
    // link opens Play to a not-found page; see dist-NOTES.md.
    static final String PLAY_URL =
            "https://play.google.com/store/apps/details?id=com.pavise.dashcam.play";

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

        // ---- how it gets updated: one card per flavour. The GitHub card is
        // built by Obtainium (GitHub source set); the Play build has no
        // Obtainium code at all, so its card says so and links to Play.
        LinearLayout updates = Ui.card(this);
        updates.addView(sectionTitle("Install and update"));
        if (BuildFlavour.IS_GITHUB) {
            Obtainium.addUpdateCard(this, updates);
        } else {
            updates.addView(Ui.text(this, "Updates come from Google Play. This build has no"
                    + " in-app update check and nothing that installs APKs.", 11f, Ui.TEXT));
            TextView play = pill("View Pavise on Google Play", Ui.ACCENT);
            play.setOnClickListener(v -> openUrl(PLAY_URL));
            updates.addView(play);
        }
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
    private void openUrl(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Throwable t) {
            Toast.makeText(this, url, Toast.LENGTH_LONG).show();
        }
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
        return "Version " + name + "  ·  build " + code + "  ·  " + BuildFlavour.DIST + "  ·  " + getPackageName();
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

}
