//! Platform-independent helpers (unit-tested on the host).
use std::collections::HashSet;
use std::fs;
use std::path::{Path, PathBuf};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

/// Join a thread with a bound, returning true when it exited in time.
/// `JoinHandle::join` waits forever, and a thread wedged in a driver call
/// would wedge whoever joins it — `Recorder::stop` joins the camera
/// threads from the supervisor's nativeStop, so an unbounded join there
/// meant the engine could never restart (API 30 emulator, 2026-12-02:
/// RESUME failed with no second engine start). On timeout the handle is
/// left to a waiter thread and this returns false; the thread keeps
/// running until whatever wedged it lets go.
pub fn join_timeout(h: std::thread::JoinHandle<()>, secs: u64) -> bool {
    let (tx, rx) = std::sync::mpsc::channel::<()>();
    std::thread::spawn(move || {
        let _ = h.join();
        let _ = tx.send(());
    });
    rx.recv_timeout(Duration::from_secs(secs)).is_ok()
}

/// UTC `YYYYMMDD_HHMMSS` from a unix timestamp. No chrono dependency.
pub fn stamp(t: u64) -> String {
    let days = (t / 86_400) as i64;
    let secs = (t % 86_400) as u32;
    // Howard Hinnant's civil_from_days.
    let z = days + 719_468;
    let era = if z >= 0 { z } else { z - 146_096 } / 146_097;
    let doe = z - era * 146_097;
    let yoe = (doe - doe / 1_460 + doe / 36_524 - doe / 146_096) / 365;
    let y = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    let y = if m <= 2 { y + 1 } else { y };
    format!(
        "{:04}{:02}{:02}_{:02}{:02}{:02}",
        y,
        m,
        d,
        secs / 3600,
        (secs % 3600) / 60,
        secs % 60
    )
}

pub fn now_secs() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

/// Delete `PAVISE_*_{tag}.mp4` segments that fall outside the retention policy:
/// first anything older than `max_age_days` (0 disables age pruning), then the
/// oldest files beyond `keep`. Returns the paths removed.
pub fn sweep(dir: &Path, keep: usize, tag: &str, max_age_days: u32) -> Vec<PathBuf> {
    let suffix = format!("_{}.mp4", tag);
    let mut files: Vec<(SystemTime, PathBuf)> = match fs::read_dir(dir) {
        Ok(rd) => rd
            .filter_map(|e| e.ok())
            .map(|e| e.path())
            .filter(|p| {
                p.file_name()
                    .and_then(|n| n.to_str())
                    .map(|n| n.starts_with("PAVISE_") && n.ends_with(&suffix))
                    .unwrap_or(false)
            })
            .map(|p| {
                let t = fs::metadata(&p)
                    .and_then(|m| m.modified())
                    .unwrap_or(UNIX_EPOCH);
                (t, p)
            })
            .collect(),
        Err(_) => return Vec::new(),
    };
    files.sort_by(|a, b| a.0.cmp(&b.0));
    let mut removed = Vec::new();

    // 1) age-based auto-delete
    if max_age_days > 0 {
        let cutoff = SystemTime::now()
            .checked_sub(std::time::Duration::from_secs(max_age_days as u64 * 86_400));
        if let Some(cutoff) = cutoff {
            files.retain(|(t, p)| {
                if *t < cutoff {
                    if fs::remove_file(p).is_ok() {
                        removed.push(p.clone());
                    }
                    false
                } else {
                    true
                }
            });
        }
    }

    // 2) ring eviction: oldest first
    while files.len() > keep {
        let (_, p) = files.remove(0);
        if fs::remove_file(&p).is_ok() {
            removed.push(p);
        }
    }
    removed
}

/// Rename `PAVISE_..._mp4` to `PAVISE_..._lock.mp4` so the retention sweep stops
/// seeing it. Returns the new path, or `None` when the file was already locked,
/// missing, or the rename failed.
pub fn lock(path: &Path) -> Option<PathBuf> {
    let name = path.file_name()?.to_str()?;
    if name.contains("_lock") || !name.ends_with(".mp4") {
        return None;
    }
    let locked = path.with_file_name(name.replace(".mp4", "_lock.mp4"));
    fs::rename(path, &locked).ok().map(|_| locked)
}

