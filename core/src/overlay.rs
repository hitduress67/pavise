//! Burned-in timestamp overlay — Stage 1: bitmap plumbing only.
//!
//! Java owns text rendering (Canvas/Paint — no font rasteriser exists in
//! this Rust codebase and no new dependency is allowed). Once a second,
//! `TimestampOverlay.java` draws "2026-12-01 14:32:07" into a small RGBA
//! bitmap and hands it here via `nativeSetOverlay`. This module only
//! *holds* the latest bitmap for the Stage 2 EGL pass to sample as a
//! texture. Until Stage 2 lands, the bitmap is stored, logged, and
//! nothing is drawn into the video — the setting is inert by design, and
//! must not be described as working until the EGL pass exists.
//!
//! Stage 2 (design in timestamp-overlay-NOTES.md): in `run_camera`, the
//! camera must stop feeding the encoder surface directly. Instead the
//! camera feeds a SurfaceTexture, an EGL context renders the camera frame
//! as a textured quad into the encoder's input surface, and this bitmap
//! is drawn as a second textured quad in the corner. That is a ~600-line
//! change to the pipeline, not a patch to this file.
use std::sync::Mutex;

use jni::objects::{JByteArray, JClass};
use jni::sys::{jbyteArray, jint};
use jni::JNIEnv;

/// Latest timestamp bitmap, RGBA, row-major. Rendered by Java at 640x48,
/// or 640x96 with the GPS stamp (time + speed on line 1, coordinates on
/// line 2); Stage 2 scales it to the video size.
pub struct OverlayBitmap {
    pub width: i32,
    pub height: i32,
    pub rgba: Vec<u8>,
}

static OVERLAY: Mutex<Option<OverlayBitmap>> = Mutex::new(None);

/// Store the latest bitmap. Called from Java once a second while
/// recording with the overlay on. Cheap: 640x48x4 = ~120 KiB per update.
pub fn set_bitmap(width: i32, height: i32, rgba: Vec<u8>) {
    if width <= 0 || height <= 0 || rgba.len() != (width * height * 4) as usize {
        return;
    }
    if let Ok(mut g) = OVERLAY.lock() {
        *g = Some(OverlayBitmap { width, height, rgba });
    }
}

/// Take the latest bitmap for the Stage 2 EGL pass. Returns None until
/// Java has rendered the first frame.
pub fn take() -> Option<OverlayBitmap> {
    OVERLAY.lock().ok().and_then(|mut g| g.take())
}

/// True once at least one bitmap has arrived — the honest readiness check
/// for Stage 2, not a boolean in the config.
pub fn ready() -> bool {
    OVERLAY.lock().map(|g| g.is_some()).unwrap_or(false)
}

#[no_mangle]
pub extern "system" fn Java_com_pavise_dashcam_NativeBridge_nativeSetOverlay(
    env: JNIEnv,
    _cls: JClass,
    width: jint,
    height: jint,
    data: jbyteArray,
) {
    // jni 0.21: convert_byte_array takes `impl AsRef<JByteArray>`, not a
    // raw jbyteArray -- passing the raw pointer fails to compile (E0277).
    let array = unsafe { JByteArray::from_raw(data) };
    let rgba = match env.convert_byte_array(&array) {
        Ok(v) => v,
        Err(_) => return,
    };
    set_bitmap(width, height, rgba);
}
