package com.pavise.dashcam;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;

/**
 * Switches the launcher icon at runtime using <activity-alias> entries.
 *
 * Order matters: the target is enabled BEFORE the others are disabled, so the app
 * never ends up with zero launcher entries (which would remove it from the app
 * drawer entirely). After the switch we re-enable the target once more — that
 * emits a second package-changed event, which is what actually makes launchers
 * such as One UI repaint the icon instead of keeping the cached one.
 */
public final class IconSwitcher {

    public static final String KEY = "icon_variant";

    /** User-facing names. Index order must match ALIASES. */
    public static final String[] LABELS = {"Shield", "Outline", "OLED"};
    public static final String HINT =
            "Shield is the solid rust shield on a tile. Outline is the simplified line art on "
                    + "black. OLED is the solid shield on pure black, for OLED screens and dark "
                    + "wallpapers. All three are the same shield, drawn by scripts/make_icons.py.";
    public static final int DEFAULT = 2; // Line dark, matching dark-mode default icons

    private static final String[] ALIASES = {".IconClassic", ".IconArctic", ".IconArcticDark"};

    private IconSwitcher() {}

    public static int count() {
        return ALIASES.length;
    }

    public static int current(Context c) {
        int v = prefs(c).getInt(KEY, DEFAULT);
        return Math.max(0, Math.min(v, ALIASES.length - 1));
    }

    private static ComponentName cn(Context c, int i) {
        return new ComponentName(c.getPackageName(), c.getPackageName() + ALIASES[i]);
    }

    /** Apply and report what the PackageManager actually ended up storing. */
    public static boolean apply(Context c, int which) {
        int idx = Math.max(0, Math.min(which, ALIASES.length - 1));
        PackageManager pm = c.getPackageManager();

        // 1. enable the target first
        try {
            pm.setComponentEnabledSetting(cn(c, idx),
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP);
        } catch (Throwable t) {
            return false;
        }
        // 2. disable the others
        for (int i = 0; i < ALIASES.length; i++) {
            if (i == idx) continue;
            try {
                pm.setComponentEnabledSetting(cn(c, i),
                        PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                        PackageManager.DONT_KILL_APP);
            } catch (Throwable ignored) {
            }
        }
        // 3. re-assert the target so launchers receive a second change event
        try {
            pm.setComponentEnabledSetting(cn(c, idx),
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP);
        } catch (Throwable ignored) {
        }

        boolean enabled = pm.getComponentEnabledSetting(cn(c, idx))
                == PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
        if (enabled) {
            prefs(c).edit().putInt(KEY, idx).apply();
        }
        return enabled;
    }

    /**
     * Apply, then relaunch the process so the launcher actually repaints.
     *
     * Even a correct alias switch leaves many launchers (One UI included) painting
     * the cached icon until the app's process dies and the package is re-queried.
     * Killing a live recording to fix an icon would be worse, so that case only
     * reports what happened.
     */
    public static String applyAndDescribe(final Activity a, int which) {
        final int idx = Math.max(0, Math.min(which, LABELS.length - 1));
        if (!apply(a, idx)) {
            return "Could not switch the icon — that launcher entry is missing from this build.";
        }
        if (DashcamService.isRunning) {
            return "Icon set to " + LABELS[idx]
                    + ". Restart Pavise once recording stops to refresh the home screen.";
        }
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            try {
                Intent i = a.getPackageManager().getLaunchIntentForPackage(a.getPackageName());
                if (i != null) {
                    i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_NEW_TASK);
                    a.startActivity(i);
                }
            } catch (Throwable ignored) {
            }
            Process.killProcess(Process.myPid());
        }, 900);
        return "Icon set to " + LABELS[idx] + " — restarting to refresh the home screen"
                + "\n" + stateReport(a);
    }

    /** Short read-out of what PackageManager actually stored, for diagnosis. */
    public static String stateReport(Context c) {
        try {
            PackageManager pm = c.getPackageManager();
            StringBuilder sb = new StringBuilder("PM:");
            for (int i = 0; i < ALIASES.length; i++) {
                int st = pm.getComponentEnabledSetting(cn(c, i));
                sb.append(' ').append(LABELS[i]).append('=')
                        .append(st == PackageManager.COMPONENT_ENABLED_STATE_ENABLED ? "on"
                                : st == PackageManager.COMPONENT_ENABLED_STATE_DISABLED ? "off"
                                : "default");
            }
            return sb.toString();
        } catch (Throwable t) {
            return "PM: unavailable";
        }
    }

    /**
     * Re-assert the stored choice at launch, repairing a half-applied switch.
     *
     * This must be a no-op in the normal case. Touching a component's enabled state makes
     * ActivityManager restart the package's process ("refused to die, but we need to
     * launch"), which kills a recording that is already running — the exact opposite of
     * what a dashcam should do when its UI is opened. So only act when the stored variant
     * is genuinely wrong: enabled state DISABLED, or a non-default variant that is still
     * only DEFAULT (meaning the alias switch was never applied).
     */
    public static void heal(Context c) {
        try {
            int idx = current(c);
            PackageManager pm = c.getPackageManager();
            int state = pm.getComponentEnabledSetting(cn(c, idx));
            if (state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED) {
                return; // already as the user asked
            }
            if (state == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT && idx == DEFAULT) {
                return; // manifest default is enabled, nothing to repair
            }
            apply(c, idx);
        } catch (Throwable ignored) {
        }
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(Storage.PREFS, Context.MODE_PRIVATE);
    }
}
