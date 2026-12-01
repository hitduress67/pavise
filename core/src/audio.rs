//! Shared microphone fan-out for dual audio — Stage 1 skeleton.
//!
//! The problem (rec.rs:652-653): a phone has one microphone. Today only
//! the rear camera thread opens it (`AudioIn::open`, rec.rs:400-493) and
//! the front file in `both` mode is video-only. Opening a second AAudio
//! stream in the front thread either fails or records the same sound
//! twice — so dual audio cannot be a one-line change to `want_audio`.
//!
//! The design (full plan in dual-audio-NOTES.md): one `MicCapture`
//! owns the single AAudio stream and pushes PCM into this ring buffer;
//! each camera thread owns its own AAC encoder and pulls from the ring
//! with its own cursor. This file is only the ring buffer — the one
//! piece that can be written, tested and trusted without a device.
//! It is host-testable: no NDK calls, no Android types.
//!
//! Stage 1 status: the ring exists and is tested. It is constructed in
//! `Recorder::start` when mode is `both` and audio is on, and nothing
//! reads from it yet. The front file is still video-only until Stage 2.
use std::collections::VecDeque;
use std::sync::Mutex;

/// 1 MiB of 44.1 kHz mono s16 — about 12 seconds of audio. A consumer
/// that falls further behind than this has lost audio; it resyncs at the
/// oldest byte still held and the loss is counted, never hidden.
pub const FANOUT_CAPACITY_BYTES: usize = 1 << 20;

/// Mono s16: one frame is one 2-byte sample, so a byte cursor is frames by / 2.
pub const FANOUT_BYTES_PER_FRAME: usize = 2;

struct FanoutInner {
    /// Bytes held, oldest first. `base` is the absolute position of the
    /// first byte in `buf`; `total` is the absolute position one past
    /// the last byte written.
    buf: VecDeque<u8>,
    base: u64,
    total: u64,
    dropped: u64,
}

pub struct AudioFanout {
    inner: Mutex<FanoutInner>,
}

impl AudioFanout {
    pub fn new() -> Self {
        AudioFanout {
            inner: Mutex::new(FanoutInner {
                buf: VecDeque::new(),
                base: 0,
                total: 0,
                dropped: 0,
            }),
        }
    }

    /// Append PCM bytes from the single microphone capture. Drops the
    /// oldest bytes when the ring is full and counts them.
    pub fn push(&self, pcm: &[u8]) {
        if pcm.is_empty() {
            return;
        }
        let mut g = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        g.buf.extend(pcm.iter());
        g.total += pcm.len() as u64;
        if g.buf.len() > FANOUT_CAPACITY_BYTES {
            let over = g.buf.len() - FANOUT_CAPACITY_BYTES;
            g.buf.drain(..over);
            g.base += over as u64;
            g.dropped += over as u64;
        }
    }

    /// Read everything written since `cursor`, and advance the cursor to
    /// the newest byte. Each consumer keeps its own cursor, so the two
    /// encoders read independently. If the consumer fell behind the ring
    /// (its cursor is older than the oldest byte held), it resyncs at the
    /// oldest held byte — the gap is real and is counted in `dropped()`.
    pub fn read(&self, cursor: &mut u64) -> Vec<u8> {
        let g = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        if *cursor < g.base {
            *cursor = g.base;
        }
        if *cursor >= g.total {
            return Vec::new();
        }
        let skip = (*cursor - g.base) as usize;
        let out: Vec<u8> = g.buf.iter().skip(skip).copied().collect();
        *cursor = g.total;
        out
    }

    /// Like `read`, plus the absolute frame number of the first byte
    /// returned — the shared sample counter both AAC encoders stamp
    /// their packets from, so the two files cannot drift apart.
    /// A resynced (stale) cursor reports the frame of the bytes actually
    /// returned, not the cursor the caller asked for.
    pub fn read_with_frame(&self, cursor: &mut u64) -> (Vec<u8>, i64) {
        let pcm = self.read(cursor);
        let first_byte = if pcm.is_empty() {
            *cursor
        } else {
            *cursor - pcm.len() as u64
        };
        (pcm, (first_byte / FANOUT_BYTES_PER_FRAME as u64) as i64)
    }

    /// Bytes dropped for slow consumers, across all consumers.
    pub fn dropped(&self) -> u64 {
        self.inner
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .dropped
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn push_read_roundtrip() {
        let f = AudioFanout::new();
        let mut c = 0u64;
        f.push(&[1, 2, 3, 4]);
        assert_eq!(f.read(&mut c), vec![1, 2, 3, 4]);
        assert_eq!(c, 4);
        assert!(f.read(&mut c).is_empty());
    }

    #[test]
    fn two_cursors_read_independently() {
        let f = AudioFanout::new();
        let mut a = 0u64;
        let mut b = 0u64;
        f.push(&[10, 20]);
        assert_eq!(f.read(&mut a), vec![10, 20]);
        assert_eq!(f.read(&mut b), vec![10, 20]);
        f.push(&[30]);
        assert_eq!(f.read(&mut a), vec![30]);
        assert_eq!(f.read(&mut b), vec![30]);
    }

    #[test]
    fn two_cursors_share_one_sample_counter() {
        let f = AudioFanout::new();
        let mut a = 0u64;
        let mut b = 0u64;
        f.push(&[0u8; 2048]); // 1024 frames
        let (_, fa) = f.read_with_frame(&mut a);
        assert_eq!(fa, 0);
        f.push(&[0u8; 2048]);
        let (_, fb) = f.read_with_frame(&mut b);
        assert_eq!(fb, 0); // b reads from the start: same counter
        let (_, fa2) = f.read_with_frame(&mut a);
        assert_eq!(fa2, 1024);
    }

    #[test]
    fn slow_consumer_resyncs_and_loss_is_counted() {
        let f = AudioFanout::new();
        let mut slow = 0u64;
        let mut fast = 0u64;
        let chunk = vec![0xAAu8; 512 * 1024];
        // Fast keeps up by reading after every push; slow never reads, so
        // the ring overwrites it. (A consumer that has not read yet has
        // also fallen behind -- it resyncs at the oldest byte held, so
        // "fast reads everything at the end" cannot hold for a 1 MiB ring.)
        for _ in 0..3 {
            f.push(&chunk);
            assert_eq!(f.read(&mut fast).len(), 512 * 1024);
        }
        let got = f.read(&mut slow);
        assert_eq!(got.len(), FANOUT_CAPACITY_BYTES);
        assert!(f.dropped() > 0, "loss must be counted, not hidden");
    }

    #[test]
    fn empty_fanout_reads_empty_with_zero_frame() {
        // The audio-priming check keys on real AAC packets, not on the
        // fan-out having been read: an empty fan-out must read as "nothing
        // yet" (frame 0), never as a successful priming sample. A capture
        // thread whose mic never started leaves the fan-out exactly like
        // this for the whole run.
        let f = AudioFanout::new();
        let mut c = 0u64;
        let (pcm, frame) = f.read_with_frame(&mut c);
        assert!(pcm.is_empty());
        assert_eq!(frame, 0);
        assert_eq!(c, 0);
    }
}
