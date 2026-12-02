//! Moov rebuilder for stashed `.part` segments (Pavise Stage 2).
//!
//! Background: segments are written by `AMediaMuxer`, which only writes the
//! `moov` box (the sample table) at `AMediaMuxer_stop`. If the process is
//! killed mid-segment, the file on disk is `ftyp` + `mdat` with encoded
//! samples and no sample table, so no player can open it. Since PR #2,
//! `run_camera` stashes such `.part` files older than 6h into `Recovered/`
//! (`util::stash_parts`) instead of deleting them, and `Seg` writes a
//! 20-byte-per-sample sidecar `.idx` (track `u32`, rebased pts `i64`, size
//! `u32`, flags `u32`, buffered) that `Seg::close` deletes on a clean close.
//!
//! This module rebuilds a playable `.mp4` from a stashed `.part` + its
//! `.idx`: it copies the `mdat` payload (de-interleaved: all video samples,
//! then all audio samples, so each track is a single chunk) and synthesises
//! a `moov` (`mvhd`/`tkhd`/`mdhd`/`hdlr`/`minf`/`stbl` with
//! `stts`/`stsz`/`stsc`/`stco`/`stss`) from the index.
//!
//! Safety policy (deliberate, do not "improve" silently):
//! * On success only: rename to `PAVISE_<stamp>_recovered.mp4`, then delete
//!   `.part` + `.idx`. On any failure the `.part` is left exactly where it
//!   was, with the reason logged. A file repair could not save is never
//!   deleted.
//! * A `.part` with no `.idx` (older release) cannot be repaired: kept, said so.
//! * A truncated tail sample (its recorded size runs past the end of `mdat`)
//!   is dropped, never padded or guessed.
//! * Audio/video pts drift is clamped to the track's own previous valid
//!   delta. Timestamps are never invented across tracks and the two tracks
//!   are never re-timed against each other.
//!
//! `.idx` format v1 (Stage 2; see `IdxHeader`):
//! * 64-byte fixed header, magic `PVIDX001`, version 1, then the codec
//!   config (`csd-0`/`csd-1` for H.264, audio `csd` for AAC) as a variable
//!   payload immediately after the header (`header_len` = 64 + csd bytes),
//!   then 20-byte records. The header is 64 bytes fixed *plus* the csd
//!   payload (never truncated: SPS/PPS sizes vary), so the record stream
//!   starts at `header_len`, not at a hardcoded offset.
//! * Old headerless indexes (pre-Stage-2) have no magic and are treated as
//!   unrepairable and kept.
//!
//! This module is `std`-only on purpose so its logic (and its tests) can run
//! on a host without the NDK. The only NDK-facing piece is
//! `write_idx_header`, called from `Seg::open`, which takes already-extracted
//! csd bytes.
//!
//! STATUS: host-compiled and unit-tested (`cargo test --lib repair`,
//! rustc 1.100.1); the `.idx` assumptions below were verified against the
//! real `Seg::write` at head 77c5178 (little-endian records, pts in
//! microseconds rebased to the segment start, raw MediaCodec flags with
//! keyframe = 1). Still device-unverified: the kill-engine test in
//! `repair-NOTES.md` (stash → relaunch → repaired clip plays, old
//! headerless indexes kept) must pass before this ships.

use std::fs::{self, File};
use std::io::{Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};

// ---------------------------------------------------------------------------
// Constants
// ---------------------------------------------------------------------------

/// Magic at the start of every Stage-2 `.idx` file.
pub const IDX_MAGIC: &[u8; 8] = b"PVIDX001";
/// `.idx` format version written by `Seg::open` (Stage 2).
pub const IDX_VERSION: u32 = 1;
/// Size of the fixed `.idx` header. The csd payload follows it; records
/// start at `header_len` (see `IdxHeader::header_len`).
pub const IDX_HEADER_LEN: usize = 64;
/// Size of one `.idx` sample record.
pub const IDX_RECORD_LEN: usize = 20;
/// Sentinel for "this track does not exist" in `IdxHeader`.
pub const NO_TRACK: u32 = u32::MAX;
/// Bit in the `.idx` record `flags` word marking a video keyframe
/// (sync sample). Verified against `rec.rs` `Seg::write` at head 77c5178:
/// it stores the raw MediaCodec flags, where `BUFFER_FLAG_KEY_FRAME` = 1.
pub const FLAG_KEYFRAME: u32 = 1;

/// Timescale used for every `mdhd` box: 1_000_000, i.e. durations are
/// microseconds, exactly the unit of the rebased pts in the `.idx`.
/// Using us directly means no rounding when converting pts deltas.
pub const MDHD_TIMESCALE: u32 = 1_000_000;
/// Timescale used for `mvhd` / `tkhd` durations (milliseconds).
pub const MVHD_TIMESCALE: u32 = 1000;

/// A per-track pts delta larger than this is treated as a glitch / drift
/// spike and clamped to the previous valid delta, never trusted.
pub const MAX_VIDEO_DELTA_US: i64 = 10_000_000; // 10 s between video frames
pub const MAX_AUDIO_DELTA_US: i64 = 1_000_000; // 1 s between audio frames

// ---------------------------------------------------------------------------
// Errors / outcomes
// ---------------------------------------------------------------------------

#[derive(Debug)]
pub enum RepairError {
    /// An I/O error (disk, permissions, …). The `.part` is kept.
    Io(std::io::Error),
    /// The file is intact but cannot be repaired by design (old index with
    /// no magic, file already has a `moov`, …). The `.part` is kept.
    Unrepairable(String),
    /// The file/index is structurally broken (truncated header, unknown
    /// track id, …). The `.part` is kept.
    Corrupt(String),
}

impl From<std::io::Error> for RepairError {
    fn from(e: std::io::Error) -> Self {
        RepairError::Io(e)
    }
}

impl std::fmt::Display for RepairError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            RepairError::Io(e) => write!(f, "I/O error: {}", e),
            RepairError::Unrepairable(s) => write!(f, "unrepairable: {}", s),
            RepairError::Corrupt(s) => write!(f, "corrupt: {}", s),
        }
    }
}

impl std::error::Error for RepairError {}

/// Outcome of attempting one stashed segment. Nothing is deleted unless the
/// outcome is `Repaired`.
#[derive(Debug)]
pub enum RepairOutcome {
    Repaired { out_name: String },
    /// Kept by design (e.g. no `.idx`, old headerless index). Not an error.
    Kept { reason: String },
    /// Attempted and failed (corrupt input, I/O error, …). File left in place.
    Failed { reason: String },
}

/// Summary of one `repair_recovered` sweep, for logging and for
/// `Stats.recovered_parts` / `nativeStatus`.
#[derive(Debug, Default)]
pub struct RepairReport {
    pub attempted: usize,
    pub repaired: usize,
    /// (file name, reason) for files deliberately kept.
    pub kept: Vec<(String, String)>,
    /// (file name, reason) for files that failed to repair.
    pub failed: Vec<(String, String)>,
    /// Human-readable log lines, e.g. `repaired <name>`. The caller logs
    /// these through the project's logger.
    pub log: Vec<String>,
}

impl RepairReport {
    pub fn log_lines(&self) -> &[String] {
        &self.log
    }
}

// ---------------------------------------------------------------------------
// `.idx` header + records
// ---------------------------------------------------------------------------

/// The 64-byte fixed `.idx` header (all integers little-endian, matching the
/// 20-byte records, which are also little-endian — verified against
/// `Seg::write` at head 77c5178).
///
/// Layout (offsets in bytes):
/// ```text
///  0..8   magic "PVIDX001"
///  8..12  version u32 (= 1)
/// 12..16  header_len u32 (= 64 + csd0_len + csd1_len + audio_csd_len)
/// 16..20  csd0_len u32  (H.264 SPS, raw NAL, start code stripped if present)
/// 20..24  csd1_len u32  (H.264 PPS)
/// 24..28  audio_csd_len u32 (AAC AudioSpecificConfig, usually 2 bytes)
/// 28..32  video_track u32 (AMediaMuxer track index, or NO_TRACK)
/// 32..36  audio_track u32 (AMediaMuxer track index, or NO_TRACK)
/// 36..40  audio_sample_rate u32 (Hz, 0 if no audio)
/// 40..44  audio_channels u32 (0 if no audio)
/// 44..48  video_width u32 (px, 0 if no video)
/// 48..52  video_height u32 (px, 0 if no video)
/// 52..64  reserved [u8; 12], zero
/// ```
/// Followed immediately by `csd0`, then `csd1`, then `audio_csd`, then the
/// 20-byte records. `header_len` is the offset of the first record.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct IdxHeader {
    pub version: u32,
    pub header_len: u32,
    pub csd0_len: u32,
    pub csd1_len: u32,
    pub audio_csd_len: u32,
    pub video_track: u32,
    pub audio_track: u32,
    pub audio_sample_rate: u32,
    pub audio_channels: u32,
    pub video_width: u32,
    pub video_height: u32,
}

