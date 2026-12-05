//! Recording engine: Camera2 NDK -> MediaCodec (H.264) + AAudio/MediaCodec (AAC)
//! -> AMediaMuxer, with time-based batch segmentation and a retention ring on disk.
use std::collections::HashSet;
use std::ffi::{c_void, CString};
use std::fs::{self, File};
use std::io::{BufWriter, Write};
use std::os::fd::AsRawFd;
use std::os::raw::c_int;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex, OnceLock};
use std::thread::JoinHandle;

use ndk_sys::*;

use crate::cams;
use crate::log;
use crate::util::{
    RotationKind, free_bytes, lock, now_secs, rotation_kind, stamp, sweep, stash_parts_except,
};

const COLOR_FORMAT_SURFACE: i32 = 0x7F00_0789; // AMEDIACODEC__COLOR_FormatSurface
const AAC_PROFILE_LC: i32 = 2;
const AUDIO_SAMPLE_RATE: i32 = 44_100;
const AUDIO_CHANNELS: i32 = 1;
const AUDIO_BITRATE: i32 = 64_000;
/// Deep enough that draining once per video frame cannot overrun the mic.
const AUDIO_BUFFER_FRAMES: i32 = 4096;
/// Frames pulled from the mic per read; the AAC encoder takes 1024-frame inputs.
const AUDIO_FRAMES_PER_READ: i32 = 1024;
/// How long the two camera threads wait for each other after priming
/// their audio encoders before either opens its first segment.
const PRIME_BARRIER_TIMEOUT_MS: u64 = 2000;
const NO_TRACK: usize = usize::MAX;

/// How long the encoder dequeue blocks when there is nothing to hand back. Sleeping here is
/// what keeps the recorder off the CPU: a non-blocking dequeue in a tight loop wakes the
/// thread hundreds of times a second to do nothing, which is exactly what a phone cannot
/// afford when the encoder itself is the expensive part.
const ENCODE_WAIT_US: i64 = 30_000;
/// Shorter wait while probing, so a pipeline that delivers nothing is noticed promptly.
const ENCODE_PROBE_WAIT_US: i64 = 10_000;

/// An impact keeps the clip being written plus this many finished ones before it.
const IMPACT_LOCK_WINDOW: usize = 3;
/// Below this the engine evicts the ring aggressively instead of just rotating.
const LOW_SPACE_BYTES: u64 = 220 * 1024 * 1024;
/// Below this, after eviction still failed, recording stops rather than writing
/// a truncated MP4 that no player can open.
const MIN_SPACE_BYTES: u64 = 40 * 1024 * 1024;
/// Recently finished segments remembered for the impact lock window.
const RECENT_CAP: usize = 8;

// --- Camera2 state callbacks -------------------------------------------
// Some OEM firmwares dereference these, so they must be real functions
// rather than null pointers in a zeroed struct.

/// Which cameras the camera service has reported lost, as a bitmask:
/// bit 0 = back, bit 1 = front. This used to be one global flag, so one
/// camera's disconnect stopped the other camera's recording too (S23 FE,
/// 2026-12-02: the back device errored and the front clip died with it).
/// Each camera thread now watches only its own bit.
static CAMERA_LOST: AtomicU32 = AtomicU32::new(0);

/// PreviewCtl slot (and bit position in CAMERA_LOST) for a camera tag.
fn camera_slot(tag: &str) -> u8 {
    if tag == "front" {
        1
    } else {
        0
    }
}

fn camera_lost(slot: u8) -> bool {
    CAMERA_LOST.load(Ordering::Acquire) & (1u32 << slot) != 0
}

fn set_camera_lost(slot: u8) {
    CAMERA_LOST.fetch_or(1u32 << slot, Ordering::Release);
}

fn camera_name(slot: u8) -> &'static str {
    match slot {
        0 => "back",
        1 => "front",
        _ => "unknown",
    }
}

/// Paths of `.part` segments this process is currently writing, one per
/// open `Seg`. `Seg::open` registers its path BEFORE creating the file
/// and `Seg::close` (and every open-failure path) unregisters it, so the
/// repair sweep can tell a live segment from an orphaned one without any
/// age guess — the 6 h gate that used to do this job silently skipped
/// every kill the user relaunched within 6 h (see `stash_parts_except`).
static LIVE_PARTS: OnceLock<Mutex<HashSet<PathBuf>>> = OnceLock::new();

fn live_parts() -> &'static Mutex<HashSet<PathBuf>> {
    LIVE_PARTS.get_or_init(|| Mutex::new(HashSet::new()))
}

/// Drop `path` from the live-segment registry (Seg::open failure paths
/// and Seg::close).
fn unlive(path: &Path) {
    if let Ok(mut live) = live_parts().lock() {
        live.remove(path);
    }
}

/// Serialises the stash+repair sweep at the start of `run_camera`: in
/// `both` mode two camera threads run it, and two concurrent
/// `repair_recovered` sweeps would both attempt the same stashed file
/// (one repairs it, the other logs a spurious FAILED line for a file
/// that is already gone).
static REPAIR_SWEEP_LOCK: Mutex<()> = Mutex::new(());
/// `std::sync::Barrier` with a timeout: a dead peer must not stall a
/// recording. Returns true when all parties arrived, false on timeout.
struct TimedBarrier {
    state: Mutex<(u64, u64)>, // (arrived this generation, generation)
    cond: Condvar,
    parties: u64,
}

impl TimedBarrier {
    fn new(parties: u64) -> Self {
        TimedBarrier {
            state: Mutex::new((0, 0)),
            cond: Condvar::new(),
            parties,
        }
    }

    fn wait_timeout(&self, timeout: std::time::Duration) -> bool {
        let mut g = self.state.lock().unwrap_or_else(|e| e.into_inner());
        let gen = g.1;
        g.0 += 1;
        if g.0 >= self.parties {
            g.0 = 0;
            g.1 += 1;
            self.cond.notify_all();
            return true;
        }
        let (g, _) = self
            .cond
            .wait_timeout(g, timeout)
            .unwrap_or_else(|e| e.into_inner());
        g.1 != gen
    }
}


/// Contexts handed to the camera service so a disconnect/error names its
/// camera. The old callbacks passed NULL, so "camera device error code 4"
/// could not say which camera disconnected — and the global flag it set
/// stopped both cameras. The context is a pointer to a static tag byte
/// (0 = back, 1 = front), so it stays valid for the device's lifetime.
static CAM_TAG_BACK: u8 = 0;
static CAM_TAG_FRONT: u8 = 1;

fn cam_tag_ptr(slot: u8) -> *mut c_void {
    if slot == 1 {
        &CAM_TAG_FRONT as *const u8 as *mut c_void
    } else {
        &CAM_TAG_BACK as *const u8 as *mut c_void
    }
}

/// Slot from a device-callback context, or 0xff when the context is NULL
/// (a callback registered before this fix, or a HAL that drops it).
fn cam_slot_from_ctx(ctx: *mut c_void) -> u8 {
    if ctx.is_null() {
        return 0xff;
    }
    unsafe { *(ctx as *const u8) }
}

unsafe extern "C" fn on_device_disconnected(ctx: *mut c_void, _dev: *mut ACameraDevice) {
    let slot = cam_slot_from_ctx(ctx);
    if slot == 0xff {
        CAMERA_LOST.store(0b11, Ordering::Release);
    } else {
        set_camera_lost(slot);
    }
    log::warn(&format!(
        "camera device disconnected [{}]",
        camera_name(slot)
    ));
}
unsafe extern "C" fn on_device_error(ctx: *mut c_void, _dev: *mut ACameraDevice, e: c_int) {
    // 1 = CAMERA_ERROR_CAMERA_IN_USE, 2 = MAX_CAMERAS_IN_USE, 3 = CAMERA_DISABLED,
    // 4 = CAMERA_DISCONNECTED (NDK numbering differs from the Java constants, so name
    // them from the value rather than assuming).
    let slot = cam_slot_from_ctx(ctx);
    if slot == 0xff {
        CAMERA_LOST.store(0b11, Ordering::Release);
    } else {
        set_camera_lost(slot);
    }
    log::warn(&format!(
        "camera device error code {} ({}) [{}]",
        e,
        error_name(e),
        camera_name(slot)
    ));
}

fn error_name(e: c_int) -> &'static str {
    match e {
        1 => "camera in use",
        2 => "max cameras in use",
        3 => "camera disabled by policy",
        4 => "camera disconnected",
        _ => "unknown",
    }
}

/// Per-session state, handed to the camera as the callback context.
///
/// `createCaptureSession` is asynchronous: the session is not usable until `onReady`
/// fires. Calling `setRepeatingRequest` before that is accepted by the emulator's HAL
/// but rejected by real ones, which is exactly the difference between the two.
struct SessionCtx {
    ready: AtomicBool,
    closed: AtomicBool,
    /// Set once frames are observed from this session. Some HALs — Samsung's, for one —
    /// never report `onReady` at all while delivering frames perfectly, so readiness alone
    /// is the wrong test for "did this session work".
    proved: AtomicBool,
}

unsafe extern "C" fn on_session_ready(ctx: *mut c_void, _s: *mut ACameraCaptureSession) {
    if !ctx.is_null() {
        (*(ctx as *mut SessionCtx)).ready.store(true, Ordering::Release);
    }
    log::info("capture session configured");
    let _ = _s;
}

unsafe extern "C" fn on_session_closed(ctx: *mut c_void, _s: *mut ACameraCaptureSession) {
    if !ctx.is_null() {
        let c = &*(ctx as *mut SessionCtx);
        c.closed.store(true, Ordering::Release);
        // A session that closes before it was ever ready is a configure failure, and it
        // used to look exactly like a healthy session that produced no frames.
        if !c.ready.load(Ordering::Acquire) && !c.proved.load(Ordering::Acquire) {
            log::warn("capture session closed without ever delivering a frame");
        }
    }
    let _ = _s;
}

unsafe extern "C" fn on_session_active(_ctx: *mut c_void, _s: *mut ACameraCaptureSession) {
    let _ = _s;
}

fn device_state_callbacks(slot: u8) -> ACameraDevice_StateCallbacks {
    ACameraDevice_StateCallbacks {
        context: cam_tag_ptr(slot),
        onDisconnected: Some(on_device_disconnected),
        onError: Some(on_device_error),
    }
}

fn session_state_callbacks(ctx: *mut c_void) -> ACameraCaptureSession_stateCallbacks {
    ACameraCaptureSession_stateCallbacks {
        context: ctx,
        onClosed: Some(on_session_closed),
        onReady: Some(on_session_ready),
        onActive: Some(on_session_active),
    }
}

#[derive(Clone, Debug)]
pub struct Cfg {
    pub retention_minutes: u32,
    pub segment_seconds: u32,
    pub mode: String, // back | front | both
    pub lens: String, // normal | wide
    pub width: i32,
    pub height: i32,
    pub bitrate: i32,
    pub fps: i32,
    pub audio: bool,
    /// Record sound into the front file too in `both` mode (shared mic,
    /// second AAC encoder). Opt-in, default off: the power gate (PR #5)
    /// keeps it off until the battery cost is measured at <=~5%.
    pub dual_audio: bool,
    /// 0 = keep until the ring evicts it.
    pub max_age_days: u32,
    /// Open the cameras for a live view only: no encoder, no files.
    pub preview_only: bool,
    /// Burn the date/time into the recorded frames. Stage 1 (this patch):
    /// setting + bitmap plumbing only. The EGL compositing pass that draws
    /// it into the encoder surface is Stage 2 — see core/src/overlay.rs.
    pub timestamp_overlay: bool,
}

impl Cfg {
    pub fn from_json(v: &serde_json::Value) -> Cfg {
        let g = |k: &str, d: i64| v.get(k).and_then(|x| x.as_i64()).unwrap_or(d);
        Cfg {
            retention_minutes: g("retention_minutes", 15).clamp(1, 1440) as u32,
            segment_seconds: g("segment_seconds", 60).clamp(5, 900) as u32,
            mode: v.get("mode").and_then(|x| x.as_str()).unwrap_or("back").to_string(),
            lens: v.get("lens").and_then(|x| x.as_str()).unwrap_or("normal").to_string(),
            width: g("width", 1920) as i32,
            height: g("height", 1080) as i32,
            bitrate: g("bitrate", 16_000_000) as i32,
            fps: g("fps", 30) as i32,
            audio: v.get("audio").and_then(|x| x.as_bool()).unwrap_or(true),
            dual_audio: v
                .get("dual_audio")
                .and_then(|x| x.as_bool())
                .unwrap_or(false),
            max_age_days: g("max_age_days", 0).clamp(0, 3650) as u32,
            preview_only: v
                .get("preview_only")
                .and_then(|x| x.as_bool())
                .unwrap_or(false),
            timestamp_overlay: v
                .get("timestamp_overlay")
                .and_then(|x| x.as_bool())
                .unwrap_or(false),
        }
    }
    fn keep_segments(&self) -> usize {
        ((self.retention_minutes as usize * 60) / self.segment_seconds.max(1) as usize) + 1
    }
}

#[derive(Default)]
pub struct Stats {
    pub running: AtomicBool,
    pub active: AtomicU64,
    pub segments: AtomicU64,
    pub bytes: AtomicU64,
    pub last_file: Mutex<String>,
    pub error: Mutex<String>,
    /// Paths of segments that finished writing, drained by Java when the user has
    /// chosen a Storage Access Framework folder (the engine cannot write there directly).
    pub closed: Mutex<Vec<String>>,
    /// Bumped whenever an impact is detected. Segments opened before the current
    /// generation are renamed to `*_lock.mp4` when they close, which excludes them
    /// from the retention sweep entirely.
    pub protect_gen: AtomicU64,
    /// Free space dropped below the guard; the UI shows a warning.
    pub low_space: AtomicBool,
    /// How many clips have been locked in this session (impact or manual).
    pub locked: AtomicU64,
    /// Newest finished segments, oldest first. `protect()` locks these as well, so a
    /// crash keeps the clip leading up to it — the footage that matters most — and
    /// not only the one being written at the moment of impact.
    pub recent: Mutex<Vec<String>>,
    /// Encoded frames written. Zero after a few seconds means the camera is not
    /// delivering to the encoder and the pipeline should be rebuilt at a lower size.
    pub frames: AtomicU64,
    /// Per-camera encoded-frame counters. `frames` is shared by both
    /// camera threads, so a probe that reads it can exit on the OTHER
    /// camera's frames and declare a dead pipeline healthy (S23 FE
    /// both-mode, 2026-12-01: back probe exited on front's frames, logged
    /// "frames flowing", then never opened a segment). The probe and the
    /// proved check must use the thread's own counter.
    pub frames_back: AtomicU64,
    pub frames_front: AtomicU64,
    /// `.part` files stashed into `Recovered/` on this start, instead of deleted,
    /// plus segments the Stage 2 repair sweep rebuilt from `Recovered/`
    /// (those appear as `PAVISE_<stamp>_recovered.mp4` in the main folder).
    pub recovered_parts: AtomicU64,
}

