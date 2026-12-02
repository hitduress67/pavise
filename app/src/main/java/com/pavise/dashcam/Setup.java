package com.pavise.dashcam;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;

import java.util.ArrayList;
import java.util.List;

/**
 * Everything Pavise needs before it can work, and how to ask for it.
 *
 * The first version requested permissions silently in onCreate and showed a toast if they
 * were missing. On a phone that reads as "the app is broken": a denied camera means no
 * preview, no recording and no sound, all at once, with nothing on screen explaining why.
 * So the requirements are now listed on the main screen with their real state, and the
 * battery exemption is asked for once, on first launch, with an explanation.
 */
final class Setup {

    static final int REQ_PERMS = 41;

    private Setup() {}

    static boolean camera(Context c) {
        return c.checkSelfPermission(Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED;
    }

    static boolean mic(Context c) {
        return c.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
    }

    static boolean notifications(Context c) {
        if (Build.VERSION.SDK_INT < 33) {
            return true;
        }
        return c.checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                == PackageManager.PERMISSION_GRANTED;
    }

    /** True when a permission was denied for good, so only app settings can fix it. */
    static boolean blocked(Activity a, String perm) {
        return !a.shouldShowRequestPermissionRationale(perm)
                && a.checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED;
    }

    /** Permissions that are still missing, in the order we should ask for them. */
    static List<String> missing(Context c, boolean wantSound) {
        List<String> out = new ArrayList<>();
        if (!camera(c)) {
            out.add(Manifest.permission.CAMERA);
        }
        if (wantSound && !mic(c)) {
            out.add(Manifest.permission.RECORD_AUDIO);
        }
        if (!notifications(c)) {
            out.add("android.permission.POST_NOTIFICATIONS");
        }
        return out;
    }

    static void request(Activity a, boolean wantSound) {
        List<String> need = missing(a, wantSound);
        if (!need.isEmpty()) {
            a.requestPermissions(need.toArray(new String[0]), REQ_PERMS);
        }
    }

    static void openAppSettings(Activity a) {
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            i.setData(Uri.parse("package:" + a.getPackageName()));
            a.startActivity(i);
        } catch (Throwable ignored) {
        }
    }

    /**
     * First launch only: explain why Android's battery optimiser has to be off, then ask.
     *
     * Doze and Samsung's app-sleep policy stop a foreground service on some builds, and the
     * only defence is an exemption the user grants. Asking once, with reasons, is the
     * difference between a dashcam that runs all night and one that dies in an hour.
     */
    static void maybeAskBattery(final Activity a) {
        if (BuildFlavour.IS_PLAY) {
            // No first-launch battery dialog in the Play flavour: Play does
            // not allow the one-tap exemption request this dialog leads to,
            // so asking would promise a button that cannot exist. The
            // Settings battery row still explains the exemption and opens
            // the system list.
            return;
        }
        SharedPreferences p = a.getSharedPreferences(Storage.PREFS, Context.MODE_PRIVATE);
        if (p.getBoolean("asked_battery", false) || Battery.isExempt(a)) {
            return;
        }
        p.edit().putBoolean("asked_battery", true).apply();
        new AlertDialog.Builder(a)
                .setTitle("Keep Pavise running")
                .setMessage("Android tries to save power by stopping background apps, and"
                        + " Samsung's battery settings do the same. A dashcam has to keep"
                        + " recording, so Pavise needs to be exempt from that.\n\n"
                        + "This only removes the time limits — Pavise still uses the power"
                        + " profile you chose in Settings.")
                .setPositiveButton("Allow", (d, w) -> Battery.requestExemption(a))
                .setNegativeButton("Not now", null)
                .show();
    }

    /** A one-line summary for the status card, or "" when nothing is outstanding. */
    static String summary(Context c, boolean wantSound) {
        List<String> miss = missing(c, wantSound);
        if (!camera(c)) {
            return "Camera permission is required — nothing can be recorded without it";
        }
        if (wantSound && !mic(c)) {
            return "Microphone permission is missing — recordings will have no sound";
        }
        if (!notifications(c)) {
            return "Allow notifications so you can see and stop the recording";
        }
        if (!Battery.isExempt(c)) {
            return "Battery optimisation is on — Android may stop recording in the background";
        }
        if (!miss.isEmpty()) {
            return "Some permissions are still missing";
        }
        return "";
    }
}
