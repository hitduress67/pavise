//! Stage 2: EGL compositing pass — burns the Stage 1 timestamp bitmap into
//! the recorded video (Fadcam approach).
//!
//! Pipeline (only when `Cfg.timestamp_overlay` is set):
//!
//! ```text
//! camera ──► SurfaceTexture ──► EGL/GLES2 quad ──► encoder input surface
//!                                        ▲
//!              overlay bitmap (640x48, or 640x96 with the GPS stamp,
//!              once/sec, from Java)
//!              drawn as a second textured quad, bottom-left
//! ```
//!
//! When the overlay is off, nothing here runs: the camera feeds the encoder
//! surface directly, exactly as before. When EGL setup fails,
//! [`GlCompositor::new`] returns `Err` and the caller falls back to the
//! direct path and logs `timestamp overlay unavailable: <reason>` — a
//! missing stamp must never mean a missing recording. (Setup fallback does
//! NOT set `stats.error`; only a mid-recording GL failure does.)
//!
//! # Status — compiles, device-unverified
//!
//! Type-checked with `cargo check --target aarch64-linux-android`
//! (rustc 1.100.1, `jni 0.21`, `ndk-sys 0.6`); the `jni 0.21` API
//! mismatches in the first draft (`JavaVM` is not `Clone`,
//! `convert_float_array` / `JFloatArray::as_obj` do not exist) are fixed.
//! The EGL/GLES2 calls are hand-written `extern "C"` blocks because
//! `ndk-sys 0.6` does not expose EGL/GLES symbols (no `egl`/`gles`
//! feature, no `libEGL` link attribute — verified against the `ndk-sys`
//! 0.6 feature/link table). Linking is via `#[link(name = "EGL")]` /
//! `#[link(name = "GLESv2")]`.
//!
//! What is NOT verified yet: the link against the real NDK stubs, the
//! emulator smoke test, and the physical-device test (stamp visible,
//! clock advancing, orientation, segment rotation) — see `gl-NOTES.md`
//! §7. Do not call this done until those pass.
//!
//! # Device failure 2026-12-01 (Galaxy S23 FE, Android 16) — EGL_BAD_MATCH
//!
//! `eglCreateWindowSurface` failed with `EGL error 0x300d`
//! (EGL_BAD_MATCH) on every run, so the stamp never appeared. The first
//! fix (8ba258cd) tried several recordable configs and called
//! `ANativeWindow_setBuffersGeometry` with each config's
//! `EGL_NATIVE_VISUAL_ID` — it still failed on all 8 configs. That
//! attempt ran **after** the probe session had already connected the
//! camera to the encoder window, so the geometry call was ignored and
//! the ordering fault hid the real mismatch. The 05e4999 ordering fix
//! (close the probe session before attaching) was necessary but not
//! sufficient: the S23 FE log then named the mismatch — the encoder
//! window's format is 34 (`HAL_PIXEL_FORMAT_IMPLEMENTATION_DEFINED`)
//! while every recordable config has visual id 1 (RGBA_8888), so no
//! config can ever match the untouched window. The correct fix, applied
//! in `attach_surface` below: set the window's format to RGBA_8888
//! **before** any `eglCreateWindowSurface` call, while the window is
//! disconnected from the camera. That is safe here only because in the
//! compositor path EGL is the window's sole producer — the camera feeds
//! a SurfaceTexture and never writes into the encoder surface directly.
//! It must never be done on the direct path, where the camera writes
//! YUV into that same window (a forced RGBA format there is exactly
//! what poisoned the surface and froze the back camera in both-mode,
//! 2026-12-01).
//!
//! # Threading
//!
//! One dedicated render thread owns the EGL context. It is the only thread
//! that calls `updateTexImage`, draws, or swaps. The recording thread talks
//! to it through [`GlCompositor::attach_window`] / `detach_window`, which
//! send commands over an `mpsc` channel and wait for an ack, so the EGL
//! window surface can be re-created per segment without ever re-attaching
//! the camera: the `SurfaceTexture` and the EGL context live for the whole
//! recording, only the window surface is per-segment. The render loop
//! always drains the `SurfaceTexture` (even with no surface attached), so
//! the camera never stalls during segment rotation.
//!
//! # JNI
//!
//! `android.graphics.SurfaceTexture` has no NDK C API, so it is created
//! through JNI (`new SurfaceTexture(texId)`), wrapped in
//! `android.view.Surface`, and converted with `ANativeWindow_fromSurface`
//! (`ndk-sys` `nativewindow` feature — see the `Cargo.toml` hunk in
//! `gl.patch`). The render thread attaches to the JVM with the `JavaVM`
//! captured in [`GlCompositor::new`].
//!
//! # Orientation
//!
//! The camera frame is drawn with the `SurfaceTexture` transform matrix
//! (`getTransformMatrix`), so the stamped clip keeps the same orientation
//! as the direct-path clip. The overlay quad flips V (see
//! [`overlay_quad`]): `glTexImage2D` row 0 is the top row of the Java
//! bitmap but GL treats it as the bottom of the texture.

#![cfg(target_os = "android")]

