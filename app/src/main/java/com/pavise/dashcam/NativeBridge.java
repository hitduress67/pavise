package com.pavise.dashcam;

/** Single JNI entry point into the Rust recording engine. */
public final class NativeBridge {
    static {
        System.loadLibrary("pavise");
    }

    private NativeBridge() {}

    /** JSON array: [{id, facing, focal[], pixel_w, pixel_h, fps}, ...] */
    public static native String nativeListCameras();

    public static native boolean nativeStart(String cfgJson, String outDir);

    public static native void nativeStop();

    /** JSON: {running, active, segments, bytes, last_file, error} */
    public static native String nativeStatus();

    public static native String nativeVersion();

    /**
     * Paths of segments that finished writing since the last call (JSON array).
     * Drains the queue, so each path is returned exactly once.
     */
    public static native String nativeTakeClosed();

    /**
     * Merge the given MP4 batches into one file.
     * Returns JSON {"ok":bool,"bytes":long,"error":String}.
     */
    public static native String nativeExport(String pathsJson, String outPath);

    /**
     * Attach (or detach, with null) a preview Surface.
     * slot 0 = rear, slot 1 = front.
     */
    public static native void nativeSetPreview(int slot, android.view.Surface surface);

    /** Protect the segments currently being written (impact detected). */
    public static native void nativeProtectCurrent();

    /**
     * Move the last `minutes` of loop footage into a Saved/ folder inside the output
     * directory, where the ring buffer cannot evict it. Returns the file count.
     */
    public static native int nativeSnapshot(int minutes);

    /** Open the cameras for a live view only — no encoder, no files. */
    public static native String nativeStartPreview(String cfgJson);

    public static native void nativeStopPreview();

    /**
     * Hand the latest timestamp bitmap (RGBA bytes, row-major) to the Rust
     * overlay holder. Rendered by TimestampOverlay once a second. Stage 1
     * only stores it; Stage 2 draws it into the encoder surface.
     */
    public static native void nativeSetOverlay(int width, int height, byte[] rgba);
}