impl IdxHeader {
    /// Build a header for a new segment. `header_len` is filled in by
    /// `write_idx_header` once the csd lengths are known.
    pub fn new(
        video_track: u32,
        audio_track: u32,
        video_width: u32,
        video_height: u32,
        audio_sample_rate: u32,
        audio_channels: u32,
    ) -> Self {
        IdxHeader {
            version: IDX_VERSION,
            header_len: 0,
            csd0_len: 0,
            csd1_len: 0,
            audio_csd_len: 0,
            video_track,
            audio_track,
            audio_sample_rate,
            audio_channels,
            video_width,
            video_height,
        }
    }

    pub fn to_bytes(&self) -> [u8; IDX_HEADER_LEN] {
        let mut b = [0u8; IDX_HEADER_LEN];
        b[0..8].copy_from_slice(IDX_MAGIC);
        b[8..12].copy_from_slice(&self.version.to_le_bytes());
        b[12..16].copy_from_slice(&self.header_len.to_le_bytes());
        b[16..20].copy_from_slice(&self.csd0_len.to_le_bytes());
        b[20..24].copy_from_slice(&self.csd1_len.to_le_bytes());
        b[24..28].copy_from_slice(&self.audio_csd_len.to_le_bytes());
        b[28..32].copy_from_slice(&self.video_track.to_le_bytes());
        b[32..36].copy_from_slice(&self.audio_track.to_le_bytes());
        b[36..40].copy_from_slice(&self.audio_sample_rate.to_le_bytes());
        b[40..44].copy_from_slice(&self.audio_channels.to_le_bytes());
        b[44..48].copy_from_slice(&self.video_width.to_le_bytes());
        b[48..52].copy_from_slice(&self.video_height.to_le_bytes());
        // 52..64 reserved, zero.
        b
    }

    pub fn parse(buf: &[u8]) -> Result<Self, RepairError> {
        if buf.len() < IDX_HEADER_LEN {
            return Err(RepairError::Corrupt(format!(
                "index header truncated: {} bytes, need {}",
                buf.len(),
                IDX_HEADER_LEN
            )));
        }
        if &buf[0..8] != IDX_MAGIC {
            return Err(RepairError::Unrepairable(
                "index has no PVIDX001 magic — written by an older release; kept".into(),
            ));
        }
        let version = u32::from_le_bytes(buf[8..12].try_into().unwrap());
        if version != IDX_VERSION {
            return Err(RepairError::Unrepairable(format!(
                "unsupported index version {} (want {}) — kept",
                version, IDX_VERSION
            )));
        }
        let header_len = u32::from_le_bytes(buf[12..16].try_into().unwrap());
        if header_len < IDX_HEADER_LEN as u32 {
            return Err(RepairError::Corrupt(format!(
                "index header_len {} is smaller than the fixed header {}",
                header_len, IDX_HEADER_LEN
            )));
        }
        Ok(IdxHeader {
            version,
            header_len,
            csd0_len: u32::from_le_bytes(buf[16..20].try_into().unwrap()),
            csd1_len: u32::from_le_bytes(buf[20..24].try_into().unwrap()),
            audio_csd_len: u32::from_le_bytes(buf[24..28].try_into().unwrap()),
            video_track: u32::from_le_bytes(buf[28..32].try_into().unwrap()),
            audio_track: u32::from_le_bytes(buf[32..36].try_into().unwrap()),
            audio_sample_rate: u32::from_le_bytes(buf[36..40].try_into().unwrap()),
            audio_channels: u32::from_le_bytes(buf[40..44].try_into().unwrap()),
            video_width: u32::from_le_bytes(buf[44..48].try_into().unwrap()),
            video_height: u32::from_le_bytes(buf[48..52].try_into().unwrap()),
        })
    }
}

/// Write the Stage-2 `.idx` header + csd payload to a freshly created `.idx`
/// file. Called from `Seg::open`, before the first sample record is written
/// (the file cursor is left at the first record, i.e. at `header_len`).
/// `csd0`/`csd1` are the H.264 SPS/PPS from `vfmt` (`csd-0`/`csd-1`) and
/// `audio_csd` is the AAC AudioSpecificConfig from `afmt` (`csd-0`);
/// any of them may be empty if that track/format has none, in which case
/// repair of that track may fail later (see `build_moov`) rather than
/// silently writing a broken file.
pub fn write_idx_header(
    file: &mut File,
    header: &IdxHeader,
    csd0: &[u8],
    csd1: &[u8],
    audio_csd: &[u8],
) -> std::io::Result<()> {
    let mut h = header.clone();
    h.csd0_len = csd0.len() as u32;
    h.csd1_len = csd1.len() as u32;
    h.audio_csd_len = audio_csd.len() as u32;
    h.header_len = (IDX_HEADER_LEN + csd0.len() + csd1.len() + audio_csd.len()) as u32;
    file.write_all(&h.to_bytes())?;
    file.write_all(csd0)?;
    file.write_all(csd1)?;
    file.write_all(audio_csd)?;
    Ok(())
}

/// One 20-byte `.idx` sample record (little-endian — VERIFY, see `IdxHeader`).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct IdxRecord {
    /// AMediaMuxer track index, as passed to `Seg::write`.
    pub track: u32,
    /// Rebased presentation timestamp, in microseconds (verified against
    /// `rec.rs` rebasing: MediaCodec pts are us, rebased to the segment
    /// start by `Seg::write`).
    pub pts: i64,
    /// Encoded sample size in bytes, as written into `mdat`.
    pub size: u32,
    /// Flags word; bit 0 (`FLAG_KEYFRAME`) marks a video keyframe.
    pub flags: u32,
}

impl IdxRecord {
    fn parse(buf: &[u8]) -> IdxRecord {
        IdxRecord {
            track: u32::from_le_bytes(buf[0..4].try_into().unwrap()),
            pts: i64::from_le_bytes(buf[4..12].try_into().unwrap()),
            size: u32::from_le_bytes(buf[12..16].try_into().unwrap()),
            flags: u32::from_le_bytes(buf[16..20].try_into().unwrap()),
        }
    }
}

/// A fully parsed `.idx` file.
pub struct IdxFile {
    pub header: IdxHeader,
    pub csd0: Vec<u8>,
    pub csd1: Vec<u8>,
    pub audio_csd: Vec<u8>,
    pub records: Vec<IdxRecord>,
    /// Bytes left over after the last whole 20-byte record (torn write from
    /// the killed process). Dropped, never interpreted as a sample.
    pub torn_record_bytes: usize,
}

pub fn read_idx(path: &Path) -> Result<IdxFile, RepairError> {
    let bytes = fs::read(path)?;
    if bytes.len() < 8 || &bytes[0..8] != IDX_MAGIC {
        // Covers both old headerless indexes (first bytes are a record, not
        // the magic) and empty/garbage files: unrepairable, keep the .part.
        return Err(RepairError::Unrepairable(
            "index has no PVIDX001 magic — written by an older release; kept".into(),
        ));
    }
    let header = IdxHeader::parse(&bytes)?;
    let header_len = header.header_len as usize;
    if bytes.len() < header_len {
        return Err(RepairError::Corrupt(format!(
            "index truncated inside header/csd: {} bytes, header_len {}",
            bytes.len(),
            header_len
        )));
    }
    let csd_end = IDX_HEADER_LEN
        + header.csd0_len as usize
        + header.csd1_len as usize
        + header.audio_csd_len as usize;
    if csd_end != header_len {
        return Err(RepairError::Corrupt(format!(
            "index header_len {} does not match csd lengths (csd end {})",
            header_len, csd_end
        )));
    }
    let csd0 = bytes[IDX_HEADER_LEN..IDX_HEADER_LEN + header.csd0_len as usize].to_vec();
    let csd1 = bytes[IDX_HEADER_LEN + header.csd0_len as usize
        ..IDX_HEADER_LEN + header.csd0_len as usize + header.csd1_len as usize]
        .to_vec();
    let audio_csd = bytes[IDX_HEADER_LEN + header.csd0_len as usize + header.csd1_len as usize
        ..csd_end]
        .to_vec();
    let rec_bytes = &bytes[header_len..];
    let n = rec_bytes.len() / IDX_RECORD_LEN;
    let torn_record_bytes = rec_bytes.len() % IDX_RECORD_LEN;
    let mut records = Vec::with_capacity(n);
    for i in 0..n {
        records.push(IdxRecord::parse(
            &rec_bytes[i * IDX_RECORD_LEN..(i + 1) * IDX_RECORD_LEN],
        ));
    }
    Ok(IdxFile {
        header,
        csd0,
        csd1,
        audio_csd,
        records,
        torn_record_bytes,
    })
}

// ---------------------------------------------------------------------------
// `.part` (ftyp + mdat) parsing
// ---------------------------------------------------------------------------

/// What we need from a killed `.part`: the `ftyp` bytes (copied verbatim
/// into the repaired file) and the location of the `mdat` payload.
pub struct PartInfo {
    pub ftyp: Vec<u8>,
    pub mdat_payload_offset: u64,
    pub mdat_payload_len: u64,
    pub file_len: u64,
}

