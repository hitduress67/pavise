package com.pavise.dashcam;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.PowerManager;
import android.provider.Settings;
import android.widget.Toast;

/**
 * Android's battery optimiser is the main reason a background recorder dies:
 * Doze and Samsung's app-sleep policies stop foreground services on some builds.
 * The only reliable defence is an exemption, which the user must grant.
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

    /**
     * True when the phone is plugged in (mains, USB, wireless or dock). Read from the
     * sticky battery intent: no receiver to register, no permission, no manifest
     * change. Parking mode uses this so a parked phone never drains itself to
     * keep watch — if the charger comes off, parking mode comes off too.
     */
    static boolean isCharging(Context c) {
        try {
            Intent i = c.registerReceiver(null,
                    new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (i == null) return false;
            int plugged = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
            return (plugged & (BatteryManager.BATTERY_PLUGGED_AC
                    | BatteryManager.BATTERY_PLUGGED_USB
                    | BatteryManager.BATTERY_PLUGGED_WIRELESS
                    | BatteryManager.BATTERY_PLUGGED_DOCK)) != 0;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * True when the screen is off. Unknown (no PowerManager) reads as "on": parking
     * mode must fail closed, never engage on a guess.
     */
    static boolean isScreenOff(Context c) {
        try {
            PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
            return pm != null && !pm.isInteractive();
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
        try {
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            i.setData(Uri.parse("package:" + a.getPackageName()));
            a.startActivity(i);
        } catch (Throwable t) {
            try {
                a.startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                Toast.makeText(a, "Find Pavise and choose “Don't optimise”",
                        Toast.LENGTH_LONG).show();
            } catch (Throwable t2) {
                Toast.makeText(a, "This device has no battery-optimisation settings",
                        Toast.LENGTH_SHORT).show();
            }
        }
    }
}
