package com.pavise.dashcam;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Renders the timestamp bitmap the Rust overlay holder samples in Stage 2.
 *
 * Java owns the text because it has Canvas/Paint and the Rust side has no
 * font rasteriser and no new dependency is allowed. The bitmap is fixed at
 * 640x48 and drawn once a second; Stage 2 scales it to the video size and
 * composites it in the bottom-left corner of each frame.
 *
 * Stage 1 only: this class renders and hands the bitmap over. Nothing is
 * burned into the video until the EGL pass exists (see overlay.rs).
 * Format is local time, "2026-12-01 14:32:07" — unambiguous, sorts as text,
 * and matches the PAVISE_YYYYMMDD_HHMMSS segment filenames.
 */
public final class TimestampOverlay {
    private static final int W = 640;
    private static final int H = 48;

    private static volatile boolean running = false;
    private static Thread worker;

    private TimestampOverlay() {}

    public static synchronized void start() {
        if (running) return;
        running = true;
        worker = new Thread(() -> {
            SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
            Paint bg = new Paint();
            bg.setColor(0x80000000); // semi-transparent black pill
            bg.setAntiAlias(true);
            Paint text = new Paint();
            text.setColor(0xFFFFFFFF);
            text.setTextSize(30f);
            text.setAntiAlias(true);
            while (running) {
                try {
                    render(fmt.format(new Date()), bg, text);
                } catch (Throwable ignored) {
                }
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException e) {
                    break;
                }
            }
        }, "pavise-timestamp");
        worker.setDaemon(true);
        worker.start();
    }

    public static synchronized void stop() {
        running = false;
        if (worker != null) worker.interrupt();
        worker = null;
    }

    private static void render(String stamp, Paint bg, Paint text) {
        Bitmap bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        c.drawRoundRect(new RectF(0, 0, W, H), 10, 10, bg);
        c.drawText(stamp, 16, 34, text);
        int[] argb = new int[W * H];
        bmp.getPixels(argb, 0, W, 0, 0, W, H);
        byte[] rgba = new byte[W * H * 4];
        for (int i = 0; i < argb.length; i++) {
            int p = argb[i];
            rgba[i * 4] = (byte) ((p >> 16) & 0xFF);
            rgba[i * 4 + 1] = (byte) ((p >> 8) & 0xFF);
            rgba[i * 4 + 2] = (byte) (p & 0xFF);
            rgba[i * 4 + 3] = (byte) ((p >> 24) & 0xFF);
        }
        bmp.recycle();
        NativeBridge.nativeSetOverlay(W, H, rgba);
    }
}