impl Stats {
    pub fn set_error(&self, e: impl Into<String>) {
        if let Ok(mut g) = self.error.lock() {
            *g = e.into();
        }
    }

    /// Encoded frames produced by this camera thread only ("back"/"front").
    pub fn frames_for(&self, tag: &str) -> u64 {
        if tag == "back" {
            self.frames_back.load(Ordering::Relaxed)
        } else {
            self.frames_front.load(Ordering::Relaxed)
        }
    }

    /// Count one encoded frame for the global counter and for this camera.
    fn add_frame(&self, tag: &str) {
        self.frames.fetch_add(1, Ordering::Relaxed);
        if tag == "back" {
            self.frames_back.fetch_add(1, Ordering::Relaxed);
        } else {
            self.frames_front.fetch_add(1, Ordering::Relaxed);
        }
    }

    /// Mark the currently-recording segment(s) and the recent ones for protection.
    pub fn protect(&self) {
        self.protect_gen.fetch_add(1, Ordering::AcqRel);

        let recent: Vec<String> = self.recent.lock().map(|g| g.clone()).unwrap_or_default();
        let mut newly = 0u64;
        for p in recent.iter().rev().take(IMPACT_LOCK_WINDOW) {
            let old = Path::new(p);
            if let Some(locked) = lock(old) {
                newly += 1;
                // A locked clip is usually already queued for SAF migration; the
                // queue would then point at a filename that no longer exists and
                // the clip would never reach the user's folder.
                self.rename_tracked(old, &locked);
            }
        }
        if newly > 0 {
            self.locked.fetch_add(newly, Ordering::Relaxed);
        }
    }

    /// Where a locked or snapshotted file used to live, so the SAF migration queue does
    /// not end up pointing at a filename that no longer exists.
    pub fn rename_tracked(&self, old: &Path, new: &Path) {
        let o = old.to_string_lossy().into_owned();
        let n = new.to_string_lossy().into_owned();
        if let Ok(mut q) = self.closed.lock() {
            for e in q.iter_mut() {
                if *e == o {
                    *e = n.clone();
                }
            }
        }
        if let Ok(mut r) = self.recent.lock() {
            for e in r.iter_mut() {
                if *e == o {
                    *e = n.clone();
                }
            }
        }
    }

    fn note_closed(&self, path: &Path) {
        let s = path.to_string_lossy().into_owned();
        if let Ok(mut q) = self.closed.lock() {
            q.push(s.clone());
        }
        if let Ok(mut r) = self.recent.lock() {
            r.push(s);
            if r.len() > RECENT_CAP {
                let drop = r.len() - RECENT_CAP;
                r.drain(..drop);
            }
        }
    }
}

fn dir_of(p: &Path) -> PathBuf {
    p.parent().map(|x| x.to_path_buf()).unwrap_or_else(|| PathBuf::from("."))
}

struct Seg {
    muxer: *mut AMediaMuxer,
    vtrack: usize,
    atrack: usize,
    _file: File,
    /// Per-sample index for the segment, written only while it is a `.part`.
    idx: Option<BufWriter<File>>,
    path: PathBuf,
    start_us: i64,
    /// Samples accepted by the muxer. A segment that closes with 0 frames
    /// and a tiny file is a rotation on a PTS jump (or a muxer that
    /// rejected every sample) — the count makes that visible in the log.
    frames: u64,
    /// Wall time the segment opened, so an early rotation can be told
    /// apart from a genuine 60 s segment.
    opened_at: std::time::Instant,
    /// Log a muxer write rejection once per segment, not once per frame.
    write_failed_logged: bool,
    /// Generation captured when this segment opened; see Stats::protect_gen.
    gen: u64,
}

/// Read a codec-config buffer (`csd-0` / `csd-1`) from an `AMediaFormat`.
/// Empty when the format has none — repair of that track fails later
/// (kept), never `Seg::open`.
unsafe fn fmt_csd(fmt: *mut AMediaFormat, key: &str) -> Vec<u8> {
    if fmt.is_null() {
        return Vec::new();
    }
    let ckey = match CString::new(key) {
        Ok(k) => k,
        Err(_) => return Vec::new(),
    };
    let mut data: *mut c_void = std::ptr::null_mut();
    let mut size: usize = 0;
    if !AMediaFormat_getBuffer(fmt, ckey.as_ptr(), &mut data, &mut size) || data.is_null() {
        return Vec::new();
    }
    std::slice::from_raw_parts(data as *const u8, size).to_vec()
}

/// Read an integer field from an `AMediaFormat`. 0 when absent.
unsafe fn fmt_int(fmt: *mut AMediaFormat, key: &str) -> u32 {
    if fmt.is_null() {
        return 0;
    }
    let ckey = match CString::new(key) {
        Ok(k) => k,
        Err(_) => return 0,
    };
    let mut out: i32 = 0;
    if AMediaFormat_getInt32(fmt, ckey.as_ptr(), &mut out) {
        out.max(0) as u32
    } else {
        0
    }
}

impl Seg {
    unsafe fn open(
        vfmt: *mut AMediaFormat,
        afmt: *mut AMediaFormat,
        dir: &Path,
        tag: &str,
        gen: u64,
    ) -> Option<Seg> {
        // Written as `.mp4.part` and renamed once the muxer has written its moov
        // atom. A process kill mid-segment therefore leaves an obviously
        // incomplete `.part` file instead of a `.mp4` that no player can open.
        let path = dir.join(format!("PAVISE_{}_{}.mp4.part", stamp(now_secs()), tag));
        // Register BEFORE the file exists: the repair sweep must never see
        // a live segment as an orphan, not even for an instant.
        if let Ok(mut live) = live_parts().lock() {
            live.insert(path.clone());
        }
        let file = match File::create(&path) {
            Ok(f) => f,
            Err(_) => {
                unlive(&path);
                return None;
            }
        };
        // Sidecar index for the .part file: one 20-byte record per sample
        // (track u32, pts i64, size u32, flags u32). Written only while the
        // segment is a .part and deleted on a clean close. If the process
        // dies, the index is what lets a future repair rebuild the moov
        // atom — without it the mdat in a .part file is an unordered bag
        // of bytes. Best-effort: a segment without an index still records.
        // Stage 2: the 64-byte header + codec config (see below) are
        // written into this file once the muxer has started, before the
        // first record, so the sidecar stays repairable.
        let mut idx_file = File::create(path.with_extension("idx")).ok();
        let muxer = AMediaMuxer_new(file.as_raw_fd(), OutputFormat::AMEDIAMUXER_OUTPUT_FORMAT_MPEG_4);
        if muxer.is_null() {
            unlive(&path);
            let _ = fs::remove_file(&path);
            let _ = fs::remove_file(path.with_extension("idx"));
            return None;
        }
        let v = AMediaMuxer_addTrack(muxer, vfmt);
        if v < 0 {
            unlive(&path);
            AMediaMuxer_delete(muxer);
            let _ = fs::remove_file(&path);
            let _ = fs::remove_file(path.with_extension("idx"));
            return None;
        }
        let mut atrack = NO_TRACK;
        if !afmt.is_null() {
            let a = AMediaMuxer_addTrack(muxer, afmt);
            if a >= 0 {
                atrack = a as usize;
            }
        }
        if AMediaMuxer_start(muxer).0 != 0 {
            unlive(&path);
            AMediaMuxer_delete(muxer);
            let _ = fs::remove_file(&path);
            let _ = fs::remove_file(path.with_extension("idx"));
            return None;
        }
        // Stage 2 (repair): write the .idx header + codec config before
        // the first sample record. Empty/missing csd is allowed — repair
        // of that track fails later (kept) — and a header write failure
        // drops the sidecar rather than leaving a partial header behind.
        // Seg::open never fails because of the header.
        let mut header_ok = true;
        if let Some(f) = idx_file.as_mut() {
            let header = crate::repair::IdxHeader::new(
                v as u32,
                atrack as u32,
                fmt_int(vfmt, "width"),
                fmt_int(vfmt, "height"),
                fmt_int(afmt, "sample-rate"),
                fmt_int(afmt, "channel-count"),
            );
            let csd0 = fmt_csd(vfmt, "csd-0");
            let csd1 = fmt_csd(vfmt, "csd-1");
            let audio_csd = fmt_csd(afmt, "csd-0");
            if crate::repair::write_idx_header(f, &header, &csd0, &csd1, &audio_csd).is_err() {
                header_ok = false;
            }
        }
        let idx = if header_ok {
            idx_file.map(BufWriter::new)
        } else {
            drop(idx_file);
            let _ = fs::remove_file(path.with_extension("idx"));
            None
        };
        Some(Seg {
            muxer,
            vtrack: v as usize,
            atrack,
            _file: file,
            idx,
            path,
            start_us: -1,
            frames: 0,
            opened_at: std::time::Instant::now(),
            write_failed_logged: false,
            gen,
        })
    }

    /// Rebase a sample onto this segment's timeline and write it.
    unsafe fn write(&mut self, track: usize, data: *const u8, info: &AMediaCodecBufferInfo) {
        if track == NO_TRACK || data.is_null() || self.muxer.is_null() {
            return;
        }
        if self.start_us < 0 {
            self.start_us = info.presentationTimeUs;
        }
        let mut w = *info;
        w.presentationTimeUs = (info.presentationTimeUs - self.start_us).max(0);
        let st = AMediaMuxer_writeSampleData(self.muxer, track, data, &w);
        if st != media_status_t::AMEDIA_OK {
            // The muxer rejects samples whose timestamps are not strictly
            // increasing (and a few other malformed inputs). The status
            // used to be ignored, so a segment whose samples were all
            // rejected closed at 0 kB with no explanation in the log.
            if !self.write_failed_logged {
                self.write_failed_logged = true;
                log::warn(&format!(
                    "muxer rejected a {} sample (status {}): samples are being lost",
                    if track == self.vtrack { "video" } else { "audio" },
                    st.0
                ));
            }
            return;
        }
        self.frames += 1;
        // Sidecar record. pts is rebased to the segment start,
        // matching the timestamps the muxer wrote.
        if let Some(idx) = self.idx.as_mut() {
            let mut rec = [0u8; 20];
            rec[0..4].copy_from_slice(&(track as u32).to_le_bytes());
            rec[4..12].copy_from_slice(&w.presentationTimeUs.to_le_bytes());
            rec[12..16].copy_from_slice(&(info.size as u32).to_le_bytes());
            rec[16..20].copy_from_slice(&(info.flags as u32).to_le_bytes());
            let _ = idx.write_all(&rec);
            // Force-stop durability: a BufWriter holds up to 8 KiB
            // (~400 records) in userspace, and a kill loses all of it —
            // a segment killed in its first seconds would keep a
            // header-only .idx and be unrepairable. Flushing per record
            // costs one small write() per sample (~70/s) and makes every
            // record durable in the kernel the moment it is written.
            // (A process kill, unlike power loss, never loses what the
            // kernel already has, so no fsync is needed here.)
            let _ = idx.flush();
        }
    }

    unsafe fn close(self, stats: &Stats) {
        AMediaMuxer_stop(self.muxer);
        AMediaMuxer_delete(self.muxer);

        // Clean close: the .mp4 is complete, so the sidecar has served its
        // purpose — remove it, or every finished segment leaves an .idx
        // file the ring buffer never sweeps.
        if let Some(mut idx) = self.idx {
            let _ = idx.flush();
        }
        let _ = fs::remove_file(self.path.with_extension("idx"));

        // 1) finalise: `.mp4.part` -> `.mp4`, so the file is complete and playable.
        let mut path = self.path.clone();
        if let Some(name) = path.file_name().and_then(|n| n.to_str()) {
            if let Some(base) = name.strip_suffix(".part") {
                let done = dir_of(&path).join(base);
                if fs::rename(&path, &done).is_ok() {
                    path = done;
                }
            }
        }

        // The segment is a finished `.mp4` now: it is no longer a live
        // `.part`, so drop it from the registry. This goes after the
        // rename above — until then the sweep must still see it as live.
        unlive(&self.path);

        // 2) an impact during this segment bumped the generation: lock it. A file
        //    named `_lock.mp4` is skipped by the sweep and by the ring eviction.
        if stats.protect_gen.load(Ordering::Acquire) != self.gen {
            if let Some(locked) = lock(&path) {
                stats.locked.fetch_add(1, Ordering::Relaxed);
                path = locked;
            }
        }

        stats.segments.fetch_add(1, Ordering::Relaxed);
        stats.note_closed(&path);
        let bytes = fs::metadata(&path).map(|m| m.len()).unwrap_or(0);
        log::info(&format!(
            "closed {} ({} kB, {} bytes, {} frames, {:.1}s wall{})",
            path.file_name().and_then(|n| n.to_str()).unwrap_or("?"),
            bytes / 1024,
            bytes,
            self.frames,
            self.opened_at.elapsed().as_secs_f64(),
            if path.to_string_lossy().contains("_lock") { ", locked" } else { "" }
        ));
        // Integer kB hid whether a "0 kB" close was an empty file or just
        // under a kilobyte; warn on a suspiciously small segment so the
        // next report is judgeable (a near-static dark scene can
        // legitimately be small).
        if bytes < 4096 {
            log::warn(&format!(
                "closed {} is only {} bytes over {} frames",
                path.file_name().and_then(|n| n.to_str()).unwrap_or("?"),
                bytes,
                self.frames
            ));
        }
        if let Ok(mut g) = stats.last_file.lock() {
            *g = path
                .file_name()
                .and_then(|n| n.to_str())
                .unwrap_or("")
                .to_string();
        }
    }