/// Read one box header at `offset`. Returns
/// `(box_type, header_len, box_total_len_or_EOF)`.
/// Handles 32-bit sizes, `size == 1` largesize, and `size == 0` (to EOF),
/// because AMediaMuxer's exact box sizing must not be assumed — VERIFY the
/// real layout from `rec.rs` / a captured `.part` (see NOTES).
fn read_box_header(
    file: &mut File,
    offset: u64,
    file_len: u64,
) -> Result<([u8; 4], u64, u64), RepairError> {
    let mut hdr = [0u8; 8];
    file.seek(SeekFrom::Start(offset))?;
    file.read_exact(&mut hdr)?;
    let mut size = u32::from_be_bytes(hdr[0..4].try_into().unwrap()) as u64;
    let typ: [u8; 4] = hdr[4..8].try_into().unwrap();
    let mut header_len: u64 = 8;
    if size == 1 {
        let mut ext = [0u8; 8];
        file.read_exact(&mut ext)?;
        size = u64::from_be_bytes(ext);
        header_len = 16;
    } else if size == 0 {
        size = file_len - offset; // box runs to end of file
    }
    if size < header_len {
        return Err(RepairError::Corrupt(format!(
            "box {:?} at {} has impossible size {}",
            std::str::from_utf8(&typ).unwrap_or("????"),
            offset,
            size
        )));
    }
    Ok((typ, header_len, size))
}

pub fn parse_part(path: &Path) -> Result<PartInfo, RepairError> {
    let mut file = File::open(path)?;
    let file_len = file.metadata()?.len();
    if file_len < 8 {
        return Err(RepairError::Corrupt(format!(
            ".part is only {} bytes — no boxes at all",
            file_len
        )));
    }
    let mut ftyp: Option<Vec<u8>> = None;
    let mut mdat: Option<(u64, u64)> = None;
    let mut offset: u64 = 0;
    while offset + 8 <= file_len {
        let (typ, header_len, size) = read_box_header(&mut file, offset, file_len)?;
        // A file killed mid-write can claim more bytes than are on disk:
        // the muxer wrote the box header, then died before the payload.
        // That is the normal shape of an interrupted segment, not proof
        // the file is garbage — clamp the mdat to what actually exists
        // and stop the walk there (nothing after a torn mdat is
        // trustworthy). Any other torn box just ends the walk; the
        // "no mdat" check below then decides the file's fate.
        if size > file_len - offset {
            if &typ == b"mdat" {
                mdat = Some((offset + header_len, file_len - (offset + header_len)));
            }
            break;
        }
        let payload_start = offset + header_len;
        let payload_len = size - header_len;
        match &typ {
            b"ftyp" => {
                if payload_len > 1_048_576 {
                    return Err(RepairError::Corrupt("ftyp box implausibly large".into()));
                }
                let mut buf = vec![0u8; size as usize];
                file.seek(SeekFrom::Start(offset))?;
                file.read_exact(&mut buf)?;
                ftyp = Some(buf);
            }
            b"mdat" => {
                if mdat.is_some() {
                    // AMediaMuxer writes a single mdat; a second one means
                    // the file is not what we think it is. Keep it, do not guess.
                    return Err(RepairError::Corrupt(
                        "multiple mdat boxes — unexpected layout, kept".into(),
                    ));
                }
                mdat = Some((payload_start, payload_len));
            }
            b"moov" => {
                // A complete file should never be stashed, but if it is,
                // there is nothing to rebuild: keep it, do not rewrite it.
                return Err(RepairError::Unrepairable(
                    "file already contains a moov box — nothing to repair; kept".into(),
                ));
            }
            _ => { /* free / wide / unknown: skip over it */ }
        }
        if size == 0 {
            break;
        }
        offset += size;
        if offset > file_len {
            return Err(RepairError::Corrupt(
                "box size runs past end of file".into(),
            ));
        }
    }
    let (mdat_payload_offset, mdat_payload_len) = match mdat {
        Some(m) => m,
        None => {
            return Err(RepairError::Corrupt(
                "no mdat box found in .part".into(),
            ))
        }
    };
    // Synthesise a minimal ftyp only if the killed file somehow has none;
    // normally AMediaMuxer always writes one first.
    let ftyp = ftyp.unwrap_or_else(|| {
        let mut payload = Vec::new();
        payload.extend_from_slice(b"isom");
        payload.extend_from_slice(&512u32.to_be_bytes());
        payload.extend_from_slice(b"isomiso2avc1mp41");
        box_bytes(b"ftyp", &payload)
    });
    Ok(PartInfo {
        ftyp,
        mdat_payload_offset,
        mdat_payload_len,
        file_len,
    })
}

// ---------------------------------------------------------------------------
// Sample tables / durations
// ---------------------------------------------------------------------------

/// One sample while rebuilding: an `.idx` record plus where its bytes live
/// in the source `mdat` payload.
#[derive(Debug, Clone)]
struct Sample {
    pts: i64,
    size: u32,
    flags: u32,
    /// Byte offset of this sample inside the source `mdat` payload.
    file_offset: u64,
    /// Duration in us (== mdhd ticks), filled in by `compute_durations`.
    duration_us: u32,
}

/// Per-track table that feeds both the `moov` builder and the `mdat` copy.
struct TrackTable {
    track_id: u32, // MP4 track id (muxer index + 1)
    is_video: bool,
    width: u32,
    height: u32,
    sample_rate: u32,
    channels: u32,
    csd0: Vec<u8>,
    csd1: Vec<u8>,
    audio_csd: Vec<u8>,
    samples: Vec<Sample>, // in pts order == copy order == stbl order
    /// Absolute file offset of this track's first byte in the NEW mdat.
    chunk_offset: u64,
    duration_us: u64, // sum of sample durations
}

/// Durations from rebased pts, per track, with clamping and no invention:
/// * delta to the next sample in the same track, when it is sane
///   (0 < delta <= MAX_*_DELTA_US); otherwise the track's previous valid
///   delta (median of valid deltas for the first sample / single-sample
///   track, else a nominal frame duration). Audio and video are computed
///   independently — drift between them is preserved, not "fixed".
/// * The last sample gets the previous valid delta: its true duration is
///   unknowable from a killed segment, and the previous delta is the least
///   invented value available.
fn compute_durations(samples: &mut [Sample], is_video: bool, sample_rate: u32) {
    if samples.is_empty() {
        return;
    }
    let max_delta = if is_video {
        MAX_VIDEO_DELTA_US
    } else {
        MAX_AUDIO_DELTA_US
    };
    let nominal: i64 = if is_video {
        40_000 // 25 fps fallback; only used if the track has no valid delta at all
    } else if sample_rate > 0 {
        1_000_000 * 1024 / sample_rate as i64 // one AAC frame
    } else {
        21_333
    };
    let mut valid: Vec<i64> = Vec::new();
    for w in samples.windows(2) {
        let d = w[1].pts - w[0].pts;
        if d > 0 && d <= max_delta {
            valid.push(d);
        }
    }
    valid.sort_unstable();
    let fallback: i64 = valid.get(valid.len() / 2).copied().unwrap_or(nominal);
    let mut prev: i64 = fallback;
    for i in 0..samples.len() {
        let d = if i + 1 < samples.len() {
            let delta = samples[i + 1].pts - samples[i].pts;
            if delta > 0 && delta <= max_delta {
                prev = delta;
                delta
            } else {
                prev // clamp: reuse previous valid delta
            }
        } else {
            prev // last sample: previous valid delta
        };
        samples[i].duration_us = d as u32;
    }
}

// ---------------------------------------------------------------------------
// MP4 box writers (all integers big-endian, per ISO BMFF)
// ---------------------------------------------------------------------------

fn be16(v: u16) -> [u8; 2] {
    v.to_be_bytes()
}
fn be32(v: u32) -> [u8; 4] {
    v.to_be_bytes()
}
fn be64(v: u64) -> [u8; 8] {
    v.to_be_bytes()
}

/// A plain box: 32-bit size + type + payload.
fn box_bytes(typ: &[u8; 4], payload: &[u8]) -> Vec<u8> {
    let mut v = Vec::with_capacity(8 + payload.len());
    v.extend_from_slice(&be32((8 + payload.len()) as u32));
    v.extend_from_slice(typ);
    v.extend_from_slice(payload);
    v
}

/// A "full" box: size + type + version (1 byte) + flags (3 bytes) + payload.
fn full_box(typ: &[u8; 4], version: u8, flags: u32, payload: &[u8]) -> Vec<u8> {
    let mut p = Vec::with_capacity(4 + payload.len());
    p.push(version);
    p.push(((flags >> 16) & 0xFF) as u8);
    p.push(((flags >> 8) & 0xFF) as u8);
    p.push((flags & 0xFF) as u8);
    p.extend_from_slice(payload);
    box_bytes(typ, &p)
}

fn unity_matrix() -> Vec<u8> {
    let mut v = Vec::new();
    for x in [0x0001_0000u32, 0, 0, 0, 0x0001_0000, 0, 0, 0, 0x4000_0000] {
        v.extend_from_slice(&be32(x));
    }
    v
}

