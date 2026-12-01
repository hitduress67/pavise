package com.pavise.dashcam;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

/**
 * GitHub-only: everything about Obtainium.
 *
 * This whole class lives in the GitHub source set (app/src/main/java-github).
 * The Play flavour compiles the stub in app/src/main/java-play instead, whose
 * addUpdateCard() is empty — so no Obtainium package name, deep link, URL or
 * install flow ships in the Play APK. AboutActivity calls addUpdateCard()
 * behind a BuildFlavour.IS_GITHUB gate either way.
 *
 * The code is unchanged from when it lived in AboutActivity, except that
 * `this` became an Activity parameter. openObtainium() was dropped: it had
 * no callers at 77c5178.
 */
public final class Obtainium {

    static final String OBTAINIUM_PKG = "dev.imranr.obtainium";
    static final String OBTAINIUM_FDROID = "https://f-droid.org/packages/dev.imranr.obtainium/";
    static final String OBTAINIUM_GITHUB = "https://github.com/ImranR98/Obtainium/releases";

    private Obtainium() {}

    /**
     * The GitHub flavour's "Install and update" card: Obtainium status, the
     * one-tap add flow, and the manual APK download.
     */
    static void addUpdateCard(Activity activity, LinearLayout updates) {
        boolean haveObtainium = obtainiumInstalled(activity);
        TextView status = Ui.text(activity, haveObtainium
                ? "Obtainium is installed. Add Pavise once and it will keep itself up to date."
                : "Obtainium is not installed. It is a small, free app store for updates from "
                + "GitHub — it is how Pavise updates itself without the Play Store.",
                11f, haveObtainium ? Ui.TEXT : Ui.AMBER);
        status.setPadding(0, 0, 0, Ui.dp(activity, 12));
        updates.addView(status);

        if (haveObtainium) {
            TextView add = pill(activity, "Add Pavise to Obtainium", Ui.ACCENT);
            add.setOnClickListener(v -> addToObtainium(activity, true));
            updates.addView(add);

            TextView copy = Ui.text(activity, "Copy the repository address instead", 11f, Ui.ACCENT);
            copy.setPadding(0, Ui.dp(activity, 12), 0, 0);
            copy.setOnClickListener(v -> copyRepo(activity));
            updates.addView(copy);
        } else {
            updates.addView(steps(activity, new String[]{
                    "1.  Install Obtainium from F-Droid or from its GitHub releases (buttons below).",
                    "2.  Come back here and tap \"Add Pavise to Obtainium\" — the address has to be"
                            + " added once.",
                    "3.  From then on, each new Pavise release arrives on its own. Obtainium picks"
                            + " the right APK for your phone.",
            }));

            TextView getFdroid = pill(activity, "Get Obtainium (F-Droid)", Ui.ACCENT);
            getFdroid.setOnClickListener(v -> openUrl(activity, OBTAINIUM_FDROID));
            LinearLayout.LayoutParams fdLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            fdLp.topMargin = Ui.dp(activity, 4);
            updates.addView(getFdroid, fdLp);

            TextView getGithub = Ui.text(activity, "Get Obtainium from GitHub instead", 11f, Ui.ACCENT);
            getGithub.setPadding(0, Ui.dp(activity, 12), 0, 0);
            getGithub.setOnClickListener(v -> openUrl(activity, OBTAINIUM_GITHUB));
            updates.addView(getGithub);

            TextView tryAdd = Ui.text(activity, "Already have it? Add Pavise now", 11f, Ui.ACCENT);
            tryAdd.setPadding(0, Ui.dp(activity, 12), 0, 0);
            tryAdd.setOnClickListener(v -> addToObtainium(activity, false));
            updates.addView(tryAdd);
        }

        TextView manualTitle = Ui.text(activity, "No Obtainium at all", 11f, Ui.TEXT);
        manualTitle.setTypeface(Typeface.DEFAULT_BOLD);
        manualTitle.setPadding(0, Ui.dp(activity, 16), 0, Ui.dp(activity, 4));
        updates.addView(manualTitle);
        updates.addView(steps(activity, new String[]{
                "You can also download the APK yourself from the releases page and install it. "
                        + "Nothing breaks — you just have to come back and do it again for each "
                        + "new version.",
                "Android will warn that the file is from outside the Play Store. That is expected "
                        + "for a sideloaded app: allow it for your browser or file manager once.",
        }));
        TextView apk = pill(activity, "Download the latest APK", Ui.SURF2);
        apk.setTextColor(Ui.TEXT);
        apk.setOnClickListener(v -> openUrl(activity, AboutActivity.RELEASES));
        LinearLayout.LayoutParams apkLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        apkLp.topMargin = Ui.dp(activity, 6);
        updates.addView(apk, apkLp);
    }

    /** Whether Obtainium is installed, so the screen can tell the truth instead of assuming. */
    static boolean obtainiumInstalled(Activity activity) {
        try {
            activity.getPackageManager().getPackageInfo(OBTAINIUM_PKG, 0);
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
    static void addToObtainium(Activity activity, boolean installed) {
        String json = "{\"id\":\"com.pavise.dashcam\",\"url\":\"" + AboutActivity.REPO
                + "\",\"author\":\"hitduress67\",\"name\":\"Pavise\"}";
        String deep = "obtainium://app/" + Uri.encode(json);
        try {
            activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(deep)));
            return;
        } catch (Throwable ignored) {
        }
        if (installed) {
            // Installed but the scheme was refused: fall back to a share, which Obtainium
            // rewrites into the same "add" flow.
            try {
                Intent share = new Intent(Intent.ACTION_SEND);
                share.setType("text/plain");
                share.putExtra(Intent.EXTRA_TEXT, AboutActivity.REPO);
                share.setPackage(OBTAINIUM_PKG);
                activity.startActivity(share);
                return;
            } catch (Throwable ignored) {
            }
        }
        try {
            activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(
                    "https://apps.obtainium.imranr.dev/redirect?r=" + Uri.encode(deep))));
            return;
        } catch (Throwable ignored) {
        }
        copyRepo(activity);
        Toast.makeText(activity, "Copied the address — paste it into Obtainium", Toast.LENGTH_LONG)
                .show();
    }

    static void copyRepo(Activity activity) {
        try {
            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                    activity.getSystemService(Activity.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(android.content.ClipData.newPlainText("Pavise repository", AboutActivity.REPO));
            Toast.makeText(activity, "Repository address copied", Toast.LENGTH_SHORT).show();
        } catch (Throwable t) {
            Toast.makeText(activity, AboutActivity.REPO, Toast.LENGTH_LONG).show();
        }
    }

    private static void openUrl(Activity activity, String url) {
        try {
            activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Throwable t) {
            Toast.makeText(activity, url, Toast.LENGTH_LONG).show();
        }
    }

    private static TextView pill(Activity activity, String label, int color) {
        TextView t = Ui.text(activity, label, 12f, Ui.BG);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setGravity(Gravity.CENTER);
        t.setBackground(Ui.round(color, Ui.dp(activity, 14)));
        t.setPadding(Ui.dp(activity, 16), Ui.dp(activity, 12), Ui.dp(activity, 16), Ui.dp(activity, 12));
        return t;
    }

    /** A numbered block of small print, so instructions are not one dense paragraph. */
    private static LinearLayout steps(Activity activity, String[] lines) {
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        for (String line : lines) {
            TextView t = Ui.text(activity, line, 11f, Ui.DIM);
            t.setPadding(0, 0, 0, Ui.dp(activity, 8));
            box.addView(t);
        }
        return box;
    }
}
