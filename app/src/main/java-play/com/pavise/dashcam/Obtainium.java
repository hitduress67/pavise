package com.pavise.dashcam;

import android.app.Activity;
import android.widget.LinearLayout;

/**
 * Play stub: this flavour has no Obtainium code at all — no package name,
 * no deep link, no URL, no install flow. AboutActivity only calls
 * addUpdateCard() behind a BuildFlavour.IS_GITHUB gate, so this is never
 * invoked; it exists so the class resolves in both flavours and a future
 * unconditional call fails safe instead of crashing.
 */
public final class Obtainium {

    private Obtainium() {}

    public static void addUpdateCard(Activity activity, LinearLayout updates) {
        // No-op by design: Play updates come from Google Play.
    }
}
