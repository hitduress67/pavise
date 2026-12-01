package com.pavise.dashcam;

import android.app.Activity;
import android.widget.LinearLayout;

/**
 * Play stub: this flavour has no update check at all — no network, no
 * GitHub API, no APK download. SettingsActivity only calls attach() behind
 * a BuildFlavour.IS_GITHUB gate, so this is never invoked; it exists so
 * the class resolves in both flavours and a future unconditional call fails
 * safe instead of crashing.
 */
public final class UpdateCheck {

    private UpdateCheck() {}

    public static void attach(Activity activity, LinearLayout about) {
        // No-op by design: Play updates come from Google Play.
    }
}
