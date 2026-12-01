package com.pavise.dashcam;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;

/**
 * A preview that renders through ordinary views instead of a camera surface.
 *
 * The camera writes YUV frames into an {@link ImageReader}; this class turns the newest one into
 * a bitmap and hands it to an {@code ImageView}. That costs CPU, which is why it is not the
 * default — but it cannot fail to display: no SurfaceView layer, no SurfaceTexture, no
 * HAL-specific surface support, just a bitmap painted by the compositor. On a device where the
 * hardware path shows a blank rectangle while the camera delivers frames perfectly, this is the
 * path that still gives the driver a picture.
 */
final class SoftPreview {

    interface Sink {
        void onFrame(Bitmap b);

        void onGap(String why);
    }

    private final ImageReader reader;
    private final HandlerThread thread;
    private final Handler handler;
    private final Sink sink;
    private final int width, height;
    private final ByteArrayOutputStream jpeg = new ByteArrayOutputStream(64 * 1024);

    /** ~5 fps: enough to see what is behind the car, cheap enough to leave running. */
    private static final long INTERVAL_MS = 190;

    private long lastAt;
    private long frames;
    private volatile boolean released;

    SoftPreview(int w, int h, Sink sink) {
        this.width = w;
        this.height = h;
        this.sink = sink;
        this.reader = ImageReader.newInstance(w, h, ImageFormat.YUV_420_888, 3);
        this.thread = new HandlerThread("pavise-soft-preview");
        this.thread.start();
        this.handler = new Handler(thread.getLooper());
        this.reader.setOnImageAvailableListener(r -> {
            Image img;
            try {
                img = r.acquireLatestImage();
            } catch (Throwable t) {
                return;
            }
            if (img == null) {
                return;
            }
            try {
                long now = System.currentTimeMillis();
                if (now - lastAt < INTERVAL_MS) {
                    return;
                }
                Bitmap b = convert(img);
                if (b != null) {
                    lastAt = now;
                    frames++;
                    sink.onFrame(b);
                }
            } catch (Throwable t) {
                sink.onGap(t.getClass().getSimpleName() + ": " + t.getMessage());
            } finally {
                try {
                    img.close();
                } catch (Throwable ignored) {
                }
            }
        }, handler);
    }

    Surface surface() {
        return reader.getSurface();
    }

    long frames() {
        return frames;
    }

    int width() {
        return width;
    }

    int height() {
        return height;
    }

    void release() {
        released = true;
        try {
            reader.close();
        } catch (Throwable ignored) {
        }
        thread.quitSafely();
    }

    /** YUV_420_888 → NV21 → JPEG → Bitmap. Slower than a shader, but portable to any HAL. */
    private Bitmap convert(Image img) {
        if (released) {
            return null;
        }
        int w = img.getWidth();
        int h = img.getHeight();
        Image.Plane[] planes = img.getPlanes();
        if (planes.length < 3) {
            return null;
        }
        ByteBuffer yb = planes[0].getBuffer();
        ByteBuffer ub = planes[1].getBuffer();
        ByteBuffer vb = planes[2].getBuffer();
        int yRow = planes[0].getRowStride();
        int yPix = planes[0].getPixelStride();
        int uRow = planes[1].getRowStride();
        int uPix = planes[1].getPixelStride();
        int vRow = planes[2].getRowStride();
        int vPix = planes[2].getPixelStride();
        int yOff = yb.position();
        int uOff = ub.position();
        int vOff = vb.position();

        byte[] nv21 = new byte[w * h * 3 / 2];
        for (int row = 0; row < h; row++) {
            for (int col = 0; col < w; col++) {
                int i = yOff + row * yRow + col * yPix;
                nv21[row * w + col] = i < yb.limit() ? yb.get(i) : 0;
            }
        }
        int cw = w / 2;
        int ch = h / 2;
        int base = w * h;
        for (int row = 0; row < ch; row++) {
            for (int col = 0; col < cw; col++) {
                int iu = uOff + row * uRow + col * uPix;
                int iv = vOff + row * vRow + col * vPix;
                nv21[base + row * w + col * 2] = iv < vb.limit() ? vb.get(iv) : (byte) 128;
                nv21[base + row * w + col * 2 + 1] = iu < ub.limit() ? ub.get(iu) : (byte) 128;
            }
        }

        jpeg.reset();
        YuvImage yu = new YuvImage(nv21, ImageFormat.NV21, w, h, null);
        if (!yu.compressToJpeg(new Rect(0, 0, w, h), 55, jpeg)) {
            return null;
        }
        byte[] bytes = jpeg.toByteArray();
        Bitmap b = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
        if (b != null) {
            // Keep the loop tight: the sink only needs the pixels.
            jpeg.reset();
        }
        return b;
    }
}