/// Strip an Annex-B start code (00 00 00 01 or 00 00 01) if present.
/// `MediaFormat` csd buffers normally hold the raw NAL without one; be
/// liberal here so either form works.
fn strip_start_code(nal: &[u8]) -> &[u8] {
    if nal.len() >= 4 && nal[0..4] == [0, 0, 0, 1] {
        &nal[4..]
    } else if nal.len() >= 3 && nal[0..3] == [0, 0, 1] {
        &nal[3..]
    } else {
        nal
    }
}

/// AVCDecoderConfigurationRecord (`avcC`) from SPS (`csd-0`) + PPS (`csd-1`).
/// `sps[1..4]` are profile / compatibility / level, straight from the SPS.
fn build_avcc(sps_raw: &[u8], pps_raw: &[u8]) -> Result<Vec<u8>, RepairError> {
    let sps = strip_start_code(sps_raw);
    let pps = strip_start_code(pps_raw);
    if sps.len() < 4 {
        return Err(RepairError::Corrupt(format!(
            "SPS (csd-0) too short to build avcC: {} bytes",
            sps.len()
        )));
    }
    if pps.is_empty() {
        return Err(RepairError::Corrupt(
            "PPS (csd-1) missing — cannot build avcC".into(),
        ));
    }
    let mut p = Vec::new();
    p.push(1); // configurationVersion
    p.push(sps[1]); // AVCProfileIndication
    p.push(sps[2]); // profile_compatibility
    p.push(sps[3]); // AVCLevelIndication
    p.push(0xFF); // reserved (6 bits) + lengthSizeMinusOne = 3 (4-byte NAL lengths)
    p.push(0xE1); // reserved (3 bits) + numOfSequenceParameterSets = 1
    p.extend_from_slice(&be16(sps.len() as u16));
    p.extend_from_slice(sps);
    p.push(1); // numOfPictureParameterSets
    p.extend_from_slice(&be16(pps.len() as u16));
    p.extend_from_slice(pps);
    Ok(box_bytes(b"avcC", &p))
}

/// 4-byte MP4 descriptor length: 28-bit base-128, big-endian, continuation
/// bit set on all but the last byte.
fn descr_len(len: usize) -> [u8; 4] {
    [
        (((len >> 21) & 0x7F) as u8) | 0x80,
        (((len >> 14) & 0x7F) as u8) | 0x80,
        (((len >> 7) & 0x7F) as u8) | 0x80,
        (len & 0x7F) as u8,
    ]
}

fn descr(tag: u8, payload: &[u8]) -> Vec<u8> {
    let mut v = vec![tag];
    v.extend_from_slice(&descr_len(payload.len()));
    v.extend_from_slice(payload);
    v
}

const SAMPLING_FREQ_TABLE: [u32; 12] = [
    96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000,
];

/// Build an AAC AudioSpecificConfig from sample rate + channels (used only
/// when the `.idx` header has no audio csd; the values themselves were
/// recorded at segment open, so this derives, not invents, the config).
fn asc_from_rate_channels(sample_rate: u32, channels: u32) -> Result<Vec<u8>, RepairError> {
    if channels == 0 || channels > 7 {
        return Err(RepairError::Corrupt(format!(
            "cannot build AAC config: channel count {}",
            channels
        )));
    }
    if let Some(idx) = SAMPLING_FREQ_TABLE.iter().position(|&r| r == sample_rate) {
        let v: u16 = (2 << 11) | ((idx as u16) << 7) | ((channels as u16) << 3);
        return Ok(v.to_be_bytes().to_vec());
    }
    // Sampling-frequency escape (index 15) + explicit 24-bit rate.
    // 5 (object) + 4 (index) + 4 (channels) + 24 (rate) + 3 (GASpecific) bits.
    let bits: u64 = (((2u64 << 11) | (15u64 << 7) | ((channels as u64) << 3)) << 27)
        | ((sample_rate as u64) << 3);
    Ok(bits.to_be_bytes()[2..8].to_vec())
}

/// `esds` box for the audio track. Prefers the recorded audio csd from the
/// `.idx` header; falls back to deriving the ASC from rate/channels.
fn build_esds(
    audio_csd: &[u8],
    sample_rate: u32,
    channels: u32,
) -> Result<Vec<u8>, RepairError> {
    let asc: Vec<u8> = if audio_csd.is_empty() {
        asc_from_rate_channels(sample_rate, channels)?
    } else {
        strip_start_code(audio_csd).to_vec()
    };
    let dec_specific = descr(0x05, &asc);
    let mut dec_config = Vec::new();
    dec_config.push(0x40); // objectTypeIndication: AAC
    dec_config.push(0x15); // streamType audio (5<<2) | upstream 0 | reserved 1
    dec_config.extend_from_slice(&[0, 0, 0]); // bufferSizeDB
    dec_config.extend_from_slice(&be32(0)); // maxBitrate (unknown)
    dec_config.extend_from_slice(&be32(0)); // avgBitrate (unknown)
    dec_config.extend_from_slice(&dec_specific);
    let dec_config = descr(0x04, &dec_config);
    let sl_config = descr(0x06, &[0x02]); // predefined SLConfig
    let mut es = Vec::new();
    es.extend_from_slice(&be16(2)); // ES_ID
    es.push(0); // flags
    es.extend_from_slice(&dec_config);
    es.extend_from_slice(&sl_config);
    let es = descr(0x03, &es);
    Ok(full_box(b"esds", 0, 0, &es))
}

/// Run-length encode a duration list for `stts`: (sample_count, delta) runs.
fn stts_entries(durations: &[u32]) -> Vec<(u32, u32)> {
    let mut runs: Vec<(u32, u32)> = Vec::new();
    for &d in durations {
        if let Some(last) = runs.last_mut() {
            if last.1 == d {
                last.0 += 1;
                continue;
            }
        }
        runs.push((1, d));
    }
    runs
}

fn build_stbl(t: &TrackTable) -> Result<Vec<u8>, RepairError> {
    // --- stsd ---
    let sample_entry: Vec<u8> = if t.is_video {
        let avcc = build_avcc(&t.csd0, &t.csd1)?;
        let mut p = Vec::new();
        p.extend_from_slice(&[0u8; 6]); // reserved
        p.extend_from_slice(&be16(1)); // data_reference_index
        p.extend_from_slice(&[0u8; 16]); // pre_defined / reserved
        p.extend_from_slice(&be16(t.width as u16));
        p.extend_from_slice(&be16(t.height as u16));
        p.extend_from_slice(&be32(0x0048_0000)); // horizresolution 72 dpi
        p.extend_from_slice(&be32(0x0048_0000)); // vertresolution 72 dpi
        p.extend_from_slice(&be32(0)); // reserved
        p.extend_from_slice(&be16(1)); // frame_count
        p.extend_from_slice(&[0u8; 32]); // compressorname
        p.extend_from_slice(&be16(0x0018)); // depth
        p.extend_from_slice(&be16(0xFFFF)); // pre_defined (-1)
        p.extend_from_slice(&avcc);
        box_bytes(b"avc1", &p)
    } else {
        if t.sample_rate == 0 || t.channels == 0 {
            return Err(RepairError::Corrupt(
                "audio track has no sample rate / channel count in the index header".into(),
            ));
        }
        let esds = build_esds(&t.audio_csd, t.sample_rate, t.channels)?;
        let mut p = Vec::new();
        p.extend_from_slice(&[0u8; 6]); // reserved
        p.extend_from_slice(&be16(1)); // data_reference_index
        p.extend_from_slice(&[0u8; 8]); // reserved
        p.extend_from_slice(&be16(t.channels as u16));
        p.extend_from_slice(&be16(16)); // samplesize
        p.extend_from_slice(&be16(0)); // pre_defined
        p.extend_from_slice(&be16(0)); // reserved
        p.extend_from_slice(&be32(t.sample_rate << 16)); // samplerate 16.16
        p.extend_from_slice(&esds);
        box_bytes(b"mp4a", &p)
    };
    let mut stsd_payload = Vec::new();
    stsd_payload.extend_from_slice(&be32(1)); // entry_count
    stsd_payload.extend_from_slice(&sample_entry);
    let stsd = full_box(b"stsd", 0, 0, &stsd_payload);

    // --- stts ---
    let durations: Vec<u32> = t.samples.iter().map(|s| s.duration_us).collect();
    let mut stts_payload = Vec::new();
    let runs = stts_entries(&durations);
    stts_payload.extend_from_slice(&be32(runs.len() as u32));
    for (count, delta) in runs {
        stts_payload.extend_from_slice(&be32(count));
        stts_payload.extend_from_slice(&be32(delta));
    }
    let stts = full_box(b"stts", 0, 0, &stts_payload);

    // --- stsc: one chunk holding all of this track's samples ---
    let mut stsc_payload = Vec::new();
    stsc_payload.extend_from_slice(&be32(1)); // entry_count
    stsc_payload.extend_from_slice(&be32(1)); // first_chunk
    stsc_payload.extend_from_slice(&be32(t.samples.len() as u32)); // samples_per_chunk
    stsc_payload.extend_from_slice(&be32(1)); // sample_description_index
    let stsc = full_box(b"stsc", 0, 0, &stsc_payload);

    // --- stsz ---
    let mut stsz_payload = Vec::new();
    stsz_payload.extend_from_slice(&be32(0)); // sample_size (0 = sizes follow)
    stsz_payload.extend_from_slice(&be32(t.samples.len() as u32));
    for s in &t.samples {
        stsz_payload.extend_from_slice(&be32(s.size));
    }
    let stsz = full_box(b"stsz", 0, 0, &stsz_payload);

    // --- stco / co64: 32-bit unless the file is > 4 GiB ---
    let chunk_box = if t.chunk_offset > u32::MAX as u64 {
        let mut p = Vec::new();
        p.extend_from_slice(&be32(1));
        p.extend_from_slice(&be64(t.chunk_offset));
        full_box(b"co64", 0, 0, &p)
    } else {
        let mut p = Vec::new();
        p.extend_from_slice(&be32(1));
        p.extend_from_slice(&be32(t.chunk_offset as u32));
        full_box(b"stco", 0, 0, &p)
    };

    // --- stss (video only, only when keyframes were actually flagged) ---
    let mut stss_box: Vec<u8> = Vec::new();
    if t.is_video {
        let syncs: Vec<u32> = t
            .samples
            .iter()
            .enumerate()
            .filter(|(_, s)| s.flags & FLAG_KEYFRAME != 0)
            .map(|(i, _)| (i + 1) as u32) // 1-based sample numbers
            .collect();
        if !syncs.is_empty() {
            let mut p = Vec::new();
            p.extend_from_slice(&be32(syncs.len() as u32));
            for n in syncs {
                p.extend_from_slice(&be32(n));
            }
            stss_box = full_box(b"stss", 0, 0, &p);
        }
        // No flagged keyframes at all: omit stss rather than guessing.
    }

    let mut stbl_payload = Vec::new();
    stbl_payload.extend_from_slice(&stsd);
    stbl_payload.extend_from_slice(&stts);
    stbl_payload.extend_from_slice(&stsc);
    stbl_payload.extend_from_slice(&stsz);
    stbl_payload.extend_from_slice(&chunk_box);
    stbl_payload.extend_from_slice(&stss_box);
    Ok(box_bytes(b"stbl", &stbl_payload))
}

