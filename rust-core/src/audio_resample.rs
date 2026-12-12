//! Streaming input conversion to the negotiated stereo mix clock.
use std::{collections::VecDeque, time::Instant};

// Linear interpolation retains up to 1 complete stereo frame + partial (7B);
// 4-point Catmull-Rom cubic interpolation retains up to 2 complete stereo frames + partial (11B).
const MAX_RETAINED_BYTES: usize = 11;

pub(crate) struct SourceSpan {
    pub first_frame: usize,
    pub frames: usize,
    pub oldest_input: Instant,
}

#[derive(Default)]
struct Conversion {
    before: usize,
    consumed: usize,
    appended: usize,
    first_phase: u64,
}

#[derive(Default)]
pub(crate) struct PcmToStereo {
    format: Option<(u32, u8, u32)>,
    bytes: Vec<u8>,
    arrivals: [Option<Instant>; MAX_RETAINED_BYTES],
    skip_prefix: usize,
    // Position of the next output sample, in units of 1/output_rate of a source frame.
    phase: u64,
    cubic: bool,
    prev_sample: Option<[i16; 2]>,
    prev_arrival: Option<Instant>,
}

impl PcmToStereo {
    /// 4 点 Catmull-Rom 三次样条插值模式（用于 44.1kHz -> 48kHz 音乐重采样，降低高频混叠杂音）。
    pub fn cubic() -> Self {
        Self { cubic: true, ..Self::default() }
    }

    pub fn clear(&mut self) {
        self.format = None;
        self.bytes.clear();
        self.arrivals.fill(None);
        self.skip_prefix = 0;
        self.phase = 0;
        self.prev_sample = None;
        self.prev_arrival = None;
    }

    fn select_format(&mut self, rate: u32, channels: u8, output_rate: u32) {
        if self.format != Some((rate, channels, output_rate)) {
            self.clear();
            self.format = Some((rate, channels, output_rate));
        }
    }

    pub fn skip_input(&mut self, len: usize, rate: u32, channels: u8, output_rate: u32) {
        if len == 0 || !(1..=2).contains(&channels) { return; }
        self.select_format(rate, channels, output_rate);
        let stride = channels as usize * 2;
        // The next accepted event may start in the middle of a frame touched by the loss.
        let position = (self.bytes.len() + len % stride) % stride;
        self.skip_prefix = (self.skip_prefix + stride - position) % stride;
        self.bytes.clear();
        self.arrivals.fill(None);
        self.phase = 0;
        self.prev_sample = None;
        self.prev_arrival = None;
    }

    pub fn push(&mut self, raw: &[u8], rate: u32, channels: u8, output_rate: u32, out: &mut VecDeque<i16>) {
        self.convert(raw, rate, channels, output_rate, out);
    }