    /// Throw a young stub away without finalising it: stop/delete the muxer,
    /// delete the `.part` and its `.idx`, unregister from live parts. No file
    /// is left behind, no segment is counted, nothing is locked, nothing is
    /// logged as closed. Used when a clock-base change across the compositor
    /// switch rotates a segment that only just opened (see `rotation_kind` in
    /// util.rs): finalising it would leave a 2-frame stub as the run's first
    /// file, and the frames in it are black warm-up frames, not real video.
    unsafe fn discard(self) {
        AMediaMuxer_stop(self.muxer);
        AMediaMuxer_delete(self.muxer);
        if let Some(mut idx) = self.idx {
            let _ = idx.flush();
        }
        let _ = fs::remove_file(self.path.with_extension("idx"));
        let _ = fs::remove_file(&self.path);
        unlive(&self.path);
    }
}

/// The single microphone: one AAudio input stream, PCM out, no encoder.
/// Owned by exactly one thread — the dedicated capture thread in `both`
/// mode, the camera thread in single-camera mode. Never shared.
struct MicCapture {
    stream: *mut AAudioStream,
    frames: i64,
    pcm: Vec<u8>,
    /// Set once the first AAudio read error has been logged, so a dead
    /// stream logs once instead of once per 2 ms spin.
    read_err_logged: bool,
}

impl MicCapture {
    /// Open the microphone, degrading settings rather than giving up.
    ///
    /// A phone that refuses the CAMCORDER preset or the deep buffer would otherwise record
    /// silent video, which looks like a broken app rather than a fussy audio HAL. Each
    /// attempt drops one nicety, and the reason is logged either way.
    unsafe fn open() -> Option<MicCapture> {
        // (input preset, deep buffer?) — most capable first.
        let attempts: [(i32, bool); 3] = [
            (AAUDIO_INPUT_PRESET_CAMCORDER as i32, true),
            (AAUDIO_INPUT_PRESET_CAMCORDER as i32, false),
            (AAUDIO_INPUT_PRESET_VOICE_RECOGNITION as i32, false),
        ];
        let mut stream: *mut AAudioStream = std::ptr::null_mut();
        for (i, (preset, deep)) in attempts.iter().enumerate() {
            let mut builder: *mut AAudioStreamBuilder = std::ptr::null_mut();
            if AAudio_createStreamBuilder(&mut builder) != 0 || builder.is_null() {
                return None;
            }
            AAudioStreamBuilder_setDirection(builder, AAUDIO_DIRECTION_INPUT as i32);
            AAudioStreamBuilder_setFormat(builder, AAUDIO_FORMAT_PCM_I16);
            AAudioStreamBuilder_setSampleRate(builder, AUDIO_SAMPLE_RATE);
            AAudioStreamBuilder_setChannelCount(builder, AUDIO_CHANNELS);
            AAudioStreamBuilder_setPerformanceMode(
                builder,
                AAUDIO_PERFORMANCE_MODE_LOW_LATENCY as i32,
            );
            AAudioStreamBuilder_setInputPreset(builder, *preset);
            if *deep {
                // A deep buffer costs latency we do not care about (timestamps come from the
                // frame counter) and buys headroom: audio is drained once per encoded video
                // frame, so without slack between those drains the mic would overrun.
                AAudioStreamBuilder_setBufferCapacityInFrames(builder, AUDIO_BUFFER_FRAMES);
            }

            let r = AAudioStreamBuilder_openStream(builder, &mut stream);
            AAudioStreamBuilder_delete(builder);
            if r == 0 && !stream.is_null() {
                if i > 0 {
                    log::warn(&format!(
                        "microphone opened with fallback settings (attempt {}, deep buffer {})",
                        i + 1,
                        deep
                    ));
                }
                break;
            }
            log::warn(&format!(
                "microphone open attempt {} failed: AAudio error {}",
                i + 1,
                r
            ));
            stream = std::ptr::null_mut();
        }
        if stream.is_null() {
            log::warn("microphone unavailable — recording video only");
            return None;
        }
        // The stream is opened stopped: without requestStart it delivers no
        // samples at all (AAudioStream_read returns INVALID_STATE), and the
        // capture thread spins forever pushing nothing. The split of AudioIn
        // into MicCapture dropped this call, which is why dual audio shipped
        // a mic that never started. A start failure is audio-fatal, not
        // retryable here — close the stream and record video-only.
        let started = AAudioStream_requestStart(stream);
        if started != 0 {
            log::warn(&format!(
                "microphone opened but could not start: AAudio error {} — recording video only",
                started
            ));
            AAudioStream_close(stream);
            return None;
        }
        log::info("microphone started: 44100 Hz mono");

        Some(MicCapture {
            stream,
            frames: 0,
            pcm: vec![0u8; 4096 * AUDIO_CHANNELS as usize * 2],
            read_err_logged: false,
        })
    }

    /// Read up to 1024 frames (non-blocking). Returns frames read, 0 when
    /// the mic had nothing ready. The frame number of the first sample in
    /// `pcm` is `frames - n` — the shared sample counter.
    unsafe fn read_once(&mut self) -> i32 {
        let n = AAudioStream_read(
            self.stream,
            self.pcm.as_mut_ptr() as *mut c_void,
            AUDIO_FRAMES_PER_READ,
            0,
        );
        if n < 0 && !self.read_err_logged {
            self.read_err_logged = true;
            log::warn(&format!(
                "microphone read error {} (AAudio) — no PCM will flow until the stream is restarted",
                n
            ));
        }
        if n > 0 {
            self.frames += n as i64;
        }
        if n > 0 {
            n
        } else {
            0
        }
    }

    unsafe fn close(&mut self) {
        AAudioStream_requestStop(self.stream);
        AAudioStream_close(self.stream);
        self.stream = std::ptr::null_mut();
    }
}

/// One AAC encoder, owned by one camera thread. Fed PCM either from the
/// shared fan-out (`both` mode) or from that thread's own MicCapture.
/// Never shared between threads: AMediaCodec is not thread-safe here.
struct AacEncoder {
    codec: *mut AMediaCodec,
    fmt: *mut AMediaFormat,
    /// Fan-out bytes already logged as dropped, so a slow consumer logs
    /// once per drop batch instead of once per read.
    dropped_seen: u64,
    /// Input frames actually queued into the encoder (priming proof #1).
    fed_frames: u64,
    /// Finished AAC packets dequeued (priming proof #2: real audio out).
    out_packets: u64,
}

impl AacEncoder {
    /// Create the 64 kbps AAC-LC encoder (same settings as before).
    unsafe fn open() -> Result<AacEncoder, String> {
        let mime = CString::new("audio/mp4a-latm").map_err(|_| "bad mime".to_string())?;
        let fmt = AMediaFormat_new();
        AMediaFormat_setString(fmt, AMEDIAFORMAT_KEY_MIME, mime.as_ptr());
        AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_SAMPLE_RATE, AUDIO_SAMPLE_RATE);
        AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_CHANNEL_COUNT, AUDIO_CHANNELS);
        AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_BIT_RATE, AUDIO_BITRATE);
        AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_AAC_PROFILE, AAC_PROFILE_LC);
        AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_MAX_INPUT_SIZE, 16_384);

        let codec = AMediaCodec_createEncoderByType(mime.as_ptr());
        if codec.is_null() {
            AMediaFormat_delete(fmt);
            return Err("no AAC encoder".into());
        }
        let cfg = AMediaCodec_configure(
            codec,
            fmt,
            std::ptr::null_mut(),
            std::ptr::null_mut(),
            AMEDIACODEC_CONFIGURE_FLAG_ENCODE as u32,
        );
        AMediaFormat_delete(fmt);
        if cfg.0 != 0 {
            AMediaCodec_delete(codec);
            return Err(format!("AAC encoder configure failed (status {})", cfg.0));
        }
        if AMediaCodec_start(codec).0 != 0 {
            AMediaCodec_delete(codec);
            return Err("AAC encoder start failed".into());
        }
        Ok(AacEncoder { codec, fmt: std::ptr::null_mut(), dropped_seen: 0, fed_frames: 0, out_packets: 0 })
    }

    fn fmt(&self) -> *mut AMediaFormat {
        self.fmt
    }

    /// PCM frames queued into the encoder so far.
    fn fed_frames(&self) -> u64 {
        self.fed_frames
    }

    /// Finished (non-CSD) AAC packets produced so far.
    fn out_packets(&self) -> u64 {
        self.out_packets
    }

    /// Encode `pcm` (mono s16) in 1024-frame chunks. `start_frame` is the
    /// absolute frame number of `pcm[0]` from the shared capture counter.
    unsafe fn encode(&mut self, pcm: &[u8], start_frame: i64, seg: &mut Option<Seg>) {
        let frame_bytes = AUDIO_CHANNELS as usize * 2;
        let chunk = AUDIO_FRAMES_PER_READ as usize * frame_bytes;
        for (i, part) in pcm.chunks(chunk).enumerate() {
            let pts = (start_frame + (i * AUDIO_FRAMES_PER_READ as usize) as i64)
                * 1_000_000
                / AUDIO_SAMPLE_RATE as i64;
            let idx = AMediaCodec_dequeueInputBuffer(self.codec, 0);
            if idx >= 0 {
                let mut cap: usize = 0;
                let buf = AMediaCodec_getInputBuffer(self.codec, idx as usize, &mut cap);
                if !buf.is_null() && cap >= part.len() {
                    std::ptr::copy_nonoverlapping(part.as_ptr(), buf, part.len());
                    self.fed_frames += (part.len() / frame_bytes) as u64;
                    AMediaCodec_queueInputBuffer(
                        self.codec, idx as usize, 0, part.len(), pts as u64, 0);
                } else if !buf.is_null() {
                    // Not enough room: hand the buffer back empty rather than truncating.
                    AMediaCodec_queueInputBuffer(self.codec, idx as usize, 0, 0, 0, 0);
                }
            }
        }
        self.drain_output(seg);
    }

    /// Emit finished AAC packets into `seg` and pick up the output format.
    unsafe fn drain_output(&mut self, seg: &mut Option<Seg>) {
        loop {
            let mut info: AMediaCodecBufferInfo = std::mem::zeroed();
            let oi = AMediaCodec_dequeueOutputBuffer(self.codec, &mut info, 0);
            if oi >= 0 {
                let idx = oi as usize;
                let is_csd =
                    (info.flags as i32) & (AMEDIACODEC_BUFFER_FLAG_CODEC_CONFIG as i32) != 0;
                if !is_csd && info.size > 0 {
                    self.out_packets += 1;
                    if let Some(s) = seg.as_mut() {
                        let mut olen: usize = 0;
                        let p = AMediaCodec_getOutputBuffer(self.codec, idx, &mut olen);
                        s.write(s.atrack, p, &info);
                    }
                }
                AMediaCodec_releaseOutputBuffer(self.codec, idx, false);
            } else if oi == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED as isize {
                self.fmt = AMediaCodec_getOutputFormat(self.codec);
            } else {
                break;
            }
        }
    }

    unsafe fn close(&mut self) {
        AMediaCodec_stop(self.codec);
        AMediaCodec_delete(self.codec);
        self.codec = std::ptr::null_mut();
    }
}

/// One audio step for a camera thread: pull PCM from the fan-out
/// (`both` mode) or this thread's own mic (single-camera mode) and encode it.
/// Returns true when PCM was encoded (false = nothing was ready).
unsafe fn feed_encoder(
    enc: &mut AacEncoder,
    mic: &mut Option<MicCapture>,
    fanout: &Option<Arc<crate::audio::AudioFanout>>,
    cursor: &mut u64,
    seg: &mut Option<Seg>,
) -> bool {
    if let Some(f) = fanout.as_ref() {
        let dropped = f.dropped();
        if dropped > enc.dropped_seen {
            log::warn(&format!("audio fan-out dropped {} bytes", dropped));
            enc.dropped_seen = dropped;
        }
        let (pcm, start_frame) = f.read_with_frame(cursor);
        if pcm.is_empty() {
            enc.drain_output(seg);
            return false;
        }
        enc.encode(&pcm, start_frame, seg);
        return true;
    }
    if let Some(m) = mic.as_mut() {
        let n = m.read_once();
        if n > 0 {
            let bytes = n as usize * AUDIO_CHANNELS as usize * 2;
            let start_frame = m.frames - n as i64;
            enc.encode(&m.pcm[..bytes], start_frame, seg);
            return true;
        }
    }
    enc.drain_output(seg);
    false
}

pub struct Recorder {
    stop: Arc<AtomicBool>,
    handles: Vec<JoinHandle<()>>,
    capture: Option<JoinHandle<()>>,
}

