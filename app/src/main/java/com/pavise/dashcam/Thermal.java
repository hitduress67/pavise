package com.pavise.dashcam;

import android.content.Context;
import android.os.Build;
import android.os.PowerManager;

/**
 * Thermal state of the device.
 *
 * Two 1080p encoders plus two Camera2 sessions is the heaviest thing a phone does
 * short of gaming. Left alone it will heat until the platform throttles the encoder,
 * which shows up as dropped frames and then as a recording that stops on its own.
 * Reading the platform's own thermal headroom lets us stop cleanly — with the clip
 * finalised — before that happens.
 */
final class Thermal {

    /** SEVERE and above: stop recording. CRITICAL would mean the OS is about to. */
    static final int STOP_AT = 3;

    private Thermal() {}

    static int status(Context c) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return 0;
        try {
            PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
            return pm == null ? 0 : pm.getCurrentThermalStatus();
        } catch (Throwable t) {
            return 0;
        }
    }

    static String label(int status) {
        switch (status) {
            case 1: return "Light";
            case 2: return "Moderate";
            case 3: return "Severe";
            case 4: return "Critical";
            case 5: return "Emergency";
            case 6: return "Shutdown";
            default: return "Nominal";
        }
    }

    /** True when recording should stop to let the phone cool down. */
    static boolean tooHot(int status) {
        return status >= STOP_AT;
    }

    static String advice(int status) {
        if (status >= 4) {
            return "Phone is too hot to record — recording stopped. Let it cool, then start again.";
        }
        if (status >= 3) {
            return "Phone is running hot — recording stopped to protect it and the clip.";
        }
        if (status == 2) {
            return "Phone is warm. Two full-resolution streams are heavy; try one camera or "
                    + "a lower batch length.";
        }
        return "";
    }
}