fn build_trak(t: &TrackTable) -> Result<Vec<u8>, RepairError> {
    // tkhd duration is this track's own duration, in the mvhd timescale (ms).
    let tkhd_duration_ms = t.duration_us / 1000;
    // tkhd
    let mut tkhd_payload = Vec::new();
    tkhd_payload.extend_from_slice(&be32(0)); // creation_time
    tkhd_payload.extend_from_slice(&be32(0)); // modification_time
    tkhd_payload.extend_from_slice(&be32(t.track_id));
    tkhd_payload.extend_from_slice(&be32(0)); // reserved
    tkhd_payload.extend_from_slice(&be32(u32::try_from(tkhd_duration_ms).unwrap_or(u32::MAX)));
    tkhd_payload.extend_from_slice(&[0u8; 8]); // reserved
    tkhd_payload.extend_from_slice(&be16(0)); // layer
    tkhd_payload.extend_from_slice(&be16(0)); // alternate_group
    tkhd_payload.extend_from_slice(&be16(if t.is_video { 0 } else { 0x0100 })); // volume
    tkhd_payload.extend_from_slice(&be16(0)); // reserved
    tkhd_payload.extend_from_slice(&unity_matrix());
    if t.is_video {
        tkhd_payload.extend_from_slice(&be32(t.width << 16));
        tkhd_payload.extend_from_slice(&be32(t.height << 16));
    } else {
        tkhd_payload.extend_from_slice(&be32(0));
        tkhd_payload.extend_from_slice(&be32(0));
    }
    let tkhd = full_box(b"tkhd", 0, 0x0000_07, &tkhd_payload); // enabled | in_movie | in_preview

    // mdhd
    let mut mdhd_payload = Vec::new();
    mdhd_payload.extend_from_slice(&be32(0)); // creation_time
    mdhd_payload.extend_from_slice(&be32(0)); // modification_time
    mdhd_payload.extend_from_slice(&be32(MDHD_TIMESCALE));
    mdhd_payload.extend_from_slice(&be32(u32::try_from(t.duration_us).unwrap_or(u32::MAX)));
    mdhd_payload.extend_from_slice(&be16(0x55C4)); // language "und"
    mdhd_payload.extend_from_slice(&be16(0)); // pre_defined
    let mdhd = full_box(b"mdhd", 0, 0, &mdhd_payload);

    // hdlr
    let (handler, name): (&[u8; 4], &[u8]) = if t.is_video {
        (b"vide", b"VideoHandler\0")
    } else {
        (b"soun", b"SoundHandler\0")
    };
    let mut hdlr_payload = Vec::new();
    hdlr_payload.extend_from_slice(&be32(0)); // pre_defined
    hdlr_payload.extend_from_slice(handler);
    hdlr_payload.extend_from_slice(&[0u8; 12]); // reserved
    hdlr_payload.extend_from_slice(name);
    let hdlr = full_box(b"hdlr", 0, 0, &hdlr_payload);

    // minf
    let media_header: Vec<u8> = if t.is_video {
        let mut p = Vec::new();
        p.extend_from_slice(&be16(0)); // graphicsmode
        p.extend_from_slice(&be16(0)); // opcolor x3
        p.extend_from_slice(&be16(0));
        p.extend_from_slice(&be16(0));
        full_box(b"vmhd", 0, 1, &p)
    } else {
        let mut p = Vec::new();
        p.extend_from_slice(&be16(0)); // balance
        p.extend_from_slice(&be16(0)); // reserved
        full_box(b"smhd", 0, 0, &p)
    };
    let url_box = full_box(b"url ", 0, 1, &[]);
    let mut dref_payload = Vec::new();
    dref_payload.extend_from_slice(&be32(1)); // entry_count
    dref_payload.extend_from_slice(&url_box);
    let dref = full_box(b"dref", 0, 0, &dref_payload);
    let dinf = box_bytes(b"dinf", &dref);
    let stbl = build_stbl(t)?;
    let mut minf_payload = Vec::new();
    minf_payload.extend_from_slice(&media_header);
    minf_payload.extend_from_slice(&dinf);
    minf_payload.extend_from_slice(&stbl);
    let minf = box_bytes(b"minf", &minf_payload);

    let mut mdia_payload = Vec::new();
    mdia_payload.extend_from_slice(&mdhd);
    mdia_payload.extend_from_slice(&hdlr);
    mdia_payload.extend_from_slice(&minf);
    let mdia = box_bytes(b"mdia", &mdia_payload);

    let mut trak_payload = Vec::new();
    trak_payload.extend_from_slice(&tkhd);
    trak_payload.extend_from_slice(&mdia);
    Ok(box_bytes(b"trak", &trak_payload))
}

fn build_moov(tracks: &[TrackTable]) -> Result<Vec<u8>, RepairError> {
    let mvhd_duration_ms = tracks
        .iter()
        .map(|t| t.duration_us / 1000)
        .max()
        .unwrap_or(0);
    let mut mvhd_payload = Vec::new();
    mvhd_payload.extend_from_slice(&be32(0)); // creation_time
    mvhd_payload.extend_from_slice(&be32(0)); // modification_time
    mvhd_payload.extend_from_slice(&be32(MVHD_TIMESCALE));
    mvhd_payload.extend_from_slice(&be32(u32::try_from(mvhd_duration_ms).unwrap_or(u32::MAX)));
    mvhd_payload.extend_from_slice(&be32(0x0001_0000)); // rate 1.0
    mvhd_payload.extend_from_slice(&be16(0x0100)); // volume 1.0
    mvhd_payload.extend_from_slice(&[0u8; 10]); // reserved
    mvhd_payload.extend_from_slice(&unity_matrix());
    mvhd_payload.extend_from_slice(&[0u8; 24]); // pre_defined
    let next_track_id = tracks.iter().map(|t| t.track_id).max().unwrap_or(0) + 1;
    mvhd_payload.extend_from_slice(&be32(next_track_id));
    let mvhd = full_box(b"mvhd", 0, 0, &mvhd_payload);

    let mut moov_payload = Vec::new();
    moov_payload.extend_from_slice(&mvhd);
    for t in tracks {
        moov_payload.extend_from_slice(&build_trak(t)?);
    }
    Ok(box_bytes(b"moov", &moov_payload))
}

// ---------------------------------------------------------------------------
// Repair driver
// ---------------------------------------------------------------------------

/// `PAVISE_…_rear.mp4.part` → `PAVISE_…_rear.mp4.idx`.
pub fn idx_path_for(part_path: &Path) -> Option<PathBuf> {
    let name = part_path.file_name()?.to_str()?;
    let stem = name.strip_suffix(".mp4.part")?;
    Some(part_path.with_file_name(format!("{}.mp4.idx", stem)))
}