use std::ffi::{c_int, c_void, CString};
use std::sync::mpsc::{channel, Receiver, Sender, TryRecvError};
use std::sync::{Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::Duration;

/// Serialises EGL setup across the camera threads. Both threads call
/// `setup()` on the shared `EGL_DEFAULT_DISPLAY`, and concurrent
/// initialisation on SwiftShader (API 30, 2026-12-02) made BOTH threads
/// fail `eglMakeCurrent` with BAD_MATCH (0x3009) 6 ms apart. The lock is
/// held only for setup; rendering runs unlocked on the render thread.
static EGL_SETUP_LOCK: Mutex<()> = Mutex::new(());

use jni::objects::{GlobalRef, JValue};
use jni::{JavaVM, JNIEnv};
use ndk_sys::{
    ANativeWindow, ANativeWindow_fromSurface, ANativeWindow_getFormat,
    ANativeWindow_release, ANativeWindow_setBuffersGeometry,
};

use crate::log;
use crate::overlay;

use ffi::*;

/// Hand-written FFI for EGL and OpenGL ES 2.0.
///
/// `ndk-sys 0.6` does not expose these symbols (no `egl`/`gles` feature
/// and no `libEGL`/`libGLESv2` link attribute — see `gl-NOTES.md`), so they
/// are declared here and linked directly against the NDK's public `libEGL`
/// / `libGLESv2` stubs. The signatures below are the Khronos C signatures
/// verbatim; they are stable NDK ABI, but this has NOT been compiled — see
/// the module docs.
mod ffi {
    use std::ffi::{c_char, c_void, CStr};

    // ---- EGL types ----
    pub type EGLint = i32;
    pub type EGLBoolean = u32;
    #[allow(dead_code)]
    pub type EGLenum = u32;
    pub type EGLDisplay = *mut c_void;
    pub type EGLConfig = *mut c_void;
    pub type EGLContext = *mut c_void;
    pub type EGLSurface = *mut c_void;
    pub type EGLNativeWindowType = *mut c_void;
    pub type EGLnsecsANDROID = i64;

    pub const EGL_DEFAULT_DISPLAY: *mut c_void = std::ptr::null_mut();
    pub const EGL_NO_DISPLAY: EGLDisplay = std::ptr::null_mut();
    pub const EGL_NO_CONTEXT: EGLContext = std::ptr::null_mut();
    pub const EGL_NO_SURFACE: EGLSurface = std::ptr::null_mut();
    pub const EGL_FALSE: EGLBoolean = 0;
    #[allow(dead_code)]
    pub const EGL_TRUE: EGLBoolean = 1;
    pub const EGL_NONE: EGLint = 0x3038;
    pub const EGL_WINDOW_BIT: EGLint = 0x0004;
    pub const EGL_SURFACE_TYPE: EGLint = 0x3033;
    pub const EGL_RENDERABLE_TYPE: EGLint = 0x3040;
    pub const EGL_OPENGL_ES2_BIT: EGLint = 0x0004;
    pub const EGL_RED_SIZE: EGLint = 0x3024;
    pub const EGL_GREEN_SIZE: EGLint = 0x3023;
    pub const EGL_BLUE_SIZE: EGLint = 0x3022;
    pub const EGL_ALPHA_SIZE: EGLint = 0x3021;
    pub const EGL_CONTEXT_CLIENT_VERSION: EGLint = 0x3098;
    /// From `EGL/eglext.h` — NOT in `EGL/egl.h`. Without this, creating a
    /// window surface on a MediaCodec input surface fails with
    /// EGL_BAD_MATCH on many devices.
    pub const EGL_RECORDABLE_ANDROID: EGLint = 0x3142;
    /// From `EGL/egl.h`: the native visual (pixel format) of a config.
    /// Logged per candidate in `attach_surface` so a remaining
    /// EGL_BAD_MATCH names the mismatch (window format vs config visual
    /// id) instead of guessing. `attach_surface` writes RGBA_8888 into
    /// the encoder window with `ANativeWindow_setBuffersGeometry` — but
    /// only there, where EGL is the window's sole producer (compositor
    /// path). Never on the direct path, where the camera writes YUV
    /// into that window: forcing RGBA there poisons the surface (S23 FE
    /// both-mode back-camera freeze, 2026-12-01).
    pub const EGL_NATIVE_VISUAL_ID: EGLint = 0x302E;
    pub const EGL_VENDOR: EGLint = 0x3053;
    pub const EGL_VERSION: EGLint = 0x3054;

    /// `EGLBoolean eglPresentationTimeANDROID(EGLDisplay, EGLSurface, EGLnsecsANDROID)`
    pub type PresentationTimeFn =
        unsafe extern "C" fn(EGLDisplay, EGLSurface, EGLnsecsANDROID) -> EGLBoolean;

    #[link(name = "EGL")]
    extern "C" {
        pub fn eglGetDisplay(display_id: *mut c_void) -> EGLDisplay;
        pub fn eglInitialize(
            dpy: EGLDisplay,
            major: *mut EGLint,
            minor: *mut EGLint,
        ) -> EGLBoolean;
        pub fn eglTerminate(dpy: EGLDisplay) -> EGLBoolean;
        pub fn eglChooseConfig(
            dpy: EGLDisplay,
            attrib_list: *const EGLint,
            configs: *mut EGLConfig,
            config_size: EGLint,
            num_config: *mut EGLint,
        ) -> EGLBoolean;
        pub fn eglGetConfigAttrib(
            dpy: EGLDisplay,
            config: EGLConfig,
            attribute: EGLint,
            value: *mut EGLint,
        ) -> EGLBoolean;
        pub fn eglCreateContext(
            dpy: EGLDisplay,
            config: EGLConfig,
            share_context: EGLContext,
            attrib_list: *const EGLint,
        ) -> EGLContext;
        pub fn eglDestroyContext(dpy: EGLDisplay, ctx: EGLContext) -> EGLBoolean;
        pub fn eglCreateWindowSurface(
            dpy: EGLDisplay,
            config: EGLConfig,
            win: EGLNativeWindowType,
            attrib_list: *const EGLint,
        ) -> EGLSurface;
        pub fn eglDestroySurface(dpy: EGLDisplay, surface: EGLSurface) -> EGLBoolean;
        pub fn eglMakeCurrent(
            dpy: EGLDisplay,
            draw: EGLSurface,
            read: EGLSurface,
            ctx: EGLContext,
        ) -> EGLBoolean;
        pub fn eglSwapBuffers(dpy: EGLDisplay, surface: EGLSurface) -> EGLBoolean;
        pub fn eglSwapInterval(dpy: EGLDisplay, interval: EGLint) -> EGLBoolean;
        pub fn eglGetError() -> EGLint;
        pub fn eglGetProcAddress(procname: *const c_char) -> *mut c_void;
        pub fn eglQueryString(dpy: EGLDisplay, name: EGLint) -> *const c_char;
    }

    // ---- GLES2 types ----
    pub type GLenum = u32;
    pub type GLboolean = u8;
    pub type GLbitfield = u32;
    pub type GLint = i32;
    pub type GLuint = u32;
    pub type GLsizei = i32;
    pub type GLfloat = f32;
    pub type GLchar = c_char;

    pub const GL_NO_ERROR: GLenum = 0;
    pub const GL_FALSE: GLboolean = 0;
    #[allow(dead_code)]
    pub const GL_TRUE: GLboolean = 1;
    pub const GL_TEXTURE_2D: GLenum = 0x0DE1;
    pub const GL_TEXTURE_EXTERNAL_OES: GLenum = 0x8D65;
    pub const GL_RGBA: GLenum = 0x1908;
    pub const GL_UNSIGNED_BYTE: GLenum = 0x1401;
    pub const GL_TEXTURE_MIN_FILTER: GLenum = 0x2801;
    pub const GL_TEXTURE_MAG_FILTER: GLenum = 0x2800;
    pub const GL_TEXTURE_WRAP_S: GLenum = 0x2802;
    pub const GL_TEXTURE_WRAP_T: GLenum = 0x2803;
    pub const GL_LINEAR: GLenum = 0x2601;
    pub const GL_CLAMP_TO_EDGE: GLenum = 0x812F;
    pub const GL_VERTEX_SHADER: GLenum = 0x8B31;
    pub const GL_FRAGMENT_SHADER: GLenum = 0x8B30;
    pub const GL_COMPILE_STATUS: GLenum = 0x8B81;
    pub const GL_LINK_STATUS: GLenum = 0x8B82;
    pub const GL_INFO_LOG_LENGTH: GLenum = 0x8B84;
    pub const GL_FLOAT: GLenum = 0x1406;
    pub const GL_TRIANGLE_STRIP: GLenum = 0x0005;
    pub const GL_COLOR_BUFFER_BIT: GLbitfield = 0x0000_4000;
    pub const GL_BLEND: GLenum = 0x0BE2;
    pub const GL_SRC_ALPHA: GLenum = 0x0302;
    pub const GL_ONE_MINUS_SRC_ALPHA: GLenum = 0x0303;
    pub const GL_TEXTURE0: GLenum = 0x84C0;

    #[link(name = "GLESv2")]
    extern "C" {
        pub fn glGetError() -> GLenum;
        pub fn glViewport(x: GLint, y: GLint, width: GLsizei, height: GLsizei);
        pub fn glClearColor(red: GLfloat, green: GLfloat, blue: GLfloat, alpha: GLfloat);
        pub fn glClear(mask: GLbitfield);
        pub fn glGenTextures(n: GLsizei, textures: *mut GLuint);
        pub fn glBindTexture(target: GLenum, texture: GLuint);
        pub fn glTexParameteri(target: GLenum, pname: GLenum, param: GLint);
        pub fn glTexImage2D(
            target: GLenum,
            level: GLint,
            internalformat: GLint,
            width: GLsizei,
            height: GLsizei,
            border: GLint,
            format: GLenum,
            type_: GLenum,
            pixels: *const c_void,
        );
        pub fn glActiveTexture(texture: GLenum);
        pub fn glCreateShader(type_: GLenum) -> GLuint;
        pub fn glShaderSource(
            shader: GLuint,
            count: GLsizei,
            string: *const *const GLchar,
            length: *const GLint,
        );
        pub fn glCompileShader(shader: GLuint);
        pub fn glGetShaderiv(shader: GLuint, pname: GLenum, params: *mut GLint);
        pub fn glGetShaderInfoLog(
            shader: GLuint,
            bufsize: GLsizei,
            length: *mut GLsizei,
            infolog: *mut GLchar,
        );
        pub fn glDeleteShader(shader: GLuint);
        pub fn glCreateProgram() -> GLuint;
        pub fn glAttachShader(program: GLuint, shader: GLuint);
        pub fn glLinkProgram(program: GLuint);
        pub fn glGetProgramiv(program: GLuint, pname: GLenum, params: *mut GLint);
        pub fn glGetProgramInfoLog(
            program: GLuint,
            bufsize: GLsizei,
            length: *mut GLsizei,
            infolog: *mut GLchar,
        );
        pub fn glDeleteProgram(program: GLuint);
        pub fn glUseProgram(program: GLuint);
        pub fn glGetAttribLocation(program: GLuint, name: *const GLchar) -> GLint;
        pub fn glGetUniformLocation(program: GLuint, name: *const GLchar) -> GLint;
        pub fn glEnableVertexAttribArray(index: GLuint);
        pub fn glDisableVertexAttribArray(index: GLuint);
        pub fn glVertexAttribPointer(
            index: GLuint,
            size: GLint,
            type_: GLenum,
            normalized: GLboolean,
            stride: GLsizei,
            pointer: *const c_void,
        );
        pub fn glUniform1i(location: GLint, v0: GLint);
        pub fn glUniformMatrix4fv(
            location: GLint,
            count: GLsizei,
            transpose: GLboolean,
            value: *const GLfloat,
        );
        pub fn glDrawArrays(mode: GLenum, first: GLint, count: GLsizei);
        pub fn glEnable(cap: GLenum);
        pub fn glDisable(cap: GLenum);
        pub fn glBlendFunc(sfactor: GLenum, dfactor: GLenum);
    }

    pub fn egl_error() -> String {
        unsafe { format!("EGL error 0x{:04x}", eglGetError()) }
    }

    pub fn query_string(dpy: EGLDisplay, name: EGLint) -> String {
        unsafe {
            let p = eglQueryString(dpy, name);
            if p.is_null() {
                String::new()
            } else {
                CStr::from_ptr(p).to_string_lossy().into_owned()
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Logging (self-contained: __android_log_write from libandroid, always linked)
// ---------------------------------------------------------------------------

/// `prio`: 4 = INFO, 5 = WARN, 6 = ERROR (android/log.h).
///
/// Every line is mirrored into pavise.log as well as logcat: the log the
/// user pastes from the device is pavise.log, which has no logcat, so an
/// EGL attach that only reached logcat looked like the compositor never
/// ran at all (S23 FE, 2026-12-02 — no "EGL window surface attached"
/// anywhere in pavise.log, while the front camera had in fact attached).
/// The file sink is a no-op until Recorder::start sets it, so early
/// lines are simply lost, never fatal.
fn gl_log(prio: c_int, msg: &str) {
    let tag = CString::new("Pavise").unwrap_or_else(|_| CString::new("Pavise").unwrap());
    let text =
        CString::new(msg).unwrap_or_else(|_| CString::new("Pavise: <log message contained NUL>").unwrap());
    unsafe {
        ndk_sys::__android_log_write(prio, tag.as_ptr(), text.as_ptr());
    }
    if prio >= 5 {
        log::warn(&format!("[egl] {}", msg));
    } else {
        log::info(&format!("[egl] {}", msg));
    }
}

fn set_error(slot: &Arc<Mutex<Option<String>>>, msg: String) {
    if let Ok(mut g) = slot.lock() {
        if g.is_none() {
            *g = Some(msg);
        }
    }
}

// ---------------------------------------------------------------------------
// Shaders
// ---------------------------------------------------------------------------

const CAMERA_VS: &str = r#"
attribute vec4 aPosition;
attribute vec2 aTexCoord;
uniform mat4 uTexMatrix;
varying vec2 vTexCoord;
void main() {
    gl_Position = aPosition;
    vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
}
"#;

const CAMERA_FS: &str = r#"
#extension GL_OES_EGL_image_external : require
precision mediump float;
varying vec2 vTexCoord;
uniform samplerExternalOES uTexture;
void main() {
    gl_FragColor = texture2D(uTexture, vTexCoord);
}
"#;

const OVERLAY_VS: &str = r#"
attribute vec4 aPosition;
attribute vec2 aTexCoord;
varying vec2 vTexCoord;
void main() {
    gl_Position = aPosition;
    vTexCoord = aTexCoord;
}
"#;

const OVERLAY_FS: &str = r#"
precision mediump float;
varying vec2 vTexCoord;
uniform sampler2D uTexture;
void main() {
    gl_FragColor = texture2D(uTexture, vTexCoord);
}
"#;

/// Fullscreen quad, triangle strip: (-1,-1), (1,-1), (-1,1), (1,1).
const QUAD_POS: [GLfloat; 8] = [-1.0, -1.0, 1.0, -1.0, -1.0, 1.0, 1.0, 1.0];
const QUAD_UV: [GLfloat; 8] = [0.0, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0, 1.0];

fn compile_shader(ty: GLenum, src: &str) -> Result<GLuint, String> {
    unsafe {
        let sh = glCreateShader(ty);
        if sh == 0 {
            return Err("glCreateShader returned 0".to_string());
        }
        let c = CString::new(src).map_err(|_| "shader source contains NUL".to_string())?;
        let ptr = c.as_ptr();
        glShaderSource(sh, 1, &ptr, std::ptr::null());
        glCompileShader(sh);
        let mut ok: GLint = 0;
        glGetShaderiv(sh, GL_COMPILE_STATUS, &mut ok);
        if ok == 0 {
            let mut len: GLint = 0;
            glGetShaderiv(sh, GL_INFO_LOG_LENGTH, &mut len);
            let mut buf = vec![0u8; len.max(1) as usize];
            glGetShaderInfoLog(
                sh,
                len,
                std::ptr::null_mut(),
                buf.as_mut_ptr() as *mut GLchar,
            );
            glDeleteShader(sh);
            return Err(format!(
                "shader compile failed: {}",
                String::from_utf8_lossy(&buf)
            ));
        }
        Ok(sh)
    }
}

fn link_program(vs_src: &str, fs_src: &str) -> Result<GLuint, String> {
    let vs = compile_shader(GL_VERTEX_SHADER, vs_src)?;
    let fs = compile_shader(GL_FRAGMENT_SHADER, fs_src).map_err(|e| {
        unsafe { glDeleteShader(vs) };
        e
    })?;
    unsafe {
        let prog = glCreateProgram();
        if prog == 0 {
            glDeleteShader(vs);
            glDeleteShader(fs);
            return Err("glCreateProgram returned 0".to_string());
        }
        glAttachShader(prog, vs);
        glAttachShader(prog, fs);
        glLinkProgram(prog);
        glDeleteShader(vs);
        glDeleteShader(fs);
        let mut ok: GLint = 0;
        glGetProgramiv(prog, GL_LINK_STATUS, &mut ok);
        if ok == 0 {
            let mut len: GLint = 0;
            glGetProgramiv(prog, GL_INFO_LOG_LENGTH, &mut len);
            let mut buf = vec![0u8; len.max(1) as usize];
            glGetProgramInfoLog(
                prog,
                len,
                std::ptr::null_mut(),
                buf.as_mut_ptr() as *mut GLchar,
            );
            glDeleteProgram(prog);
            return Err(format!(
                "program link failed: {}",
                String::from_utf8_lossy(&buf)
            ));
        }
        Ok(prog)
    }
}

fn attrib(program: GLuint, name: &str) -> Result<GLint, String> {
    let c = CString::new(name).unwrap();
    let loc = unsafe { glGetAttribLocation(program, c.as_ptr()) };
    if loc < 0 {
        return Err(format!("attribute {name} not found"));
    }
    Ok(loc)
}

fn uniform(program: GLuint, name: &str) -> Result<GLint, String> {
    let c = CString::new(name).unwrap();
    let loc = unsafe { glGetUniformLocation(program, c.as_ptr()) };
    if loc < 0 {
        return Err(format!("uniform {name} not found"));
    }
    Ok(loc)
}

fn check_gl(where_: &str) -> Result<(), String> {
    let e = unsafe { glGetError() };
    if e != GL_NO_ERROR {
        Err(format!("{where_}: GL error 0x{e:04x}"))
    } else {
        Ok(())
    }
}

// ---------------------------------------------------------------------------
// Commands from the recording thread to the render thread
// ---------------------------------------------------------------------------

enum GlCmd {
    Attach {
        window: *mut ANativeWindow,
        ack: Sender<Result<(), String>>,
    },
    Detach {
        ack: Sender<Result<(), String>>,
    },
    Stop,
}

// SAFETY: the window pointer is only ever dereferenced on the render
// thread (to create the EGL window surface); the recording thread only
// moves it through the channel.
unsafe impl Send for GlCmd {}

// ---------------------------------------------------------------------------
// Render-thread state (owned by the render thread after start())
// ---------------------------------------------------------------------------

struct GlState {
    /// `Option` because `start()` moves it out into the render thread:
    /// `jni 0.21`'s `JavaVM` is `Send` + `Sync` but not `Clone`, so the
    /// handle cannot be duplicated for the thread.
    vm: Option<JavaVM>,
    display: EGLDisplay,
    config: EGLConfig,
    /// Recordable candidate configs in preference order (RGBA8888, then
    /// opaque RGBX8888). `attach_surface` tries each until one matches
    /// the encoder window — see the BAD_MATCH note in the module docs.
    configs: Vec<EGLConfig>,
    context: EGLContext,
    /// Current encoder window surface, or EGL_NO_SURFACE between segments.
    window_surface: EGLSurface,
    /// android.graphics.SurfaceTexture — the camera's output target.
    surface_texture: GlobalRef,
    cam_tex: GLuint,
    overlay_tex: GLuint,
    cam_program: GLuint,
    overlay_program: GLuint,
    cam_pos: GLint,
    cam_uv: GLint,
    cam_matrix: GLint,
    cam_sampler: GLint,
    ov_pos: GLint,
    ov_uv: GLint,
    ov_sampler: GLint,
    /// eglPresentationTimeANDROID, resolved once (best effort).
    present_fn: Option<PresentationTimeFn>,
    width: i32,
    height: i32,
    /// Last stamp from overlay::latest(). The handoff is shared, not
    /// consumed: in `both` mode the two compositors sample the same slot,
    /// and a destructive take() let them steal the bitmap from each
    /// other, so each camera only saw every other bitmap and its stamp
    /// froze ~2 s at a time (S23 FE, 2026-12-03). The bitmap is re-used
    /// every frame until Java sends a new one (~once a second);
    /// `Arc::ptr_eq` in pump_frame tells a fresh bitmap from the one
    /// already uploaded.
    overlay: Option<Arc<overlay::OverlayBitmap>>,
    overlay_dirty: bool,
    /// Logged once when the first stamp bitmap arrives from Java, so the
    /// log can prove the Java-to-Rust handoff happened.
    overlay_first_logged: bool,
    last_ts: i64,
    swap_failures: u32,
}

// SAFETY: after start(), GlState is only touched by the render thread.
// The EGL handles are raw pointers only because the EGL API is; the
// context is current on exactly one thread at a time by construction.
unsafe impl Send for GlState {}

impl Drop for GlState {
    fn drop(&mut self) {
        // Runs on the render thread (or on the recording thread if the
        // compositor was never started). Destroying the context frees all
        // GL objects created under it, so no glDelete* calls are needed.
        unsafe {
            if self.display != EGL_NO_DISPLAY {
                let _ = eglMakeCurrent(
                    self.display,
                    EGL_NO_SURFACE,
                    EGL_NO_SURFACE,
                    EGL_NO_CONTEXT,
                );
                if self.window_surface != EGL_NO_SURFACE {
                    let _ = eglDestroySurface(self.display, self.window_surface);
                    self.window_surface = EGL_NO_SURFACE;
                }
                if self.context != EGL_NO_CONTEXT {
                    let _ = eglDestroyContext(self.display, self.context);
                }
                // Never eglTerminate here: the display is EGL_DEFAULT_DISPLAY,
                // shared with the other camera thread. Terminating it while
                // that thread is mid-setup poisons its eglMakeCurrent with
                // BAD_MATCH (API 30, 2026-12-02 — both cameras failed 0x3009
                // 6 ms apart after one thread's setup abort terminated the
                // display). The display stays initialised for the process;
                // eglInitialize is idempotent, so a later setup just reuses it.
            }
        }
        // `surface_texture` (GlobalRef) deletes its global ref on drop.
    }
}

/// The EGL compositing pass.
///
/// Lifecycle (driven by the recording code in `rec.rs` — see `gl-NOTES.md`
/// for the integration patch):
///
/// 1. `GlCompositor::new(&env, width, height)` — EGL init, programs,
///    camera texture, `SurfaceTexture`, camera `ANativeWindow`. Fails fast
///    on any error so the caller can fall back to the direct path.
/// 2. `start()` — spawns the render thread, which takes the EGL context.
/// 3. `attach_window(encoder_window)` — per segment, before the camera is
///    configured for that segment. Returns the camera target via
///    [`GlCompositor::camera_window`].
/// 4. `detach_window()` — per segment end, before the encoder surface is
///    released.
/// 5. `Drop` — stops the render thread, releases the camera window.
///
/// Only the render thread touches EGL after `start()`. `attach_window` /
/// `detach_window` / `take_error` are `&self` and safe to call from the
/// recording thread while the render thread runs.
pub struct GlCompositor {
    state: Option<GlState>,
    /// Owned camera target window (from `ANativeWindow_fromSurface`).
    /// Released in `Drop`, after the render thread has joined.
    camera_window: *mut ANativeWindow,
    tx: Sender<GlCmd>,
    rx: Option<Receiver<GlCmd>>,
    thread: Option<JoinHandle<()>>,
    /// First fatal GL error, if any — the recording loop should copy this
    /// into `stats.error` (see `gl-NOTES.md`).
    error: Arc<Mutex<Option<String>>>,
}

impl GlCompositor {
    /// Create the EGL context, programs, camera texture and SurfaceTexture.
    /// Must be called on a thread attached to the JVM (the recording-start
    /// JNI entry point qualifies). Does NOT create a window surface yet —
    /// that happens per segment in [`GlCompositor::attach_window`].
    ///
    /// On `Err`, nothing is left half-initialised: the caller must fall
    /// back to the direct camera-to-encoder path.
    pub fn new(env: &mut JNIEnv, width: i32, height: i32) -> Result<Self, String> {
        if width <= 0 || height <= 0 {
            return Err(format!("invalid video size {width}x{height}"));
        }
        let vm = env
            .get_java_vm()
            .map_err(|e| format!("get_java_vm failed: {e}"))?;
        let (tx, rx) = channel::<GlCmd>();
        let error = Arc::new(Mutex::new(None));
        let (state, camera_window) = Self::setup(env, vm, width, height)?;
        Ok(Self {
            state: Some(state),
            camera_window,
            tx,
            rx: Some(rx),
            thread: None,
            error,
        })
    }

    /// Convenience wrapper for call sites that hold a `JavaVM` but no
    /// `JNIEnv` (e.g. a native recording thread). Attaches the calling
    /// thread for the duration of setup only.
    pub fn new_with_vm(vm: &JavaVM, width: i32, height: i32) -> Result<Self, String> {
        let mut env = vm
            .attach_current_thread()
            .map_err(|e| format!("AttachCurrentThread failed: {e}"))?;
        Self::new(&mut env, width, height)
    }

    /// The `ANativeWindow` the camera must use as its output target while
    /// the overlay is on. Valid from `new()` until `Drop`.
    pub fn camera_window(&self) -> *mut ANativeWindow {
        self.camera_window
    }

    /// Spawn the render thread. Call once, after `new()`, before or after
    /// the camera starts — the thread idles (draining frames) until a
    /// window surface is attached.
    pub fn start(&mut self) -> Result<(), String> {
        if self.thread.is_some() {
            return Ok(());
        }
        let mut state = self.state.take().ok_or("GL compositor already started")?;
        let rx = self.rx.take().ok_or("GL compositor already started")?;
        let vm = state
            .vm
            .take()
            .ok_or("GL compositor already started")?;
        let error = Arc::clone(&self.error);
        let thread = thread::Builder::new()
            .name("pavise-gl".to_string())
            .spawn(move || render_thread_main(state, vm, rx, error))
            .map_err(|e| format!("failed to spawn GL render thread: {e}"))?;
        self.thread = Some(thread);
        Ok(())
    }

    /// Attach the encoder's input surface for the current segment. Blocks
    /// until the render thread has created the EGL window surface and made
    /// it current (or 5 s, then `Err`). Call before the camera is
    /// configured for this segment; on `Err` the caller must fall back to
    /// the direct path for this segment.
    pub fn attach_window(&self, window: *mut ANativeWindow) -> Result<(), String> {
        if window.is_null() {
            return Err("attach_window: null encoder window".to_string());
        }
        let (ack_tx, ack_rx) = channel::<Result<(), String>>();
        self.tx
            .send(GlCmd::Attach {
                window,
                ack: ack_tx,
            })
            .map_err(|_| "GL render thread is gone".to_string())?;
        ack_rx.recv_timeout(Duration::from_secs(5)).map_err(|_| {
            "timed out waiting for GL thread to attach the encoder surface".to_string()
        })?
    }

    /// Detach the current segment's encoder surface. Call BEFORE the
    /// encoder stops and before its input surface is released: stopping
    /// the encoder disconnects its input surface, and the render thread
    /// swapping into it after that fails BAD_MATCH on every frame until
    /// detach (S23 FE 0.15.0, 2026-12-03). A no-op if no surface is
    /// attached.
    pub fn detach_window(&self) -> Result<(), String> {
        let (ack_tx, ack_rx) = channel::<Result<(), String>>();
        self.tx
            .send(GlCmd::Detach { ack: ack_tx })
            .map_err(|_| "GL render thread is gone".to_string())?;
        ack_rx.recv_timeout(Duration::from_secs(5)).map_err(|_| {
            "timed out waiting for GL thread to detach the encoder surface".to_string()
        })?
    }

    /// Stop the render thread (idempotent). Called automatically by `Drop`,
    /// but prefer an explicit call at recording stop so errors surface.
    pub fn stop(&mut self) {
        if let Some(t) = self.thread.take() {
            let _ = self.tx.send(GlCmd::Stop);
            let _ = t.join();
        }
    }

    /// Take the first fatal GL error recorded by the render thread, if any.
    /// The recording loop should poll this and copy it into `stats.error`.
    pub fn take_error(&self) -> Option<String> {
        self.error.lock().ok().and_then(|mut g| g.take())
    }

    fn setup(
        env: &mut JNIEnv,
        vm: JavaVM,
        width: i32,
        height: i32,
    ) -> Result<(GlState, *mut ANativeWindow), String> {
        // Serialise EGL setup across the camera threads (see EGL_SETUP_LOCK).
        // The guard lives for the whole of setup: every early return below
        // drops it on the way out.
        let _setup_guard = EGL_SETUP_LOCK.lock().ok();
        unsafe {
            let display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
            if display == EGL_NO_DISPLAY {
                return Err("eglGetDisplay returned EGL_NO_DISPLAY".to_string());
            }
            let mut major: EGLint = 0;
            let mut minor: EGLint = 0;
            if eglInitialize(display, &mut major, &mut minor) == EGL_FALSE {
                return Err(format!("eglInitialize failed: {}", egl_error()));
            }
            gl_log(
                4,
                &format!(
                    "EGL {}.{} vendor={} version={}",
                    major,
                    minor,
                    query_string(display, EGL_VENDOR),
                    query_string(display, EGL_VERSION),
                ),
            );

            // The config MUST be recordable or eglCreateWindowSurface on a
            // MediaCodec input surface fails with EGL_BAD_MATCH on many
            // devices (Grafika / Fadcam use the same attribute list).
            //
            // Collect several candidates in preference order — RGBA8888
            // first, then opaque RGBX8888 — and let attach_surface try
            // each one. The context is created from the first candidate;
            // the working config is recorded on attach. attach_surface
            // sets the encoder window's format to RGBA_8888 with
            // ANativeWindow_setBuffersGeometry before creating the
            // surface: the window's format is 34 (IMPLEMENTATION_DEFINED)
            // on the S23 FE and no RGBA config can match it otherwise.
            // That is safe only in the compositor path, where EGL is the
            // window's sole producer. The window must also be unconnected
            // when attach runs — see run_camera in rec.rs, which closes
            // the probe session first; a window already connected to the
            // camera fails BAD_MATCH on every config.
            let mut configs: Vec<EGLConfig> = Vec::new();
            for alpha in [8, 0] {
                let attribs: [EGLint; 15] = [
                    EGL_SURFACE_TYPE,
                    EGL_WINDOW_BIT,
                    EGL_RENDERABLE_TYPE,
                    EGL_OPENGL_ES2_BIT,
                    EGL_RED_SIZE,
                    8,
                    EGL_GREEN_SIZE,
                    8,
                    EGL_BLUE_SIZE,
                    8,
                    EGL_ALPHA_SIZE,
                    alpha,
                    EGL_RECORDABLE_ANDROID,
                    1,
                    EGL_NONE,
                ];
                let mut buf: [EGLConfig; 8] = [std::ptr::null_mut(); 8];
                let mut nconfigs: EGLint = 0;
                if eglChooseConfig(
                    display,
                    attribs.as_ptr(),
                    buf.as_mut_ptr(),
                    buf.len() as EGLint,
                    &mut nconfigs,
                ) == EGL_FALSE
                {
                    continue;
                }
                for c in buf.iter().take(nconfigs.max(0) as usize) {
                    if !c.is_null() && !configs.contains(c) {
                        configs.push(*c);
                    }
                }
            }
            if configs.is_empty() {
                let e = egl_error();
                return Err(format!("eglChooseConfig found no recordable ES2 config: {e}"));
            }
            let config = configs[0];
            gl_log(
                4,
                &format!("EGL: {} recordable ES2 config candidate(s)", configs.len()),
            );

            let ctx_attribs: [EGLint; 3] = [EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE];
            let context = eglCreateContext(display, config, EGL_NO_CONTEXT, ctx_attribs.as_ptr());
            if context == EGL_NO_CONTEXT {
                let e = egl_error();
                return Err(format!("eglCreateContext failed: {e}"));
            }
            // From here on, unwind is just "destroy context": every GL
            // object dies with the context. Never eglTerminate the shared
            // display on failure — see GlState::drop.
            let abort = |display: EGLDisplay, context: EGLContext| {
                if context != EGL_NO_CONTEXT {
                    let _ = eglDestroyContext(display, context);
                }
            };

            // Make the context current on THIS thread so the SurfaceTexture
            // created below attaches to it. The render thread takes the
            // context over in start(); see render_thread_main.
            if eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, context) == EGL_FALSE {
                let e = egl_error();
                abort(display, context);
                return Err(format!("eglMakeCurrent failed: {e}"));
            }
            // Encoder surfaces are not vsynced; never block the render
            // thread on swap. Best effort — some drivers reject this.
            let _ = eglSwapInterval(display, 0);

            let cam_program = match link_program(CAMERA_VS, CAMERA_FS) {
                Ok(p) => p,
                Err(e) => {
                    abort(display, context);
                    return Err(format!("camera program: {e}"));
                }
            };
            let overlay_program = match link_program(OVERLAY_VS, OVERLAY_FS) {
                Ok(p) => p,
                Err(e) => {
                    abort(display, context);
                    return Err(format!("overlay program: {e}"));
                }
            };
            let locs = match (
                attrib(cam_program, "aPosition"),
                attrib(cam_program, "aTexCoord"),
                uniform(cam_program, "uTexMatrix"),
                uniform(cam_program, "uTexture"),
                attrib(overlay_program, "aPosition"),
                attrib(overlay_program, "aTexCoord"),
                uniform(overlay_program, "uTexture"),
            ) {
                (Ok(a), Ok(b), Ok(c), Ok(d), Ok(e), Ok(f), Ok(g)) => (a, b, c, d, e, f, g),
                _ => {
                    abort(display, context);
                    return Err("failed to locate shader attributes/uniforms".to_string());
                }
            };
            let (cam_pos, cam_uv, cam_matrix, cam_sampler, ov_pos, ov_uv, ov_sampler) = locs;

            let mut cam_tex: GLuint = 0;
            glGenTextures(1, &mut cam_tex);
            glBindTexture(GL_TEXTURE_EXTERNAL_OES, cam_tex);
            glTexParameteri(
                GL_TEXTURE_EXTERNAL_OES,
                GL_TEXTURE_MIN_FILTER,
                GL_LINEAR as GLint,
            );
            glTexParameteri(
                GL_TEXTURE_EXTERNAL_OES,
                GL_TEXTURE_MAG_FILTER,
                GL_LINEAR as GLint,
            );
            glTexParameteri(
                GL_TEXTURE_EXTERNAL_OES,
                GL_TEXTURE_WRAP_S,
                GL_CLAMP_TO_EDGE as GLint,
            );
            glTexParameteri(
                GL_TEXTURE_EXTERNAL_OES,
                GL_TEXTURE_WRAP_T,
                GL_CLAMP_TO_EDGE as GLint,
            );

            let mut overlay_tex: GLuint = 0;
            glGenTextures(1, &mut overlay_tex);
            glBindTexture(GL_TEXTURE_2D, overlay_tex);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR as GLint);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR as GLint);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE as GLint);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE as GLint);

            // SurfaceTexture bound to cam_tex. The context is current on
            // this thread, so the texture attaches to OUR context.
            let surface_texture = match create_surface_texture(env, cam_tex) {
                Ok(s) => s,
                Err(e) => {
                    abort(display, context);
                    return Err(e);
                }
            };
            if let Err(e) = env.call_method(
                &surface_texture,
                "setDefaultBufferSize",
                "(II)V",
                &[JValue::Int(width), JValue::Int(height)],
            ) {
                abort(display, context);
                return Err(format!("SurfaceTexture.setDefaultBufferSize: {e}"));
            }
            let camera_window = match create_camera_window(env, &surface_texture) {
                Ok(w) => w,
                Err(e) => {
                    abort(display, context);
                    return Err(e);
                }
            };

            // eglPresentationTimeANDROID (best effort): stamps each swapped
            // frame with the camera timestamp instead of arrival time.
            let present_fn = {
                let name = CString::new("eglPresentationTimeANDROID").unwrap();
                let p = eglGetProcAddress(name.as_ptr());
                if p.is_null() {
                    gl_log(
                        5,
                        "eglPresentationTimeANDROID not available; encoder timestamps will be arrival-time",
                    );
                    None
                } else {
                    Some(std::mem::transmute::<*mut c_void, PresentationTimeFn>(p))
                }
            };

            // Release the context from this thread; the render thread
            // takes it over in start().
            let _ = eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);

            Ok((
                GlState {
                    vm: Some(vm),
                    display,
                    config,
                    configs,
                    context,
                    window_surface: EGL_NO_SURFACE,
                    surface_texture,
                    cam_tex,
                    overlay_tex,
                    cam_program,
                    overlay_program,
                    cam_pos,
                    cam_uv,
                    cam_matrix,
                    cam_sampler,
                    ov_pos,
                    ov_uv,
                    ov_sampler,
                    present_fn,
                    width,
                    height,
                    overlay: None,
                    overlay_dirty: false,
                    overlay_first_logged: false,
                    last_ts: -1,
                    swap_failures: 0,
                },
                camera_window,
            ))
        }
    }
}

