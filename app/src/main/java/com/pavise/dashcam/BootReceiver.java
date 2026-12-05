package com.pavise.dashcam;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.util.Log;

/**
 * Resume recording after a reboot, when the user asked for it — by asking
 * the user, not by starting the recorder directly.
 *
 * A camera/microphone foreground service cannot be started from the
 * background: Android 12+ refuses FGS starts from BOOT_COMPLETED, and at
 * targetSdk 35+ the camera/mic types are refused outright. The old code
 * tried the start and fell back to a notification when the platform said
 * no; on the devices that matter the platform always says no, so the
 * attempt only produced a "could not auto-start" log line and a race with
 * the notification. Both flavours now skip the attempt and post the
 * notification straight away — an unattended dashcam that quietly stopped
 * recording is worse than one that asks for a tap.
 *
 * The notification opens MainActivity with autostart=true, which starts
 * recording from the foreground through the same path the Start button
 * uses (MainActivity.toggle), so the tap is one step, not a hunt.
 */
public class BootReceiver extends BroadcastReceiver {

    private static final String TAG = "Pavise";
    private static final String CHAN = "pavise_boot";
    private static final int NOTIF_PROMOTE = 0x9A12;

    @Override
    public void onReceive(Context c, Intent intent) {
        String action = intent == null ? "" : intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !"android.intent.action.QUICKBOOT_POWERON".equals(action)
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            return;
        }

        SharedPreferences p = c.getSharedPreferences(Storage.PREFS, Context.MODE_PRIVATE);
        if (!p.getBoolean("autostart", false)) return;
        // Only when a recording was in progress: after a boot or an update
        // where nothing was recording, the notification is noise (and after
        // an update the "stopped after the restart" wording is wrong).
        if (!p.getBoolean("was_recording", false)) return;

        // Notification only: do not attempt startForegroundService() here.
        // See the class comment. The tap resumes from the foreground.
        promote(c);
        Log.i(TAG, "posted resume notification after boot");
    }

    /** One tap to resume: opens MainActivity, which starts recording from the foreground. */
    private static void promote(Context c) {
        try {
            NotificationManager nm = c.getSystemService(NotificationManager.class);
            if (nm == null) return;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(new NotificationChannel(
                        CHAN, "Startup", NotificationManager.IMPORTANCE_DEFAULT));
            }
            Intent main = new Intent(c, MainActivity.class)
                    .putExtra("autostart", true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            PendingIntent pi = PendingIntent.getActivity(c, 0, main,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification.Builder nb = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? new Notification.Builder(c, CHAN)
                    : new Notification.Builder(c);
            nb.setContentTitle("Pavise stopped after the restart")
                    .setContentText("Recording did not resume on its own. Tap to start recording again.")
                    .setSmallIcon(android.R.drawable.presence_video_online)
                    .setContentIntent(pi)
                    .setAutoCancel(true);
            nm.notify(NOTIF_PROMOTE, nb.build());
        } catch (Throwable ignored) {
        }
    }
}