impl Recorder {
    pub fn start(
        cfg: Cfg,
        dir: PathBuf,
        stats: Arc<Stats>,
        preview_back: Arc<PreviewCtl>,
        preview_front: Arc<PreviewCtl>,
    ) -> Result<Recorder, String> {
        if let Err(e) = fs::create_dir_all(&dir) {
            return Err(format!("cannot create output dir: {}", e));
        }
        let cams = cams::enumerate();
        if cams.is_empty() {
            return Err("no cameras reported by Camera2".into());
        }
        // Everything from here on is mirrored to a file the Diagnostics screen can share,
        // so a failure on someone else's phone is diagnosable without a cable.
        log::set_file(dir.join("pavise.log"));

        let mut targets: Vec<(String, &'static str)> = Vec::new();
        if cfg.mode == "back" || cfg.mode == "both" {
            match cams::pick(&cams, cams::FACING_BACK, &cfg.lens) {
                Some(c) => targets.push((c.id, "back")),
                None => return Err("no back camera available".into()),
            }
        }
        if cfg.mode == "front" || cfg.mode == "both" {
            match cams::pick(&cams, cams::FACING_FRONT, "normal") {
                Some(c) => targets.push((c.id, "front")),
                None => return Err("no front camera available".into()),
            }
        }
        if targets.is_empty() {
            return Err("no camera selected".into());
        }

        let stop = Arc::new(AtomicBool::new(false));
        CAMERA_LOST.store(0, Ordering::Release);

        // Dual audio, Stage 2: one mic, two encoders. When it is on
        // (`both` mode + sound on + the opt-in toggle), a dedicated
        // capture thread owns the single AAudio stream and pushes PCM
        // into the fan-out; both camera threads own only an AAC encoder
        // and rendezvous on the priming barrier before their first segment.
        // Single-camera mode is unchanged: direct capture, no fan-out.
        // Power gate (PR #5): the decision lives in audio.rs so the host
        // tests cover it; rec.rs only applies it.
        let dual_audio = crate::audio::dual_audio_enabled(&cfg.mode, cfg.audio, cfg.dual_audio);
        let audio_fanout: Option<Arc<crate::audio::AudioFanout>> = if dual_audio {
            log::info("dual audio: fan-out created, one mic feeding two AAC encoders");
            Some(Arc::new(crate::audio::AudioFanout::new()))
        } else {
            None
        };
        let audio_barrier: Option<Arc<TimedBarrier>> = if dual_audio {
            Some(Arc::new(TimedBarrier::new(2)))
        } else {
            None
        };
        let mut capture_handle: Option<JoinHandle<()>> = None;
        if dual_audio {
            let fanout = audio_fanout.clone().unwrap();
            let stop_c = stop.clone();
            let stats_c = stats.clone();
            capture_handle = Some(std::thread::spawn(move || {
                let Some(mut cap) = (unsafe { MicCapture::open() }) else {
                    log::warn("dual audio: capture thread stopping — microphone unavailable");
                    stats_c.set_error("microphone unavailable".to_string());
                    return;
                };
                let mut first_push_logged = false;
                while !stop_c.load(Ordering::Acquire) {
                    let n = unsafe { cap.read_once() };
                    if n > 0 {
                        let bytes = n as usize * AUDIO_CHANNELS as usize * 2;
                        fanout.push(&cap.pcm[..bytes]);
                        if !first_push_logged {
                            first_push_logged = true;
                            log::info(&format!(
                                "dual audio: mic streaming — first {} frames pushed to fan-out",
                                n
                            ));
                        }
                    } else {
                        std::thread::sleep(std::time::Duration::from_millis(2));
                    }
                }
                if cap.frames == 0 {
                    log::warn("dual audio: capture thread stopping — mic delivered 0 frames this run");
                }
                unsafe { cap.close() };
            }));
        }
        stats.active.store(targets.len() as u64, Ordering::Release);
        stats.running.store(true, Ordering::Release);

        log::info(&format!(
            "engine start: build={} mode={} lens={} seg={}s retention={}min preview={} timestamp={} dual_audio={} out={}",
            crate::build_stamp(),
            cfg.mode,
            cfg.lens,
            cfg.segment_seconds,
            cfg.retention_minutes,
            cfg.preview_only,
            cfg.timestamp_overlay,
            dual_audio,
            dir.display()
        ));
        for (id, tag) in &targets {
            log::info(&format!("{} camera: id={}", tag, id));
        }

        let mut handles = Vec::new();
        for (id, tag) in targets {
            let stop = stop.clone();
            let stats = stats.clone();
            let cfg = cfg.clone();
            let dir = dir.clone();
            let preview = if tag == "front" {
                preview_front.clone()
            } else {
                preview_back.clone()
            };
            // One mic per device: in `both` mode the capture thread owns the
            // single AAudio stream; both camera threads own only an AAC
            // encoder fed from the fan-out. Never open a second stream.
            // Stage 1 fallback when dual audio is off: only the rear thread
            // records sound, exactly as before this PR — the front file is
            // video-only and no second AAudio stream is ever opened.
            let want_audio = crate::audio::camera_wants_audio(cfg.audio, dual_audio, tag);
            let fanout = audio_fanout.clone();
            let prime_barrier = audio_barrier.clone();
            if cfg.audio && tag == "front" && fanout.is_some() {
                log::info("front camera: audio from shared mic (dual audio)");
            }
            if cfg.audio && tag == "front" && fanout.is_none() {
                log::info("front camera: video-only (dual audio off — rear file carries the sound)");
            }
            handles.push(std::thread::spawn(move || {
                let r = unsafe {
                    run_camera(
                        &cfg, &id, tag, &dir, &stop, &stats, &preview, want_audio, fanout,
                        prime_barrier,
                    )
                };
                if let Err(e) = r {
                    stats.set_error(format!("{} camera: {}", tag, e));
                }
                if stats.active.fetch_sub(1, Ordering::AcqRel) <= 1 {
                    stats.running.store(false, Ordering::Release);
                }
            }));
        }
        Ok(Recorder {
            stop,
            handles,
            capture: capture_handle,
        })
    }

    pub fn stop(self) {
        self.stop.store(true, Ordering::Release);
        for (i, h) in self.handles.into_iter().enumerate() {
            if !crate::util::join_timeout(h, 10) {
                log::warn(&format!(
                    "engine stop: camera {} thread did not exit in 10s — continuing without it (camera may stay held until the process dies)",
                    i
                ));
            }
        }
        if let Some(h) = self.capture {
            if !crate::util::join_timeout(h, 5) {
                log::warn("engine stop: audio capture thread did not exit in 5s — continuing without it");
            }
        }
    }
}

/// Rotate/evict when the disk runs low. Returns false when the engine must stop:
/// below `MIN_SPACE_BYTES` a muxer write would fail mid-segment and leave a file
/// no player can open, which is worse than stopping.
fn ensure_space(dir: &Path, keep: usize, tag: &str, max_age_days: u32, stats: &Stats) -> bool {
    let mut free = free_bytes(dir);
    if free == u64::MAX {
        return true;
    }
    if free >= LOW_SPACE_BYTES {
        stats.low_space.store(false, Ordering::Release);
        return true;
    }

    stats.low_space.store(true, Ordering::Release);
    let mut k = keep;
    for _ in 0..4 {
        if free >= LOW_SPACE_BYTES {
            break;
        }
        k = (k / 2).max(2);
        sweep(dir, k, tag, max_age_days);
        free = free_bytes(dir);
    }

    if free < MIN_SPACE_BYTES {
        stats.set_error(format!(
            "storage full ({} MB free) — recording stopped to protect the clips already saved",
            free / (1024 * 1024)
        ));
        log::warn(&format!("storage full: {} MB free, stopping", free / (1024 * 1024)));
        return false;
    }
    true
}

/// Drain (and drop) encoder output already queued before a session
/// switch, without counting frames or opening segments.
///
/// The probe phase leaves direct-path frames in the encoder's output
/// queue; the compositor then stamps frames with the camera timestamp,
/// and the two regimes disagree about the PTS base. A segment opened on
/// a leftover direct frame rotates the moment the first composited frame
/// arrives — its PTS jumps by far more than a segment length — leaving a
/// 0 kB stub as the run's first file (S23 FE, 2026-12-02). Dropping the
/// leftovers makes the first segment start clean on composited frames.
/// Bounded and timeout-0, so it cannot stall the start.
///
/// The output format is recorded into `vfmt`: the format-change event
/// is one-shot, and if the drain eats it without recording the format,
/// pump_video never learns the format and silently drops every frame
/// (vfmt stays null) — zero segments with no error anywhere (API 36
/// emulator, 2026-12-02).
unsafe fn drain_encoder_output(
    codec: *mut AMediaCodec,
    vfmt: &mut *mut AMediaFormat,
) -> usize {
    let mut dropped = 0usize;
    for _ in 0..64 {
        let mut info: AMediaCodecBufferInfo = std::mem::zeroed();
        let idx = AMediaCodec_dequeueOutputBuffer(codec, &mut info, 0);
        if idx >= 0 {
            AMediaCodec_releaseOutputBuffer(codec, idx as usize, false);
            dropped += 1;
        } else if idx == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED as isize {
            *vfmt = AMediaCodec_getOutputFormat(codec);
            if !vfmt.is_null() {
                log::info("encoder output format ready");
            }
            // Keep draining: frames may already be queued behind it.
        } else {
            // -1: queue empty. -3: try again later — nothing queued.
            break;
        }
    }
    dropped
}

unsafe fn pump_video(
    codec: *mut AMediaCodec,
    vfmt: &mut *mut AMediaFormat,
    afmt: *mut AMediaFormat,
    seg: &mut Option<Seg>,
    cfg: &Cfg,
    dir: &Path,
    tag: &str,
    stats: &Stats,
    wait_us: i64,
    allow_open: bool,
) -> bool {
    let seg_us = cfg.segment_seconds as i64 * 1_000_000;
    let mut saw_frame = false;
    let mut saw_format = false;
    let mut open_failed_logged = false;
    loop {
        let mut info: AMediaCodecBufferInfo = std::mem::zeroed();
        // Blocks until a frame is encoded or `wait_us` elapses; this sleep is the whole
        // difference between idling at 30 wakeups/s and spinning at 200.
        let idx = AMediaCodec_dequeueOutputBuffer(codec, &mut info, wait_us);

        if idx >= 0 {
            let idx = idx as usize;
            let is_csd = (info.flags as i32) & (AMEDIACODEC_BUFFER_FLAG_CODEC_CONFIG as i32) != 0;
            if !is_csd && info.size > 0 && vfmt.is_null() {
                // The output-format event is one-shot: a drain or an
                // earlier phase may have consumed it, and then every
                // frame is dropped silently for the whole run (API 36
                // emulator, 2026-12-02: zero segments, no error). The
                // codec has produced a frame, so the format exists —
                // fetch it on demand instead of dropping the frame.
                *vfmt = AMediaCodec_getOutputFormat(codec);
                if !vfmt.is_null() {
                    log::info("encoder output format ready (fetched on first frame)");
                }
            }
            if !is_csd && info.size > 0 && !vfmt.is_null() {
                if !saw_frame {
                    saw_frame = true;
                    // Only the first frame of the whole run. `saw_frame` is per call, so the
                    // old check logged every single frame — 30 lines a second into the log
                    // file, each with an fsync.
                    if stats.frames.load(Ordering::Relaxed) == 0 {
                        log::info(&format!(
                            "first encoded frame: {} bytes pts={}us",
                            info.size, info.presentationTimeUs
                        ));
                    }
                }
                // Count every encoded frame, whether or not it lands in a file. The probe
                // that decides whether a candidate size/template works reads this counter,
                // and counting only inside the write path made it declare a perfectly
                // healthy pipeline dead: it tore down working sessions and retried for 32 s.
                stats.add_frame(tag);
                if seg.is_none() && allow_open {
                    // A segment needs both track formats up front; the video format
                    // arrives first, so audio is safe to attach once `afmt` is known.
                    *seg = Seg::open(*vfmt, afmt, dir, tag, stats.protect_gen.load(Ordering::Acquire));
                    match seg.as_ref() {
                        Some(s) => log::info(&format!(
                            "segment open: {} (tracks: video{}, first pts {}us)",
                            s.path.file_name().and_then(|n| n.to_str()).unwrap_or("?"),
                            if afmt.is_null() { "" } else { "+audio" },
                            info.presentationTimeUs
                        )),
                        None => {
                            if !open_failed_logged {
                                open_failed_logged = true;
                                log::warn("segment open failed: muxer could not start");
                            }
                        }
                    }
                }
                if let Some(s) = seg.as_mut() {
                    let mut out_size: usize = 0;
                    let p = AMediaCodec_getOutputBuffer(codec, idx, &mut out_size);
                    if !p.is_null() {
                        // A rotation-sized span in a segment that only just
                        // opened is a clock-base change across the compositor
                        // switch, not a rotation (see rotation_kind in
                        // util.rs): the segment opened on a warm-up frame the
                        // encoder stamped with its own arrival-time clock,
                        // and this frame is the first camera-timestamped
                        // composited one. Discard the stub BEFORE writing
                        // this frame into it, so the frame lands in the
                        // fresh segment instead of being thrown away with
                        // the stub.
                        if s.start_us >= 0
                            && rotation_kind(
                                s.frames,
                                s.opened_at.elapsed(),
                                info.presentationTimeUs - s.start_us,
                                seg_us,
                            ) == RotationKind::DiscardYoung
                        {
                            log::info(&format!(
                                "segment clock-base change: pts span {}us over {} frames in {:.1}s wall — discarding young stub, reopening on composited timestamps",
                                info.presentationTimeUs - s.start_us,
                                s.frames,
                                s.opened_at.elapsed().as_secs_f64()
                            ));
                            if let Some(stub) = seg.take() {
                                stub.discard();
                            }
                            *seg = Seg::open(*vfmt, afmt, dir, tag, stats.protect_gen.load(Ordering::Acquire));
                        }
                        // The segment may just have been reopened above; the
                        // frame below goes to whichever segment is current.
                        if let Some(s) = seg.as_mut() {
                            s.write(s.vtrack, p, &info);
                            stats.bytes.fetch_add(info.size as u64, Ordering::Relaxed);
                            if s.start_us >= 0 && info.presentationTimeUs - s.start_us >= seg_us {
                                // The PTS span is what decides a rotation, so log
                                // it with the segment's age: a jump of far more
                                // than a segment length minutes into a run is a
                                // clock-base change, and a segment that rotates
                                // after a fraction of a second with one frame is
                                // the 0 kB stub of 2026-12-02, not 60 s of video.
                                log::info(&format!(
                                    "segment rotation: pts span {}us over {} frames in {:.1}s wall (segment is {}s)",
                                    info.presentationTimeUs - s.start_us,
                                    s.frames,
                                    s.opened_at.elapsed().as_secs_f64(),
                                    cfg.segment_seconds
                                ));
                                if let Some(done) = seg.take() {
                                    done.close(stats);
                                }
                                *seg = Seg::open(*vfmt, afmt, dir, tag, stats.protect_gen.load(Ordering::Acquire));
                                sweep(dir, cfg.keep_segments(), tag, cfg.max_age_days);
                                if !ensure_space(dir, cfg.keep_segments(), tag, cfg.max_age_days, stats) {
                                    AMediaCodec_releaseOutputBuffer(codec, idx, false);
                                    return false;
                                }
                            }
                        }
                    }
                }
            }
            AMediaCodec_releaseOutputBuffer(codec, idx, false);
        } else if idx == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED as isize {
            *vfmt = AMediaCodec_getOutputFormat(codec);
            if !saw_format {
                saw_format = true;
                log::info("encoder output format ready");
            }
        } else if idx == AMEDIACODEC_INFO_OUTPUT_BUFFERS_CHANGED as isize
            || idx == -1 // AMEDIACODEC_INFO_TRY_AGAIN_LATER
        {
            break;
        } else {
            // AMEDIA_ERROR_UNKNOWN (-10000) is what a codec returns once it has been
            // stopped; the teardown drain is not a fault. Only complain while running.
            if wait_us > 0 {
                log::warn(&format!("encoder dequeue returned {}", idx));
            }
            break;
        }
    }
    true
}


/// Preview surface handle shared with the camera thread.
/// Holds a raw `ANativeWindow*` (as usize) so the engine can attach a preview
/// output to the same capture session that feeds the encoder.
pub struct PreviewCtl {
    win: Mutex<Option<usize>>,
    dirty: AtomicBool,
}

impl PreviewCtl {
    pub fn new() -> Arc<PreviewCtl> {
        Arc::new(PreviewCtl {
            win: Mutex::new(None),
            dirty: AtomicBool::new(false),
        })
    }

