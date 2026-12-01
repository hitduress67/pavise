//! Pavise dashcam — JNI surface.
//!
//! Java owns only the Activity, foreground Service and permission flow; every
//! camera, encoder, muxer and retention decision lives here.
//!
//! `util` is platform-independent so it can be unit-tested on the host; the
//! Android-only modules below are gated so `cargo test` works without the NDK.
mod util;

/// Shared-microphone fan-out for dual audio. Platform-independent (no NDK
/// calls), so it is unit-tested on the host like `util`.
mod audio;

/// Moov rebuilder for stashed `.part` segments (Stage 2). `std`-only like
/// `util`, so it is deliberately NOT android-gated: its unit tests run on
/// the host under `cargo test`, and gating it would silently drop them
/// from CI (`build.yml` runs host tests).
mod repair;

#[cfg(target_os = "android")]
mod log;

#[cfg(target_os = "android")]
mod cams;
#[cfg(target_os = "android")]
mod export;
#[cfg(target_os = "android")]
mod rec;

#[cfg(target_os = "android")]
mod overlay;

/// Stage 2: EGL timestamp burn-in (see `gl`).
#[cfg(target_os = "android")]
mod gl;

/// JavaVM captured once at `nativeStart`, so the EGL pass can attach its
/// render thread from a native recording thread that has no `JNIEnv`.
/// Best-effort only: recording must never fail for lack of a VM.
#[cfg(target_os = "android")]
pub(crate) static JAVA_VM: std::sync::OnceLock<jni::JavaVM> = std::sync::OnceLock::new();

#[cfg(target_os = "android")]
mod android_api {
    use std::panic::{catch_unwind, AssertUnwindSafe};
    use std::sync::{Arc, Mutex, OnceLock};

    use jni::objects::{JClass, JObject, JString};
    use jni::sys::{jboolean, jint, jstring, JNI_FALSE, JNI_TRUE};
    use jni::JNIEnv;
    use ndk_sys::{ANativeWindow, ANativeWindow_fromSurface, ANativeWindow_release};

    use crate::cams;
    use crate::rec;

    static STATS: OnceLock<Arc<rec::Stats>> = OnceLock::new();
    static ENGINE: Mutex<Option<rec::Recorder>> = Mutex::new(None);
    /// Output directory of the running engine, so snapshot can find the ring buffer.
    static ENGINE_DIR: Mutex<Option<std::path::PathBuf>> = Mutex::new(None);
    static PREVIEW_BACK: OnceLock<Arc<rec::PreviewCtl>> = OnceLock::new();
    static PREVIEW_FRONT: OnceLock<Arc<rec::PreviewCtl>> = OnceLock::new();
    static PREVIEW_ENGINE: Mutex<Option<rec::Recorder>> = Mutex::new(None);
    static PREVIEW_STATS: OnceLock<Arc<rec::Stats>> = OnceLock::new();

    fn preview_stats() -> Arc<rec::Stats> {
        PREVIEW_STATS.get_or_init(|| Arc::new(rec::Stats::default())).clone()
    }

    /// Protect the segment(s) currently being written (impact detected).
    #[no_mangle]
    pub extern "system" fn Java_com_pavise_dashcam_NativeBridge_nativeProtectCurrent(
        _env: JNIEnv,
        _cls: JClass,
    ) {
        stats().protect();
    }

