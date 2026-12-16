//! AAC-LC encoder (in-process `oxideav-aac` software backend with Android NDK MediaCodec fallback).
//! One raw access unit per RTP packet (no ADTS/AU header, 1024 samples/frame stereo, 256 kbps).
//! Protocol reference: CarPToCarL AacLcEncoder/AudioSender.
use std::io;
use std::sync::atomic::{AtomicBool, Ordering};
pub const FRAMES: usize = 1024;
const TARGET_BITRATE_BPS: u32 = 256_000;

static SOFTWARE_AAC_ENABLED: AtomicBool = AtomicBool::new(false);

pub(crate) fn set_software_aac_enabled(enabled: bool) {
    SOFTWARE_AAC_ENABLED.store(enabled, Ordering::Relaxed);
}

pub(crate) fn software_aac_enabled() -> bool {
    SOFTWARE_AAC_ENABLED.load(Ordering::Relaxed)
}

/// Pure-Rust in-process AAC-LC encoder backed by `oxideav-aac` (MIT, ~320x realtime @ 48 kHz stereo).
/// Eliminates cross-process Android MediaCodec / `media.swcodec` Binder IPC stalls during app switches.
struct SoftwareAacEncoder {
    codec: Box<oxideav_aac::encoder::StreamEncoder>,
    pending: Vec<i16>,
    sample_rate: u32,
    bitrate_kbps: u32,
    max_au_bytes: usize,
    logged_mtu_warn: bool,
}

impl SoftwareAacEncoder {
    fn new(sample_rate: u32) -> io::Result<Self> {
        Self::create(sample_rate, true)
    }

    fn create(sample_rate: u32, log_init: bool) -> io::Result<Self> {
        if !matches!(sample_rate, 44_100 | 48_000) {
            return Err(io::Error::other("unsupported AAC sample rate"));
        }
        let config = oxideav_aac::encoder::EncoderConfig::new(sample_rate, 2, TARGET_BITRATE_BPS);
        let mut codec = oxideav_aac::encoder::StreamEncoder::new(config).map_err(io::Error::other)?;
        codec.set_raw(true);
        let asc = codec.audio_specific_config().map_err(io::Error::other)?;
        let expected_asc: &[u8] = if sample_rate == 48_000 { &[0x11, 0x90] } else { &[0x12, 0x10] };
        if asc.as_slice() != expected_asc {
            return Err(io::Error::other(format!(
                "unexpected software AAC-LC AudioSpecificConfig {asc:02x?} for rate={sample_rate}"
            )));
        }
        if log_init {
            crate::emit_log(&format!(
                "AAC-ENC: backend=oxideav-sw rate={sample_rate} bitrate={TARGET_BITRATE_BPS}bps asc={asc:02x?}"
            ));
        }
        Ok(Self {
            codec: Box::new(codec),
            pending: Vec::with_capacity(FRAMES * 4),
            sample_rate,
            bitrate_kbps: TARGET_BITRATE_BPS / 1000,
            max_au_bytes: 0,
            logged_mtu_warn: false,
        })
    }

    /// Reinitialize the lightweight pure-Rust encoder in-place to clear its 1024-sample
    /// MDCT overlap window across same-grant track boundaries without triggering AAC-RESTART.
    fn reset_overlap(&mut self) -> io::Result<()> {
        let mut fresh = Self::create(self.sample_rate, false)?;
        fresh.max_au_bytes = self.max_au_bytes;
        fresh.logged_mtu_warn = self.logged_mtu_warn;
        *self = fresh;
        Ok(())
    }

