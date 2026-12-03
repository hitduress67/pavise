//! Shared timestamp-bitmap slot — std-only, deliberately NOT
//! android-gated, so its unit tests run on the host under `cargo test`
//! (same reason as `repair`: gating it would silently drop the tests
//! from CI, which runs host tests).
//!
//! One slot, many consumers: Java renders one bitmap a second into it,
//! and every camera's EGL compositor samples it. The handoff MUST be
//! non-destructive. The old `take()`-style consumption let the two
//! compositors in `both` mode steal the bitmap from each other, so each
//! camera only saw every other bitmap and its stamp froze for ~2 s at a
//! time (S23 FE, 2026-12-03). Consumers hold an `Arc` to the bitmap they
//! last uploaded and compare pointers to tell a fresh bitmap from the
//! one they already have; a consumer that polls every ~1 ms never misses
//! one. A bitmap a slow consumer never saw is still lost when the next
//! one replaces it — only the latest matters for a clock.

use std::sync::{Arc, Mutex};

/// Latest timestamp bitmap, RGBA, row-major. Rendered by Java at 640x48,
/// or 640x96 with the GPS stamp (time + speed on line 1, coordinates on
/// line 2); the EGL pass scales it to the video size.
pub struct OverlayBitmap {
    pub width: i32,
    pub height: i32,
    pub rgba: Vec<u8>,
}

/// Single latest bitmap, shared by all consumers.
pub struct OverlaySlot {
    slot: Mutex<Option<Arc<OverlayBitmap>>>,
}

impl OverlaySlot {
    pub const fn new() -> Self {
        Self {
            slot: Mutex::new(None),
        }
    }

    /// Store the latest bitmap, replacing whatever was there. Cheap:
    /// 640x48x4 = ~120 KiB per update. Silently ignores bad dimensions
    /// instead of storing a bitmap the EGL pass would reject.
    pub fn set(&self, width: i32, height: i32, rgba: Vec<u8>) {
        if width <= 0 || height <= 0 || rgba.len() != (width * height * 4) as usize {
            return;
        }
        if let Ok(mut g) = self.slot.lock() {
            *g = Some(Arc::new(OverlayBitmap { width, height, rgba }));
        }
    }

    /// The latest bitmap, shared — does NOT consume it, so any number of
    /// consumers can each see every bitmap. Returns `None` until Java has
    /// rendered the first frame.
    pub fn latest(&self) -> Option<Arc<OverlayBitmap>> {
        self.slot.lock().ok().and_then(|g| g.clone())
    }

    /// True once at least one bitmap has arrived — the honest readiness
    /// check for the EGL pass, not a boolean in the config.
    pub fn ready(&self) -> bool {
        self.slot.lock().map(|g| g.is_some()).unwrap_or(false)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 2x1 bitmap whose bytes encode the second, so a consumer can tell
    /// bitmaps apart by content as well as by pointer.
    fn bitmap(second: u8) -> (i32, i32, Vec<u8>) {
        (2, 1, vec![second, 0, 0, 255, second, 0, 0, 255])
    }

    #[test]
    fn latest_is_nondestructive() {
        let slot = OverlaySlot::new();
        assert!(slot.latest().is_none());
        assert!(!slot.ready());
        let (w, h, rgba) = bitmap(7);
        slot.set(w, h, rgba);
        assert!(slot.ready());
        let a = slot.latest().expect("bitmap present");
        let b = slot.latest().expect("bitmap still present after a read");
        assert!(Arc::ptr_eq(&a, &b), "a second read must see the same bitmap");
        assert_eq!(a.rgba[0], 7);
    }

    #[test]
    fn two_consumers_both_see_every_bitmap() {
        // Regression test for the S23 FE both-mode freeze (2026-12-03):
        // with a destructive take(), the back camera's compositor took
        // the bitmap and the front camera's got None, so each camera
        // only saw every other bitmap and its stamp froze ~2 s at a time.
        // Both consumers must see bitmap 7 AND bitmap 8.
        let slot = OverlaySlot::new();
        let (w, h, rgba) = bitmap(7);
        slot.set(w, h, rgba);
        let back = slot.latest().expect("back sees bitmap 7");
        let front = slot.latest().expect("front sees bitmap 7 too");
        assert!(Arc::ptr_eq(&back, &front));
        assert_eq!(back.rgba[0], 7);
        assert_eq!(front.rgba[0], 7);

        let (w, h, rgba) = bitmap(8);
        slot.set(w, h, rgba);
        let back2 = slot.latest().expect("back sees bitmap 8");
        let front2 = slot.latest().expect("front sees bitmap 8 too");
        assert!(!Arc::ptr_eq(&back, &back2), "new bitmap is a new Arc");
        assert!(Arc::ptr_eq(&back2, &front2));
        assert_eq!(back2.rgba[0], 8);
        assert_eq!(front2.rgba[0], 8);
    }

    #[test]
    fn set_rejects_bad_dimensions() {
        let slot = OverlaySlot::new();
        slot.set(2, 1, vec![0u8; 4]); // 2x1x4 = 8 bytes, not 4
        assert!(slot.latest().is_none());
        slot.set(0, 1, vec![]);
        assert!(slot.latest().is_none());
        slot.set(-1, 1, vec![]);
        assert!(slot.latest().is_none());
    }
}
