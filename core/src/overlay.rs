//! Burned-in timestamp overlay — Stage 1: bitmap plumbing only.
//!
//! Java owns text rendering (Canvas/Paint — no font rasteriser exists in
//! this Rust codebase and no new dependency is allowed). Once a second,
//! `TimestampOverlay.java` draws "2026-12-01 14:32:07" into a small RGBA
//! bitmap and hands it here via `nativeSetOverlay`. This module only
//! *holds* the latest bitmap for the Stage 2 EGL pass to sample as a
//! texture. The holding itself lives in `overlay_slot` (std-only, unit
//! tested on the host): the handoff is deliberately non-destructive —
//! `latest()` shares the bitmap instead of consuming it — because in
//! `both` mode the two cameras' compositors sample the same slot, and a
//! destructive `take()` let them steal the bitmap from each other, so
//! each camera only saw every other bitmap and its stamp froze for ~2 s
//! at a time (S23 FE, 2026-12-03). See `overlay_slot` for the mechanism
//! and the regression test.
//!
//! Stage 2 (design in timestamp-overlay-NOTES.md): in `run_camera`, the
//! camera must stop feeding the encoder surface directly. Instead the
//! camera feeds a SurfaceTexture, an EGL context renders the camera frame
//! as a textured quad into the encoder's input surface, and this bitmap
//! is drawn as a second textured quad in the corner. That is a ~600-line
//! change to the pipeline, not a patch to this file.
use std::sync::Arc;

use jni::objects::{JByteArray, JClass};
use jni::sys::{jbyteArray, jint};
use jni::JNIEnv;

pub use crate::overlay_slot::OverlayBitmap;
use crate::overlay_slot::OverlaySlot;

/// The single latest bitmap, shared by every camera's compositor.
static OVERLAY: OverlaySlot = OverlaySlot::new();

/// Store the latest bitmap. Called from Java once a second while
/// recording with the overlay on. Cheap: 640x48x4 = ~120 KiB per update.
pub fn set_bitmap(width: i32, height: i32, rgba: Vec<u8>) {
    OVERLAY.set(width, height, rgba);
}

/// The latest bitmap, shared — does NOT consume it, so every camera's
/// compositor sees every bitmap. Returns None until Java has rendered
/// the first frame.
pub fn latest() -> Option<Arc<OverlayBitmap>> {
    OVERLAY.latest()
}

/// True once at least one bitmap has arrived — the honest readiness check
/// for Stage 2, not a boolean in the config.
pub fn ready() -> bool {
    OVERLAY.ready()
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