impl Drop for GlCompositor {
    fn drop(&mut self) {
        // Join the render thread FIRST: it may still be calling
        // updateTexImage on the SurfaceTexture, which feeds camera_window.
        self.stop();
        if !self.camera_window.is_null() {
            unsafe { ANativeWindow_release(self.camera_window) };
            self.camera_window = std::ptr::null_mut();
        }
    }
}

// ---------------------------------------------------------------------------
// JNI helpers: SurfaceTexture has no NDK C API
// ---------------------------------------------------------------------------

/// `new SurfaceTexture(texId)` — the texture must already exist in the GL
/// context that is current on the calling thread; the SurfaceTexture
/// attaches to it.
fn create_surface_texture(env: &mut JNIEnv, tex: GLuint) -> Result<GlobalRef, String> {
    let cls = env
        .find_class("android/graphics/SurfaceTexture")
        .map_err(|e| format!("find SurfaceTexture class: {e}"))?;
    let obj = env
        .new_object(cls, "(I)V", &[JValue::Int(tex as i32)])
        .map_err(|e| format!("new SurfaceTexture: {e}"))?;
    env.new_global_ref(obj)
        .map_err(|e| format!("new_global_ref SurfaceTexture: {e}"))
}

/// `new Surface(surfaceTexture)` then `ANativeWindow_fromSurface`.
/// The returned window is owned by the caller (`ANativeWindow_release`).
fn create_camera_window(
    env: &mut JNIEnv,
    surface_texture: &GlobalRef,
) -> Result<*mut ANativeWindow, String> {
    let cls = env
        .find_class("android/view/Surface")
        .map_err(|e| format!("find Surface class: {e}"))?;
    let surface = env
        .new_object(
            cls,
            "(Landroid/graphics/SurfaceTexture;)V",
            &[JValue::Object(surface_texture.as_obj())],
        )
        .map_err(|e| format!("new Surface(SurfaceTexture): {e}"))?;
    let win = unsafe { ANativeWindow_fromSurface(env.get_raw(), surface.as_raw()) };
    let _ = env.delete_local_ref(surface);
    if win.is_null() {
        return Err("ANativeWindow_fromSurface returned null".to_string());
    }
    Ok(win)
}