    fn encode(&mut self, pcm: &[i16]) -> io::Result<Vec<Vec<u8>>> {
        if pcm.len() % 2 != 0 {
            return Err(io::Error::other("AAC requires complete stereo samples"));
        }
        self.pending.extend_from_slice(pcm);
        if self.pending.len() > self.sample_rate as usize {
            return Err(io::Error::other("AAC input stalled >500ms"));
        }
        let mut frames = Vec::new();
        while self.pending.len() >= FRAMES * 2 {
            let au = self.codec.encode_access_unit(&self.pending[..FRAMES * 2]).map_err(io::Error::other)?;
            self.pending.drain(..FRAMES * 2);
            let raw = raw_access_unit_at_rate(&au, self.sample_rate)?;
            if raw.len() > self.max_au_bytes {
                self.max_au_bytes = raw.len();
                if self.max_au_bytes > 1350 && !self.logged_mtu_warn {
                    self.logged_mtu_warn = true;
                    crate::emit_log(&format!(
                        "AAC-ENC: backend=oxideav-sw peak_au_bytes={} exceeds_mtu_guard=1350",
                        self.max_au_bytes
                    ));
                }
            }
            frames.push(raw.to_vec());
        }
        Ok(frames)
    }
}

#[cfg(target_os = "android")]
mod platform {
    use super::*;
    use std::ffi::{c_char, c_void};
    #[repr(C)]
    #[derive(Default)]
    struct BufferInfo { offset: i32, size: i32, pts: i64, flags: u32 }
    #[link(name = "mediandk")]
    extern "C" {
        fn AMediaCodec_createEncoderByType(mime: *const c_char) -> *mut c_void;
        fn AMediaCodec_configure(codec: *mut c_void, format: *const c_void, window: *mut c_void, crypto: *mut c_void, flags: u32) -> i32;
        fn AMediaCodec_start(codec: *mut c_void) -> i32;
        fn AMediaCodec_stop(codec: *mut c_void) -> i32;
        fn AMediaCodec_delete(codec: *mut c_void) -> i32;
        fn AMediaCodec_dequeueInputBuffer(codec: *mut c_void, timeout_us: i64) -> isize;
        fn AMediaCodec_getInputBuffer(codec: *mut c_void, index: usize, size: *mut usize) -> *mut u8;
        fn AMediaCodec_queueInputBuffer(codec: *mut c_void, index: usize, offset: libc::off_t, size: usize, pts: u64, flags: u32) -> i32;
        fn AMediaCodec_dequeueOutputBuffer(codec: *mut c_void, info: *mut BufferInfo, timeout_us: i64) -> isize;
        fn AMediaCodec_getOutputFormat(codec: *mut c_void) -> *mut c_void;
        fn AMediaFormat_getInt32(format: *mut c_void, key: *const c_char, value: *mut i32) -> bool;
        fn AMediaCodec_getOutputBuffer(codec: *mut c_void, index: usize, size: *mut usize) -> *mut u8;
        fn AMediaCodec_releaseOutputBuffer(codec: *mut c_void, index: usize, render: bool) -> i32;
        fn AMediaFormat_new() -> *mut c_void;
        fn AMediaFormat_delete(format: *mut c_void) -> i32;
        fn AMediaFormat_setString(format: *mut c_void, key: *const c_char, value: *const c_char);
        fn AMediaFormat_setInt32(format: *mut c_void, key: *const c_char, value: i32);
    }
    fn status(code: i32, operation: &str) -> io::Result<()> {
        if code == 0 { Ok(()) } else { Err(io::Error::other(format!("AAC {operation}: status={code}"))) }
    }
    pub(super) struct MediaCodecAacEncoder {
        codec: *mut c_void,
        submitted: u64,
        pending: Vec<i16>,
        sample_rate: u32,
        bitrate_kbps: u32,
        max_au_bytes: usize,
        logged_mtu_warn: bool,
    }
    // Exclusive &mut access; NDK synchronous codec calls can move between Tokio worker threads.
    unsafe impl Send for MediaCodecAacEncoder {}
    impl MediaCodecAacEncoder {
        pub fn sample_rate(&self) -> u32 { self.sample_rate }
        pub fn bitrate_kbps(&self) -> u32 { self.bitrate_kbps }
        pub fn at_rate(sample_rate: u32) -> io::Result<Self> {
            Self::configure(sample_rate, false)
        }
        pub fn realtime(sample_rate: u32) -> io::Result<Self> {
            Self::configure(sample_rate, true).or_else(|error| {
                crate::emit_log(&format!("AUDIO: AAC realtime priority setup failed ({error}); retry original format"));
                Self::at_rate(sample_rate)
            })
        }
        fn configure(sample_rate: u32, realtime: bool) -> io::Result<Self> {
            if !matches!(sample_rate,44_100|48_000) { return Err(io::Error::other("unsupported AAC sample rate")); }
            // Standalone Android test binaries have no framework-started Binder pool.
            // Codec2 needs it for asynchronous buffer completion; app processes already have one.
            #[cfg(test)] {
                static INIT: std::sync::Once = std::sync::Once::new();
                INIT.call_once(|| unsafe {
                    // Process helpers are exported by the platform library, not NDK API stubs.
                    let library=libc::dlopen(b"libbinder_ndk.so\0".as_ptr().cast(),libc::RTLD_NOW);
                    assert!(!library.is_null(), "Binder library unavailable in standalone tests");
                    let start=libc::dlsym(library,b"ABinderProcess_startThreadPool\0".as_ptr().cast());
                    assert!(!start.is_null(), "Binder thread-pool helper unavailable");
                    std::mem::transmute::<*mut c_void,unsafe extern "C" fn()>(start)();
                });
            }
            unsafe fn configure_and_start(sample_rate: u32, bitrate: i32, realtime: bool) -> io::Result<*mut c_void> {
                let codec = AMediaCodec_createEncoderByType(b"audio/mp4a-latm\0".as_ptr().cast());
                if codec.is_null() { return Err(io::Error::other("AAC encoder unavailable")); }
                let format = AMediaFormat_new();
                if format.is_null() {
                    AMediaCodec_delete(codec);
                    return Err(io::Error::other("AAC format allocation failed"));
                }
                AMediaFormat_setString(format, b"mime\0".as_ptr().cast(), b"audio/mp4a-latm\0".as_ptr().cast());
                for (key, value) in [("sample-rate", sample_rate as i32), ("channel-count", 2), ("aac-profile", 2),
                    ("bitrate", bitrate), ("max-input-size", 4096)] {
                    let key = std::ffi::CString::new(key).unwrap();
                    AMediaFormat_setInt32(format, key.as_ptr(), value);
                }
                if realtime { AMediaFormat_setInt32(format, b"priority\0".as_ptr().cast(), 0); }
                let configured = AMediaCodec_configure(codec, format, std::ptr::null_mut(), std::ptr::null_mut(), 1);
                AMediaFormat_delete(format);
                if configured != 0 {
                    AMediaCodec_delete(codec);
                    return status(configured, "configure").map(|()| std::ptr::null_mut());
                }
                let started = AMediaCodec_start(codec);
                if started != 0 {
                    AMediaCodec_delete(codec);
                    return status(started, "start").map(|()| std::ptr::null_mut());
                }
                Ok(codec)
            }
            unsafe {
                // Keep standard CarPlay 256kbps AAC-LC: transparent at 48kHz stereo while avoiding
                // extra MediaCodec software-encoder pressure and queue-recovery restarts.
                let bitrate = 256_000;
                let codec = configure_and_start(sample_rate, bitrate, realtime)?;
                crate::emit_log(&format!("AAC-ENC: backend=mediacodec rate={sample_rate} requested_bitrate={bitrate}bps realtime={realtime}"));
                Ok(Self { codec, submitted: 0, pending: Vec::new(), sample_rate, bitrate_kbps: (bitrate / 1000) as u32, max_au_bytes: 0, logged_mtu_warn: false })
            }
        }
        pub fn encode(&mut self, pcm: &[i16]) -> io::Result<Vec<Vec<u8>>> {
            if pcm.len() % 2 != 0 { return Err(io::Error::other("AAC requires complete stereo samples")); }
            self.pending.extend_from_slice(pcm);
            if self.pending.len() > self.sample_rate as usize { return Err(io::Error::other("AAC input stalled >500ms")); }
            let mut frames = self.drain()?;
            while self.pending.len() >= FRAMES * 2 {
                unsafe {
                    let index = AMediaCodec_dequeueInputBuffer(self.codec, 0);
                    if index == -1 { break; } // Retain input and retry on the next audio tick.
                    if index < 0 { return Err(io::Error::other(format!("AAC input index={index}"))); }
                    let mut capacity = 0;
                    let buffer = AMediaCodec_getInputBuffer(self.codec, index as usize, &mut capacity);
                    if buffer.is_null() || capacity < FRAMES * 4 { return Err(io::Error::other("AAC input buffer too small")); }
                    let output = std::slice::from_raw_parts_mut(buffer, FRAMES * 4);
                    for (sample, bytes) in self.pending[..FRAMES*2].iter().zip(output.chunks_exact_mut(2)) {
                        bytes.copy_from_slice(&sample.to_le_bytes());
                    }
                    status(AMediaCodec_queueInputBuffer(self.codec, index as usize, 0, FRAMES*4,
                        self.submitted * 1_000_000 / self.sample_rate as u64, 0), "queue")?;
                    self.pending.drain(..FRAMES*2);
                    self.submitted += FRAMES as u64;
                }
                frames.extend(self.drain()?);
            }
            Ok(frames)
        }
        fn drain(&mut self) -> io::Result<Vec<Vec<u8>>> {
            let mut frames = Vec::new();
            for _ in 0..64 { // Bound work even if a broken vendor codec keeps reporting changes.
                unsafe {
                    let mut info = BufferInfo::default();
                    let index = AMediaCodec_dequeueOutputBuffer(self.codec, &mut info, 0);
                    if index == -1 { return Ok(frames); }
                    if index == -2 {
                        let format=AMediaCodec_getOutputFormat(self.codec);
                        if format.is_null() { return Err(io::Error::other("AAC output format unavailable")); }
                        let mut rate=0; let mut channels=0; let mut actual_bitrate=0;
                        let valid=AMediaFormat_getInt32(format,b"sample-rate\0".as_ptr().cast(),&mut rate) &&
                            AMediaFormat_getInt32(format,b"channel-count\0".as_ptr().cast(),&mut channels);
                        let has_bitrate = AMediaFormat_getInt32(format,b"bitrate\0".as_ptr().cast(),&mut actual_bitrate);
                        AMediaFormat_delete(format);
                        if !valid || rate != self.sample_rate as i32 || channels != 2 {
                            return Err(io::Error::other("AAC codec output differs from negotiated rate/channels"));
                        }
                        crate::emit_log(&format!(
                            "AAC-ENC: output_format rate={rate} channels={channels} bitrate={}",
                            if has_bitrate { actual_bitrate.to_string() } else { "unreported".into() }
                        ));
                        continue;
                    }
                    if index == -3 { continue; }
                    if index < 0 { return Err(io::Error::other(format!("AAC output index={index}"))); }
                    let mut capacity = 0;
                    let buffer = AMediaCodec_getOutputBuffer(self.codec, index as usize, &mut capacity);
                    let valid = info.offset >= 0 && info.size >= 0 && (info.offset as usize)
                        .checked_add(info.size as usize).is_some_and(|end| end <= capacity);
                    let result = if !valid || (info.size > 0 && buffer.is_null()) {
                        Err(io::Error::other("AAC invalid output bounds"))
                    } else if info.size > 0 && info.flags & 2 == 0 {
                        // Codec config (AudioSpecificConfig) is not an audio access unit.
                        let bytes = std::slice::from_raw_parts(buffer.add(info.offset as usize), info.size as usize);
                        raw_access_unit_at_rate(bytes, self.sample_rate).map(|raw| {
                            if raw.len() > self.max_au_bytes {
                                self.max_au_bytes = raw.len();
                                if self.max_au_bytes > 1350 && !self.logged_mtu_warn {
                                    self.logged_mtu_warn = true;
                                    crate::emit_log(&format!("AAC-ENC: peak_au_bytes={} exceeds_mtu_guard=1350", self.max_au_bytes));
                                }
                            }
                            frames.push(raw.to_vec());
                        })
                    } else { Ok(()) };
                    let released = AMediaCodec_releaseOutputBuffer(self.codec, index as usize, false);
                    result?; status(released, "release")?;
                }
            }
            Err(io::Error::other("AAC output did not quiesce"))
        }
    }
    impl Drop for MediaCodecAacEncoder {
        fn drop(&mut self) { unsafe { AMediaCodec_stop(self.codec); AMediaCodec_delete(self.codec); } }
    }
}

