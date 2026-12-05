package com.pavise.dashcam;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.Log;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Renders the timestamp bitmap the Rust overlay holder samples in Stage 2.
 *
 * Java owns the text because it has Canvas/Paint and the Rust side has no
 * font rasteriser and no new dependency is allowed. The bitmap is drawn
 * once a second; Stage 2 scales it to the video size and composites it in
 * the bottom-left corner of each frame.
 *
 * Two sizes: 640x48 for the time alone, 640x96 when the GPS stamp is on
 * and a fix has arrived — line 1 is the time plus the speed, line 2 the
 * coordinates. Until the first fix lands the bitmap stays 48 tall, so the
 * pill does not grow an empty half. Format is local time,
 * "2026-12-01 14:32:07" — unambiguous, sorts as text, and matches the
 * PAVISE_YYYYMMDD_HHMMSS segment filenames. Coordinates are 5 decimals,
 * about a metre.
 */
public final class TimestampOverlay {
    private static final int W = 640;
    private static final int H = 48;
    private static final int H_GPS = 96;

    private static volatile boolean running = false;
    private static volatile boolean gps = false;
    private static Thread worker;

    private TimestampOverlay() {}

    public static synchronized void start() {
        start(false);
    }

    public static synchronized void start(boolean withGps) {
        if (running) return;
        running = true;
        gps = withGps;
        worker = new Thread(() -> {
            SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
            Paint bg = new Paint();
            bg.setColor(0x80000000); // semi-transparent black pill
            bg.setAntiAlias(true);
            Paint text = new Paint();
            text.setColor(0xFFFFFFFF);
            text.setTextSize(30f);
            text.setAntiAlias(true);
            Paint small = new Paint();
            small.setColor(0xFFFFFFFF);
            small.setTextSize(24f);
            small.setAntiAlias(true);
            while (running) {
                try {
                    render(fmt.format(new Date()), bg, text, small);
                } catch (Throwable t) {
                    // One bad render must not kill the stamp thread.
                    Log.w("Pavise", "timestamp render failed", t);
                }
                try {
                    // Sleep until the next wall-clock second boundary, not
                    // a fixed 1000 ms: render + sleep(1000) ran long by
                    // the render time on every iteration, so the stamp
                    // drifted behind wall clock (~1 s per 100 s). Aligned
                    // to the boundary the stamp ticks exactly once a
                    // second and shows the second that just started.
                    long now = System.currentTimeMillis();
                    long delay = 1000 - (now % 1000);
                    // A render that runs past the boundary makes the delay
                    // zero or negative, and sleep() throws
                    // IllegalArgumentException — which the old
                    // InterruptedException-only catch let kill the thread
                    // (running stayed true, so start() would never restart
                    // it and the stamp stopped for the rest of the
                    // recording). Clamp and keep going.
                    if (delay < 50) delay = 50;
                    Thread.sleep(delay);
                } catch (InterruptedException e) {
                    break;
                } catch (Throwable t) {
                    Log.w("Pavise", "timestamp sleep failed", t);
                }
            }
        }, "pavise-timestamp");
        worker.setDaemon(true);
        worker.start();
    }

    public static synchronized void stop() {
        running = false;
        gps = false;
        if (worker != null) worker.interrupt();
        worker = null;
    }

    private static void render(String stamp, Paint bg, Paint text, Paint small) {
        GpsTracker.Fix fix = gps ? GpsTracker.latest() : null;
        int h = (gps && fix != null) ? H_GPS : H;
        Bitmap bmp = Bitmap.createBitmap(W, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        c.drawRoundRect(new RectF(0, 0, W, h), 10, 10, bg);
        String line1 = stamp;
        if (fix != null) {
            line1 = stamp + "  ·  " + Math.round(fix.speedKmh) + " km/h";
        }
        c.drawText(line1, 16, 34, text);
        if (fix != null) {
            String line2 = String.format(Locale.US, "%.5f, %.5f", fix.lat, fix.lon);
            c.drawText(line2, 16, 78, small);
        }
        int[] argb = new int[W * h];
        bmp.getPixels(argb, 0, W, 0, 0, W, h);
        byte[] rgba = new byte[W * h * 4];
        for (int i = 0; i < argb.length; i++) {
            int p = argb[i];
            rgba[i * 4] = (byte) ((p >> 16) & 0xFF);
            rgba[i * 4 + 1] = (byte) ((p >> 8) & 0xFF);
            rgba[i * 4 + 2] = (byte) (p & 0xFF);
            rgba[i * 4 + 3] = (byte) ((p >> 24) & 0xFF);
        }
        bmp.recycle();
        NativeBridge.nativeSetOverlay(W, h, rgba);
    }
}
