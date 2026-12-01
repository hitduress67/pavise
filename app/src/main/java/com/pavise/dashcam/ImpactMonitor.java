package com.pavise.dashcam;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;

/**
 * Crash detection for the impact lock.
 *
 * A dashcam's ring buffer overwrites footage within minutes, which is exactly when
 * a collision clip matters most. This watches the accelerometer for a jolt and asks
 * the engine to protect the segment being written.
 *
 * Thresholds are linear acceleration in m/s² after gravity is removed — around
 * 0.3 g for the highest sensitivity, rising to ~2.5 g which only a real collision
 * reaches. Optional: level 0 disables it entirely.
 */
final class ImpactMonitor implements SensorEventListener {

    interface Sink {
        void onImpact();
    }

    /** index = sensitivity level; 0 is "off". */
    private static final float[] THRESHOLD = {0f, 25f, 15f, 8f};
    private static final long COOLDOWN_MS = 3000;
    /**
     * Linear-acceleration magnitude that counts as motion for stillness. A phone
     * sitting in a parked car measures well under this after the gravity low-pass
     * (sensor noise is ~0.05–0.15 m/s²); a door closing or someone leaning on the
     * car exceeds it. Estimate, not a measured value — tune on a real phone
     * (see parking-NOTES.md). Deliberately far below the smallest impact
     * threshold (8 m/s²), so a nudge exits parking mode without locking a clip.
     */
    private static final float MOTION_THRESHOLD = 0.5f;

    private final SensorManager sm;
    private final Sensor accelerometer;
    private final Sink sink;
    private final float threshold;
    private final float[] gravity = new float[3];
    private long lastImpactMs;
    /** Last time motion above MOTION_THRESHOLD was seen; the stillness clock. */
    private volatile long lastMotionMs;

    private ImpactMonitor(SensorManager sm, Sensor s, float threshold, Sink sink) {
        this.sm = sm;
        this.accelerometer = s;
        this.threshold = threshold;
        this.sink = sink;
        this.lastMotionMs = System.currentTimeMillis();
    }

    static final String[] LABELS = {"Off", "Low", "Medium", "High"};

    static ImpactMonitor start(Context c, int level, Sink sink) {
        return start(c, level, sink, false);
    }

    /**
     * As {@link #start(Context, int, Sink)}, but also track stillness for parking
     * mode. When {@code trackStillness} is true the listener registers even with
     * impact detection off (level 0): the impact threshold is then set so high it
     * can never fire, and only the motion clock runs. The accelerometer at
     * SENSOR_DELAY_GAME is a rounding error next to two camera pipelines, and
     * starting it unconditionally keeps parking mode working when the user flips
     * the setting mid-recording.
     */
    static ImpactMonitor start(Context c, int level, Sink sink, boolean trackStillness) {
        boolean impactOn = level > 0 && level < THRESHOLD.length;
        if (!impactOn && !trackStillness) return null;
        try {
            SensorManager sm = (SensorManager) c.getSystemService(Context.SENSOR_SERVICE);
            if (sm == null) return null;
            Sensor acc = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
            if (acc == null) return null;
            float threshold = impactOn ? THRESHOLD[level] : Float.MAX_VALUE;
            ImpactMonitor m = new ImpactMonitor(sm, acc, threshold, impactOn ? sink : null);
            sm.registerListener(m, acc, SensorManager.SENSOR_DELAY_GAME);
            return m;
        } catch (Throwable t) {
            return null;
        }
    }

    /** True when no motion above the noise floor has been seen for quietMs. */
    boolean isStill(long quietMs) {
        return stillForMs() >= quietMs;
    }

    /** Milliseconds since motion above the noise floor was last seen. */
    long stillForMs() {
        return System.currentTimeMillis() - lastMotionMs;
    }

    void stop() {
        try {
            sm.unregisterListener(this);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onSensorChanged(SensorEvent e) {
        if (e.values.length < 3) return;

        // Low-pass the signal to estimate gravity, then measure what is left.
        gravity[0] = 0.8f * gravity[0] + 0.2f * e.values[0];
        gravity[1] = 0.8f * gravity[1] + 0.2f * e.values[1];
        gravity[2] = 0.8f * gravity[2] + 0.2f * e.values[2];

        float lx = e.values[0] - gravity[0];
        float ly = e.values[1] - gravity[1];
        float lz = e.values[2] - gravity[2];
        float mag = (float) Math.sqrt(lx * lx + ly * ly + lz * lz);

        long now = System.currentTimeMillis();
        if (mag >= MOTION_THRESHOLD) {
            lastMotionMs = now;
        }
        if (sink != null && mag >= threshold && now - lastImpactMs > COOLDOWN_MS) {
            lastImpactMs = now;
            sink.onImpact();
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
    }
}
