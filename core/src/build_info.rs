//! Build identity, stamped into the engine-start log and `nativeVersion`.
//!
//! `build.sh` regenerates this file from `git rev-parse` before every
//! build, so a CI APK reports the exact commit + branch it was built
//! from. The values below are only the fallback for a plain `cargo`
//! build with no git checkout: every PR build still says 0.14.1 in the
//! version header otherwise, and two different PR APKs were
//! indistinguishable on device (S23 FE, 2026-12-01 — the 8ba258cd log
//! kept coming back after the 05e4999 APK link was sent, because the
//! install had silently failed; see build.sh for the signing note).
pub const GIT_SHA: &str = "unknown";
pub const GIT_BRANCH: &str = "unknown";