/// Free bytes on the filesystem holding `dir` (u64::MAX when unknown).
#[cfg(target_os = "android")]
pub fn free_bytes(dir: &Path) -> u64 {
    use std::ffi::CString;
    let c = match CString::new(dir.to_string_lossy().as_bytes()) {
        Ok(c) => c,
        Err(_) => return u64::MAX,
    };
    unsafe {
        let mut st: libc::statvfs = std::mem::zeroed();
        if libc::statvfs(c.as_ptr(), &mut st) != 0 {
            return u64::MAX;
        }
        (st.f_bavail as u64).saturating_mul(st.f_frsize as u64)
    }
}

#[cfg(not(target_os = "android"))]
pub fn free_bytes(_dir: &Path) -> u64 {
    u64::MAX
}

/// Delete `*.mp4.part` files left behind by a killed process: they were never
/// finalised, so the MP4 has no `moov` atom and no player can open them.
pub fn sweep_parts(dir: &Path, older_than_secs: u64) -> Vec<PathBuf> {
    let cutoff = SystemTime::now()
        .checked_sub(std::time::Duration::from_secs(older_than_secs))
        .unwrap_or(UNIX_EPOCH);
    let mut removed = Vec::new();
    if let Ok(rd) = fs::read_dir(dir) {
        for e in rd.filter_map(|e| e.ok()) {
            let p = e.path();
            let is_part = p
                .file_name()
                .and_then(|n| n.to_str())
                .map(|n| n.starts_with("PAVISE_") && n.ends_with(".mp4.part"))
                .unwrap_or(false);
            if !is_part {
                continue;
            }
            let t = fs::metadata(&p).and_then(|m| m.modified()).unwrap_or(UNIX_EPOCH);
            if t < cutoff && fs::remove_file(&p).is_ok() {
                removed.push(p);
            }
        }
    }
    removed
}

/// Move `*.mp4.part` files left by a killed process into `Recovered/`
/// instead of deleting them.
///
/// A killed segment has no `moov` atom, so it is not playable as-is —
/// but deleting it destroys the only copy of the footage before a crash.
/// Stashing preserves it, keeps it out of the retention sweep (which only
/// matches `PAVISE_*.mp4`), and lets a future repair pass — or the user,
/// with ffmpeg — have a go at it. Files younger than `older_than_secs`
/// are left alone: the segment currently being written is a live `.part`
/// file too. A matching `.mp4.idx` sidecar, if one exists, moves with it.
/// `sweep_parts` is kept untouched: the host test
/// `sweep_parts_only_removes_old_staged_files` depends on it.
pub fn stash_parts(dir: &Path, older_than_secs: u64) -> Vec<PathBuf> {
    stash_parts_except(dir, older_than_secs, &HashSet::new())
}

/// Like [`stash_parts`], but never touches a path in `live` — the segments
/// this process is currently writing (see `rec::Seg`'s live registry).
/// A live segment is recognised by the registry, not by age, so callers
/// that guarantee registration before the file exists can pass
/// `older_than_secs = 0` and still never stash a live segment.
///
/// This matters: the old 6 h age gate was the only thing separating an
/// orphaned `.part` from a live one, so a kill the user relaunched within
/// 6 h was never stashed and the repair sweep (which only looks in
/// `Recovered/`) found nothing — `recovered_parts 0` on the next start,
/// every time (Galaxy S23 FE force-stop test, 2026-12-01).
pub fn stash_parts_except(
    dir: &Path,
    older_than_secs: u64,
    live: &HashSet<PathBuf>,
) -> Vec<PathBuf> {
    let cutoff = SystemTime::now()
        .checked_sub(std::time::Duration::from_secs(older_than_secs))
        .unwrap_or(UNIX_EPOCH);
    let recovered = dir.join("Recovered");
    let mut stashed = Vec::new();
    if let Ok(rd) = fs::read_dir(dir) {
        for e in rd.filter_map(|e| e.ok()) {
            let p = e.path();
            let is_part = p
                .file_name()
                .and_then(|n| n.to_str())
                .map(|n| n.starts_with("PAVISE_") && n.ends_with(".mp4.part"))
                .unwrap_or(false);
            if !is_part {
                continue;
            }
            if live.contains(&p) {
                continue;
            }
            let t = fs::metadata(&p).and_then(|m| m.modified()).unwrap_or(UNIX_EPOCH);
            if t >= cutoff {
                continue;
            }
            if fs::create_dir_all(&recovered).is_err() {
                continue;
            }
            let dest = recovered.join(p.file_name().unwrap());
            if fs::rename(&p, &dest).is_ok() {
                // The sidecar index is what makes a future repair possible;
                // move it with the segment, best-effort.
                let idx_src = p.with_extension("idx");
                if idx_src.exists() {
                    let _ = fs::rename(&idx_src, dest.with_extension("idx"));
                }
                stashed.push(dest);
            }
        }
    }
    stashed
}