/// Output file name in the main folder: `PAVISE_<stamp>_recovered.mp4`.
/// The stamp is taken from the original segment name, so a repaired clip
/// stays recognisable and sortable next to its siblings.
fn recovered_out_name(part_path: &Path) -> Option<String> {
    let name = part_path.file_name()?.to_str()?;
    let stem = name.strip_suffix(".mp4.part")?;
    Some(format!("{}_recovered.mp4", stem))
}

fn unique_out_path(out_dir: &Path, base_name: &str) -> PathBuf {
    let mut candidate = out_dir.join(base_name);
    if !candidate.exists() {
        return candidate;
    }
    let stem = base_name.strip_suffix(".mp4").unwrap_or(base_name);
    let mut n = 2u32;
    loop {
        candidate = out_dir.join(format!("{}_{}.mp4", stem, n));
        if !candidate.exists() {
            return candidate;
        }
        n += 1;
    }
}

fn copy_sample(
    src: &mut File,
    offset: u64,
    size: u64,
    dst: &mut File,
) -> std::io::Result<()> {
    src.seek(SeekFrom::Start(offset))?;
    let mut limited = (&mut *src).take(size);
    std::io::copy(&mut limited, dst)?;
    Ok(())
}

/// Repair one stashed segment. Never deletes anything unless the repaired
/// file has been renamed into place successfully.
pub fn repair_one(part_path: &Path, idx_path: &Path, out_dir: &Path) -> RepairOutcome {
    let file_name = part_path
        .file_name()
        .map(|n| n.to_string_lossy().into_owned())
        .unwrap_or_else(|| part_path.display().to_string());
    match repair_one_inner(part_path, idx_path, out_dir) {
        Ok(out_name) => RepairOutcome::Repaired { out_name },
        Err(RepairError::Unrepairable(reason)) => RepairOutcome::Kept { reason },
        // A corrupt .part is a file that was never valid (killed
        // mid-write, torn header, no complete samples) — keep it
        // quietly. FAILED is for unexpected errors (I/O); alarming on
        // every interrupted segment hides the real failures and tells
        // the user a recovery failed when there was nothing to recover
        // (S23 FE, 2026-12-02: "box size runs past end of file" on a
        // segment orphaned by a camera disconnect).
        Err(RepairError::Corrupt(reason)) => RepairOutcome::Kept {
            reason: format!("corrupt/truncated .part — kept: {}", reason),
        },
        Err(e) => RepairOutcome::Failed {
            reason: format!("{}: {}", file_name, e),
        },
    }
}

fn repair_one_inner(
    part_path: &Path,
    idx_path: &Path,
    out_dir: &Path,
) -> Result<String, RepairError> {
    let idx = read_idx(idx_path)?;
    if idx.torn_record_bytes > 0 {
        eprintln!(
            "[repair] {}: dropping {} torn trailing index bytes",
            part_path.display(),
            idx.torn_record_bytes
        );
    }
    let part = parse_part(part_path)?;

    // --- Build per-record sample list in file (mdat) order, with offsets.
    // Drop zero-size records; drop the incomplete tail while the recorded
    // sizes run past the end of the mdat payload (killed mid-sample).
    let mut samples: Vec<Sample> = Vec::with_capacity(idx.records.len());
    let mut offset: u64 = 0;
    let mut dropped_tail = 0usize;
    for r in &idx.records {
        if r.size == 0 {
            continue;
        }
        samples.push(Sample {
            pts: r.pts,
            size: r.size,
            flags: r.flags,
            file_offset: part.mdat_payload_offset + offset,
            duration_us: 0,
        });
        offset += r.size as u64;
    }
    // Re-derive the track of each kept sample from the records (same order,
    // skipping zero-size ones).
    let kept_tracks: Vec<u32> = idx
        .records
        .iter()
        .filter(|r| r.size != 0)
        .map(|r| r.track)
        .collect();
    while offset > part.mdat_payload_len {
        // Remove the last sample (the incomplete tail) and retry.
        match samples.pop() {
            Some(last) => {
                offset -= last.size as u64;
                dropped_tail += 1;
            }
            None => break,
        }
    }
    let kept_tracks = &kept_tracks[..samples.len()];
    if dropped_tail > 0 {
        eprintln!(
            "[repair] {}: dropped {} truncated tail sample(s)",
            part_path.display(),
            dropped_tail
        );
    }
    if samples.is_empty() {
        return Err(RepairError::Corrupt(
            "no complete samples left after dropping the truncated tail".into(),
        ));
    }

    // --- Split by track. An unknown track id fails the repair (kept):
    // silently dropping a whole track would be data loss disguised as success.
    let h = &idx.header;
    let mut video: Vec<Sample> = Vec::new();
    let mut audio: Vec<Sample> = Vec::new();
    for (i, s) in samples.into_iter().enumerate() {
        let track = kept_tracks[i];
        if h.video_track != NO_TRACK && track == h.video_track {
            video.push(s);
        } else if h.audio_track != NO_TRACK && track == h.audio_track {
            audio.push(s);
        } else {
            return Err(RepairError::Corrupt(format!(
                "sample references unknown track id {} (video_track={}, audio_track={})",
                track, h.video_track, h.audio_track
            )));
        }
    }
    let video_samples: Vec<Sample> = video;
    if video_samples.is_empty() && audio.is_empty() {
        return Err(RepairError::Corrupt("no samples for any known track".into()));
    }

    // --- Per-track tables: pts order, negative-pts rebase, durations.
    let mut tracks: Vec<TrackTable> = Vec::new();
    if !video_samples.is_empty() {
        if h.video_width == 0 || h.video_height == 0 {
            return Err(RepairError::Corrupt(
                "index header has no video dimensions — cannot write tkhd/avc1".into(),
            ));
        }
        let mut vs = video_samples;
        vs.sort_by_key(|s| s.pts);
        rebase_negative_pts(&mut vs);
        compute_durations(&mut vs, true, 0);
        let duration_us: u64 = vs.iter().map(|s| s.duration_us as u64).sum();
        tracks.push(TrackTable {
            track_id: h.video_track + 1,
            is_video: true,
            width: h.video_width,
            height: h.video_height,
            sample_rate: 0,
            channels: 0,
            csd0: idx.csd0.clone(),
            csd1: idx.csd1.clone(),
            audio_csd: Vec::new(),
            samples: vs,
            chunk_offset: 0, // filled in below
            duration_us,
        });
    }
    if !audio.is_empty() {
        let mut au = audio;
        au.sort_by_key(|s| s.pts);
        rebase_negative_pts(&mut au);
        compute_durations(&mut au, false, h.audio_sample_rate);
        let duration_us: u64 = au.iter().map(|s| s.duration_us as u64).sum();
        tracks.push(TrackTable {
            track_id: h.audio_track + 1,
            is_video: false,
            width: 0,
            height: 0,
            sample_rate: h.audio_sample_rate,
            channels: h.audio_channels,
            csd0: Vec::new(),
            csd1: Vec::new(),
            audio_csd: idx.audio_csd.clone(),
            samples: au,
            chunk_offset: 0, // filled in below
            duration_us,
        });
    }

    // --- Output layout: ftyp | mdat (video samples, then audio) | moov.
    // De-interleaving makes each track exactly one chunk, so stco is one
    // entry per track and stsc is (1, N, 1).
    let ftyp_len = part.ftyp.len() as u64;
    let total_payload: u64 = tracks.iter().map(|t| t.sample_bytes()).sum();
    let mdat_header_len: u64 = if total_payload + 8 < u32::MAX as u64 { 8 } else { 16 };
    let mut cursor = ftyp_len + mdat_header_len;
    for t in tracks.iter_mut() {
        t.chunk_offset = cursor;
        cursor += t.sample_bytes();
    }
    let moov = build_moov(&tracks)?;

    // --- Write to a temp file in the destination dir (same filesystem, so
    // the final rename is atomic), fsync, rename, then delete inputs.
    let base_name = recovered_out_name(part_path).ok_or_else(|| {
        RepairError::Corrupt("cannot derive an output name from the .part name".into())
    })?;
    let out_path = unique_out_path(out_dir, &base_name);
    let tmp_path = out_dir.join(format!(
        ".{}.tmp",
        out_path
            .file_name()
            .map(|n| n.to_string_lossy().into_owned())
            .unwrap_or_else(|| "recovered".into())
    ));
    let write_result = (|| -> Result<(), RepairError> {
        let mut src = File::open(part_path)?;
        let mut dst = File::create(&tmp_path)?;
        dst.write_all(&part.ftyp)?;
        // mdat header
        if mdat_header_len == 8 {
            dst.write_all(&be32((total_payload + 8) as u32))?;
            dst.write_all(b"mdat")?;
        } else {
            dst.write_all(&be32(1))?;
            dst.write_all(b"mdat")?;
            dst.write_all(&be64(total_payload + 16))?;
        }
        for t in &tracks {
            for s in &t.samples {
                copy_sample(&mut src, s.file_offset, s.size as u64, &mut dst)?;
            }
        }
        dst.write_all(&moov)?;
        dst.sync_all()?;
        Ok(())
    })();
    if let Err(e) = write_result {
        let _ = fs::remove_file(&tmp_path);
        return Err(e);
    }
    if let Err(e) = fs::rename(&tmp_path, &out_path) {
        let _ = fs::remove_file(&tmp_path);
        return Err(RepairError::Io(e));
    }
    // Success is now durable: only now delete the inputs.
    let _ = fs::remove_file(part_path);
    let _ = fs::remove_file(idx_path);
    Ok(out_path
        .file_name()
        .map(|n| n.to_string_lossy().into_owned())
        .unwrap_or(base_name))
}