    pub fn push_timed(&mut self, raw: &[u8], rate: u32, channels: u8, output_rate: u32, out: &mut VecDeque<i16>,
        arrival: Instant, spans: &mut Vec<SourceSpan>) {
        spans.clear();
        let conversion = self.convert(raw, rate, channels, output_rate, out);
        if output_rate == 0 || rate == 0 || !(1..=2).contains(&channels) { return; }
        let stride = channels as usize * 2;
        let clock = u64::from(output_rate);
        let step = u64::from(rate);
        let carried_until = (conversion.before.div_ceil(stride) as u64 * clock).saturating_sub(conversion.first_phase);
        let carried = (carried_until.div_ceil(step) as usize).min(conversion.appended);
        let prev_arrival = self.prev_arrival;
        let lookahead = if self.cubic { 2 } else { 1 };
        for offset in 0..carried {
            let phase = conversion.first_phase + offset as u64 * step;
            let frame_index = (phase / clock) as usize;
            let start = frame_index * stride;
            let end = start + stride * (1 + usize::from(phase % clock != 0) * lookahead);
            let mut oldest = self.arrivals[start..end.min(conversion.before)]
                .iter().flatten().copied().fold(arrival, Instant::min);
            if self.cubic && frame_index == 0 && phase % clock != 0 {
                if let Some(prev) = prev_arrival {
                    oldest = oldest.min(prev);
                }
            }
            if let Some(last) = spans.last_mut().filter(|span| span.oldest_input == oldest) {
                last.frames += 1;
            } else {
                spans.push(SourceSpan { first_frame: offset, frames: 1, oldest_input: oldest });
            }
        }
        if conversion.appended > carried {
            let frames = conversion.appended - carried;
            if let Some(last) = spans.last_mut().filter(|span| span.oldest_input == arrival) {
                last.frames += frames;
            } else {
                spans.push(SourceSpan { first_frame: carried, frames, oldest_input: arrival });
            }
        }
        let previous = self.arrivals;
        if self.cubic && conversion.consumed > 0 {
            let last_start = (conversion.consumed - 1) * stride;
            let last_end = last_start + stride;
            self.prev_arrival = Some(
                (last_start..last_end)
                    .filter_map(|i| if i < conversion.before { previous[i] } else { Some(arrival) })
                    .fold(arrival, Instant::min),
            );
        }
        for (offset, time) in self.arrivals.iter_mut().take(self.bytes.len()).enumerate() {
            let index = conversion.consumed * stride + offset;
            *time = if index < conversion.before { previous[index] } else { Some(arrival) };
        }
    }

    fn convert(&mut self, raw: &[u8], rate: u32, channels: u8, output_rate: u32, out: &mut VecDeque<i16>) -> Conversion {
        self.select_format(rate, channels, output_rate);
        if output_rate == 0 || rate == 0 || !(1..=2).contains(&channels) { return Conversion::default(); }
        let skip = self.skip_prefix.min(raw.len());
        self.skip_prefix -= skip;
        let raw = &raw[skip..];
        let stride = channels as usize * 2;
        let before = self.bytes.len();
        self.bytes.extend_from_slice(raw);
        let frames = self.bytes.len() / stride;
        if rate == output_rate {
            for frame in self.bytes.chunks_exact(stride) {
                out.push_back(i16::from_le_bytes([frame[0], frame[1]]));
                out.push_back(i16::from_le_bytes([frame[stride - 2], frame[stride - 1]]));
            }
            self.bytes.drain(..frames * stride);
            return Conversion { before, consumed: frames, appended: frames, first_phase: 0 };
        }
        let clock = u64::from(output_rate);
        let step = u64::from(rate);
        let first_phase = self.phase;
        let read_lane = |bytes: &[u8], frame: usize, lane: usize| -> i16 {
            let offset = frame * stride + lane;
            i16::from_le_bytes([bytes[offset], bytes[offset + 1]])
        };
        if self.cubic {
            loop {
                let index = (self.phase / clock) as usize;
                let fraction = (self.phase % clock) as u64;
                let needed_end = if fraction == 0 { index } else { index + 2 };
                if needed_end >= frames { break; }
                let t = fraction as f64 / clock as f64;
                for (ch, lane) in [0, stride - 2].into_iter().enumerate() {
                    let sample = if fraction == 0 {
                        read_lane(&self.bytes, index, lane)
                    } else {
                        let y1 = read_lane(&self.bytes, index, lane) as f64;
                        let y0 = if index > 0 {
                            read_lane(&self.bytes, index - 1, lane) as f64
                        } else {
                            self.prev_sample.map_or(y1, |p| p[ch] as f64)
                        };
                        let y2 = read_lane(&self.bytes, index + 1, lane) as f64;
                        let y3 = read_lane(&self.bytes, index + 2, lane) as f64;
                        catmull_rom(y0, y1, y2, y3, t)
                    };
                    out.push_back(sample);
                }
                self.phase += step;
            }
        } else {
            loop {
                let index = (self.phase / clock) as usize;
                let fraction = (self.phase % clock) as i64;
                let next = index + usize::from(fraction != 0);
                if next >= frames { break; } // Wait for the next packet's interpolation endpoint.
                for lane in [0, stride - 2] {
                    let read = |frame| read_lane(&self.bytes, frame, lane) as i64;
                    let weighted = read(index) * (clock as i64 - fraction) + read(next) * fraction;
                    out.push_back((weighted / clock as i64) as i16);
                }
                self.phase += step;
            }
        }
        let appended = ((self.phase - first_phase) / step) as usize;
        let consumed = frames.min((self.phase / clock) as usize);
        if self.cubic && consumed > 0 {
            let last = consumed - 1;
            self.prev_sample = Some([
                read_lane(&self.bytes, last, 0),
                read_lane(&self.bytes, last, stride - 2),
            ]);
        }
        self.bytes.drain(..consumed * stride);
        self.phase -= consumed as u64 * clock;
        Conversion { before, consumed, appended, first_phase }
    }
}