/// Inverse of `stamp` for a `PAVISE_YYYYMMDD_HHMMSS...` filename: the UTC second the
/// segment started, so a snapshot can decide what falls inside the last N minutes
/// without depending on filesystem timestamps (which the SAF copy resets).
pub fn file_secs(name: &str) -> Option<u64> {
    let rest = name.strip_prefix("PAVISE_")?;
    let b = rest.as_bytes();
    if b.len() < 15 || b[8] != b'_' {
        return None;
    }
    let num = |s: &str| -> Option<i64> { s.parse::<i64>().ok() };
    let y = num(rest.get(0..4)?)?;
    let mo = num(rest.get(4..6)?)?;
    let d = num(rest.get(6..8)?)?;
    let h = num(rest.get(9..11)?)?;
    let mi = num(rest.get(11..13)?)?;
    let s = num(rest.get(13..15)?)?;
    if !(1..=12).contains(&mo) || !(1..=31).contains(&d) || h > 23 || mi > 59 || s > 60 {
        return None;
    }
    // days_from_civil (Howard Hinnant)
    let y2 = if mo <= 2 { y - 1 } else { y };
    let era = if y2 >= 0 { y2 } else { y2 - 399 } / 400;
    let yoe = y2 - era * 400;
    let mp = if mo > 2 { mo - 3 } else { mo + 9 };
    let doy = (153 * mp + 2) / 5 + d - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    let days = era * 146_097 + doe - 719_468;
    if days < 0 {
        return None;
    }
    Some(days as u64 * 86_400 + h as u64 * 3600 + mi as u64 * 60 + s as u64)
}

/// Move the loop segments that started within the last `minutes` out of the ring and
/// into `dir/Saved/`, where eviction and age-pruning never look. This is the
/// "keep what just happened" action: the recording stays in the buffer, and the part
/// that matters is taken out of harm's way.
///
/// Files that are already locked are left alone (they are permanent already), as are
/// other cameras' segments and anything mid-write (`.part`).
pub fn snapshot(dir: &Path, minutes: u32, tag: &str, now: u64) -> Vec<PathBuf> {
    let cutoff = now.saturating_sub(minutes as u64 * 60);
    let suffix = format!("_{}.mp4", tag);
    let saved_dir = dir.join("Saved");
    let mut moved = Vec::new();
    let rd = match fs::read_dir(dir) {
        Ok(rd) => rd,
        Err(_) => return moved,
    };
    for e in rd.filter_map(|e| e.ok()) {
        let p = e.path();
        if !p.is_file() {
            continue;
        }
        let name = match p.file_name().and_then(|n| n.to_str()) {
            Some(n) => n.to_string(),
            None => continue,
        };
        if !name.starts_with("PAVISE_") || !name.ends_with(&suffix) {
            continue;
        }
        let started = match file_secs(&name) {
            Some(s) => s,
            None => continue,
        };
        if started < cutoff {
            continue;
        }
        if fs::create_dir_all(&saved_dir).is_err() {
            return moved;
        }
        let target = saved_dir.join(&name);
        if fs::rename(&p, &target).is_ok() {
            moved.push(target);
        }
    }
    moved
}

