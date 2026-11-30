//! Platform-independent helpers (unit-tested on the host).
use std::fs;
use std::path::{Path, PathBuf};
use std::time::{SystemTime, UNIX_EPOCH};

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
    fn sweep_ignores_locked_and_partial_files() {
        let dir = std::env::temp_dir().join(format!("pavise_sweeplock_{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        touch(&dir, "PAVISE_1_1_back_lock.mp4");
        touch(&dir, "PAVISE_1_2_back.mp4.part");
        assert!(sweep(&dir, 0, "back", 0).is_empty());
        let _ = fs::remove_dir_all(&dir);
    }
}