// ---------------------------------------------------------------------------
// Render thread
// ---------------------------------------------------------------------------

fn render_thread_main(
    mut state: GlState,
    vm: JavaVM,
    rx: Receiver<GlCmd>,
    error: Arc<Mutex<Option<String>>>,
) {
    let mut env = match vm.attach_current_thread() {
        Ok(guard) => guard,
        Err(e) => {
            set_error(
                &error,
                format!("GL thread: AttachCurrentThread failed: {e}"),
            );
            return;
        }
    };
    // Take the context over on this thread. No window surface is attached
    // yet (that happens per segment), so make it current surfaceless: GL
    // calls that do not need a framebuffer (e.g. texture upload) work.
    unsafe {
        if eglMakeCurrent(
            state.display,
            EGL_NO_SURFACE,
            EGL_NO_SURFACE,
            state.context,
        ) == EGL_FALSE
        {
            set_error(
                &error,
                format!("GL thread: eglMakeCurrent failed: {}", egl_error()),
            );
            return;
        }
    }

    'run: loop {
        // Drain pending commands first.
        loop {
            match rx.try_recv() {
                Ok(GlCmd::Attach { window, ack }) => {
                    let r = attach_surface(&mut state, window);
                    let _ = ack.send(r);
                }
                Ok(GlCmd::Detach { ack }) => {
                    let r = detach_surface(&mut state);
                    let _ = ack.send(r);
                }
                Ok(GlCmd::Stop) => break 'run,
                Err(TryRecvError::Empty) => break,
                Err(TryRecvError::Disconnected) => break 'run,
            }
        }
        match pump_frame(&mut env, &mut state) {
            Ok(()) => {}
            Err(e) => {
                set_error(&error, e);
                break 'run;
            }
        }
    }
    // `state` drops here, on this thread: EGL teardown + GlobalRef
    // deletion happen with the context still current on this thread.
}