/// What a rotation-sized PTS span means for a segment.
///
/// A genuine rotation happens after a segment's worth of video: ~1800 frames
/// and ~60 s of wall time for a 60 s segment. A span that large in a segment
/// with a handful of frames and a fraction of a second of wall age is the
/// clock-base change across the compositor switch, not a rotation: the
/// segment opened on a warm-up frame the encoder stamped with its own
/// arrival-time clock before the first camera-timestamped composited frame
/// arrived (S23 FE, 2026-12-04: 107,338,309,947 us over 2 frames in 0.3 s
/// wall, front camera, timestamp on). Closing that stub finalises a 2-frame
/// file as the run's first segment; discarding it and reopening on the
/// jumping frame loses only a black warm-up frame.
#[derive(Debug, PartialEq, Eq)]
pub enum RotationKind {
    /// Close this segment and open the next: a real segment's worth of video,
    /// or a jump minutes into a run (a clock change mid-run rotates, it does
    /// not throw real video away).
    Rotate,
    /// Throw this young stub away without finalising it and open a fresh
    /// segment on the jumping frame: a clock-base change at the start.
    DiscardYoung,
}

pub fn rotation_kind(frames: u64, wall_age: Duration, span_us: i64, seg_us: i64) -> RotationKind {
    if span_us >= seg_us && frames < 90 && wall_age < Duration::from_secs(5) {
        RotationKind::DiscardYoung
    } else {
        RotationKind::Rotate
    }
}

/// The preview window size for one camera: the buffer the camera squeezes its
/// 16:9 image into, so it must be 16:9 itself.
///
/// The size used to be whatever the TextureView measured at session-build
/// time: the view's `SurfaceTexture` buffer follows the view
/// (`TextureView.onSizeChanged` sets it to the view size, and the app's
/// listener only restores 1280x720 afterwards), the two cameras build their
/// sessions at different moments while the layout is still settling, and a
/// width and a height from different layout passes can even disagree
/// (S23 FE, 2026-12-05: front 1280x720 vs back 1068x601 in one run, both
/// 1068x601 in another, back-only 967x608 — 1.590, not 16:9 — so the footage
/// came out stretched and the two previews rendered differently). The
/// recording path now fixes the geometry before every session build instead
/// of trusting the view, and this is the size it fixes it to: 1280x720 when
/// the camera advertises it, else the largest advertised 16:9 size, else
/// 1280x720 anyway — a size the HAL does not support makes `Session::build`
/// fall back to encoder-only, which is the documented behaviour, rather
/// than recording a stretched preview.
pub fn preview_target_size(advertised: &[(i32, i32)]) -> (i32, i32) {
    const WANT: (i32, i32) = (1280, 720);
    if advertised.contains(&WANT) {
        return WANT;
    }
    let mut best: Option<(i32, i32)> = None;
    for &(w, h) in advertised {
        if w > 0 && h > 0 && w * 9 == h * 16 {
            let area = w as i64 * h as i64;
            if best.map_or(true, |(bw, bh)| area > bw as i64 * bh as i64) {
                best = Some((w, h));
            }
        }
    }
    best.unwrap_or(WANT)
}

