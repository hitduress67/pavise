//! Camera2 NDK enumeration: ids, facing, focal lengths, sensor size.
use ndk_sys::*;

pub const FACING_FRONT: i32 = 0;
pub const FACING_BACK: i32 = 1;
pub const FACING_EXTERNAL: i32 = 2;

// Camera2 metadata tags, values taken from NdkCameraMetadataTags.h in NDK 27.
const TAG_AE_FPS_RANGES: u32 = 0x0001_0014; // ACAMERA_CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES
const TAG_LENS_FACING: u32 = 0x0008_0005; // ACAMERA_LENS_FACING
const TAG_LENS_FOCAL: u32 = 0x0009_0002; // ACAMERA_LENS_INFO_AVAILABLE_FOCAL_LENGTHS
const TAG_PIXEL_ARRAY: u32 = 0x000F_0006; // ACAMERA_SENSOR_INFO_PIXEL_ARRAY_SIZE

#[derive(Clone, Debug)]
pub struct CamInfo {
    pub id: String,
    pub facing: i32,
    pub focal: Vec<f32>,
    pub pixel_w: i32,
    pub pixel_h: i32,
    pub fps: f32,
}

impl CamInfo {
    /// Smallest focal length = widest field of view.
    pub fn min_focal(&self) -> f32 {
        self.focal.iter().cloned().fold(f32::MAX, f32::min)
    }
    fn pixels(&self) -> i64 {
        self.pixel_w as i64 * self.pixel_h as i64
    }
}

unsafe fn entry(md: *mut ACameraMetadata, tag: u32) -> Option<ACameraMetadata_const_entry> {
    if md.is_null() {
        return None;
    }
    let mut e: ACameraMetadata_const_entry = std::mem::zeroed();
    if ACameraMetadata_getConstEntry(md, tag, &mut e).0 == 0 {
        Some(e)
    } else {
        None
    }
}

unsafe fn i32s(md: *mut ACameraMetadata, tag: u32) -> Vec<i32> {
    match entry(md, tag) {
        Some(e) if !e.data.i32_.is_null() && e.count > 0 && e.count < 64 => {
            std::slice::from_raw_parts(e.data.i32_, e.count as usize).to_vec()
        }
        _ => Vec::new(),
    }
}

unsafe fn f32s(md: *mut ACameraMetadata, tag: u32) -> Vec<f32> {
    match entry(md, tag) {
        Some(e) if !e.data.f.is_null() && e.count > 0 && e.count < 64 => {
            std::slice::from_raw_parts(e.data.f, e.count as usize).to_vec()
        }
        _ => Vec::new(),
    }
}

/// Enumerate all cameras reported by the Camera2 NDK.
pub fn enumerate() -> Vec<CamInfo> {
    let mut out = Vec::new();
    unsafe {
        let mgr = ACameraManager_create();
        if mgr.is_null() {
            return out;
        }
        let mut list: *mut ACameraIdList = std::ptr::null_mut();
        if ACameraManager_getCameraIdList(mgr, &mut list).0 == 0 && !list.is_null() {
            let n = (*list).numCameras.max(0) as usize;
            let ids = std::slice::from_raw_parts((*list).cameraIds, n);
            for &cid in ids {
                if cid.is_null() {
                    continue;
                }
                let id = std::ffi::CStr::from_ptr(cid).to_string_lossy().into_owned();
                let mut md: *mut ACameraMetadata = std::ptr::null_mut();
                if ACameraManager_getCameraCharacteristics(mgr, cid, &mut md).0 != 0
                    || md.is_null()
                {
                    continue;
                }

                let facing = i32s(md, TAG_LENS_FACING).first().copied().unwrap_or(-1);
                let focal = f32s(md, TAG_LENS_FOCAL);
                let px = i32s(md, TAG_PIXEL_ARRAY);

                // AE fps ranges are (min,max) pairs scaled by 1000; keep the largest max.
                let ranges = i32s(md, TAG_AE_FPS_RANGES);
                let fps = ranges
                    .chunks(2)
                    .filter(|p| p.len() == 2)
                    .map(|p| p[1] as f32 / 1000.0)
                    .fold(0.0f32, f32::max);

                ACameraMetadata_free(md);

                out.push(CamInfo {
                    id,
                    facing,
                    focal,
                    pixel_w: px.first().copied().unwrap_or(0),
                    pixel_h: px.get(1).copied().unwrap_or(0),
                    fps: if fps > 0.0 { fps } else { 30.0 },
                });
            }
            ACameraManager_deleteCameraIdList(list);
        }
        ACameraManager_delete(mgr);
    }
    out
}

/// Choose one camera for `facing`, given a lens preference.
///
/// `wide`  -> smallest focal length (ultra-wide on the S23 FE).
/// `normal`-> the main sensor, identified by the largest pixel array. The S23 FE
///            reports three back sensors; the main one always has the most pixels,
///            which is more reliable than guessing at a focal-length band.
pub fn pick(cams: &[CamInfo], facing: i32, lens: &str) -> Option<CamInfo> {
    let pool: Vec<&CamInfo> = cams.iter().filter(|c| c.facing == facing).collect();
    if pool.is_empty() {
        return None;
    }
    let chosen = if lens == "wide" {
        pool.iter()
            .min_by(|a, b| {
                a.min_focal()
                    .partial_cmp(&b.min_focal())
                    .unwrap_or(std::cmp::Ordering::Equal)
            })
            .copied()
    } else {
        pool.iter().max_by_key(|c| c.pixels()).copied()
    };
    chosen.cloned()
}