fn attach_surface(state: &mut GlState, window: *mut ANativeWindow) -> Result<(), String> {
    // Serialise window-surface creation across the camera threads, like
    // setup: two concurrent eglCreateWindowSurface calls raced into
    // BAD_ALLOC on the second camera (API 36 emulator relaunch,
    // 2026-12-02). The guard lives for the whole attach.
    let _attach_guard = EGL_SETUP_LOCK.lock().ok();
    unsafe {
        if state.window_surface != EGL_NO_SURFACE {
            let _ = eglDestroySurface(state.display, state.window_surface);
            state.window_surface = EGL_NO_SURFACE;
        }
        // Assert the RGBA geometry here, after the encoder has started —
        // never before start (see open_encoder_rgba in rec.rs). The
        // encoder window's format is 34 (IMPLEMENTATION_DEFINED) on
        // the S23 FE while every recordable config is visual id 1
        // (RGBA_8888): no config can match the untouched window, and
        // trying more configs will never work. Always assert, even
        // when getFormat already reads 1: the reading can reflect a
        // stale default while the queue's negotiated state differs, and
        // asserting it immediately before eglCreateWindowSurface is
        // the ordering that recorded fine on API 30 and 36 in the old
        // flow. Setting it before start instead left the surface
        // unswappable on the API 36 emulator (eglSwapBuffers BAD_MATCH
        // 0x300d on every frame, zero segments — 2026-12-02). The
        // status and the re-read format are logged so a failure names
        // itself. The encoder behind this window must also be fresh —
        // one that has never consumed a YUV frame (see open_encoder_rgba
        // in rec.rs). An encoder that latched YUV from the probe and is
        // then switched to RGBA misreads the composited frames as YUV
        // (horizontal stripe corruption, S23 FE 2026-12-02).
        let wfmt_before = ANativeWindow_getFormat(window);
        let r = ANativeWindow_setBuffersGeometry(window, state.width, state.height, 1);
        let wfmt = ANativeWindow_getFormat(window);
        gl_log(
            4,
            &format!(
                "EGL attach: encoder window format {wfmt_before} -> RGBA_8888 (setBuffersGeometry status {r}, format now {wfmt})",
            ),
        );
        let configs = state.configs.clone();
        let total = configs.len();
        gl_log(
            4,
            &format!(
                "EGL attach: encoder window format {wfmt} ({}x{}), {} recordable config candidate(s)",
                state.width, state.height, total
            ),
        );
        let mut attempts: Vec<String> = Vec::new();
        for (i, cfg) in configs.into_iter().enumerate() {
            let mut visual_id: EGLint = 0;
            if eglGetConfigAttrib(state.display, cfg, EGL_NATIVE_VISUAL_ID, &mut visual_id)
                == EGL_FALSE
            {
                attempts.push(format!(
                    "config {} of {}: eglGetConfigAttrib failed: {}",
                    i + 1,
                    total,
                    egl_error()
                ));
                continue;
            }
            let surf = eglCreateWindowSurface(
                state.display,
                cfg,
                window as EGLNativeWindowType,
                std::ptr::null(),
            );
            if surf == EGL_NO_SURFACE {
                attempts.push(format!(
                    "config {} of {} (visual id {}): {}",
                    i + 1,
                    total,
                    visual_id,
                    egl_error()
                ));
                continue;
            }
            state.window_surface = surf;
            state.config = cfg;
            if eglMakeCurrent(state.display, surf, surf, state.context) == EGL_FALSE {
                let e = egl_error();
                let _ = eglDestroySurface(state.display, surf);
                state.window_surface = EGL_NO_SURFACE;
                attempts.push(format!(
                    "config {} of {} (visual id {}): eglMakeCurrent failed: {e}",
                    i + 1,
                    total,
                    visual_id
                ));
                continue;
            }
            glViewport(0, 0, state.width, state.height);
            gl_log(
                4,
                &format!(
                    "EGL window surface attached (config {} of {}, visual id {}, window format {})",
                    i + 1,
                    total,
                    visual_id,
                    wfmt
                ),
            );
            return Ok(());
        }
        Err(format!(
            "eglCreateWindowSurface failed on all {total} recordable config(s) (window format {wfmt}): {}",
            attempts.join("; ")
        ))
    }
}

