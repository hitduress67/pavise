//! Camera2 NDK enumeration: ids, facing, focal lengths, sensor size.
use ndk_sys::*;

pub const FACING_FRONT: i32 = 0;
pub const FACING_BACK: i32 = 1;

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

// --- supported stream sizes ------------------------------------------------
// ACAMERA_SCALER is section 13, so its tags start at 0x000D0000; the stream
// configuration list is +10 (NdkCameraMetadataTags.h).
const TAG_SCALER_STREAM_CONFIGS: u32 = 0x000D_000A;
const FORMAT_IMPLEMENTATION_DEFINED: i32 = 0x22; // what a Surface / encoder input uses
const FORMAT_YUV_420_888: i32 = 0x23;

/// The stream-configuration entry is int32[n*4] of (format, width, height, isInput),
/// so unlike the other tags it is routinely longer than the 64 values `i32s` accepts.
unsafe fn stream_configs(md: *mut ACameraMetadata) -> Vec<i32> {
    if md.is_null() {
        return Vec::new();
    }
    let mut e: ACameraMetadata_const_entry = std::mem::zeroed();
    if ACameraMetadata_getConstEntry(md, TAG_SCALER_STREAM_CONFIGS, &mut e).0 != 0
        || e.data.i32_.is_null()
        || e.count < 4
    {
        return Vec::new();
    }
    std::slice::from_raw_parts(e.data.i32_, e.count as usize).to_vec()
}

/// Surface output sizes the camera advertises, largest first.
///
/// Requesting a size a camera does not advertise makes `createCaptureSession` fail, and
/// the recorder then produces nothing at all — which is what a phone does and an
/// emulator, whose virtual camera says yes to everything, never does.
pub fn output_sizes(cam_id: &str) -> Vec<(i32, i32)> {
    let mut sizes: Vec<(i32, i32)> = Vec::new();
    unsafe {
        let mgr = ACameraManager_create();
        if mgr.is_null() {
            return sizes;
        }
        let cid = match std::ffi::CString::new(cam_id) {
            Ok(c) => c,
            Err(_) => {
                ACameraManager_delete(mgr);
                return sizes;
            }
        };
        let mut md: *mut ACameraMetadata = std::ptr::null_mut();
        if ACameraManager_getCameraCharacteristics(mgr, cid.as_ptr(), &mut md).0 == 0
            && !md.is_null()
        {
            let cfg = stream_configs(md);
            for want in [FORMAT_IMPLEMENTATION_DEFINED, FORMAT_YUV_420_888] {
                for q in cfg.chunks(4) {
                    // q[3] == 0 means an output configuration; 1 is a reprocess input.
                    if q.len() < 4 || q[0] != want || q[3] != 0 {
                        continue;
                    }
                    let (w, h) = (q[1], q[2]);
                    if w > 0 && h > 0 && !sizes.contains(&(w, h)) {
                        sizes.push((w, h));
                    }
                }
                if !sizes.is_empty() {
                    break;
                }
            }
            ACameraMetadata_free(md);
        }
        ACameraManager_delete(mgr);
    }
    sizes.sort_by_key(|s| -(s.0 as i64 * s.1 as i64));
    sizes
}

/// Closest supported size at or below the request, preferring the same aspect ratio.
/// `None` when the camera advertises nothing, so callers can keep their own default.
pub fn pick_size(cam_id: &str, want_w: i32, want_h: i32) -> Option<(i32, i32)> {
    let sizes = output_sizes(cam_id);
    if sizes.is_empty() {
        return None;
    }
    if sizes.contains(&(want_w, want_h)) {
        return Some((want_w, want_h));
    }
    let want_area = want_w as i64 * want_h as i64;
    let want_ar = want_w as f32 / want_h as f32;
    let same_ar: Vec<(i32, i32)> = sizes
        .iter()
        .copied()
        .filter(|s| ((s.0 as f32 / s.1 as f32) - want_ar).abs() < 0.02)
        .collect();
    let pool: &[(i32, i32)] = if same_ar.is_empty() { &sizes } else { &same_ar };
    pool.iter()
        .copied()
        .find(|s| (s.0 as i64 * s.1 as i64) <= want_area)
        .or_else(|| pool.last().copied())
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