    /// Open the cameras for a live view only, with no encoder and no files.
    #[no_mangle]
    pub extern "system" fn Java_com_pavise_dashcam_NativeBridge_nativeStartPreview(
        mut env: JNIEnv,
        _cls: JClass,
        cfg_json: JString,
    ) -> jstring {
        let result = catch_unwind(AssertUnwindSafe(|| -> Result<(), String> {
            let cfg_s = jstr(&mut env, &cfg_json)?;
            let v: serde_json::Value =
                serde_json::from_str(&cfg_s).map_err(|e| format!("bad config json: {}", e))?;
            let mut cfg = rec::Cfg::from_json(&v);
            cfg.preview_only = true;
            cfg.audio = false;

            let mut guard = PREVIEW_ENGINE
                .lock()
                .map_err(|_| "preview lock poisoned".to_string())?;
            if let Some(old) = guard.take() {
                old.stop();
            }
            let rec = rec::Recorder::start(
                cfg,
                std::env::temp_dir(),
                preview_stats(),
                preview_ctl(0),
                preview_ctl(1),
            )?;
            *guard = Some(rec);
            Ok(())
        }));

        let json = match result {
            Ok(Ok(())) => serde_json::json!({"ok": true, "error": ""}),
            Ok(Err(e)) => serde_json::json!({"ok": false, "error": e}),
            Err(_) => serde_json::json!({"ok": false, "error": "panic in preview"}),
        }
        .to_string();
        to_jstring(&mut env, json)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_pavise_dashcam_NativeBridge_nativeStopPreview(
        _env: JNIEnv,
        _cls: JClass,
    ) {
        let _ = catch_unwind(AssertUnwindSafe(|| {
            if let Ok(mut guard) = PREVIEW_ENGINE.lock() {
                if let Some(r) = guard.take() {
                    r.stop();
                }
            }
            preview_stats()
                .running
                .store(false, std::sync::atomic::Ordering::Release);
        }));
    }

    fn preview_ctl(slot: i32) -> Arc<rec::PreviewCtl> {
        if slot == 1 {
            PREVIEW_FRONT.get_or_init(rec::PreviewCtl::new).clone()
        } else {
            PREVIEW_BACK.get_or_init(rec::PreviewCtl::new).clone()
        }
    }

    /// Attach or detach a preview Surface (slot 0 = back, 1 = front).
    /// Passing null detaches; the camera thread then rebuilds its session without
    /// a preview output instead of writing into a destroyed window.
    #[no_mangle]
    pub extern "system" fn Java_com_pavise_dashcam_NativeBridge_nativeSetPreview(
        env: JNIEnv,
        _cls: JClass,
        slot: jint,
        surface: JObject,
    ) {
        let ctl = preview_ctl(slot);
        if surface.is_null() {
            if let Some(old) = ctl.swap(None) {
                unsafe { ANativeWindow_release(old as *mut ANativeWindow) };
            }
            return;
        }
        let win = unsafe {
            ANativeWindow_fromSurface(
                env.get_native_interface() as *mut _,
                surface.as_raw() as *mut _,
            )
        };
        if win.is_null() {
            return;
        }
        if let Some(old) = ctl.swap(Some(win as usize)) {
            unsafe { ANativeWindow_release(old as *mut ANativeWindow) };
        }
    }

    fn stats() -> Arc<rec::Stats> {
        STATS
            .get_or_init(|| Arc::new(rec::Stats::default()))
            .clone()
    }

    fn to_jstring(env: &mut JNIEnv, s: String) -> jstring {
        match env.new_string(s) {
            Ok(j) => j.into_raw(),
            Err(_) => std::ptr::null_mut(),
        }
    }

    fn jstr(env: &mut JNIEnv, s: &JString) -> Result<String, String> {
        env.get_string(s)
            .map(|v| v.to_string_lossy().into_owned())
            .map_err(|e| format!("bad java string: {}", e))
    }

    /// JSON array describing every camera the platform exposes.
    #[no_mangle]
    pub extern "system" fn Java_com_pavise_dashcam_NativeBridge_nativeListCameras(
        mut env: JNIEnv,
        _cls: JClass,
    ) -> jstring {
        let json = catch_unwind(AssertUnwindSafe(|| {
            let list: Vec<serde_json::Value> = cams::enumerate()
                .into_iter()
                .map(|c| {
                    serde_json::json!({
                        "id": c.id,
                        "facing": c.facing,
                        "focal": c.focal,
                        "pixel_w": c.pixel_w,
                        "pixel_h": c.pixel_h,
                        "fps": c.fps,
                    })
                })
                .collect();
            serde_json::to_string(&list).unwrap_or_else(|_| "[]".into())
        }))
        .unwrap_or_else(|_| "[]".into());
        to_jstring(&mut env, json)
    }

    /// Start recording. Returns true when at least one camera pipeline started.
    #[no_mangle]
    pub extern "system" fn Java_com_pavise_dashcam_NativeBridge_nativeStart(
        mut env: JNIEnv,
        _cls: JClass,
        cfg_json: JString,
        out_dir: JString,
    ) -> jboolean {
        let result = catch_unwind(AssertUnwindSafe(|| -> Result<(), String> {
            let cfg_s = jstr(&mut env, &cfg_json)?;
            let dir_s = jstr(&mut env, &out_dir)?;
            let v: serde_json::Value =
                serde_json::from_str(&cfg_s).map_err(|e| format!("bad config json: {}", e))?;
            let cfg = rec::Cfg::from_json(&v);

            // Stage 2: capture the JavaVM once so the EGL timestamp pass can
            // attach its render thread. Best-effort — recording must never
            // fail for lack of a VM.
            if crate::JAVA_VM.get().is_none() {
                if let Ok(vm) = env.get_java_vm() {
                    let _ = crate::JAVA_VM.set(vm);
                }
            }

            let st = stats();
            st.set_error("");

            let mut guard = ENGINE
                .lock()
                .map_err(|_| "engine lock poisoned".to_string())?;
            if let Some(old) = guard.take() {
                old.stop();
            }
            let rec = rec::Recorder::start(
                cfg,
                std::path::PathBuf::from(dir_s.clone()),
                st.clone(),
                preview_ctl(0),
                preview_ctl(1),
            )?;
            *guard = Some(rec);
            if let Ok(mut d) = ENGINE_DIR.lock() {
                *d = Some(std::path::PathBuf::from(dir_s));
            }
            Ok(())
        }));

        match result {
            Ok(Ok(())) => JNI_TRUE,
            Ok(Err(e)) => {
                stats().set_error(e);
                JNI_FALSE
            }
            Err(_) => {
                stats().set_error("panic in nativeStart");
                JNI_FALSE
            }
        }
    }

    #[no_mangle]
    pub extern "system" fn Java_com_pavise_dashcam_NativeBridge_nativeStop(
        _env: JNIEnv,
        _cls: JClass,
    ) {
        let _ = catch_unwind(AssertUnwindSafe(|| {
            if let Ok(mut guard) = ENGINE.lock() {
                if let Some(r) = guard.take() {
                    r.stop();
                }
            }
            stats()
                .running
                .store(false, std::sync::atomic::Ordering::Release);
        }));
    }

    /// Live engine status as JSON.
    #[no_mangle]
    pub extern "system" fn Java_com_pavise_dashcam_NativeBridge_nativeStatus(
        mut env: JNIEnv,
        _cls: JClass,
    ) -> jstring {
        let st = stats();
        let json = serde_json::json!({
            "running": st.running.load(std::sync::atomic::Ordering::Acquire),
            "active": st.active.load(std::sync::atomic::Ordering::Relaxed),
            "segments": st.segments.load(std::sync::atomic::Ordering::Relaxed),
            "bytes": st.bytes.load(std::sync::atomic::Ordering::Relaxed),
            "locked": st.locked.load(std::sync::atomic::Ordering::Relaxed),
            "recovered_parts": st.recovered_parts.load(std::sync::atomic::Ordering::Relaxed),
            "low_space": st.low_space.load(std::sync::atomic::Ordering::Relaxed),
            "last_file": st.last_file.lock().map(|g| g.clone()).unwrap_or_default(),
            "error": st.error.lock().map(|g| g.clone()).unwrap_or_default(),
        })
        .to_string();
        to_jstring(&mut env, json)
    }

    #[no_mangle]
    pub extern "system" fn Java_com_pavise_dashcam_NativeBridge_nativeVersion(
        mut env: JNIEnv,
        _cls: JClass,
    ) -> jstring {
        to_jstring(&mut env, env!("CARGO_PKG_VERSION").to_string())
    }

    /// Returns (and clears) the paths of segments that finished writing since the
    /// last call. Used to migrate files into a user-chosen SAF folder.
    #[no_mangle]
    pub extern "system" fn Java_com_pavise_dashcam_NativeBridge_nativeTakeClosed(
        mut env: JNIEnv,
        _cls: JClass,
    ) -> jstring {
        let st = stats();
        let items: Vec<String> = st
            .closed
            .lock()
            .map(|mut q| q.drain(..).collect())
            .unwrap_or_default();
        let json = serde_json::to_string(&items).unwrap_or_else(|_| "[]".into());
        to_jstring(&mut env, json)
    }

    /// Move the last `minutes` of loop footage into `Saved/`, out of reach of the ring
    /// buffer. Returns how many files were preserved.
    #[no_mangle]
    pub extern "system" fn Java_com_pavise_dashcam_NativeBridge_nativeSnapshot(
        _env: JNIEnv,
        _cls: JClass,
        minutes: jint,
    ) -> jint {
        catch_unwind(AssertUnwindSafe(|| -> i32 {
            let dir = match ENGINE_DIR.lock().ok().and_then(|g| g.clone()) {
                Some(d) => d,
                None => return 0,
            };
            let mins = minutes.clamp(1, 1440) as u32;
            let now = crate::util::now_secs();
            let st = stats();
            let mut moved = 0i32;
            for tag in ["back", "front"] {
                for new_path in crate::util::snapshot(&dir, mins, tag, now) {
                    let name = new_path
                        .file_name()
                        .and_then(|n| n.to_str())
                        .unwrap_or("")
                        .to_string();
                    // The file usually sits in the SAF migration queue under its old
                    // path; move the queue entry too or the saved clip never reaches
                    // the user's folder.
                    st.rename_tracked(&dir.join(&name), &new_path);
                    moved += 1;
                }
            }
            crate::log::info(&format!("snapshot: {} clip(s) kept", moved));
            moved
        }))
        .unwrap_or(0)
    }

    /// Merge batches into one MP4. Returns {"ok":bool,"bytes":n,"error":""}.
    #[no_mangle]
    pub extern "system" fn Java_com_pavise_dashcam_NativeBridge_nativeExport(
        mut env: JNIEnv,
        _cls: JClass,
        paths_json: JString,
        out_path: JString,
    ) -> jstring {
        let result = catch_unwind(AssertUnwindSafe(|| -> Result<u64, String> {
            let list_s = jstr(&mut env, &paths_json)?;
            let out_s = jstr(&mut env, &out_path)?;
            let list: Vec<String> = serde_json::from_str(&list_s)
                .map_err(|e| format!("bad path list: {}", e))?;
            if out_s.is_empty() {
                return Err("no output path".into());
            }
            unsafe { crate::export::merge(&list, &out_s) }
        }));

        let json = match result {
            Ok(Ok(bytes)) => serde_json::json!({"ok": true, "bytes": bytes, "error": ""}),
            Ok(Err(e)) => serde_json::json!({"ok": false, "bytes": 0, "error": e}),
            Err(_) => serde_json::json!({"ok": false, "bytes": 0, "error": "panic in export"}),
        }
        .to_string();
        to_jstring(&mut env, json)
    }
}