    /// Replace the handle, returning the previous one so the caller can release it.
    /// `None` detaches (the Activity's SurfaceView is going away).
    pub fn swap(&self, win: Option<usize>) -> Option<usize> {
        let mut old = None;
        let mut changed = false;
        if let Ok(mut g) = self.win.lock() {
            old = *g;
            changed = *g != win;
            *g = win;
        }
        // Only a real change rebuilds the session. The Activity calls
        // attachPreview(slot, null) on every 1 s UI tick while recording,
        // and an unconditional dirty flag rebuilt the capture session
        // once a second — the back camera delivered frames only in the
        // gaps between rebuilds (~10 fps, bursts with 1.2 s gaps, and
        // the preview frozen on one frame — S23 FE, 2026-12-02). A
        // no-op swap must never cost a rebuild.
        if changed {
            self.dirty.store(true, Ordering::Release);
        }
        old
    }

    fn current(&self) -> usize {
        self.win.lock().ok().and_then(|g| *g).unwrap_or(0)
    }

    fn take_dirty(&self) -> bool {
        self.dirty.swap(false, Ordering::AcqRel)
    }
}

/// Everything a capture session owns. Kept in one place so it can be torn down
/// and rebuilt when the preview surface comes or goes.
struct Session {
    container: *mut ACaptureSessionOutputContainer,
    enc_out: *mut ACaptureSessionOutput,
    enc_tgt: *mut ACameraOutputTarget,
    pv_out: *mut ACaptureSessionOutput,
    pv_tgt: *mut ACameraOutputTarget,
    session: *mut ACameraCaptureSession,
    request: *mut ACaptureRequest,
    /// Kept so a rebuild after a preview change uses the same request template.
    template: ACameraDevice_request_template,
    /// Callback context. Boxed so the address handed to the camera stays put; the
    /// callbacks write `ready` when the session finishes configuring.
    ctx: Box<SessionCtx>,
    /// Which camera this session belongs to (0 = back, 1 = front): the
    /// device-lost flag is per camera, so the session must know which bit
    /// to watch in wait_ready / wait_closed.
    slot: u8,
    /// Contexts of sessions closed by `rebuild`. `ACameraCaptureSession_close`
    /// is asynchronous: the camera may still deliver onClosed/onReady for a
    /// closed session after `close()` returns, and those callbacks hold a
    /// raw pointer to the old context. Dropping the Box in `rebuild` was a
    /// use-after-free — it produced spurious "capture session closed
    /// without ever delivering a frame" warnings on the S23 FE (2026-12-01)
    /// and could read freed memory. Retired contexts stay alive as long
    /// as this `Session` lives.
    retired_ctxs: Vec<Box<SessionCtx>>,
}

impl Session {
    /// Build a capture session for this encoder (+ optional preview output).
    ///
    /// If session creation fails while a preview output is attached, retry
    /// once encoder-only: a dead preview window must never kill a
    /// recording. S23 FE, 2026-12-02 — the back camera's session was
    /// rejected for all six size/template candidates because PreviewCtl
    /// still held the soft-preview ImageReader surface after the reader
    /// was closed; the front camera (no preview window) built fine.
    /// The two failing calls are logged separately with their numeric
    /// statuses: the old single line could not say which one rejected.
    unsafe fn build(
        dev: *mut ACameraDevice,
        enc: *mut ANativeWindow,
        preview_win: usize,
        template: ACameraDevice_request_template,
        slot: u8,
    ) -> Option<Session> {
        match Self::build_inner(dev, enc, preview_win, template, slot) {
            Some(s) => Some(s),
            None => {
                if preview_win == 0 {
                    return None;
                }
                log::warn(
                    "session: createCaptureSession failed with a preview output — retrying encoder-only",
                );
                Self::build_inner(dev, enc, 0, template, slot)
            }
        }
    }

    unsafe fn build_inner(
        dev: *mut ACameraDevice,
        enc: *mut ANativeWindow,
        preview_win: usize,
        template: ACameraDevice_request_template,
        slot: u8,
    ) -> Option<Session> {
        let mut s = Session {
            container: std::ptr::null_mut(),
            enc_out: std::ptr::null_mut(),
            enc_tgt: std::ptr::null_mut(),
            pv_out: std::ptr::null_mut(),
            pv_tgt: std::ptr::null_mut(),
            session: std::ptr::null_mut(),
            request: std::ptr::null_mut(),
            template,
            ctx: Box::new(SessionCtx {
                ready: AtomicBool::new(false),
                closed: AtomicBool::new(false),
                proved: AtomicBool::new(false),
            }),
            slot,
            retired_ctxs: Vec::new(),
        };

        if ACaptureSessionOutputContainer_create(&mut s.container).0 != 0 {
            return None;
        }
        if !enc.is_null() {
            if ACaptureSessionOutput_create(enc, &mut s.enc_out).0 != 0
                || ACaptureSessionOutputContainer_add(s.container, s.enc_out).0 != 0
                || ACameraOutputTarget_create(enc, &mut s.enc_tgt).0 != 0
            {
                s.close();
                return None;
            }
        }

        let pv = preview_win as *mut ANativeWindow;
        if !pv.is_null() {
            if ACaptureSessionOutput_create(pv, &mut s.pv_out).0 == 0
                && ACaptureSessionOutputContainer_add(s.container, s.pv_out).0 == 0
            {
                if ACameraOutputTarget_create(pv, &mut s.pv_tgt).0 != 0 {
                    s.pv_tgt = std::ptr::null_mut();
                }
            } else {
                if !s.pv_out.is_null() {
                    ACaptureSessionOutput_free(s.pv_out);
                    s.pv_out = std::ptr::null_mut();
                }
            }
        }

        let scb = session_state_callbacks(&mut *s.ctx as *mut SessionCtx as *mut c_void);
        let sess_st = ACameraDevice_createCaptureSession(dev, s.container, &scb, &mut s.session).0;
        let req_st = if sess_st == 0 {
            ACameraDevice_createCaptureRequest(dev, template, &mut s.request).0
        } else {
            0
        };
        if sess_st != 0 || req_st != 0 {
            log::warn(&format!(
                "createCaptureSession status {} / createCaptureRequest status {} — rejected (preview window {})",
                sess_st,
                req_st,
                if preview_win == 0 { "none" } else { "attached" }
            ));
            // A session was created when sess_st == 0: wait for its
            // onClosed before dropping the context (see close_and_wait).
            // When createCaptureSession itself failed there is no session
            // and no callback pending, so a plain close is enough.
            if sess_st == 0 {
                s.close_and_wait(500);
            } else {
                s.close();
            }
            return None;
        }
        if !s.enc_tgt.is_null() && ACaptureRequest_addTarget(s.request, s.enc_tgt).0 != 0 {
            log::warn("session: could not add the encoder target to the request");
            s.close_and_wait(500);
            return None;
        }
        if s.enc_tgt.is_null() && s.pv_tgt.is_null() {
            s.close_and_wait(500);
            return None;
        }
        if !s.pv_tgt.is_null() {
            let st = ACaptureRequest_addTarget(s.request, s.pv_tgt).0;
            if st != 0 {
                // Preview rejected: keep recording rather than failing the session — but say
                // so, because a silently dropped preview is a black rectangle for the user.
                log::warn(&format!(
                    "session: request rejected the preview target (status {}) — recording only",
                    st
                ));
                ACameraOutputTarget_free(s.pv_tgt);
                s.pv_tgt = std::ptr::null_mut();
            } else {
                let (dw, dh) = unsafe {
                    (
                        ANativeWindow_getWidth(pv),
                        ANativeWindow_getHeight(pv),
                    )
                };
                log::info(&format!(
                    "session: preview target attached at {}x{}, encoder {}",
                    dw,
                    dh,
                    if s.enc_tgt.is_null() { "no" } else { "yes" }
                ));
            }
        } else if !pv.is_null() {
            log::warn("session: preview window given but no output target was created");
        }
        Some(s)
    }

    /// Service the camera's looper until the session reports it is configured.
    ///
    /// The callbacks are dispatched on the thread that owns the looper, so this loop has
    /// to poll it — sleeping instead would never let `onReady` run.
    unsafe fn wait_ready(&self, ms: u64) -> bool {
        if self.ctx.ready.load(Ordering::Acquire) {
            return true;
        }
        let deadline = std::time::Instant::now() + std::time::Duration::from_millis(ms);
        while std::time::Instant::now() < deadline {
            ALooper_pollOnce(
                20,
                std::ptr::null_mut(),
                std::ptr::null_mut(),
                std::ptr::null_mut(),
            );
            if self.ctx.ready.load(Ordering::Acquire) {
                return true;
            }
            if camera_lost(self.slot) {
                return false;
            }
        }
        false
    }

    /// Wait for this session's onClosed callback (up to `ms`). Session
    /// close is asynchronous: building a second session on the same camera
    /// device while the first is still closing can leave the new session
    /// repeating into nothing — the camera keeps delivering to the dead
    /// session, and the new pipeline produces no frames for the whole run
    /// (S23 FE both-mode back camera, 2026-12-01, after the overlay-failure
    /// fallback rebuild). Rebuilds must wait for this before creating the
    /// replacement session.
    unsafe fn wait_closed(&self, ms: u64) -> bool {
        if self.ctx.closed.load(Ordering::Acquire) {
            return true;
        }
        let deadline = std::time::Instant::now() + std::time::Duration::from_millis(ms);
        while std::time::Instant::now() < deadline {
            ALooper_pollOnce(
                20,
                std::ptr::null_mut(),
                std::ptr::null_mut(),
                std::ptr::null_mut(),
            );
            if self.ctx.closed.load(Ordering::Acquire) {
                return true;
            }
            if camera_lost(self.slot) {
                return false;
            }
        }
        false
    }

    /// Record that frames are arriving. Suppresses the "no frames" warning at close.
    fn mark_proved(&self) {
        self.ctx.proved.store(true, Ordering::Release);
    }

    unsafe fn start_repeating(&mut self) -> i32 {
        // Try the request first and only wait when the HAL says it is not
        // ready yet. Some HALs never report ready but configure fine, and
        // the old 600 ms upfront wait made every session build — probe,
        // compositor rebuild, preview engine — sit still for over half a
        // second while the user watched a frozen preview (S23 FE,
        // 2026-12-03: the start handover froze twice, once per build).
        // A setRepeatingRequest on an unconfigured session returns
        // INVALID_OPERATION on real hardware, and the retry loop below is
        // the safety net for a slow HAL: six attempts, 400 ms apart,
        // cover the same ~2 s a slow configure needs as the old
        // 600 ms + 4x400 ms did.
        let mut last = 0;
        for attempt in 0..6 {
            let mut seq: i32 = 0;
            last = ACameraCaptureSession_setRepeatingRequest(
                self.session,
                std::ptr::null_mut(),
                1,
                &mut self.request,
                &mut seq,
            )
            .0;
            if last == 0 {
                if attempt > 0 {
                    log::info(&format!("setRepeatingRequest succeeded on attempt {}", attempt + 1));
                }
                return 0;
            }
            log::warn(&format!(
                "setRepeatingRequest attempt {} rejected with status {}",
                attempt + 1,
                last
            ));
            if camera_lost(self.slot) {
                return last;
            }
            if !self.wait_ready(400) && attempt == 0 {
                log::info("capture session reported no ready callback — retrying anyway");
            }
        }
        last
    }

    unsafe fn rebuild(
        &mut self,
        dev: *mut ACameraDevice,
        enc: *mut ANativeWindow,
        preview_win: usize,
    ) -> bool {
        self.close();
        // Do not build the replacement until the old session reports
        // closed: two live sessions on one device race, and the new one
        // can end up repeating into nothing. 1 s is generous — onClosed
        // normally arrives in milliseconds — and a timeout only warns.
        if !self.wait_closed(1000) {
            log::warn("capture session rebuild: previous session did not report closed within 1s — rebuilding anyway");
        }
        // Retry the build: on a loaded device the old session can still
        // be closing when the first attempt runs, and createCaptureSession
        // is rejected until it finishes — the back camera died exactly
        // this way on the API 30 emulator (2026-12-02), where the
        // EGL-fallback rebuild failed once and run_camera gave up the
        // camera for the whole run. Between attempts, wait on the old
        // session's close instead of hammering a device that is still
        // tearing the previous session down.
        for attempt in 0..3 {
            match Session::build(dev, enc, preview_win, self.template, self.slot) {
                Some(mut ns) => {
                    // Keep the old callback context alive (see `retired_ctxs`):
                    // the camera may still call onClosed/onReady on it after
                    // close() returns.
                    let mut retired = std::mem::take(&mut self.retired_ctxs);
                    let old_ctx = std::mem::replace(
                        &mut self.ctx,
                        Box::new(SessionCtx {
                            ready: AtomicBool::new(false),
                            closed: AtomicBool::new(false),
                            proved: AtomicBool::new(false),
                        }),
                    );
                    retired.push(old_ctx);
                    ns.retired_ctxs = retired;
                    *self = ns;
                    return self.start_repeating() == 0;
                }
                None => {
                    if attempt < 2 {
                        log::warn(&format!(
                            "capture session rebuild: attempt {} rejected — waiting for the old session to finish closing",
                            attempt + 1
                        ));
                        self.wait_closed(500);
                    }
                }
            }
        }
        false
    }