fn detach_surface(state: &mut GlState) -> Result<(), String> {
    unsafe {
        let _ = eglMakeCurrent(
            state.display,
            EGL_NO_SURFACE,
            EGL_NO_SURFACE,
            state.context,
        );
        if state.window_surface != EGL_NO_SURFACE {
            let _ = eglDestroySurface(state.display, state.window_surface);
            state.window_surface = EGL_NO_SURFACE;
        }
        Ok(())
    }
}

/// One iteration: drain the newest camera frame, refresh the stamp, draw.
/// Returns `Err` only when the GL path is dead (repeated swap failure) —
/// transient per-frame failures are logged and skipped.
fn pump_frame(env: &mut JNIEnv, state: &mut GlState) -> Result<(), String> {
    // 1. Drain the newest camera frame. Always — even with no encoder
    //    surface attached — so the camera never stalls between segments.
    if let Err(e) = env.call_method(&state.surface_texture, "updateTexImage", "()V", &[]) {
        gl_log(5, &format!("SurfaceTexture.updateTexImage failed: {e}"));
        return Ok(());
    }
    let ts = match env.call_method(&state.surface_texture, "getTimestamp", "()J", &[]) {
        Ok(v) => v.j().unwrap_or(0),
        Err(e) => {
            gl_log(5, &format!("SurfaceTexture.getTimestamp failed: {e}"));
            return Ok(());
        }
    };

    // No camera frame yet: getTimestamp() returns 0 until the first one
    // arrives, and last_ts starts at -1, so without this the first pump
    // swaps a black frame with no presentation time set — the encoder
    // stamps it with its own arrival-time clock while every composited
    // frame after it carries SENSOR_TIMESTAMP, and the ~30 h gap between
    // the two clocks (the phone's suspend time) rotated the first segment
    // after 2 frames (S23 FE, 2026-12-04; PR #26's discard papered over
    // it). Do not swap anything until the first real frame: the encoder's
    // first frame is then a camera-timestamped composited one, and there
    // is no stub to discard. The 1 ms sleep keeps the render thread from
    // spinning while it waits.
    if ts <= 0 {
        thread::sleep(Duration::from_millis(1));
        return Ok(());
    }

    // 2. Pick up a fresh stamp if Java rendered one. latest() is shared,
    // not consumed, so both compositors in `both` mode see every bitmap.
    // Only a bitmap this compositor has not uploaded yet marks it dirty.
    if let Some(bm) = overlay::latest() {
        let is_new = match &state.overlay {
            Some(cur) => !Arc::ptr_eq(cur, &bm),
            None => true,
        };
        if is_new {
            if !state.overlay_first_logged {
                state.overlay_first_logged = true;
                gl_log(
                    4,
                    &format!(
                        "timestamp overlay: first bitmap received ({}x{})",
                        bm.width, bm.height
                    ),
                );
            }
            state.overlay = Some(bm);
            state.overlay_dirty = true;
        }
    }

    // 3. Nothing new to show.
    if ts == state.last_ts && !state.overlay_dirty {
        thread::sleep(Duration::from_millis(1));
        return Ok(());
    }
    state.last_ts = ts;

    // 4. Upload a new stamp (needs only the context, not a surface).
    if state.overlay_dirty {
        if let Err(e) = upload_overlay(state) {
            gl_log(5, &format!("overlay upload failed: {e}"));
        }
        state.overlay_dirty = false;
    }

    // 5. No encoder surface attached (between segments): nothing to draw.
    if state.window_surface == EGL_NO_SURFACE {
        return Ok(());
    }

    // 6. Draw camera frame + stamp, present with the camera timestamp.
    let matrix = match transform_matrix(env, state) {
        Ok(m) => m,
        Err(e) => {
            gl_log(5, &format!("getTransformMatrix failed: {e}"));
            return Ok(());
        }
    };
    unsafe {
        glViewport(0, 0, state.width, state.height);
        glClearColor(0.0, 0.0, 0.0, 1.0);
        glClear(GL_COLOR_BUFFER_BIT);
        draw_camera(state, &matrix);
        if state.overlay.is_some() {
            draw_overlay(state);
        }
        if let Some(present) = state.present_fn {
            if ts > 0 {
                let _ = present(state.display, state.window_surface, ts);
            }
        }
        if eglSwapBuffers(state.display, state.window_surface) == EGL_FALSE {
            let e = egl_error();
            state.swap_failures += 1;
            gl_log(
                5,
                &format!("eglSwapBuffers failed ({} in a row): {e}", state.swap_failures),
            );
            if state.swap_failures > 60 {
                return Err(format!("eglSwapBuffers failed repeatedly: {e}"));
            }
        } else {
            state.swap_failures = 0;
        }
    }
    Ok(())
}

