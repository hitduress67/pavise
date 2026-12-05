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
 * 0.8 g for the highest sensitivity, rising to ~2.5 g which only a real collision
 * reaches. Optional: level 0 disables it entirely.
 */
final class ImpactMonitor implements SensorEventListener {

    interface Sink {
        void onImpact();
    }

    /** index = sensitivity level; 0 is "off". */
    private static final float[] THRESHOLD = {0f, 25f, 15f, 8f};
    private static final long COOLDOWN_MS = 3000;

    private final SensorManager sm;
    private final Sensor accelerometer;
    private final Sink sink;
    private final float threshold;
    private final float[] gravity = new float[3];
    private long lastImpactMs;

    private ImpactMonitor(SensorManager sm, Sensor s, float threshold, Sink sink) {
        this.sm = sm;
        this.accelerometer = s;
        this.threshold = threshold;
        this.sink = sink;
    }

    static final String[] LABELS = {"Off", "Low", "Medium", "High"};

    static ImpactMonitor start(Context c, int level, Sink sink) {
        if (level <= 0 || level >= THRESHOLD.length) return null;
        try {
            SensorManager sm = (SensorManager) c.getSystemService(Context.SENSOR_SERVICE);
            if (sm == null) return null;
            Sensor acc = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
            if (acc == null) return null;
            ImpactMonitor m = new ImpactMonitor(sm, acc, THRESHOLD[level], sink);
            sm.registerListener(m, acc, SensorManager.SENSOR_DELAY_GAME);
            return m;
        } catch (Throwable t) {
            return null;
        }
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
        if (mag >= threshold && now - lastImpactMs > COOLDOWN_MS) {
            lastImpactMs = now;
            sink.onImpact();
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
    }
}