enum AacBackend {
    Software(SoftwareAacEncoder),
    #[cfg(target_os = "android")]
    MediaCodec(platform::MediaCodecAacEncoder),
}

pub struct AacEncoder {
    backend: AacBackend,
}

impl AacEncoder {
    pub fn sample_rate(&self) -> u32 {
        match &self.backend {
            AacBackend::Software(enc) => enc.sample_rate,
            #[cfg(target_os = "android")]
            AacBackend::MediaCodec(enc) => enc.sample_rate(),
        }
    }

    pub fn bitrate_kbps(&self) -> u32 {
        match &self.backend {
            AacBackend::Software(enc) => enc.bitrate_kbps,
            #[cfg(target_os = "android")]
            AacBackend::MediaCodec(enc) => enc.bitrate_kbps(),
        }
    }

    pub fn at_rate(sample_rate: u32) -> io::Result<Self> {
        Self::open(sample_rate, false)
    }

    pub fn realtime(sample_rate: u32) -> io::Result<Self> {
        Self::open(sample_rate, true)
    }

    fn open(sample_rate: u32, realtime: bool) -> io::Result<Self> {
        if software_aac_enabled() {
            match SoftwareAacEncoder::new(sample_rate) {
                Ok(enc) => return Ok(Self { backend: AacBackend::Software(enc) }),
                Err(err) => {
                    crate::emit_log(&format!("AAC-ENC: backend=oxideav-sw init failed ({err}); falling back to platform MediaCodec"));
                }
            }
        }
        #[cfg(target_os = "android")]
        {
            let enc = if realtime {
                platform::MediaCodecAacEncoder::realtime(sample_rate)?
            } else {
                platform::MediaCodecAacEncoder::at_rate(sample_rate)?
            };
            Ok(Self { backend: AacBackend::MediaCodec(enc) })
        }
        #[cfg(not(target_os = "android"))]
        {
            let _ = realtime;
            Err(io::Error::other("AAC encoder requires Android"))
        }
    }

