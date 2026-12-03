package com.pavise.dashcam;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Looper;
import android.util.Log;

import java.util.Locale;

/**
 * GPS fixes for the speed stamp, GitHub flavour only.
 *
 * No Play Services, no new dependency: plain LocationManager. Updates run
 * only while recording (DashcamService starts this with the engine and
 * stops it when recording stops), so the GPS radio is not held while the
 * app idles. Speed comes from the fix itself when the provider reports
 * one; otherwise it is computed from consecutive fixes, which is what the
 * emulator's geo-fix path needs (it reports no speed).
 *
 * Nothing here leaves the device: the latest fix is read once a second by
 * TimestampOverlay and burned into the video the user records. No
 * background location is ever requested — the foreground service declares
 * the location type, so access while recording is foreground access, and
 * the Play build declares neither the permission nor the type.
 */
public final class GpsTracker {
    private static final String TAG = "Pavise";

    public static final class Fix {
        public final double speedKmh;
        public final double lat;
        public final double lon;
        public final long timeMs;

        public Fix(double speedKmh, double lat, double lon, long timeMs) {
            this.speedKmh = speedKmh;
            this.lat = lat;
            this.lon = lon;
            this.timeMs = timeMs;
        }
    }

    private static volatile Fix latest;
    private static volatile boolean firstFixLogged;
    private static LocationManager manager;
    private static LocationListener listener;
    private static Location previous;

    private GpsTracker() {}

    public static boolean hasPermission(Context c) {
        return c.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED
                || c.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    public static synchronized void start(Context c) {
        if (manager != null) return;
        if (!hasPermission(c)) return;
        LocationManager lm = (LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) return;
        listener = new LocationListener() {
            @Override
            public void onLocationChanged(Location loc) {
                onFix(loc);
            }

            @Override
            public void onStatusChanged(String provider, int status, Bundle extras) {}

            @Override
            public void onProviderEnabled(String provider) {}

            @Override
            public void onProviderDisabled(String provider) {}
        };
        try {
            // GPS first; network as a fallback for a faster first fix. Both
            // deliver to the same listener, newest fix wins.
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000, 0,
                    listener, Looper.getMainLooper());
            try {
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 1000, 0,
                        listener, Looper.getMainLooper());
            } catch (Throwable ignored) {
                // Network provider absent on this device; GPS alone is fine.
            }
            manager = lm;
            previous = null;
            latest = null;
            firstFixLogged = false;
        } catch (Throwable t) {
            // SecurityException (permission revoked mid-flight) or
            // IllegalArgumentException (provider missing): no fixes, no crash.
            // The stamp simply shows the time without speed until a fix lands.
            manager = null;
            listener = null;
        }
    }

    public static synchronized void stop() {
        if (manager != null && listener != null) {
            try {
                manager.removeUpdates(listener);
            } catch (Throwable ignored) {
            }
        }
        manager = null;
        listener = null;
        previous = null;
    }

    public static Fix latest() {
        return latest;
    }

    private static void onFix(Location loc) {
        if (loc == null) return;
        double speedMs;
        if (loc.hasSpeed()) {
            speedMs = loc.getSpeed();
        } else if (previous != null && loc.getTime() > previous.getTime()) {
            float[] d = new float[1];
            Location.distanceBetween(previous.getLatitude(), previous.getLongitude(),
                    loc.getLatitude(), loc.getLongitude(), d);
            double dt = (loc.getTime() - previous.getTime()) / 1000.0;
            speedMs = dt > 0 ? d[0] / dt : 0;
        } else {
            speedMs = 0;
        }
        previous = loc;
        latest = new Fix(speedMs * 3.6, loc.getLatitude(), loc.getLongitude(), loc.getTime());
        if (!firstFixLogged) {
            firstFixLogged = true;
            try {
                String line = String.format(Locale.US,
                        "gps: first fix %.5f, %.5f speed %.1f km/h",
                        loc.getLatitude(), loc.getLongitude(), speedMs * 3.6);
                Log.i(TAG, line);
                PaviseLog.note(line);
            } catch (Throwable ignored) {
            }
        }
    }
}