fn transform_matrix(env: &mut JNIEnv, state: &GlState) -> Result<[f32; 16], String> {
    // Fresh local array each frame; deleted below so the local-ref table
    // cannot grow over a long recording.
    let arr = env
        .new_float_array(16)
        .map_err(|e| format!("new_float_array: {e}"))?;
    env.call_method(
        &state.surface_texture,
        "getTransformMatrix",
        "([F)V",
        &[JValue::Object(arr.as_ref())],
    )
    .map_err(|e| format!("getTransformMatrix: {e}"))?;
    // jni 0.21 has no convert_float_array; copy the region out instead.
    let mut m = [0f32; 16];
    env.get_float_array_region(&arr, 0, &mut m)
        .map_err(|e| format!("get_float_array_region: {e}"))?;
    let _ = env.delete_local_ref(arr);
    Ok(m)
}

fn upload_overlay(state: &GlState) -> Result<(), String> {
    let ov = state.overlay.as_ref().ok_or("no overlay bitmap")?;
    unsafe {
        glBindTexture(GL_TEXTURE_2D, state.overlay_tex);
        glTexImage2D(
            GL_TEXTURE_2D,
            0,
            GL_RGBA as GLint,
            ov.width,
            ov.height,
            0,
            GL_RGBA,
            GL_UNSIGNED_BYTE,
            ov.rgba.as_ptr() as *const c_void,
        );
        check_gl("glTexImage2D(overlay)")?;
    }
    Ok(())
}