/// Whether an encoder output buffer is a keyframe (`AMEDIACODEC_BUFFER_FLAG_
/// KEY_FRAME` = 1). A segment must open on one: the probe consumes the
/// encoder's initial keyframe, so a segment that opens on the first P-frame
/// and closes before the next keyframe (1 s interval) holds only P-frames —
/// tens of bytes each for a static scene — and no sync sample (S23 FE,
/// 2026-12-05: a 1.2 s recording closed a 0 kB front segment with 26 frames).
pub fn is_key_frame(flags: i32) -> bool {
    flags & 1 != 0
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs::File;
    use std::thread::sleep;
    use std::time::Duration;

    #[test]
    fn stamp_epoch() {
        assert_eq!(stamp(0), "19700101_000000");
    }

    #[test]
    fn stamp_known_dates() {
        // Vectors cross-checked against Python datetime.fromtimestamp(t, timezone.utc).
        assert_eq!(stamp(1_793_741_130), "20261103_212530");
        assert_eq!(stamp(1_709_164_800), "20240229_000000"); // leap day
        assert_eq!(stamp(1_735_689_599), "20241231_235959"); // year end
        assert_eq!(stamp(1_767_225_600), "20260101_000000"); // new year
        assert_eq!(stamp(951_782_400), "20000229_000000"); // century leap day
        assert_eq!(stamp(4_102_444_799), "20991231_235959");
    }

    fn touch(dir: &Path, name: &str) {
        let p = dir.join(name);
        File::create(&p).unwrap();
    }

    #[test]
    fn sweep_keeps_newest_and_ignores_other_tags() {
        let dir = std::env::temp_dir().join(format!("pavise_sweep_{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();

        for i in 0..6 {
            touch(&dir, &format!("PAVISE_20260101_00000{}_back.mp4", i));
            sleep(Duration::from_millis(12));
        }
        // a front-camera file and an unrelated file must survive
        touch(&dir, "PAVISE_20260101_000000_front.mp4");
        touch(&dir, "notes.txt");

        let removed = sweep(&dir, 2, "back", 0);
        let remaining: Vec<String> = fs::read_dir(&dir)
            .unwrap()
            .map(|e| e.unwrap().file_name().to_string_lossy().into_owned())
            .collect();

        assert_eq!(removed.len(), 4, "expected 4 evictions, got {:?}", removed);
        assert_eq!(remaining.iter().filter(|n| n.ends_with("_back.mp4")).count(), 2);
        assert!(remaining.iter().any(|n| n.ends_with("_front.mp4")));
        assert!(remaining.iter().any(|n| n == "notes.txt"));
        // the two newest back segments are the ones kept
        assert!(remaining.contains(&"PAVISE_20260101_000004_back.mp4".to_string()));
        assert!(remaining.contains(&"PAVISE_20260101_000005_back.mp4".to_string()));

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn sweep_noop_when_under_limit() {
        let dir = std::env::temp_dir().join(format!("pavise_sweep2_{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        touch(&dir, "PAVISE_1_2_back.mp4");
        assert!(sweep(&dir, 5, "back", 0).is_empty());
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn sweep_deletes_by_age_when_configured() {
        let dir = std::env::temp_dir().join(format!("pavise_age_{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();

        let old = dir.join("PAVISE_20200101_000000_back.mp4");
        File::create(&old).unwrap();
        let f = fs::OpenOptions::new().write(true).open(&old).unwrap();
        f.set_modified(SystemTime::now() - Duration::from_secs(10 * 86_400))
            .unwrap();

        let fresh = dir.join("PAVISE_20260101_000000_back.mp4");
        File::create(&fresh).unwrap();

        // 5-day cap with a generous ring: only the aged file goes.
        let removed = sweep(&dir, 100, "back", 5);
        assert_eq!(removed.len(), 1, "got {:?}", removed);
        assert!(!old.exists(), "aged segment should be deleted");
        assert!(fresh.exists(), "recent segment must survive");

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn lock_renames_and_is_idempotent() {
        let dir = std::env::temp_dir().join(format!("pavise_lock_{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();

        let a = dir.join("PAVISE_20260101_000000_back.mp4");
        File::create(&a).unwrap();
        let locked = lock(&a).expect("first lock should rename");
        assert_eq!(locked.file_name().unwrap(), "PAVISE_20260101_000000_back_lock.mp4");
        assert!(!a.exists());
        assert!(locked.exists());

        // second call must not double-suffix
        assert!(lock(&locked).is_none());
        assert_eq!(
            fs::read_dir(&dir).unwrap().count(),
            1,
            "no stray files after repeated locking"
        );

        // a locked file is invisible to the sweep, which is the whole point
        assert!(sweep(&dir, 0, "back", 0).is_empty());

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn sweep_parts_only_removes_old_staged_files() {
        let dir = std::env::temp_dir().join(format!("pavise_parts_{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();

        let old = dir.join("PAVISE_20200101_000000_back.mp4.part");
        File::create(&old).unwrap();
        fs::OpenOptions::new()
            .write(true)
            .open(&old)
            .unwrap()
            .set_modified(SystemTime::now() - Duration::from_secs(10 * 3600))
            .unwrap();

        let fresh = dir.join("PAVISE_20260101_000000_back.mp4.part");
        File::create(&fresh).unwrap();
        let finished = dir.join("PAVISE_20260101_000001_back.mp4");
        File::create(&finished).unwrap();

        let removed = sweep_parts(&dir, 6 * 3600);
        assert_eq!(removed.len(), 1, "got {:?}", removed);
        assert!(!old.exists());
        assert!(fresh.exists(), "a live segment being written must survive");
        assert!(finished.exists(), "finalised segments are not .part files");

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn stash_parts_except_stashes_orphan_at_age_zero_and_skips_live() {
        let dir = std::env::temp_dir().join(format!("pavise_stash_{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();

        // Orphan from a killed run, brand new on disk: with age 0 it must
        // still be stashed — the old 6 h gate is what lost force-stop
        // footage on the next start.
        let orphan = dir.join("PAVISE_20260101_000000_back.mp4.part");
        File::create(&orphan).unwrap();
        let orphan_idx = dir.join("PAVISE_20260101_000000_back.mp4.idx");
        File::create(&orphan_idx).unwrap();
        // Live segment being written by this process: must survive even
        // at age 0, because the registry — not the clock — protects it.
        let live = dir.join("PAVISE_20260101_000001_back.mp4.part");
        File::create(&live).unwrap();
        let mut live_set = HashSet::new();
        live_set.insert(live.clone());

        let stashed = stash_parts_except(&dir, 0, &live_set);
        assert_eq!(stashed.len(), 1, "got {:?}", stashed);
        assert!(!orphan.exists(), "orphan .part must move to Recovered/");
        assert!(
            dir.join("Recovered")
                .join("PAVISE_20260101_000000_back.mp4.part")
                .exists()
        );
        assert!(
            dir.join("Recovered")
                .join("PAVISE_20260101_000000_back.mp4.idx")
                .exists(),
            "the .idx sidecar must move with its segment"
        );
        assert!(live.exists(), "a live segment must never be stashed");

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn sweep_ignores_locked_and_partial_files() {
        let dir = std::env::temp_dir().join(format!("pavise_sweeplock_{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        touch(&dir, "PAVISE_1_1_back_lock.mp4");
        touch(&dir, "PAVISE_1_2_back.mp4.part");
        assert!(sweep(&dir, 0, "back", 0).is_empty());
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn file_secs_round_trips_stamp() {
        for t in [0u64, 951_782_400, 1_709_164_800, 1_735_689_599, 1_793_741_130] {
            let name = format!("PAVISE_{}_back.mp4", stamp(t));
            assert_eq!(file_secs(&name), Some(t), "round trip failed for {}", t);
        }
        assert_eq!(file_secs("PAVISE_2026_back.mp4"), None);
        assert_eq!(file_secs("notes.txt"), None);
    }

    #[test]
    fn snapshot_takes_the_last_minutes_and_leaves_the_rest() {
        let dir = std::env::temp_dir().join(format!("pavise_snap_{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();

        let now = 1_793_741_130u64; // 2026-11-03 21:25:30 UTC
        let recent = format!("PAVISE_{}_back.mp4", stamp(now - 60));
        let old = format!("PAVISE_{}_back.mp4", stamp(now - 3600));
        let other_tag = format!("PAVISE_{}_front.mp4", stamp(now - 60));
        let locked = format!("PAVISE_{}_back_lock.mp4", stamp(now - 60));
        let part = format!("PAVISE_{}_back.mp4.part", stamp(now - 60));
        for n in [&recent, &old, &other_tag, &locked, &part] {
            touch(&dir, n);
        }

        let moved = snapshot(&dir, 5, "back", now);
        assert_eq!(moved.len(), 1, "moved: {:?}", moved);
        assert!(dir.join("Saved").join(&recent).exists(), "recent clip must be saved");
        assert!(!dir.join(&recent).exists(), "and must leave the ring buffer");

        for keep in [&old, &other_tag, &locked, &part] {
            assert!(dir.join(keep).exists(), "{} must stay put", keep);
        }

        let _ = fs::remove_dir_all(&dir);
    }
    #[test]
    fn join_timeout_is_bounded() {
        // A thread wedged in a driver call must not wedge the joiner.
        let t0 = std::time::Instant::now();
        let quick = std::thread::spawn(|| {});
        assert!(join_timeout(quick, 10), "quick thread must join");
        assert!(t0.elapsed() < Duration::from_secs(5));

        let t0 = std::time::Instant::now();
        let stuck = std::thread::spawn(|| sleep(Duration::from_secs(60)));
        assert!(!join_timeout(stuck, 1), "stuck thread must time out");
        let took = t0.elapsed();
        assert!(
            took >= Duration::from_millis(900) && took < Duration::from_secs(10),
            "bounded join must return after ~1s, took {:?}",
            took
        );
    }

    #[test]
    fn rotation_kind_discards_young_stub_on_clock_base_change() {
        // S23 FE, 2026-12-04, timestamp on: 107,338,309,947 us over 2 frames
        // in 0.3 s wall on the front camera — the compositor-switch jump.
        assert_eq!(
            rotation_kind(2, Duration::from_millis(300), 107_338_309_947, 60_000_000),
            RotationKind::DiscardYoung
        );
    }

    #[test]
    fn rotation_kind_rotates_genuine_segment() {
        // A full 60 s segment: ~1800 frames, ~60 s wall, span of a segment.
        assert_eq!(
            rotation_kind(1800, Duration::from_secs(60), 60_000_000, 60_000_000),
            RotationKind::Rotate
        );
    }

    #[test]
    fn preview_target_size_prefers_720p() {
        assert_eq!(
            preview_target_size(&[(1920, 1080), (1280, 720), (640, 480)]),
            (1280, 720)
        );
    }

    #[test]
    fn preview_target_size_largest_16_9_when_no_720p() {
        // No 1280x720 advertised: the largest 16:9 size, still 16:9.
        assert_eq!(
            preview_target_size(&[(1920, 1080), (640, 480)]),
            (1920, 1080)
        );
        assert_eq!(preview_target_size(&[(960, 540), (640, 480)]), (960, 540));
    }

    #[test]
    fn preview_target_size_falls_back_to_720p() {
        // Nothing advertised, or no 16:9 size at all: 1280x720, and
        // Session::build falls back to encoder-only if the HAL rejects it.
        assert_eq!(preview_target_size(&[]), (1280, 720));
        assert_eq!(preview_target_size(&[(640, 480)]), (1280, 720));
    }

    #[test]
    fn is_key_frame_reads_the_flag() {
        // AMEDIACODEC_BUFFER_FLAG_KEY_FRAME = 1; CODEC_CONFIG = 2.
        assert!(is_key_frame(1));
        assert!(is_key_frame(1 | 2));
        assert!(!is_key_frame(0));
        assert!(!is_key_frame(2));
    }

    #[test]
    fn rotation_kind_rotates_old_segment_on_huge_jump() {
        // The same jump minutes into a run is a clock change mid-run: rotate
        // and keep the real video, do not discard it.
        assert_eq!(
            rotation_kind(9000, Duration::from_secs(300), 107_338_309_947, 60_000_000),
            RotationKind::Rotate
        );
    }

    #[test]
    fn sweep_never_touches_trash_or_saved() {
        // The retention ring only ever looks at the top-level directory:
        // a trashed clip and a saved clip must survive even a keep=0 sweep.
        // This is the invariant Trash (Trash.java) relies on — Delete moves a
        // clip into Trash/ instead of deleting it, and the loop must never
        // undo that.
        let dir = std::env::temp_dir().join(format!("pavise_sweep_trash_{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        let trash = dir.join("Trash");
        let saved = dir.join("Saved");
        fs::create_dir_all(&trash).unwrap();
        fs::create_dir_all(&saved).unwrap();
        touch(&trash, "PAVISE_20260101_000000_back.mp4");
        touch(&saved, "PAVISE_20260101_000000_back.mp4");
        touch(&dir, "PAVISE_20260101_000000_back.mp4");

        let removed = sweep(&dir, 0, "back", 0);
        assert_eq!(removed.len(), 1, "only the ring file goes: {:?}", removed);
        assert!(trash.join("PAVISE_20260101_000000_back.mp4").exists(),
            "a trashed clip must survive the sweep");
        assert!(saved.join("PAVISE_20260101_000000_back.mp4").exists(),
            "a saved clip must survive the sweep");

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn rotation_kind_needs_both_youth_bounds() {
        // 90 frames is a real (if short) piece of video; 5 s of wall age is
        // a segment that has been open a while. Either bound alone must not
        // discard.
        assert_eq!(
            rotation_kind(90, Duration::from_millis(300), 107_338_309_947, 60_000_000),
            RotationKind::Rotate
        );
        assert_eq!(
            rotation_kind(2, Duration::from_secs(5), 107_338_309_947, 60_000_000),
            RotationKind::Rotate
        );
        // A small span is no rotation at all.
        assert_eq!(
            rotation_kind(2, Duration::from_millis(300), 1_000_000, 60_000_000),
            RotationKind::Rotate
        );
    }

}