#[inline]
fn catmull_rom(y0: f64, y1: f64, y2: f64, y3: f64, t: f64) -> i16 {
    let a = -0.5 * y0 + 1.5 * y1 - 1.5 * y2 + 0.5 * y3;
    let b = y0 - 2.5 * y1 + 2.0 * y2 - 0.5 * y3;
    let c = -0.5 * y0 + 0.5 * y2;
    let d = y1;
    let val = (((a * t + b) * t + c) * t + d).round();
    val.clamp(i16::MIN as f64, i16::MAX as f64) as i16
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn partial_source_frames_do_not_cross_formats_or_restarts() {
        let mut converter = PcmToStereo::default();
        let mut out = VecDeque::new();
        converter.push(&[99], 44_100, 2, 48000, &mut out);
        converter.push(&[10, 0, 20], 48_000, 2, 48000, &mut out);
        assert!(out.is_empty());
        converter.push(&[0], 48_000, 2, 48000, &mut out);
        assert_eq!(out, [10, 20]);
        converter.push(&[99], 48_000, 1, 48000, &mut out);
        converter.clear();
        converter.push(&[30, 0], 48_000, 1, 48000, &mut out);
        assert_eq!(out, [10, 20, 30, 30]);
    }

    #[test]
    fn consecutive_skips_stop_at_the_next_frame_and_reset_with_format_or_source() {
        let mut converter = PcmToStereo::default();
        let mut out = VecDeque::new();
        converter.skip_input(1, 48_000, 2, 48_000);
        converter.skip_input(2, 48_000, 2, 48_000);
        converter.push(&[255, 10, 0, 20, 0], 48_000, 2, 48_000, &mut out);
        assert_eq!(out, [10, 20]);

        converter.skip_input(1, 48_000, 2, 48_000);
        converter.push(&30i16.to_le_bytes(), 48_000, 1, 48_000, &mut out);
        assert_eq!(out, [10, 20, 30, 30]);

        converter.skip_input(1, 48_000, 1, 48_000);
        converter.clear();
        converter.push(&40i16.to_le_bytes(), 48_000, 1, 48_000, &mut out);
        assert_eq!(out, [10, 20, 30, 30, 40, 40]);
    }

    #[test]
    fn stereo_conversion_is_chunk_invariant_at_both_mix_rates() {
        let frames: Vec<_> = (0..48000).flat_map(|i| [(i%30000) as i16,-((i%30000) as i16)]).collect();
        let bytes: Vec<_> = frames.iter().flat_map(|n| n.to_le_bytes()).collect();
        for (source, target, expected_frames) in [(48000,44100,44100),(44100,44100,48000),(48000,48000,48000)] {
            for chunk in [1,703,4096,bytes.len()] {
                let mut converter = PcmToStereo::default();
                let mut result = VecDeque::new();
                for part in bytes.chunks(chunk) { converter.push(part,source,2,target,&mut result); }
                assert_eq!(result.len(),expected_frames*2);
                if source==target { assert_eq!(result.make_contiguous(),frames.as_slice()); }
                else {
                    for (i,pair) in result.make_contiguous().chunks_exact(2).enumerate() {
                        let pos=i*48000;
                        let a=frames[2*(pos/44100)] as i64;
                        let b=frames[2*(pos/44100+1)] as i64;
                        let frac=(pos%44100) as i64;
                        let sample=((a*(44100-frac)+b*frac)/44100) as i16;
                        assert_eq!(pair,[sample,-sample]);
                    }
                }
            }
        }
    }

    #[test]
    fn cubic_resampler_is_chunk_invariant_and_cleaner_than_linear_on_44k_to_48k_sine() {
        let freq = 9_500.0_f64;
        let src_rate = 44_100.0_f64;
        let dst_rate = 48_000.0_f64;
        let n_src = 4410usize; // 100 ms
        let frames: Vec<i16> = (0..n_src).flat_map(|i| {
            let s = (24_000.0 * (2.0 * std::f64::consts::PI * freq * i as f64 / src_rate).sin()).round() as i16;
            [s, -s]
        }).collect();
        let bytes: Vec<u8> = frames.iter().flat_map(|n| n.to_le_bytes()).collect();

        // 1) Bit-exact chunk invariance across arbitrary packet splits.
        let mut full_cubic = VecDeque::new();
        PcmToStereo::cubic().push(&bytes, 44_100, 2, 48_000, &mut full_cubic);
        for chunk in [1, 703, 4096] {
            let mut conv = PcmToStereo::cubic();
            let mut out = VecDeque::new();
            for part in bytes.chunks(chunk) {
                conv.push(part, 44_100, 2, 48_000, &mut out);
            }
            assert_eq!(out, full_cubic, "cubic resampler must be chunk-invariant for chunk={chunk}");
        }

        // 2) Substantially lower RMS error than 2-point linear interpolation on high-frequency sine.
        let mut full_linear = VecDeque::new();
        PcmToStereo::default().push(&bytes, 44_100, 2, 48_000, &mut full_linear);
        let compare_frames = (full_cubic.len() / 2).min(full_linear.len() / 2).saturating_sub(20);
        assert!(compare_frames > 4000);
        let rms_err = |buf: &VecDeque<i16>| -> f64 {
            let sum_sq: f64 = (20..compare_frames).map(|i| {
                let expected = 24_000.0 * (2.0 * std::f64::consts::PI * freq * i as f64 / dst_rate).sin();
                let diff = buf[i * 2] as f64 - expected;
                diff * diff
            }).sum();
            (sum_sq / (compare_frames - 20) as f64).sqrt()
        };
        let linear_err = rms_err(&full_linear);
        let cubic_err = rms_err(&full_cubic);
        assert!(cubic_err < linear_err * 0.35, "cubic RMS error ({cubic_err:.1}) should be <35% of linear ({linear_err:.1})");
    }

    #[test]
    fn cubic_resampler_propagates_stale_prev_sample_arrival_timestamp() {
        let mut conv = PcmToStereo::cubic();
        let mut out = VecDeque::new();
        let mut spans = Vec::new();
        let now = Instant::now();
        let stale = now - std::time::Duration::from_millis(200);
        // Push 4 stereo frames from a stale chunk; cubic consumes early frames and records prev_arrival = stale.
        let stale_bytes: Vec<u8> = [100i16, 100, 200, 200, 300, 300, 400, 400]
            .into_iter().flat_map(i16::to_le_bytes).collect();
        conv.push_timed(&stale_bytes, 44_100, 2, 48_000, &mut out, stale, &mut spans);
        assert!(conv.prev_arrival == Some(stale));

        // Next fresh chunk starts interpolating with y0 = prev_sample; first span must carry stale timestamp.
        let fresh_bytes: Vec<u8> = [500i16, 500, 600, 600, 700, 700, 800, 800]
            .into_iter().flat_map(i16::to_le_bytes).collect();
        conv.push_timed(&fresh_bytes, 44_100, 2, 48_000, &mut out, now, &mut spans);
        assert!(!spans.is_empty());
        assert_eq!(spans[0].oldest_input, stale);
        assert_eq!(spans.last().unwrap().oldest_input, now);
    }
}