    unsafe fn close(&mut self) {
        if !self.session.is_null() {
            ACameraCaptureSession_stopRepeating(self.session);
            ACameraCaptureSession_close(self.session);
            self.session = std::ptr::null_mut();
        }
        if !self.request.is_null() {
            ACaptureRequest_free(self.request);
            self.request = std::ptr::null_mut();
        }
        if !self.enc_tgt.is_null() {
            ACameraOutputTarget_free(self.enc_tgt);
            self.enc_tgt = std::ptr::null_mut();
        }
        if !self.pv_tgt.is_null() {
            ACameraOutputTarget_free(self.pv_tgt);
            self.pv_tgt = std::ptr::null_mut();
        }
        if !self.container.is_null() {
            ACaptureSessionOutputContainer_free(self.container);
            self.container = std::ptr::null_mut();
        }
        if !self.enc_out.is_null() {
            ACaptureSessionOutput_free(self.enc_out);
            self.enc_out = std::ptr::null_mut();
        }
        if !self.pv_out.is_null() {
            ACaptureSessionOutput_free(self.pv_out);
            self.pv_out = std::ptr::null_mut();
        }
    }

    /// Close the session and wait (bounded) for its onClosed callback
    /// before the Session — and its callback context — is dropped.
    /// Session close is asynchronous: dropping the context while onClosed
    /// is still pending lets the camera service write into freed memory.
    /// Only needed when a session was actually created; the container /
    /// output failures before createCaptureSession have no callback pending.
    unsafe fn close_and_wait(&mut self, ms: u64) {
        let had_session = !self.session.is_null();
        self.close();
        if had_session {
            let _ = self.wait_closed(ms);
        }
    }
}

/// A throwaway camera output used only by the live preview.
///
/// Two jobs: make the preview session configurable on HALs that refuse a session whose
/// only output is a SurfaceView (the emulator's does), and count frames so the engine can
/// say whether the preview is actually delivering pictures. Frames are dropped on arrival,
/// so this costs a buffer copy and nothing else — no encode, no file.
struct PreviewReader {
    reader: *mut AImageReader,
    /// Owned by the reader; never released here.
    window: *mut ANativeWindow,
    frames: std::sync::atomic::AtomicU64,
}

const FORMAT_YUV_420_888: i32 = 0x23;

impl PreviewReader {
    unsafe fn open(cam_id: &str, want_w: i32, want_h: i32) -> Option<PreviewReader> {
        // Deliberately small: this stream exists to satisfy the HAL, not to be looked at.
        let (w, h) = crate::cams::pick_size(cam_id, want_w.min(640), want_h.min(480))
            .unwrap_or((640, 480));
        let mut reader: *mut AImageReader = std::ptr::null_mut();
        if AImageReader_new(w, h, FORMAT_YUV_420_888, 2, &mut reader).0 != 0 || reader.is_null() {
            log::warn("preview: no helper ImageReader — trying a surface-only session");
            return None;
        }
        let mut win: *mut ANativeWindow = std::ptr::null_mut();
        if AImageReader_getWindow(reader, &mut win).0 != 0 || win.is_null() {
            log::warn("preview: ImageReader has no window");
            AImageReader_delete(reader);
            return None;
        }
        log::info(&format!("preview: helper output {}x{} YUV_420_888", w, h));
        Some(PreviewReader {
            reader,
            window: win,
            frames: std::sync::atomic::AtomicU64::new(0),
        })
    }

    /// Take every available image and drop it. Cheap, and it keeps the queue from stalling
    /// the camera (an output that nobody drains stops the whole session).
    unsafe fn drain(&self) {
        loop {
            let mut img: *mut AImage = std::ptr::null_mut();
            if AImageReader_acquireLatestImage(self.reader, &mut img).0 != 0 || img.is_null() {
                return;
            }
            AImage_delete(img);
            self.frames.fetch_add(1, Ordering::Relaxed);
        }
    }

    fn count(&self) -> u64 {
        self.frames.load(Ordering::Relaxed)
    }