    pub(crate) fn is_software(&self) -> bool {
        matches!(self.backend, AacBackend::Software(_))
    }

    pub(crate) fn reset_software_overlap(&mut self) -> io::Result<()> {
        match &mut self.backend {
            AacBackend::Software(enc) => enc.reset_overlap(),
            #[cfg(target_os = "android")]
            AacBackend::MediaCodec(_) => Ok(()),
        }
    }

    pub fn encode(&mut self, pcm: &[i16]) -> io::Result<Vec<Vec<u8>>> {
        match &mut self.backend {
            AacBackend::Software(enc) => enc.encode(pcm),
            #[cfg(target_os = "android")]
            AacBackend::MediaCodec(enc) => enc.encode(pcm),
        }
    }
}

/// Accept raw output, or a complete, single AAC-LC 44.1/48 kHz stereo ADTS frame from a vendor codec.
#[cfg(test)]
fn raw_access_unit(bytes: &[u8]) -> io::Result<&[u8]> { raw_access_unit_at_rate(bytes,48000) }
fn raw_access_unit_at_rate(bytes: &[u8], sample_rate: u32) -> io::Result<&[u8]> {
    if bytes.is_empty() { return Err(io::Error::other("empty AAC frame")); }
    if bytes.len() < 2 || bytes[0] != 0xff || bytes[1] & 0xf0 != 0xf0 { return Ok(bytes); }
    if bytes.len() < 7 { return Err(io::Error::other("truncated ADTS header")); }
    let header = if bytes[1] & 1 != 0 { 7 } else { 9 };
    let size = ((bytes[3] as usize & 3) << 11) | ((bytes[4] as usize) << 3) | (bytes[5] as usize >> 5);
    let channels = ((bytes[2] & 1) << 2) | (bytes[3] >> 6);
    if bytes[1] & 6 != 0 || bytes[2] >> 6 != 1 || (bytes[2] >> 2) & 15 != if sample_rate == 44100 { 4 } else { 3 } || channels != 2 ||
        bytes[6] & 3 != 0 || size != bytes.len() || size <= header {
        return Err(io::Error::other("unsupported/malformed ADTS output"));
    }
    Ok(&bytes[header..])
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test] fn raw_frames_are_never_byte_swapped() { assert_eq!(raw_access_unit(&[0x21,0x10,0x56]).unwrap(), &[0x21,0x10,0x56]); }
    #[test] fn strips_only_complete_single_lc48_stereo_adts() {
        let frame = [0xff,0xf1,0x4c,0x80,0x01,0x3f,0xfc,0x21,0x10];
        assert_eq!(raw_access_unit(&frame).unwrap(), &[0x21,0x10]);
        assert!(raw_access_unit(&frame[..8]).is_err());
        let mut invalid = frame; invalid[6] |= 1; assert!(raw_access_unit(&invalid).is_err());
    }
    #[test] fn adts_rate_must_match_negotiated_stream() {
        let frame=[0xff,0xf1,0x50,0x80,0x01,0x3f,0xfc,0x21,0x10];
        assert_eq!(raw_access_unit_at_rate(&frame,44100).unwrap(), &[0x21,0x10]);
        assert!(raw_access_unit_at_rate(&frame,48000).is_err());
    }
    #[test] fn software_aac_lc_encodes_raw_aus_and_decodes_cleanly_at_48k_and_44k1() {
        for (rate, fs_index) in [(48_000u32, 3u8), (44_100u32, 4u8)] {
            let mut enc = SoftwareAacEncoder::new(rate).unwrap();
            let mut dec = oxideav_aac::decode::StreamDecoder::new();
            let mut total_bytes = 0usize;
            let mut decoded_nonzero = 0usize;
            let mut encode_only_us = 0u128;
            let mut max_au = 0usize;
            for block in 0..32usize {
                let mut pcm = Vec::with_capacity(FRAMES * 2);
                let mut seed = (0x9E37_79B9_7F4A_7C15u64).wrapping_add(block as u64);
                for i in 0..FRAMES {
                    let t = (block * FRAMES + i) as f64 / f64::from(rate);
                    seed ^= seed << 13;
                    seed ^= seed >> 7;
                    seed ^= seed << 17;
                    let noise = ((seed >> 11) as f64 / (1u64 << 52) as f64 - 1.0) * 1800.0;
                    let l = (((std::f64::consts::TAU * 440.0 * t).sin()
                        + 0.5 * (std::f64::consts::TAU * 1320.0 * t).sin()
                        + 0.25 * (std::f64::consts::TAU * 3520.0 * t).sin()) * 6_000.0 + noise) as i16;
                    let r = (((std::f64::consts::TAU * 554.37 * t).sin()
                        + 0.5 * (std::f64::consts::TAU * 2217.5 * t).sin()) * 6_000.0 - noise) as i16;
                    pcm.push(l);
                    pcm.push(r);
                }
                let t_enc = std::time::Instant::now();
                let frames = enc.encode(&pcm).unwrap();
                encode_only_us += t_enc.elapsed().as_micros();
                assert_eq!(frames.len(), 1, "software AAC-LC must emit 1 raw AU per 1024 stereo frames");
                let au = &frames[0];
                assert!(!au.is_empty() && au.len() < 1350, "rate={rate} au_len={}", au.len());
                max_au = max_au.max(au.len());
                assert!(!(au.len() >= 2 && au[0] == 0xff && au[1] & 0xf0 == 0xf0), "must not carry ADTS header");
                total_bytes += au.len();
                let decoded = dec.decode_raw_data_block(2, fs_index, rate, 2, 1, au).unwrap();
                assert_eq!(decoded.channels, 2);
                assert_eq!(decoded.pcm.len(), FRAMES * 2);
                if block >= 2 && decoded.pcm.iter().any(|&s| s.abs() > 500) {
                    decoded_nonzero += 1;
                }
            }
            assert_eq!(decoded_nonzero, 30, "all post-priming AUs must decode to non-zero PCM");
            let avg_kbps = (total_bytes as f64 * 8.0) / (32.0 * FRAMES as f64 / f64::from(rate)) / 1000.0;
            assert!(avg_kbps > 50.0 && avg_kbps < 320.0, "rate={rate} unexpected bitrate {avg_kbps:.1}kbps");
            eprintln!("oxideav-aac rate={rate} encode_only_32_us={encode_only_us} avg_encode_us_per_au={} max_au={max_au} avg_kbps={avg_kbps:.1}",
                encode_only_us / 32);
        }
    }
    #[test] fn software_aac_reset_overlap_clears_previous_track_tail() {
        let rate = 48_000u32;
        let mut loud = Vec::with_capacity(FRAMES * 2);
        for i in 0..FRAMES {
            let s = ((std::f64::consts::TAU * 1000.0 * i as f64 / f64::from(rate)).sin() * 20_000.0) as i16;
            loud.push(s);
            loud.push(s);
        }
        let silence = vec![0i16; FRAMES * 2];
        let peak = |pcm: &[i16]| pcm.iter().map(|&s| i32::from(s).abs()).max().unwrap_or(0);

        // Both encoders & decoders share identical Track-1 history before Track-2 silence begins.
        let mut enc_no_reset = SoftwareAacEncoder::new(rate).unwrap();
        let mut dec_no_reset = oxideav_aac::decode::StreamDecoder::new();
        let mut enc_reset = SoftwareAacEncoder::new(rate).unwrap();
        let mut dec_reset = oxideav_aac::decode::StreamDecoder::new();
        for _ in 0..4 {
            let au_a = &enc_no_reset.encode(&loud).unwrap()[0];
            let _ = dec_no_reset.decode_raw_data_block(2, 3, rate, 2, 1, au_a).unwrap();
            let au_b = &enc_reset.encode(&loud).unwrap()[0];
            let _ = dec_reset.decode_raw_data_block(2, 3, rate, 2, 1, au_b).unwrap();
        }
        enc_reset.reset_overlap().unwrap();

        // Compare continuous-decoder outputs for Frame 0 and Frame 1 of Track-2 silence.
        // Frame 0 still carries the decoder's own IMDCT overlap from the last Track-1 AU;
        // Frame 1 directly isolates whether the encoder leaked Track-1's MDCT window into AU #0 of Track 2.
        let mut no_reset_peaks = Vec::new();
        let mut reset_peaks = Vec::new();
        for _ in 0..3 {
            let au_a = &enc_no_reset.encode(&silence).unwrap()[0];
            let pcm_a = dec_no_reset.decode_raw_data_block(2, 3, rate, 2, 1, au_a).unwrap().pcm;
            no_reset_peaks.push(peak(&pcm_a));

            let au_b = &enc_reset.encode(&silence).unwrap()[0];
            let pcm_b = dec_reset.decode_raw_data_block(2, 3, rate, 2, 1, au_b).unwrap().pcm;
            reset_peaks.push(peak(&pcm_b));
        }
        // Without reset, encoder-side overlap leaks loud Track-1 energy into Frame 1.
        assert!(no_reset_peaks[1] > 100, "baseline without reset must exhibit encoder overlap bleed, got {no_reset_peaks:?}");
        // With reset_overlap(), encoder-side overlap leak on Frame 1 is eliminated under identical continuous decoder history.
        assert!(reset_peaks[1] <= 2, "reset_overlap must eliminate encoder-side bleed on Frame 1, got {reset_peaks:?}");
        assert!(reset_peaks[2] <= 2, "reset_overlap Frame 2 must remain silent, got {reset_peaks:?}");
        eprintln!("oxideav-aac continuous-decoder overlap check: no_reset={no_reset_peaks:?} with_reset={reset_peaks:?}");
    }
    #[cfg(target_os="android")]
    #[test] fn device_encoder_emits_raw_aac_at_1024_frame_cadence() {
        for rate in [44100,48000] {
        let mut encoder=AacEncoder::at_rate(rate).unwrap();
        let pcm:Vec<i16>=(0..2048).map(|i| ((i as f32 * 0.0576).sin()*6000.) as i16).collect();
        let mut count=0;
        for _ in 0..24 {
            for frame in encoder.encode(&pcm).unwrap() { assert!(!frame.is_empty()); assert!(frame.len()<1400); count+=1; }
            std::thread::sleep(std::time::Duration::from_millis(22));
        }
        assert!(count>=20, "rate={rate}: encoded only {count} AAC access units");
        }
    }
}