unsafe fn draw_camera(state: &GlState, matrix: &[f32; 16]) {
    glUseProgram(state.cam_program);
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_EXTERNAL_OES, state.cam_tex);
    glUniform1i(state.cam_sampler, 0);
    glUniformMatrix4fv(state.cam_matrix, 1, GL_FALSE, matrix.as_ptr());
    glEnableVertexAttribArray(state.cam_pos as GLuint);
    glEnableVertexAttribArray(state.cam_uv as GLuint);
    glVertexAttribPointer(
        state.cam_pos as GLuint,
        2,
        GL_FLOAT,
        GL_FALSE,
        0,
        QUAD_POS.as_ptr() as *const c_void,
    );
    glVertexAttribPointer(
        state.cam_uv as GLuint,
        2,
        GL_FLOAT,
        GL_FALSE,
        0,
        QUAD_UV.as_ptr() as *const c_void,
    );
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    glDisableVertexAttribArray(state.cam_pos as GLuint);
    glDisableVertexAttribArray(state.cam_uv as GLuint);
}

/// Stamp quad in NDC, bottom-left with a 16 px margin, at natural bitmap
/// size capped at 40% of the video width (aspect preserved).
///
/// Returns `(positions, uvs)`. The UVs are V-flipped: `glTexImage2D` row 0
/// is the top row of the Java bitmap, but GL treats it as the bottom of
/// the texture — without the flip the stamp text would be upside-down.
fn overlay_quad(state: &GlState) -> ([GLfloat; 8], [GLfloat; 8]) {
    let (bw, bh) = match &state.overlay {
        Some(o) => (o.width as f32, o.height as f32),
        None => (0.0, 0.0),
    };
    let vw = state.width as f32;
    let vh = state.height as f32;
    let mut w = bw;
    let mut h = bh;
    if w > 0.4 * vw {
        let s = 0.4 * vw / w;
        w *= s;
        h *= s;
    }
    let x0 = -1.0 + 2.0 * 16.0 / vw;
    let x1 = x0 + 2.0 * w / vw;
    let y0 = -1.0 + 2.0 * 16.0 / vh;
    let y1 = y0 + 2.0 * h / vh;
    let pos = [x0, y0, x1, y0, x0, y1, x1, y1];
    let uv = [0.0, 1.0, 1.0, 1.0, 0.0, 0.0, 1.0, 0.0];
    (pos, uv)
}

unsafe fn draw_overlay(state: &GlState) {
    let (pos, uv) = overlay_quad(state);
    glEnable(GL_BLEND);
    glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);
    glUseProgram(state.overlay_program);
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_2D, state.overlay_tex);
    glUniform1i(state.ov_sampler, 0);
    glEnableVertexAttribArray(state.ov_pos as GLuint);
    glEnableVertexAttribArray(state.ov_uv as GLuint);
    glVertexAttribPointer(
        state.ov_pos as GLuint,
        2,
        GL_FLOAT,
        GL_FALSE,
        0,
        pos.as_ptr() as *const c_void,
    );
    glVertexAttribPointer(
        state.ov_uv as GLuint,
        2,
        GL_FLOAT,
        GL_FALSE,
        0,
        uv.as_ptr() as *const c_void,
    );
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    glDisableVertexAttribArray(state.ov_pos as GLuint);
    glDisableVertexAttribArray(state.ov_uv as GLuint);
    glDisable(GL_BLEND);
}