impl TrackTable {
    fn sample_bytes(&self) -> u64 {
        self.samples.iter().map(|s| s.size as u64).sum()
    }
}

/// If rebasing produced negative pts (should not happen, but a kill can
/// interrupt the rebase bookkeeping), shift the whole track so its first
/// sample starts at 0. This is a rebase, not an invented timestamp: relative
/// spacing is preserved exactly.
fn rebase_negative_pts(samples: &mut [Sample]) {
    if let Some(min) = samples.iter().map(|s| s.pts).min() {
        if min < 0 {
            for s in samples.iter_mut() {
                s.pts -= min;
            }
        }
    }
}

/// Sweep `Recovered/` under `recordings_dir` (the main clips folder) and
/// repair every stashed `.part` that has a matching Stage-2 `.idx`.
///
/// Call from `run_camera` before recording starts, after the storage
/// directory is resolved. Files are processed in name order (oldest first,
/// given the `PAVISE_<stamp>` naming).
pub fn repair_recovered(recordings_dir: &Path) -> RepairReport {
    let mut report = RepairReport::default();
    let recovered_dir = recordings_dir.join("Recovered");
    if !recovered_dir.is_dir() {
        return report; // nothing stashed, nothing to do
    }
    let entries = match fs::read_dir(&recovered_dir) {
        Ok(e) => e,
        Err(err) => {
            report.log.push(format!(
                "[repair] cannot list Recovered/: {} — skipping repair sweep",
                err
            ));
            return report;
        }
    };
    let mut parts: Vec<PathBuf> = Vec::new();
    for entry in entries.flatten() {
        let p = entry.path();
        if p.extension().map(|e| e == "part").unwrap_or(false)
            && p.file_name()
                .map(|n| n.to_string_lossy().ends_with(".mp4.part"))
                .unwrap_or(false)
        {
            parts.push(p);
        }
    }
    parts.sort();
    for part_path in parts {
        let name = part_path
            .file_name()
            .map(|n| n.to_string_lossy().into_owned())
            .unwrap_or_default();
        report.attempted += 1;
        let idx_path = match idx_path_for(&part_path) {
            Some(p) => p,
            None => {
                report.kept.push((name.clone(), "unrecognised .part name".into()));
                report
                    .log
                    .push(format!("[repair] kept {}: unrecognised .part name", name));
                continue;
            }
        };
        if !idx_path.exists() {
            let reason = "no .idx sidecar (older release or index lost) — kept";
            report.kept.push((name.clone(), reason.into()));
            report
                .log
                .push(format!("[repair] kept {}: {}", name, reason));
            continue;
        }
        match repair_one(&part_path, &idx_path, recordings_dir) {
            RepairOutcome::Repaired { out_name } => {
                report.repaired += 1;
                report.log.push(format!("repaired {}", out_name));
            }
            RepairOutcome::Kept { reason } => {
                report.kept.push((name.clone(), reason.clone()));
                report
                    .log
                    .push(format!("[repair] kept {}: {}", name, reason));
            }
            RepairOutcome::Failed { reason } => {
                report.failed.push((name.clone(), reason.clone()));
                report
                    .log
                    .push(format!("[repair] FAILED {}: {} (file left in place)", name, reason));
            }
        }
    }
    report
}

// ---------------------------------------------------------------------------
// Host unit tests (std-only; run with `cargo test --lib repair` on a host —
// NOT compiled or run for this delivery, see repair-NOTES.md).
// ---------------------------------------------------------------------------

#[cfg(test)]
mod tests {
    use super::*;

    fn test_dir(name: &str) -> PathBuf {
        let d = std::env::temp_dir()
            .join(format!("pavise-repair-test-{}-{}", std::process::id(), name));
        let _ = fs::remove_dir_all(&d);
        fs::create_dir_all(d.join("Recovered")).unwrap();
        d
    }

    fn ftyp_bytes() -> Vec<u8> {
        let mut payload = Vec::new();
        payload.extend_from_slice(b"isom");
        payload.extend_from_slice(&512u32.to_be_bytes());
        payload.extend_from_slice(b"isomiso2avc1mp41");
        box_bytes(b"ftyp", &payload)
    }

    /// Synthetic .part: ftyp + one mdat holding the given samples in order.
    fn synthetic_part(samples: &[&[u8]]) -> Vec<u8> {
        let mut payload = Vec::new();
        for s in samples {
            payload.extend_from_slice(s);
        }
        let mut v = ftyp_bytes();
        v.extend_from_slice(&box_bytes(b"mdat", &payload));
        v
    }

    fn test_sps() -> Vec<u8> {
        // Plausible High-profile SPS (no Annex-B start code, as in csd-0).
        vec![
            0x67, 0x64, 0x00, 0x1f, 0xac, 0xd9, 0x40, 0x78, 0x02, 0x27, 0xe5, 0x84, 0x00,
            0x00, 0x03, 0x00, 0x04, 0x00, 0x00, 0x03, 0x00, 0xf0, 0x3c, 0x60, 0xc9, 0x20,
        ]
    }

    fn test_pps() -> Vec<u8> {
        vec![0x68, 0xeb, 0xe3, 0xcb, 0x22, 0xc0]
    }

    /// Synthetic v1 .idx: header + csd + records in file order.
    fn synthetic_idx(records: &[IdxRecord], video_sizes: &[usize]) -> Vec<u8> {
        let _ = video_sizes;
        let sps = test_sps();
        let pps = test_pps();
        let acsd = vec![0x11, 0x90]; // AAC LC, 48 kHz, stereo
        let mut header = IdxHeader::new(0, 1, 1920, 1080, 48000, 2);
        header.csd0_len = sps.len() as u32;
        header.csd1_len = pps.len() as u32;
        header.audio_csd_len = acsd.len() as u32;
        header.header_len =
            (IDX_HEADER_LEN + sps.len() + pps.len() + acsd.len()) as u32;
        let mut v = header.to_bytes().to_vec();
        v.extend_from_slice(&sps);
        v.extend_from_slice(&pps);
        v.extend_from_slice(&acsd);
        for r in records {
            v.extend_from_slice(&r.track.to_le_bytes());
            v.extend_from_slice(&r.pts.to_le_bytes());
            v.extend_from_slice(&r.size.to_le_bytes());
            v.extend_from_slice(&r.flags.to_le_bytes());
        }
        v
    }

    /// Recursively collect payload ranges of boxes of the given type.
    /// Ranges are absolute offsets into the original `data`.
    fn find_boxes(data: &[u8], typ: &[u8; 4], out: &mut Vec<(usize, usize)>) {
        find_boxes_at(data, typ, out, 0);
    }

    fn find_boxes_at(data: &[u8], typ: &[u8; 4], out: &mut Vec<(usize, usize)>, base: usize) {
        let mut off = 0usize;
        while off + 8 <= data.len() {
            let size = u32::from_be_bytes(data[off..off + 4].try_into().unwrap()) as usize;
            if size < 8 || off + size > data.len() {
                break;
            }
            let t: &[u8; 4] = data[off + 4..off + 8].try_into().unwrap();
            if t == typ {
                out.push((base + off + 8, base + off + size));
            }
            if matches!(t, b"moov" | b"trak" | b"mdia" | b"minf" | b"stbl" | b"dinf") {
                find_boxes_at(&data[off + 8..off + size], typ, out, base + off + 8);
            }
            off += size;
        }
    }

    fn stsz_counts(data: &[u8]) -> Vec<u32> {
        let mut boxes = Vec::new();
        find_boxes(data, b"stsz", &mut boxes);
        boxes
            .iter()
            .map(|(start, _)| u32::from_be_bytes(data[start + 8..start + 12].try_into().unwrap()))
            .collect()
    }

    fn rec(track: u32, pts: i64, size: u32, flags: u32) -> IdxRecord {
        IdxRecord {
            track,
            pts,
            size,
            flags,
        }
    }

