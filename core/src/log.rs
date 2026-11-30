//! Logcat output from the native side.
//!
//! The engine owns the camera and the muxer, and on a device you cannot attach to the
//! only debugger is the log itself. These wrap `__android_log_write` directly rather
//! than going through Java so the lines appear even if the service thread is wedged.

#[cfg(target_os = "android")]
mod imp {
    use std::ffi::CString;

    const ANDROID_LOG_INFO: i32 = 4;
    const ANDROID_LOG_WARN: i32 = 5;
    const TAG: &[u8] = b"Pavise\0";

    extern "C" {
        fn __android_log_write(prio: i32, tag: *const u8, text: *const u8) -> i32;
    }

    fn write(prio: i32, msg: &str) {
        if let Ok(c) = CString::new(msg.replace('\0', " ")) {
            unsafe {
                __android_log_write(prio, TAG.as_ptr(), c.as_ptr() as *const u8);
            }
        }
    }

    pub fn info(msg: &str) {
        write(ANDROID_LOG_INFO, msg);
    }

    pub fn warn(msg: &str) {
        write(ANDROID_LOG_WARN, msg);
    }
}

#[cfg(not(target_os = "android"))]
mod imp {
    pub fn info(_msg: &str) {}
    pub fn warn(_msg: &str) {}
}

pub use imp::info;
pub use imp::warn;
