//! Logcat output from the native side, mirrored into a file on the device.
//!
//! The engine owns the camera and the muxer, and on a device you cannot attach to the
//! only debugger is the log itself. These wrap `__android_log_write` directly rather
//! than going through Java so the lines appear even if the service thread is wedged.
//!
//! The file copy exists because "it doesn't work" from a phone is otherwise unanswerable:
//! the user can share `pavise.log` from the Diagnostics screen instead of needing adb.

#[cfg(target_os = "android")]
mod imp {
    use std::ffi::CString;
    use std::fs::{File, OpenOptions};
    use std::io::Write;
    use std::path::PathBuf;
    use std::sync::{Mutex, OnceLock};
    use std::time::{SystemTime, UNIX_EPOCH};

    const ANDROID_LOG_INFO: i32 = 4;
    const ANDROID_LOG_WARN: i32 = 5;
    const TAG: &[u8] = b"Pavise\0";
    /// Keep the file small: it is a diagnostic aid, not a journal.
    const MAX_BYTES: u64 = 256 * 1024;

    extern "C" {
        fn __android_log_write(prio: i32, tag: *const u8, text: *const u8) -> i32;
    }

    static SINK: OnceLock<Mutex<Option<File>>> = OnceLock::new();

    fn sink() -> &'static Mutex<Option<File>> {
        SINK.get_or_init(|| Mutex::new(None))
    }

    /// `sync` is for warnings: ordinary lines are buffered, because flushing every line
    /// means a write syscall per frame while recording.
    fn append(line: &str, sync: bool) {
        let ms = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_millis() % 100_000_000)
            .unwrap_or(0);
        if let Ok(mut g) = sink().lock() {
            if let Some(f) = g.as_mut() {
                let _ = writeln!(f, "{:>8} {}", ms, line);
                if sync {
                    let _ = f.flush();
                }
            }
        }
    }

    fn write(prio: i32, msg: &str) {
        if let Ok(c) = CString::new(msg.replace('\0', " ")) {
            unsafe {
                __android_log_write(prio, TAG.as_ptr(), c.as_ptr() as *const u8);
            }
        }
        append(msg, prio >= ANDROID_LOG_WARN);
    }

    pub fn info(msg: &str) {
        write(ANDROID_LOG_INFO, msg);
    }

    pub fn warn(msg: &str) {
        write(ANDROID_LOG_WARN, msg);
    }

    /// Mirror every line into `path`, appending. Starts over past MAX_BYTES.
    pub fn set_file(path: PathBuf) {
        let too_big = std::fs::metadata(&path)
            .map(|m| m.len() > MAX_BYTES)
            .unwrap_or(false);
        if too_big {
            let _ = std::fs::remove_file(&path);
        }
        if let Ok(f) = OpenOptions::new().create(true).append(true).open(&path) {
            if let Ok(mut g) = sink().lock() {
                *g = Some(f);
            }
            append("---- log started ----", true);
        }
    }
}

#[cfg(not(target_os = "android"))]
mod imp {
    pub fn info(_msg: &str) {}
    pub fn warn(_msg: &str) {}
    pub fn set_file(_path: std::path::PathBuf) {}
}

pub use imp::info;
pub use imp::set_file;
pub use imp::warn;