    #[test]
    fn moov_built_from_synthetic_idx_and_mdat() {
        let dir = test_dir("moov");
        // Interleaved write order: v0 a0 v1 a1 v2.
        let v0 = vec![0x00u8; 100];
        let a0 = vec![0x11u8; 50];
        let v1 = vec![0x00u8; 120];
        let a1 = vec![0x11u8; 48];
        let v2 = vec![0x00u8; 110];
        let part = synthetic_part(&[&v0, &a0, &v1, &a1, &v2]);
        let records = vec![
            rec(0, 0, 100, 1),
            rec(1, 0, 50, 0),
            rec(0, 33_333, 120, 0),
            rec(1, 21_333, 48, 0),
            rec(0, 66_666, 110, 0),
        ];
        let idx = synthetic_idx(&records, &[]);
        let part_path = dir.join("Recovered/PAVISE_20261201_120000_rear.mp4.part");
        let idx_path = dir.join("Recovered/PAVISE_20261201_120000_rear.mp4.idx");
        fs::write(&part_path, &part).unwrap();
        fs::write(&idx_path, &idx).unwrap();

        let report = repair_recovered(&dir);
        assert_eq!(report.repaired, 1, "log: {:?}", report.log);
        assert!(report.failed.is_empty(), "log: {:?}", report.log);
        assert!(!part_path.exists(), ".part must be deleted on success");
        assert!(!idx_path.exists(), ".idx must be deleted on success");
        let out = dir.join("PAVISE_20261201_120000_rear_recovered.mp4");
        assert!(out.exists());
        let data = fs::read(&out).unwrap();
        // moov present, with avcC + esds, video stsz 3, audio stsz 2.
        let mut moov = Vec::new();
        find_boxes(&data, b"moov", &mut moov);
        assert_eq!(moov.len(), 1, "exactly one moov box");
        assert!(data.windows(4).any(|w| w == b"avcC"), "avcC missing");
        assert!(data.windows(4).any(|w| w == b"esds"), "esds missing");
        assert_eq!(stsz_counts(&data), vec![3, 2]);
        // stss must list the single keyframe (sample 1 of the video track).
        let mut stss = Vec::new();
        find_boxes(&data, b"stss", &mut stss);
        assert_eq!(stss.len(), 1);
        let (s, _) = stss[0];
        let count = u32::from_be_bytes(data[s + 4..s + 8].try_into().unwrap());
        assert_eq!(count, 1);
        assert_eq!(
            u32::from_be_bytes(data[s + 8..s + 12].try_into().unwrap()),
            1
        );
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn truncated_tail_sample_is_dropped() {
        let dir = test_dir("tail");
        // Last video record claims 100 bytes but only 10 are in mdat.
        let v0 = vec![0x00u8; 100];
        let v1 = vec![0x00u8; 10]; // truncated tail
        let part = synthetic_part(&[&v0, &v1]);
        let records = vec![rec(0, 0, 100, 1), rec(0, 33_333, 100, 0)];
        let idx = synthetic_idx(&records, &[]);
        let part_path = dir.join("Recovered/PAVISE_20261201_120000_rear.mp4.part");
        let idx_path = dir.join("Recovered/PAVISE_20261201_120000_rear.mp4.idx");
        fs::write(&part_path, &part).unwrap();
        fs::write(&idx_path, &idx).unwrap();
        let report = repair_recovered(&dir);
        assert_eq!(report.repaired, 1, "log: {:?}", report.log);
        let out = dir.join("PAVISE_20261201_120000_rear_recovered.mp4");
        let data = fs::read(&out).unwrap();
        assert_eq!(stsz_counts(&data), vec![1], "tail sample must be dropped");
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn truncated_mdat_header_is_clamped_not_failed() {
        // S23 FE, 2026-12-02: a segment orphaned by a camera disconnect
        // failed repair with "box size runs past end of file" — the muxer
        // wrote the mdat header, then died before the payload. The header
        // claiming more bytes than exist is the normal shape of an
        // interrupted segment: clamp the mdat to what is on disk and
        // repair from the .idx, instead of failing.
        let dir = test_dir("clamp");
        let mut part = synthetic_part(&[&[0u8; 100]]);
        // ftyp box is 32 bytes; patch the mdat size field (offset 32)
        // to claim 5000 bytes past the end of the file.
        let claimed = (part.len() + 5000) as u32;
        part[32..36].copy_from_slice(&claimed.to_be_bytes());
        let records = vec![rec(0, 0, 100, 1)];
        let idx = synthetic_idx(&records, &[]);
        let part_path = dir.join("Recovered/PAVISE_20261201_120000_rear.mp4.part");
        let idx_path = dir.join("Recovered/PAVISE_20261201_120000_rear.mp4.idx");
        fs::write(&part_path, &part).unwrap();
        fs::write(&idx_path, &idx).unwrap();
        let info = parse_part(&part_path).expect("truncated mdat must parse");
        assert_eq!(
            info.mdat_payload_len,
            (part.len() - 40) as u64,
            "mdat payload must clamp to the bytes on disk"
        );
        let report = repair_recovered(&dir);
        assert_eq!(report.failed.len(), 0, "log: {:?}", report.log);
        assert_eq!(report.repaired, 1, "log: {:?}", report.log);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn corrupt_part_is_kept_not_failed() {
        // A .part that was never valid (garbage box headers, no mdat)
        // must be kept quietly, not reported as a repair FAILED — the
        // FAILED line used to alarm on every interrupted segment.
        let dir = test_dir("corrupt");
        let part_path = dir.join("Recovered/PAVISE_20261201_120000_rear.mp4.part");
        let idx_path = dir.join("Recovered/PAVISE_20261201_120000_rear.mp4.idx");
        fs::write(&part_path, vec![0xFFu8; 100]).unwrap();
        fs::write(&idx_path, synthetic_idx(&[], &[])).unwrap();
        let report = repair_recovered(&dir);
        assert_eq!(report.repaired, 0);
        assert_eq!(report.failed.len(), 0, "log: {:?}", report.log);
        assert_eq!(report.kept.len(), 1);
        assert!(part_path.exists(), "corrupt .part must be kept");
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn part_without_idx_is_kept() {
        let dir = test_dir("noidx");
        let part_path = dir.join("Recovered/PAVISE_20261201_120000_rear.mp4.part");
        fs::write(&part_path, synthetic_part(&[&[0u8; 50]])).unwrap();
        let report = repair_recovered(&dir);
        assert_eq!(report.repaired, 0);
        assert_eq!(report.kept.len(), 1);
        assert!(part_path.exists(), ".part without .idx must be kept");
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn bad_magic_index_is_ignored_and_kept() {
        let dir = test_dir("badmagic");
        let part_path = dir.join("Recovered/PAVISE_20261201_120000_rear.mp4.part");
        let idx_path = dir.join("Recovered/PAVISE_20261201_120000_rear.mp4.idx");
        fs::write(&part_path, synthetic_part(&[&[0u8; 50]])).unwrap();
        // 64 zero bytes: no magic.
        fs::write(&idx_path, vec![0u8; 64]).unwrap();
        let report = repair_recovered(&dir);
        assert_eq!(report.repaired, 0);
        assert_eq!(report.kept.len(), 1);
        assert!(part_path.exists() && idx_path.exists());
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn old_headerless_index_is_kept() {
        let dir = test_dir("headerless");
        let part_path = dir.join("Recovered/PAVISE_20261201_120000_rear.mp4.part");
        let idx_path = dir.join("Recovered/PAVISE_20261201_120000_rear.mp4.idx");
        fs::write(&part_path, synthetic_part(&[&[0u8; 50]])).unwrap();
        // Pre-Stage-2 index: bare 20-byte records, no header at all.
        let mut raw = Vec::new();
        let r = rec(0, 0, 50, 1);
        raw.extend_from_slice(&r.track.to_le_bytes());
        raw.extend_from_slice(&r.pts.to_le_bytes());
        raw.extend_from_slice(&r.size.to_le_bytes());
        raw.extend_from_slice(&r.flags.to_le_bytes());
        fs::write(&idx_path, raw).unwrap();
        let report = repair_recovered(&dir);
        assert_eq!(report.repaired, 0);
        assert_eq!(report.kept.len(), 1);
        assert!(part_path.exists() && idx_path.exists());
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn idx_header_roundtrip() {
        let mut f = tempfile_like();
        let header = IdxHeader::new(0, 1, 1920, 1080, 48000, 2);
        write_idx_header(&mut f.0, &header, &test_sps(), &test_pps(), &[0x11, 0x90]).unwrap();
        drop(f.0);
        let idx = read_idx(&f.1).unwrap();
        assert_eq!(idx.header.video_track, 0);
        assert_eq!(idx.header.audio_track, 1);
        assert_eq!(idx.header.video_width, 1920);
        assert_eq!(idx.csd0, test_sps());
        assert_eq!(idx.csd1, test_pps());
        assert_eq!(idx.audio_csd, vec![0x11, 0x90]);
        let _ = fs::remove_file(&f.1);
    }

    /// Minimal stand-in for a temp file (no external crates in this module).
    fn tempfile_like() -> (File, PathBuf) {
        let p = std::env::temp_dir().join(format!(
            "pavise-repair-header-{}.idx",
            std::process::id()
        ));
        let _ = fs::remove_file(&p);
        (File::create(&p).unwrap(), p)
    }
}