    unsafe fn close(self) {
        AImageReader_delete(self.reader);
    }
}

/// Stash orphaned `.part` files and repair stashed ones at the start of
/// `run_camera`. Serialised across camera threads by REPAIR_SWEEP_LOCK:
/// in `both` mode two camera threads run this at start, and two concurrent
/// sweeps would both attempt the same stashed file.
///
/// The lock is held ONLY for the sweep itself. It used to be held for the
/// whole recording loop — the guard was created in the same block as the
/// loop, so whichever camera thread entered first held it for the entire
/// run and the other blocked on `lock()` from its "audio primed" line
/// until engine stop, never opening a segment (S23 FE + emulator,
/// 2026-12-02; the AUDIO smoke check failed because the back clip did
/// not exist). Keeping the sweep in its own function makes that scope
/// bug impossible by construction: the guard drops when this returns.
fn repair_sweep(dir: &Path, stats: &Stats) {
    // Anything left as `.mp4.part` by a previous kill has no moov atom
    // and is not playable as-is — but it is the only copy of the
    // footage before the crash, so stash it in Recovered/ instead of
    // deleting it. The sidecar .idx file (if any) goes with it; a
    // future repair pass can rebuild the moov from the index.
    //
    // No age gate any more: the old 6 h cutoff also skipped every
    // kill the user relaunched within 6 h, so the repair sweep below
    // found nothing and `recovered_parts` stayed 0 (force-stop test,
    // 2026-12-01). A live segment is recognised by the LIVE_PARTS
    // registry instead — Seg::open registers before the file exists
    // — so age 0 is safe.
    let _sweep_guard = REPAIR_SWEEP_LOCK.lock().ok();
    let live = live_parts().lock().map(|g| g.clone()).unwrap_or_default();
    let stashed = stash_parts_except(dir, 0, &live);
    if !stashed.is_empty() {
        stats
            .recovered_parts
            .fetch_add(stashed.len() as u64, Ordering::Relaxed);
        for p in &stashed {
            log::info(&format!(
                "recovered part stashed: {}",
                p.file_name().and_then(|n| n.to_str()).unwrap_or("?")
            ));
        }
    }

    // Stage 2 (repair): rebuild any .part stashed in Recovered/ by a
    // previous killed run. Never deletes a file it could not save;
    // see core/src/repair.rs. Repaired clips land in the main folder
    // as PAVISE_<stamp>_recovered.mp4.
    let repair_report = crate::repair::repair_recovered(dir);
    stats
        .recovered_parts
        .fetch_add(repair_report.repaired as u64, Ordering::Relaxed);
    for line in repair_report.log_lines() {
        log::info(line);
    }
}

unsafe fn run_camera(
    cfg: &Cfg,
    cam_id: &str,
    tag: &str,
    dir: &Path,
    stop: &AtomicBool,
    stats: &Stats,
    preview: &PreviewCtl,
    want_audio: bool,
    fanout: Option<Arc<crate::audio::AudioFanout>>,
    prime_barrier: Option<Arc<TimedBarrier>>,
) -> Result<(), String> {
    ALooper_prepare(ALOOPER_PREPARE_ALLOW_NON_CALLBACKS as i32);
    // Which camera this thread serves (0 = back, 1 = front): the
    // device-lost flag and the session callbacks are per camera.
    let slot = camera_slot(tag);

    let mgr = ACameraManager_create();
    if mgr.is_null() {
        return Err("ACameraManager_create failed".into());
    }

    let cid = CString::new(cam_id).map_err(|_| "bad camera id".to_string())?;
    let mut dev: *mut ACameraDevice = std::ptr::null_mut();
    let cbs = device_state_callbacks(slot);
    if ACameraManager_openCamera(mgr, cid.as_ptr(), &cbs as *const _ as *mut _, &mut dev).0 != 0
        || dev.is_null()
    {
        ACameraManager_delete(mgr);
        log::warn(&format!("{} camera {}: openCamera failed (in use or denied)", tag, cam_id));
        return Err("openCamera failed (in use or denied)".into());
    }

    // --- preview-only: no encoder, no files, just a live view ----------
    if cfg.preview_only {
        // Align the SurfaceView's buffer with a size this camera actually advertises. A
        // window whose geometry the HAL does not support is the difference between a live
        // view and a rectangle of the background colour.
        let win = preview.current() as *mut ANativeWindow;
        if !win.is_null() {
            if let Some((w, h)) = crate::cams::pick_size(cam_id, cfg.width, cfg.height) {
                let fmt = ANativeWindow_getFormat(win);
                let r = ANativeWindow_setBuffersGeometry(win, w, h, if fmt <= 0 { 0 } else { fmt });
                if (w, h) != (cfg.width, cfg.height) || r != 0 {
                    log::info(&format!(
                        "preview window geometry {}x{} (requested {}x{}, format {}, status {})",
                        w, h, cfg.width, cfg.height, fmt, r
                    ));
                }
            }
        }

        // A session whose only output is a SurfaceView does not configure on every HAL —
        // the emulator's refuses it outright, and the result is a black rectangle with no
        // error anywhere. Give the session a second, real output: an ImageReader small
        // enough to be free, whose frames we drop. It also gives the engine a frame
        // counter, which is the only honest way to say the preview is alive.
        let reader = PreviewReader::open(cam_id, cfg.width, cfg.height);
        let reader_win = reader
            .as_ref()
            .map(|r| r.window)
            .unwrap_or(std::ptr::null_mut());
        // The Activity attaches its surface before starting the engine, so the dirty flag
        // is already set. Consume it here or the brand-new session is torn down and
        // rebuilt in the first loop iteration, which on a real HAL costs a frame or two
        // and on some devices never recovers.
        let _ = preview.take_dirty();
        let mut sess = match Session::build(
            dev,
            reader_win,
            preview.current(),
            ACameraDevice_request_template::TEMPLATE_PREVIEW,
            slot,
        ) {
            Some(s) => s,
            None => {
                if let Some(r) = reader {
                    r.close();
                }
                ACameraDevice_close(dev);
                ACameraManager_delete(mgr);
                return Err("preview session setup failed".into());
            }
        };
        let started = sess.start_repeating() == 0;
        if started {
            let mut last_report = std::time::Instant::now();
            while !stop.load(Ordering::Acquire) {
                // 50 ms: a preview only has to service camera callbacks and surface
                // swaps, so there is no reason to wake twenty times a second.
                ALooper_pollOnce(50, std::ptr::null_mut(), std::ptr::null_mut(),
                                 std::ptr::null_mut());
                if let Some(r) = reader.as_ref() {
                    r.drain();
                    if r.count() > 0 {
                        sess.mark_proved();
                    }
                    if last_report.elapsed().as_secs() >= 5 {
                        last_report = std::time::Instant::now();
                        log::info(&format!("preview: {} frames delivered", r.count()));
                    }
                }
                if preview.take_dirty() {
                    // A dirty flag racing the engine stop must not buy a
                    // rebuild: the fresh session closes immediately and
                    // logs "closed without ever delivering a frame"
                    // (API 36 emulator, 2026-12-02).
                    if stop.load(Ordering::Acquire) {
                        break;
                    }
                    if !sess.rebuild(dev, reader_win, preview.current()) {
                        break;
                    }
                }
            }
        }
        sess.close();
        if let Some(r) = reader {
            r.close();
        }
        ACameraDevice_close(dev);
        ACameraManager_delete(mgr);
        return if started { Ok(()) } else { Err("preview rejected".into()) };
    }

    // --- video encoder -------------------------------------------------
    // Try the requested size, then 720p. Emulator images and some sensors with an
    // unusual native size refuse a 1080p surface-input encoder, and in `both` mode a
    // second full-res encoder is a real resource ask; degrading one stream is much
    // better than losing the recording.
    // Ask the camera what it can actually stream before asking it for a size. A HAL
    // that does not advertise 1920x1080 fails configure outright — that is a silent
    // "records nothing" on a real phone, and the emulator never reproduces it.
    let supported = crate::cams::output_sizes(cam_id);
    let mut sizes = vec![crate::cams::pick_size(cam_id, cfg.width, cfg.height)
        .unwrap_or((cfg.width, cfg.height))];
    // Second choice is 720p, then VGA: somewhere to land instead of recording silence.
    for fallback in [(1280, 720), (640, 480)] {
        if !sizes.contains(&fallback) && (supported.is_empty() || supported.contains(&fallback)) {
            sizes.push(fallback);
        }
    }
    if sizes[0] != (cfg.width, cfg.height) {
        log::info(&format!(
            "{} camera: {}x{} not advertised ({} sizes) — using {}x{} instead",
            tag, cfg.width, cfg.height, supported.len(), sizes[0].0, sizes[0].1
        ));
    }

    // Size first, then request template: an emulator HAL — and some OEM firmware —
    // accepts TEMPLATE_RECORD and then delivers nothing, because the
    // video-stabilisation settings that template implies are not implemented.
    let mut candidates: Vec<((i32, i32), ACameraDevice_request_template)> = Vec::new();
    for (w, h) in &sizes {
        candidates.push(((*w, *h), ACameraDevice_request_template::TEMPLATE_RECORD));
        candidates.push(((*w, *h), ACameraDevice_request_template::TEMPLATE_PREVIEW));
    }

    let mut chosen: Option<(
        *mut AMediaCodec,
        *mut ANativeWindow,
        Session,
        (i32, i32),
        *mut AMediaFormat,
        Option<Seg>,
    )> = None;
    let mut last_err = "encoder setup failed".to_string();
    let total = candidates.len();
    for (ci, ((w, h), template)) in candidates.into_iter().enumerate() {
        let is_last = ci + 1 == total;
        let (codec, surface) = match open_encoder(cfg, w, h) {
            Ok(v) => v,
            Err(e) => {
                last_err = format!("{} at {}x{}", e, w, h);
                continue;
            }
        };
        let sess = match Session::build(dev, surface, preview.current(), template, slot) {
            Some(s) => s,
            None => {
                ANativeWindow_release(surface);
                AMediaCodec_stop(codec);
                AMediaCodec_delete(codec);
                last_err = format!("capture session setup failed at {}x{}", w, h);
                continue;
            }
        };
        let mut sess = sess;
        let rep = sess.start_repeating();
        if rep != 0 {
            sess.close();
            ANativeWindow_release(surface);
            AMediaCodec_stop(codec);
            AMediaCodec_delete(codec);
            last_err = format!("setRepeatingRequest rejected at {}x{} (status {})", w, h, rep);
            continue;
        }

        // Give the pipeline eight seconds to produce one frame. A software-rendered
        // emulator on two cores can be slow to start, and a real phone that advertises
        // a size it cannot stream would otherwise record silence indefinitely.
        // Per-camera counter: the global one is shared, so this thread's
        // probe used to exit the moment the OTHER camera produced a frame
        // and then logged "frames flowing" for a pipeline that had
        // delivered nothing of its own.
        let before = stats.frames_for(tag);
        let deadline = std::time::Instant::now() + std::time::Duration::from_secs(8);
        let mut probe_vfmt: *mut AMediaFormat = std::ptr::null_mut();
        let mut probe_seg: Option<Seg> = None;
        while std::time::Instant::now() < deadline
            && stats.frames_for(tag) == before
            && !stop.load(Ordering::Acquire)
        {
            ALooper_pollOnce(0, std::ptr::null_mut(), std::ptr::null_mut(), std::ptr::null_mut());
            pump_video(
                codec,
                &mut probe_vfmt,
                std::ptr::null_mut(),
                &mut probe_seg,
                cfg,
                dir,
                tag,
                stats,
                ENCODE_PROBE_WAIT_US,
                false,
            );
        }
        let got_frames = stats.frames_for(tag) > before;
        if got_frames {
            sess.mark_proved();
        }

        if !got_frames && !is_last {
            log::warn(&format!(
                "{} camera: no frames at {}x{} with {:?} — retrying",
                tag, w, h, template
            ));
            if let Some(s) = probe_seg.take() {
                s.close(stats);
            }
            sess.close();
            ANativeWindow_release(surface);
            AMediaCodec_stop(codec);
            AMediaCodec_delete(codec);
            last_err = format!("camera delivered no frames at {}x{}", w, h);
            continue;
        }
        if !got_frames {
            // Last resort: keep the pipeline rather than giving up, so a slow start
            // still records. The 15 s stall watchdog reports the truth.
            log::warn(&format!(
                "{} camera: no frames yet at {}x{} with {:?} — keeping the pipeline open",
                tag, w, h, template
            ));
        } else {
            log::info(&format!(
                "{} camera: frames flowing at {}x{} with {:?}",
                tag, w, h, template
            ));
        }
        chosen = Some((codec, surface, sess, (w, h), probe_vfmt, probe_seg));
        break;
    }

    let (mut codec, mut surface, mut sess, used, mut vfmt, mut seg) = match chosen {
        Some(v) => v,
        None => {
            ACameraDevice_close(dev);
            ACameraManager_delete(mgr);
            return Err(last_err);
        }
    };

    // --- Stage 2: EGL timestamp burn-in --------------------------------
    // When the overlay is on, the camera feeds a SurfaceTexture and the GL
    // compositor draws each frame (plus the timestamp stamp) into the
    // encoder's input surface. Any setup failure falls back to the direct
    // path — a missing stamp must never mean a missing recording, and
    // setup fallback does not set stats.error.
    //
    // Ordering is the whole fix (S23 FE, 2026-12-01): the probe session
    // above built a capture session with the encoder surface as its
    // output target and was streaming into it. A native window has
    // exactly one producer, so eglCreateWindowSurface on that already
    // connected window failed BAD_MATCH (0x300d) on every config, and
    // the failed attach's setBuffersGeometry calls had already rewritten
    // the encoder surface's format — after which the back camera in
    // both-mode never produced another frame ("capture session closed
    // without ever delivering a frame", only the front file saved).
    // So: close the probe session BEFORE attaching, never touch the
    // encoder window's geometry (see gl.rs), and on attach failure
    // rebuild the encoder from scratch rather than trusting a surface
    // an EGL attempt may have half-connected. The fallback is per
    // camera: one camera's overlay failure must never kill the other
    // camera's recording.
    let mut compositor: Option<crate::gl::GlCompositor> = None;
    if cfg.timestamp_overlay {
        match crate::JAVA_VM.get() {
            Some(vm) => match crate::gl::GlCompositor::new_with_vm(vm, used.0, used.1) {
                Ok(mut g) => {
                    // Disconnect the probe session from the encoder
                    // surface before EGL tries to connect to it.
                    sess.close();
                    // close() is asynchronous: wait for onClosed before
                    // EGL connects, or the window is still owned by the
                    // camera when eglCreateWindowSurface runs — BAD_ALLOC
                    // (0x3003) on SwiftShader, BAD_MATCH (0x300d) on some
                    // HALs.
                    if !sess.wait_closed(1000) {
                        log::warn("timestamp overlay: probe session did not report closed within 1s — attaching anyway");
                    }
                    // Fresh encoder for the compositor phase. The probe
                    // encoder carried the camera's YUV frames; forcing
                    // its surface to RGBA for EGL afterwards makes the
                    // encoder misread RGBA as YUV (horizontal stripe
                    // corruption, no camera image, no stamp — S23 FE,
                    // 2026-12-02). The fresh encoder's first buffers
                    // are the compositor's RGBA frames, so the codec
                    // converts them correctly. The probe encoder is
                    // discarded here; the recording loop opens the first
                    // segment on composited frames only.
                    let mut fresh_ok = true;
                    match open_encoder_rgba(cfg, used.0, used.1) {
                        Ok((nc, nsurf)) => {
                            AMediaCodec_stop(codec);
                            AMediaCodec_delete(codec);
                            ANativeWindow_release(surface);
                            codec = nc;
                            surface = nsurf;
                            // The output format belongs to the dead codec;
                            // the fresh one reports its own.
                            vfmt = std::ptr::null_mut();
                        }
                        Err(e) => {
                            log::warn(&format!(
                                "timestamp overlay unavailable: fresh RGBA encoder failed: {e}"
                            ));
                            fresh_ok = false;
                        }
                    }
                    let setup = if fresh_ok {
                        (|| -> Result<(), String> {
                            g.start()?;
                            // The window may still be closing when the
                            // first attach runs (BAD_ALLOC on a loaded
                            // emulator, 2026-12-02) — retry instead of
                            // losing the overlay for the whole run.
                            let mut last_err = String::new();
                            for attempt in 1..=3 {
                                match g.attach_window(surface) {
                                    Ok(()) => {
                                        last_err.clear();
                                        break;
                                    }
                                    Err(e) => {
                                        last_err = e;
                                        log::warn(&format!(
                                            "timestamp overlay: attach attempt {attempt}/3 failed: {last_err}"
                                        ));
                                        std::thread::sleep(
                                            std::time::Duration::from_millis(300),
                                        );
                                    }
                                }
                            }
                            if !last_err.is_empty() {
                                return Err(last_err);
                            }
                            if !sess.rebuild(dev, g.camera_window(), preview.current()) {
                                return Err("capture session rebuild for overlay failed".into());
                            }
                            Ok(())
                        })()
                    } else {
                        Err("fresh RGBA encoder failed".into())
                    };
                    match setup {
                        Ok(()) => compositor = Some(g),
                        Err(e) => {
                            log::warn(&format!("timestamp overlay unavailable: {}", e));
                            let _ = g.detach_window();
                            g.stop();
                            drop(g);
                            // Rebuild the encoder from scratch: the failed
                            // EGL attach may have left the surface
                            // half-connected, and a poisoned surface is
                            // exactly what froze the back camera in
                            // both-mode. A fresh encoder + fresh direct
                            // session costs a few hundred ms at start and
                            // only runs on this failure path.
                            AMediaCodec_stop(codec);
                            AMediaCodec_delete(codec);
                            ANativeWindow_release(surface);
                            match open_encoder(cfg, used.0, used.1) {
                                Ok((nc, nsurf)) => {
                                    codec = nc;
                                    surface = nsurf;
                                    vfmt = std::ptr::null_mut();
                                }
                                Err(e2) => {
                                    ACameraDevice_close(dev);
                                    ACameraManager_delete(mgr);
                                    return Err(format!(
                                        "overlay setup failed ({e}) and encoder rebuild failed: {e2}"
                                    ));
                                }
                            }
                            if !sess.rebuild(dev, surface, preview.current()) {
                                ACameraDevice_close(dev);
                                ACameraManager_delete(mgr);
                                return Err(format!(
                                    "overlay setup failed and direct session could not be restored: {}",
                                    e
                                ));
                            }
                            log::info(&format!(
                                "{} camera: overlay unavailable, recording direct on a rebuilt encoder",
                                tag
                            ));
                            // Prove the rebuilt pipeline before trusting it:
                            // the 8ba258cd fallback rebuilt and then recorded
                            // nothing for the whole run (back camera, both
                            // mode) with no warning until close. Per-camera
                            // counter again — the global one would be
                            // satisfied by the other camera's frames.
                            let rb_before = stats.frames_for(tag);
                            let rb_deadline = std::time::Instant::now()
                                + std::time::Duration::from_secs(3);
                            while std::time::Instant::now() < rb_deadline
                                && stats.frames_for(tag) == rb_before
                                && !stop.load(Ordering::Acquire)
                            {
                                ALooper_pollOnce(
                                    0,
                                    std::ptr::null_mut(),
                                    std::ptr::null_mut(),
                                    std::ptr::null_mut(),
                                );
                                pump_video(
                                    codec,
                                    &mut vfmt,
                                    std::ptr::null_mut(),
                                    &mut seg,
                                    cfg,
                                    dir,
                                    tag,
                                    stats,
                                    ENCODE_PROBE_WAIT_US,
                                    false,
                                );
                            }
                            if stats.frames_for(tag) > rb_before {
                                log::info(&format!(
                                    "{} camera: rebuilt encoder frames flowing",
                                    tag
                                ));
                            } else {
                                log::warn(&format!(
                                    "{} camera: rebuilt encoder produced no frames in 3s — recording continues direct, first segment may not open",
                                    tag
                                ));
                            }
                        }
                    }
                }
                Err(e) => {
                    log::warn(&format!("timestamp overlay unavailable: {}", e));
                }
            },
            None => {
                log::warn("timestamp overlay unavailable: no JavaVM captured");
            }
        }
    }

    // The compositor switch changes the PTS regime (direct-phase frames
    // still queued in the encoder vs camera-timestamped composited
    // frames). Drop the leftovers before the recording loop opens the
    // first segment on one — see drain_encoder_output.
    if compositor.is_some() {
        let dropped = drain_encoder_output(codec, &mut vfmt);
        if dropped > 0 {
            log::info(&format!(
                "timestamp overlay: dropped {} pre-switch encoder frame(s) so the first segment starts on composited timestamps",
                dropped
            ));
        }
        // The drained leftovers held the probe keyframe, and a segment
        // that opens on a P-frame shows garbage until the next keyframe
        // (1 s interval). Ask for a fresh one; best effort, ignored on
        // codecs that do not honour it. The key is a plain string so no
        // API-31 symbol is referenced (minSdk 26).
        let key = CString::new("request-sync").unwrap_or_else(|_| CString::new("").unwrap());
        let fmt = AMediaFormat_new();
        AMediaFormat_setInt32(fmt, key.as_ptr(), 0);
        let _ = AMediaCodec_setParameters(codec, fmt);
        AMediaFormat_delete(fmt);
    }

    if used != (cfg.width, cfg.height) {
        stats.set_error(format!(
            "{} camera: {}x{} not supported, recording at {}x{}",
            tag, cfg.width, cfg.height, used.0, used.1
        ));
        log::warn(&format!(
            "{} camera: fell back to {}x{}",
            tag, used.0, used.1
        ));
    } else {
        log::info(&format!("{} camera: encoding at {}x{}", tag, used.0, used.1));
    }

    // --- microphone ----------------------------------------------------
    // Stage 2 (dual audio): one capture, two encoders. In `both` mode the
    // capture thread owns the mic and pushes PCM into `fanout`; each camera
    // thread owns only an AacEncoder fed from its own cursor. In
    // single-camera mode this thread captures directly — no fan-out, no barrier.
    let mut mic: Option<MicCapture> = None;
    let mut enc: Option<AacEncoder> = None;
    let mut fanout_cursor: u64 = 0;
    if want_audio {
        match AacEncoder::open() {
            Ok(e) => enc = Some(e),
            Err(reason) => {
                // Never fail the whole recording for the second audio track:
                // the file goes video-only and the error is visible.
                let msg = if tag == "front" {
                    format!("front audio encoder failed: {}", reason)
                } else {
                    format!("{} camera: audio encoder failed: {}", tag, reason)
                };
                log::warn(&msg);
                stats.set_error(format!("{} audio encoder failed: {}", tag, reason));
            }
        }
        if fanout.is_none() && enc.is_some() {
            mic = MicCapture::open();
            if mic.is_none() {
                stats.set_error(format!("{} camera: microphone unavailable", tag));
            }
        }
    }

    // Prime the AAC encoder before the first segment opens. MediaMuxer fixes its track
    // list at start(), so a segment opened before the audio format is known stays
    // video-only for its whole length — which is exactly what happened when the mic was
    // pumped on the same tight loop as the video: the ordering hid the race.
    // Priming succeeds only when the encoder has actually emitted an AAC packet.
    // "Format ready" alone proved nothing: the encoder reports its format from its
    // configuration with zero input frames, so both cameras logged "audio format
    // ready" on a run where the mic never started and no audio was ever recorded.
    if let Some(e) = enc.as_mut() {
        let mut scratch: Option<Seg> = None;
        let deadline = std::time::Instant::now() + std::time::Duration::from_millis(800);
        while e.out_packets() == 0 && std::time::Instant::now() < deadline {
            feed_encoder(e, &mut mic, &fanout, &mut fanout_cursor, &mut scratch);
            std::thread::sleep(std::time::Duration::from_millis(5));
        }
        if e.out_packets() > 0 {
            log::info(&format!(
                "{} camera: audio primed — {} PCM frames encoded, {} AAC packets out, format {}",
                tag,
                e.fed_frames(),
                e.out_packets(),
                if e.fmt().is_null() { "pending" } else { "ready" }
            ));
        } else if e.fed_frames() > 0 {
            log::warn(&format!(
                "{} camera: audio priming FAILED — {} PCM frames fed but no AAC packet out in 800ms; segments will carry a silent audio track",
                tag, e.fed_frames()
            ));
        } else if e.fmt().is_null() {
            log::warn(&format!(
                "{} camera: audio priming FAILED — no PCM reached the encoder in 800ms (mic silent or capture thread dead); first segment will be video-only",
                tag
            ));
        } else {
            log::warn(&format!(
                "{} camera: audio priming FAILED — format ready but no PCM reached the encoder in 800ms; segments will carry a silent audio track",
                tag
            ));
        }
    }
    // Rendezvous: neither thread opens its first segment until both
    // encoders are primed — or the wait times out, so a dead peer cannot
    // stall the other camera. Runs even when this thread's encoder failed.
    if let Some(b) = prime_barrier.as_ref() {
        if !b.wait_timeout(std::time::Duration::from_millis(PRIME_BARRIER_TIMEOUT_MS)) {
            log::warn(&format!("{} camera: audio priming barrier timed out — starting without the other camera", tag));
        }
    }

    {
        // Stash + repair of orphaned `.part` files from a previous kill.
        // The sweep lock is held only inside repair_sweep() — see its
        // docs — so the second camera in `both` mode is never blocked
        // here while the first one records.
        repair_sweep(dir, stats);

        let recording_started = std::time::Instant::now();
        let mut stall_logged = false;
        let mut stall_fallback_done = false;
        while !stop.load(Ordering::Acquire) {
            // Non-blocking: drain any pending camera callbacks. The sleeping happens in
            // pump_video's encoder dequeue, not here.
            ALooper_pollOnce(0, std::ptr::null_mut(), std::ptr::null_mut(), std::ptr::null_mut());

            // Stage 2: a mid-recording GL failure stops the render thread;
            // surface it instead of silently losing frames. If the
            // compositor is dead, the camera would stall against its
            // SurfaceTexture, so rebuild the session on the direct path
            // and keep recording unstamped.
            let gl_err = compositor.as_ref().and_then(|g| g.take_error());
            if let Some(e) = gl_err {
                log::warn(&format!("timestamp overlay failed: {}", e));
                stats.set_error(format!("timestamp overlay failed: {}", e));
                if let Some(mut g) = compositor.take() {
                    let _ = g.detach_window();
                    g.stop();
                    drop(g);
                }
                if !sess.rebuild(dev, surface, preview.current()) {
                    log::warn("timestamp overlay failed: direct session rebuild failed, stopping");
                    break;
                }
            }

            // Stall safety net: a compositor path that produces no
            // segment is a dead recording, whatever the cause — a
            // session that configures minutes late, an unswappable
            // EGL surface, a swallowed format event (API 36 emulator,
            // 2026-12-02: zero segments on both cameras while the
            // probe path worked). Fall back to the direct path after
            // 8 s without a segment instead of recording nothing:
            // valid video without a stamp beats no video. Fires once;
            // the GL-error path above already clears `compositor`, so
            // the two cannot double-fire. The direct rebuild reuses
            // the fresh encoder's surface, whose first buffers are
            // then the camera's own frames.
            if compositor.is_some()
                && !stall_fallback_done
                && seg.is_none()
                && recording_started.elapsed().as_secs() >= 8
            {
                stall_fallback_done = true;
                log::warn(&format!(
                    "{} camera: timestamp overlay stalled: no segment after 8s — falling back to direct recording",
                    tag
                ));
                stats.set_error(format!(
                    "{} camera: timestamp overlay stalled, recording direct without a stamp",
                    tag
                ));
                if let Some(mut g) = compositor.take() {
                    let _ = g.detach_window();
                    g.stop();
                    drop(g);
                }
                if !sess.rebuild(dev, surface, preview.current()) {
                    log::warn("timestamp overlay stalled: direct session rebuild failed, stopping");
                    break;
                }
                log::info(&format!(
                    "{} camera: overlay stalled, recording direct on a rebuilt encoder",
                    tag
                ));
            }

            // A camera that never delivers a frame is indistinguishable from a slow
            // one in the status JSON; say so out loud once. Per camera:
            // seg.is_none() is this thread's own open segment. The old
            // check read the global closed-segment counter, which stays 0
            // until the first 60 s segment closes (so it cried wolf on
            // every healthy run at 15 s) and which the *other* camera in
            // both-mode increments (so it never fired for a frozen camera:
            // S23 FE, 2026-12-01 — back camera produced nothing while
            // front recorded fine).
            if !stall_logged
                && recording_started.elapsed().as_secs() >= 15
                && seg.is_none()
            {
                stall_logged = true;
                log::warn(&format!(
                    "{} camera: no segment after 15s — frames are not reaching the encoder",
                    tag
                ));
            }

            if camera_lost(slot) {
                stats.set_error(format!(
                    "{} camera was taken over by another app or the system — recording stopped",
                    tag
                ));
                log::warn(&format!("{} camera: device lost, stopping", tag));
                break;
            }

            // The preview surface appears/disappears with the Activity. Leaving a
            // dead window in the session would tear recording down, so rebuild.
            if preview.take_dirty() {
                // A dirty flag racing the engine stop must not buy a
                // rebuild: the fresh session closes immediately and logs
                // "closed without ever delivering a frame" (API 36
                // emulator, 2026-12-02).
                if stop.load(Ordering::Acquire) {
                    break;
                }
                // Stage 2: while the overlay is on, the camera feeds the
                // compositor's window, not the encoder surface directly.
                let enc_target = compositor
                    .as_ref()
                    .map(|g| g.camera_window())
                    .unwrap_or(surface);
                if !sess.rebuild(dev, enc_target, preview.current()) {
                    stats.set_error(format!("{} camera: preview reattach failed", tag));
                }
            }

            if let Some(e) = enc.as_mut() {
                // Drain cadence preserved: up to 8 reads per video frame.
                for _ in 0..8 {
                    if !feed_encoder(e, &mut mic, &fanout, &mut fanout_cursor, &mut seg) {
                        break;
                    }
                }
            }
            if stats.frames_for(tag) > 0 {
                sess.mark_proved();
            }
            let afmt = enc.as_ref().map(|e| e.fmt()).unwrap_or(std::ptr::null_mut());
            // ensure_space() sets the error; stop cleanly instead of writing into a
            // full disk, which would truncate the segment being written.
            if !pump_video(codec, &mut vfmt, afmt, &mut seg, cfg, dir, tag, stats, ENCODE_WAIT_US, true) {
                break;
            }
        }
        if let Some(e) = enc.as_mut() {
            // Final drain: encode any PCM still in the fan-out / mic.
            feed_encoder(e, &mut mic, &fanout, &mut fanout_cursor, &mut seg);
            e.close();
        }
        if let Some(m) = mic.as_mut() {
            m.close();
        }
        // --- teardown, in dependency order ------------------------------
        // 1. Stop the camera session first: no new frames reach the
        //    compositor's SurfaceTexture.
        sess.close();
        // Session close is asynchronous: closing the device while onClosed is
        // still pending can wedge ACameraDevice_close (the callback needs this
        // thread's looper, which nobody polls once we block in the close) and
        // with it the supervisor's nativeStop, which joins this thread — the
        // engine then never restarts after a kill (API 30 emulator, 2026-12-02:
        // RESUME failed with no second engine start). A bounded wait is enough;
        // onClosed normally arrives in milliseconds.
        let _ = sess.wait_closed(1000);
        // 2. Detach the encoder surface and stop the render thread BEFORE
        //    the encoder stops. AMediaCodec_stop disconnects the encoder's
        //    input surface, and a render thread still swapping into it
        //    fails BAD_MATCH on every frame until detach (S23 FE 0.15.0,
        //    2026-12-03: eglSwapBuffers 0x300d 1..7 in a row after the
        //    segments closed, plus a knock-on GL 0x0502 surfaced at the
        //    next overlay upload). Detaching first leaves nothing to swap.
        //    Detach-while-encoder-running is the existing pattern: the
        //    mid-recording GL-error and stall-fallback paths do the same
        //    before rebuilding the session on the live encoder.
        if let Some(mut g) = compositor.take() {
            let _ = g.detach_window();
            g.stop();
        }
        // 3. Now stop the encoder and drain its last output into the segment.
        AMediaCodec_stop(codec);
        pump_video(codec, &mut vfmt, std::ptr::null_mut(), &mut seg, cfg, dir, tag, stats, 0, false);
        if let Some(s) = seg.take() {
            s.close(stats);
        }
        sweep(dir, cfg.keep_segments(), tag, cfg.max_age_days);
    }

    ANativeWindow_release(surface);
    AMediaCodec_delete(codec);
    ACameraDevice_close(dev);
    ACameraManager_delete(mgr);
    Ok(())
}

/// Configure a surface-input H.264 encoder and start it.
unsafe fn open_encoder(
    cfg: &Cfg,
    w: i32,
    h: i32,
) -> Result<(*mut AMediaCodec, *mut ANativeWindow), String> {
    let mime = CString::new("video/avc").map_err(|_| "bad mime".to_string())?;
    let fmt = AMediaFormat_new();
    AMediaFormat_setString(fmt, AMEDIAFORMAT_KEY_MIME, mime.as_ptr());
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_WIDTH, w);
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_HEIGHT, h);
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_BIT_RATE, cfg.bitrate);
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_FRAME_RATE, cfg.fps);
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_I_FRAME_INTERVAL, 1);
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_COLOR_FORMAT, COLOR_FORMAT_SURFACE);

    let codec = AMediaCodec_createEncoderByType(mime.as_ptr());
    if codec.is_null() {
        AMediaFormat_delete(fmt);
        return Err("no H.264 encoder".into());
    }
    let mut surface: *mut ANativeWindow = std::ptr::null_mut();
    let bad = AMediaCodec_configure(
        codec,
        fmt,
        std::ptr::null_mut(),
        std::ptr::null_mut(),
        AMEDIACODEC_CONFIGURE_FLAG_ENCODE as u32,
    )
    .0 != 0
        || AMediaCodec_createInputSurface(codec, &mut surface).0 != 0
        || surface.is_null();
    AMediaFormat_delete(fmt);
    if bad {
        AMediaCodec_delete(codec);
        return Err("encoder configure failed".into());
    }
    if AMediaCodec_start(codec).0 != 0 {
        if !surface.is_null() {
            ANativeWindow_release(surface);
        }
        AMediaCodec_delete(codec);
        return Err("encoder start failed".into());
    }
    Ok((codec, surface))
}

