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
 * Resume recording after a reboot, when the user asked for it.
 *
 * Android 11+ refuses to start a camera foreground service from the background, so
 * this tries the start and, if the platform refuses, posts a notification instead of
 * failing silently — an unattended dashcam that quietly stopped recording is worse
 * than one that asks for a tap.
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

        Intent svc = new Intent(c, DashcamService.class)
                .setAction(DashcamService.ACTION_START)
                .putExtra("retention", p.getInt("retention", 15))
                .putExtra("mode", p.getString("mode", "back"))
                .putExtra("lens", p.getString("lens", "normal"))
                .putExtra("audio", p.getBoolean("audio", true))
                .putExtra("segment", p.getInt("segment", 60))
                .putExtra("max_age_days", p.getInt("max_age_days", 0));

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                c.startForegroundService(svc);
            } else {
                c.startService(svc);
            }
            Log.i(TAG, "auto-start after boot");
        } catch (Throwable t) {
            Log.w(TAG, "could not auto-start after boot", t);
            promote(c);
        }
    }

    /** Ask for one tap, since the platform may refuse a background camera start. */
    private static void promote(Context c) {
        try {
            NotificationManager nm = c.getSystemService(NotificationManager.class);
            if (nm == null) return;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(new NotificationChannel(
                        CHAN, "Startup", NotificationManager.IMPORTANCE_DEFAULT));
            }
            PendingIntent pi = PendingIntent.getActivity(c, 0,
                    new Intent(c, MainActivity.class),
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification.Builder nb = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? new Notification.Builder(c, CHAN)
                    : new Notification.Builder(c);
            nb.setContentTitle("Pavise did not resume on its own")
                    .setContentText("Android blocked the start. Tap to open and start recording.")
                    .setSmallIcon(android.R.drawable.presence_video_online)
                    .setContentIntent(pi)
                    .setAutoCancel(true);
            nm.notify(NOTIF_PROMOTE, nb.build());
        } catch (Throwable ignored) {
        }
    }
}
