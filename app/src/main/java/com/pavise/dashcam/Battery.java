package com.pavise.dashcam;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.PowerManager;
import android.provider.Settings;
import android.widget.Toast;

/**
 * Android's battery optimiser is the main reason a background recorder dies:
 * Doze and Samsung's app-sleep policies stop foreground services on some builds.
 * The only reliable defence is an exemption, which the user must grant.
 *
 * Two paths, by flavour. GitHub asks for the exemption directly with
 * ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS (the manifest declares the
 * permission). Play cannot: the permission is restricted, the Play manifest
 * does not declare it, and firing that intent without it throws. The Play
 * path opens the system battery-optimisation list instead, where the user
 * finds Pavise and chooses "Don't optimise" themselves.
 */
final class Battery {

    private Battery() {}

    static boolean isExempt(Context c) {
        try {
            PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(c.getPackageName());
        } catch (Throwable t) {
            return false;
        }
    }

    static void requestExemption(Activity a) {
        if (isExempt(a)) {
            Toast.makeText(a, "Pavise is already exempt from battery optimisation",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        if (BuildFlavour.IS_PLAY) {
            // See the class comment: the direct request is not available here.
            openOptimizationSettings(a);
            return;
        }
        try {
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            i.setData(Uri.parse("package:" + a.getPackageName()));
            a.startActivity(i);
        } catch (Throwable t) {
            openOptimizationSettings(a);
        }
    }

    /** The system battery-optimisation list: the only exemption path Play allows. */
    static void openOptimizationSettings(Activity a) {
        try {
            a.startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            Toast.makeText(a, "Find Pavise and choose “Don't optimise”",
                    Toast.LENGTH_LONG).show();
        } catch (Throwable t) {
            Toast.makeText(a, "This device has no battery-optimisation settings",
                    Toast.LENGTH_SHORT).show();
        }
    }
}
