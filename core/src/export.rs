//! Merge recorded batches into a single MP4 (remux, no re-encode).
//!
//! Tracks are matched by MIME type (`video/avc`, `audio/mp4a-latm`), not by
//! index: the first batch may be a front-camera clip with no audio track, so
//! track order cannot be trusted.
use std::ffi::{CStr, CString};
use std::fs::File;
use std::os::fd::AsRawFd;
use std::os::raw::c_char;

use ndk_sys::*;

const NO_TRACK: usize = usize::MAX;
const FILLER_US: i64 = 33_000; // ~1 frame gap inserted between batches

/// MIME type of a track format, e.g. "video/avc" or "audio/mp4a-latm".
unsafe fn track_mime(fmt: *mut AMediaFormat) -> String {
    let mut out: *const c_char = std::ptr::null();
    if AMediaFormat_getString(fmt, AMEDIAFORMAT_KEY_MIME, &mut out) && !out.is_null() {
        CStr::from_ptr(out).to_string_lossy().into_owned()
    } else {
        String::new()
    }
}

/// Concatenate `inputs` (in order) into `out_path`. Returns bytes written.
pub unsafe fn merge(inputs: &[String], out_path: &str) -> Result<u64, String> {
    if inputs.is_empty() {
        return Err("no recordings to merge".into());
    }

    let out = File::create(out_path).map_err(|e| format!("cannot create output: {}", e))?;
    let muxer = AMediaMuxer_new(out.as_raw_fd(), OutputFormat::AMEDIAMUXER_OUTPUT_FORMAT_MPEG_4);
    if muxer.is_null() {
        return Err("muxer create failed".into());
    }

    // Output tracks are created from the first input that has each kind: a
    // front-camera clip carries no audio, so taking tracks from inputs[0] by
    // index left a_out unset and dropped every later batch's audio silently.
    // Every batch shares the encoder settings, so the first of each kind is
    // representative.
    let mut v_out = NO_TRACK;
    let mut a_out = NO_TRACK;
    for path in inputs {
        if v_out != NO_TRACK && a_out != NO_TRACK {
            break;
        }
        let c = match CString::new(path.clone()) {
            Ok(c) => c,
            Err(_) => continue,
        };
        let ex = AMediaExtractor_new();
        if ex.is_null() {
            continue;
        }
        if AMediaExtractor_setDataSource(ex, c.as_ptr()).0 != 0 {
            AMediaExtractor_delete(ex);
            continue;
        }
        let n = AMediaExtractor_getTrackCount(ex);
        for i in 0..n {
            let fmt = AMediaExtractor_getTrackFormat(ex, i);
            if fmt.is_null() {
                continue;
            }
            let mime = track_mime(fmt);
            let want = (mime == "video/avc" && v_out == NO_TRACK)
                || (mime == "audio/mp4a-latm" && a_out == NO_TRACK);
            if !want {
                AMediaFormat_delete(fmt);
                continue;
            }
            let t = AMediaMuxer_addTrack(muxer, fmt);
            AMediaFormat_delete(fmt);
            if t < 0 {
                continue;
            }
            if mime == "video/avc" {
                v_out = t as usize;
            } else {
                a_out = t as usize;
            }
        }
        AMediaExtractor_delete(ex);
    }

    if v_out == NO_TRACK {
        AMediaMuxer_delete(muxer);
        return Err("no video track found".into());
    }
    if AMediaMuxer_start(muxer).0 != 0 {
        AMediaMuxer_delete(muxer);
        return Err("muxer start failed".into());
    }

    let mut buf = vec![0u8; 4 * 1024 * 1024];
    let mut offset: i64 = 0;
    let mut written: u64 = 0;
    let mut merged = 0usize;

    for path in inputs {
        let c = match CString::new(path.clone()) {
            Ok(c) => c,
            Err(_) => continue,
        };
        let ex = AMediaExtractor_new();
        if ex.is_null() {
            continue;
        }
        if AMediaExtractor_setDataSource(ex, c.as_ptr()).0 != 0 {
            AMediaExtractor_delete(ex);
            continue;
        }

        let n = AMediaExtractor_getTrackCount(ex);
        let mut map: Vec<usize> = vec![NO_TRACK; n];
        for (i, slot) in map.iter_mut().enumerate() {
            let fmt = AMediaExtractor_getTrackFormat(ex, i);
            if fmt.is_null() {
                continue;
            }
            let mime = track_mime(fmt);
            AMediaFormat_delete(fmt);
            *slot = if mime == "video/avc" {
                v_out
            } else if mime == "audio/mp4a-latm" {
                a_out
            } else {
                NO_TRACK
            };
            if *slot != NO_TRACK {
                AMediaExtractor_selectTrack(ex, i);
            }
        }

        let mut max_pts: i64 = 0;
        loop {
            let ti = AMediaExtractor_getSampleTrackIndex(ex);
            if ti < 0 {
                break;
            }
            let ti = ti as usize;
            let size = AMediaExtractor_readSampleData(ex, buf.as_mut_ptr(), buf.len());
            if size < 0 {
                break;
            }
            let pts = AMediaExtractor_getSampleTime(ex);
            if ti < map.len() && map[ti] != NO_TRACK && size > 0 {
                let mut info: AMediaCodecBufferInfo = std::mem::zeroed();
                info.offset = 0;
                info.size = size as i32;
                info.presentationTimeUs = pts + offset;
                info.flags = AMediaExtractor_getSampleFlags(ex);
                AMediaMuxer_writeSampleData(muxer, map[ti], buf.as_ptr(), &info);
                written += size as u64;
                if pts > max_pts {
                    max_pts = pts;
                }
            }
            if !AMediaExtractor_advance(ex) {
                break;
            }
        }

        AMediaExtractor_delete(ex);
        offset += max_pts + FILLER_US;
        merged += 1;
    }

    AMediaMuxer_stop(muxer);
    AMediaMuxer_delete(muxer);

    if merged == 0 {
        return Err("no readable batches".into());
    }
    Ok(written)
}