/// Configure a surface-input H.264 encoder whose input surface is RGBA
/// from the first frame. Used only for the compositor phase: the encoder
/// latches its input format from the first buffers it consumes, so a
/// surface that carried the camera's YUV probe frames and is then forced
/// to RGBA for EGL is misread as YUV afterwards — horizontal stripe
/// corruption on the S23 FE (2026-12-02), no camera image, no stamp.
/// A fresh encoder that has never seen a YUV buffer records valid
/// RGBA-composited frames (the arrangement screen recording uses).
/// The RGBA geometry is NOT set here: it is asserted by attach_surface
/// after the encoder starts (see gl.rs). Setting it before start left
/// the EGL window surface unswappable on the API 36 emulator
/// (eglSwapBuffers BAD_MATCH 0x300d on every frame, zero segments —
/// 2026-12-02), while asserting it after start is the ordering that
/// recorded fine on API 30 and 36 in the old flow. Any failure here is
/// a plain Err — the caller falls back to the direct path.
unsafe fn open_encoder_rgba(
    cfg: &Cfg,
    w: i32,
    h: i32,
) -> Result<(*mut AMediaCodec, *mut ANativeWindow), String> {
    let mime = CString::new("video/avc").map_err(|_| "bad mime".to_string())?;
    let fmt = AMediaFormat_new();
    AMediaFormat_setString(fmt, AMEDIAFORMAT_KEY_MIME, mime.as_ptr());
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_WIDTH, w);
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_HEIGHT, h);
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_BIT_RATE, cfg.bitrate);
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_FRAME_RATE, cfg.fps);
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_I_FRAME_INTERVAL, 1);
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_COLOR_FORMAT, COLOR_FORMAT_SURFACE);

    let codec = AMediaCodec_createEncoderByType(mime.as_ptr());
    if codec.is_null() {
        AMediaFormat_delete(fmt);
        return Err("no H.264 encoder".into());
    }
    let mut surface: *mut ANativeWindow = std::ptr::null_mut();
    let bad = AMediaCodec_configure(
        codec,
        fmt,
        std::ptr::null_mut(),
        std::ptr::null_mut(),
        AMEDIACODEC_CONFIGURE_FLAG_ENCODE as u32,
    )
    .0 != 0
        || AMediaCodec_createInputSurface(codec, &mut surface).0 != 0
        || surface.is_null();
    AMediaFormat_delete(fmt);
    if bad {
        AMediaCodec_delete(codec);
        return Err("encoder configure failed".into());
    }
    // No setBuffersGeometry here: the RGBA geometry is asserted by
    // attach_surface AFTER the encoder starts (see gl.rs). Setting it
    // before start left the EGL window surface unswappable on the API 36
    // emulator (eglSwapBuffers BAD_MATCH 0x300d on every frame, zero
    // segments — 2026-12-02), while asserting it after start is the
    // ordering that recorded fine on API 30 and 36 in the old flow.
    // The fresh encoder still never sees a YUV buffer: its first
    // buffers are the compositor's RGBA frames.
    if AMediaCodec_start(codec).0 != 0 {
        if !surface.is_null() {
            ANativeWindow_release(surface);
        }
        AMediaCodec_delete(codec);
        return Err("encoder start failed".into());
    }
    Ok((codec, surface))
}
