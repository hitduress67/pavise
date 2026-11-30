fn main() {
    // Camera2 NDK + MediaCodec/MediaMuxer/MediaFormat live in separate NDK
    // libraries; without these DT_NEEDED entries dlopen fails at startup with
    // "undefined symbol: ACameraManager_create".
    //
    // Gated on the target OS so host-side `cargo test` (which never touches the
    // Android modules) does not try to link libraries that only exist in the NDK.
    if std::env::var("CARGO_CFG_TARGET_OS").as_deref() == Ok("android") {
        println!("cargo:rustc-link-lib=dylib=camera2ndk");
        println!("cargo:rustc-link-lib=dylib=mediandk");
        println!("cargo:rustc-link-lib=dylib=aaudio");
        println!("cargo:rustc-link-lib=dylib=android");
        println!("cargo:rustc-link-lib=dylib=log");
    }
}
