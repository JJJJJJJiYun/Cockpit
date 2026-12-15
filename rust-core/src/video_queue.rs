//! Bound encoded video backlog before the main video pump without interrupting TCP writes.
use std::collections::VecDeque;
use std::sync::Arc;
use std::time::Duration;

use parking_lot::Mutex;
use tokio::sync::mpsc;
use tokio::time::Instant;

use crate::engine::SourceEvent;
use crate::video_format::FrameOrigin;

const MAX_AGE: Duration = Duration::from_millis(300);
pub(crate) const MAX_FRAMES: usize = 32;
const MAX_BYTES: usize = 16 * 1024 * 1024;

#[derive(Clone)]
pub(crate) struct Sender {
    wake: mpsc::Sender<()>,
    observer: Observer,
}

pub(crate) struct Receiver {
    wake: mpsc::Receiver<()>,
    observer: Observer,
    last_dequeue_age_ms: Option<u64>,
}

#[derive(Clone, Default)]
pub(crate) struct Observer(Arc<Mutex<State>>);

#[derive(Default)]
struct State {
    events: VecDeque<SourceEvent>,
    closed: bool,
    dropped_frames: usize,
    dropped_bytes: usize,
    dropped_oldest_ms: u64,
    // Only video events have timestamps. Control events retain their FIFO order.
    queued_at: VecDeque<Instant>,
    queued_bytes: usize,
    dequeue_connection: Option<u64>,
    dequeued_frames: u64,
    last_dequeued_ms: Option<u64>,
    max_dequeued_ms: Option<u64>,
    last_report: Option<Instant>,
}

pub(crate) struct Report {
    connection_id: u64,
    queued_frames: usize,
    queued_bytes: usize,
    oldest_ms: Option<u64>,
    dequeued_frames: u64,
    last_dequeued_ms: Option<u64>,
    max_dequeued_ms: Option<u64>,
}

pub(crate) fn channel() -> (Sender, Receiver) {
    let (tx, rx) = mpsc::channel(1);
    let observer = Observer::default();
    (Sender { wake: tx, observer: observer.clone() }, Receiver { wake: rx, observer, last_dequeue_age_ms: None })
}

fn frame_bytes(event: &SourceEvent) -> Option<usize> {
    match event {
        SourceEvent::VideoFrame { data, .. } | SourceEvent::VideoFrameTagged { data, .. } => Some(data.len()),
        _ => None,
    }
}

fn is_generation_boundary(event: &SourceEvent) -> bool {
    matches!(
        event,
        SourceEvent::EncoderResolution { .. }
            | SourceEvent::ResetVideoSource(_)
            | SourceEvent::ReplayVideoSource
    )
}

fn is_complete_live_keyframe(event: &SourceEvent) -> bool {
    match event {
        SourceEvent::VideoFrame { data, .. } => has_h264_config_and_idr(data),
        SourceEvent::VideoFrameTagged { data, codec, origin, .. } => {
            *origin == crate::video_format::FrameOrigin::Live && match codec {
                crate::video_format::VideoCodec::H264 => has_h264_config_and_idr(data),
                crate::video_format::VideoCodec::Hevc => has_hevc_config_and_idr(data),
            }
        }
        _ => false,
    }
}

fn has_h264_config_and_idr(data: &[u8]) -> bool {
    let (mut sps, mut pps, mut idr) = (false, false, false);
    for nal in crate::screen::annexb_nals(data) {
        match crate::screen::nal_type(nal) {
            7 => sps = true,
            8 => pps = true,
            5 => idr = true,
            _ => {}
        }
    }
    sps && pps && idr
}

fn has_hevc_config_and_idr(data: &[u8]) -> bool {
    let (mut vps, mut sps, mut pps, mut idr) = (false, false, false, false);
    for nal in crate::screen::annexb_nals(data) {
        if nal.is_empty() { continue; }
        match (nal[0] >> 1) & 0x3f {
            32 => vps = true,
            33 => sps = true,
            34 => pps = true,
            19 | 20 | 21 => idr = true,
            _ => {}
        }
    }
    vps && sps && pps && idr
}

impl Sender {
    pub fn send(&self, event: SourceEvent) -> Result<(), mpsc::error::SendError<SourceEvent>> {
        let mut state = self.observer.0.lock();
        if state.closed { return Err(mpsc::error::SendError(event)); }
        // Replay resets both the converter and sender. Superseded pictures
        // must not crowd the replacement GOP or trigger live backlog recovery.
        if matches!(event, SourceEvent::ReplayVideoSource) && !state.queued_at.is_empty() {
            state.clear_video();
        }
        if let Some(bytes) = frame_bytes(&event) {
            let now = Instant::now();
            state.prefer_live_sync(&event, now);
            state.expire_video(now);
            if state.queued_at.len() >= MAX_FRAMES || state.queued_bytes + bytes > MAX_BYTES {
                state.trim_to_latest_keyframe_or_discard(now, bytes);
            }
            if bytes <= MAX_BYTES {
                state.queued_at.push_back(now);
                state.queued_bytes += bytes;
                state.events.push_back(event);
            } else {
                state.dropped_frames += 1;
                state.dropped_bytes += bytes;
            }
        } else {
            state.events.push_back(event);
        }
        let _ = self.wake.try_send(());
        Ok(())
    }
}

impl Receiver {
    pub fn last_dequeue_age_ms(&self) -> Option<u64> {
        self.last_dequeue_age_ms
    }

    pub fn observer(&self) -> Observer {
        self.observer.clone()
    }

    // The pump checks this before sending any already-converted output.
    pub fn take_discontinuity(&mut self) -> Option<SourceEvent> {
        let mut state = self.observer.0.lock();
        state.expire_video(Instant::now());
        state.take_discontinuity()
    }

    pub async fn recv(&mut self, connection: Option<u64>) -> Option<SourceEvent> {
        self.last_dequeue_age_ms = None;
        loop {
            {
                let mut state = self.observer.0.lock();
                let now = Instant::now();
                state.expire_video(now);
                if let Some(gap) = state.take_discontinuity() { return Some(gap); }
                if let Some(event) = state.events.pop_front() {
                    if let Some(bytes) = frame_bytes(&event) {
                        let queued = state.queued_at.pop_front().expect("each video event has a timestamp");
                        let age = (now - queued).as_millis() as u64;
                        self.last_dequeue_age_ms = Some(age);
                        state.queued_bytes -= bytes;
                        if state.dequeue_connection != connection {
                            state.reset_dequeues();
                            state.dequeue_connection = connection;
                        }
                        if connection.is_some() {
                            state.dequeued_frames += 1;
                            state.last_dequeued_ms = Some(age);
                            state.max_dequeued_ms = Some(state.max_dequeued_ms.unwrap_or(0).max(age));
                        }
                    }
                    return Some(event);
                }
                if self.wake.is_closed() { return None; }
            }
            let _ = self.wake.recv().await;
        }
    }
}

impl Drop for Receiver {
    fn drop(&mut self) {
        let mut state = self.observer.0.lock();
        state.closed = true;
        self.wake.close();
        state.events.clear();
        state.queued_at.clear();
        state.queued_bytes = 0;
    }
}

impl State {
    // A replay burst and the source's response can reach us in the same
    // scheduler turn. Reclaim the old GOP at a live random access point,
    // before the following delta can evict that sync frame as backlog.
    fn prefer_live_sync(&mut self, incoming: &SourceEvent, now: Instant) {
        let SourceEvent::VideoFrameTagged { origin: FrameOrigin::Live, codec, data, .. } = incoming else { return; };
        if self.queued_at.is_empty() || !matches!(
            self.events.iter().find(|ev| frame_bytes(ev).is_some()),
            Some(SourceEvent::VideoFrameTagged { origin: FrameOrigin::Cached, .. })
        ) { return; }
        use crate::screen::{recovery_access_unit, RecoveryAccessUnit};
        use crate::video_format::VideoCodec;
        let nals = crate::screen::annexb_nals(data);
        if crate::screen::keyframe::sync_frame(*codec, &nals).is_none() { return; }
        // The normal CarWith path includes parameters on every sync. Don't
        // rescan cached pictures or let an old parameter timestamp expire it.
        let configured = match codec {
            VideoCodec::H264 => [7, 8].iter().all(|&kind| nals.iter().any(|nal| crate::screen::nal_type(nal) == kind)),
            VideoCodec::Hevc => (32..=34).all(|kind| nals.iter().any(|nal| crate::hevc::nal_type(nal) == Some(kind))),
        };
        if configured {
            self.clear_video();
            return;
        }
        // Keep controls and standalone parameter sets for bare IDRs. Remove
        // dependent pictures too, including live deltas from the old GOP.
        let mut kept = 0;
        self.events.retain(|ev| {
            let Some(bytes) = frame_bytes(ev) else { return true; };
            if let SourceEvent::VideoFrameTagged { data, codec: prior, origin, .. } = ev {
                if prior == codec && matches!(recovery_access_unit(*prior, data, *origin), RecoveryAccessUnit::Parameters) {
                    // Only decoder configuration carries over to the new GOP.
                    // Its old replay deadline must not expire a fresh bare IDR.
                    self.queued_at[kept] = now;
                    kept += 1;
                    return true;
                }
            }
            self.queued_bytes -= bytes;
            self.queued_at.remove(kept);
            false
        });
    }

    fn expire_video(&mut self, now: Instant) {
        if self.queued_at.front().is_some_and(|at| now - *at >= MAX_AGE) {
            self.trim_to_latest_keyframe_or_discard(now, 0);
        }
    }

    /// Prefer trimming only frames older than the latest fresh complete live keyframe in the
    /// current codec generation so short bursts recover immediately without waiting seconds for a new IDR.
    fn trim_to_latest_keyframe_or_discard(&mut self, now: Instant, incoming_bytes: usize) {
        let mut video_index = self.queued_at.len();
        let mut keep_event_idx: Option<usize> = None;
        let mut keep_video_idx: Option<usize> = None;
        let mut kept_frames = 0usize;
        let mut kept_bytes = 0usize;
        for (idx, event) in self.events.iter().enumerate().rev() {
            if is_generation_boundary(event) { break; }
            let Some(bytes) = frame_bytes(event) else { continue; };
            video_index -= 1;
            let at = self.queued_at[video_index];
            if now.saturating_duration_since(at) >= MAX_AGE { break; }
            kept_frames += 1;
            kept_bytes += bytes;
            if kept_frames >= MAX_FRAMES || kept_bytes + incoming_bytes > MAX_BYTES { break; }
            if is_complete_live_keyframe(event) {
                keep_event_idx = Some(idx);
                keep_video_idx = Some(video_index);
                break;
            }
        }
        let (Some(keep_event), Some(keep_video)) = (keep_event_idx, keep_video_idx) else {
            self.discard_video(now);
            return;
        };
        if keep_video == 0 {
            // The head frame itself is the latest keyframe and still overflows; discard all.
            self.discard_video(now);
            return;
        }
        if let Some(oldest) = self.queued_at.front() {
            self.dropped_oldest_ms = self.dropped_oldest_ms.max((now - *oldest).as_millis() as u64);
        }
        for _ in 0..keep_video {
            self.queued_at.pop_front();
        }
        let mut dropped_frames = 0usize;
        let mut dropped_bytes = 0usize;
        let mut new_events = VecDeque::with_capacity(self.events.len() - keep_video);
        for (idx, event) in self.events.drain(..).enumerate() {
            if idx < keep_event {
                if let Some(bytes) = frame_bytes(&event) {
                    dropped_frames += 1;
                    dropped_bytes += bytes;
                    continue;
                }
            }
            new_events.push_back(event);
        }
        self.events = new_events;
        self.queued_bytes = self.queued_bytes.saturating_sub(dropped_bytes);
        self.dropped_frames += dropped_frames;
        self.dropped_bytes += dropped_bytes;
    }

    fn discard_video(&mut self, now: Instant) {
        if let Some(oldest) = self.queued_at.front() {
            self.dropped_oldest_ms = self.dropped_oldest_ms.max((now - *oldest).as_millis() as u64);
        }
        self.dropped_frames += self.queued_at.len();
        self.dropped_bytes += self.queued_bytes;
        self.clear_video();
    }

    fn clear_video(&mut self) {
        self.queued_at.clear();
        self.queued_bytes = 0;
        self.events.retain(|event| frame_bytes(event).is_none());
    }

    fn take_discontinuity(&mut self) -> Option<SourceEvent> {
        if self.dropped_frames == 0 { return None; }
        let retained_live_keyframe = self.events.iter()
            .take_while(|event| !is_generation_boundary(event))
            .find(|event| frame_bytes(event).is_some())
            .is_some_and(is_complete_live_keyframe);
        Some(SourceEvent::VideoBacklogDropped {
            frames: std::mem::take(&mut self.dropped_frames),
            bytes: std::mem::take(&mut self.dropped_bytes),
            oldest_ms: std::mem::take(&mut self.dropped_oldest_ms),
            retained_live_keyframe,
        })
    }

    fn reset_dequeues(&mut self) {
        self.dequeued_frames = 0;
        self.last_dequeued_ms = None;
        self.max_dequeued_ms = None;
    }
}

impl Observer {
    /// Called on the independent health tick, including while a frame write is pending.
    pub fn report(&self, connection: Option<u64>) -> Option<Report> {
        let connection_id = connection?;
        let mut state = self.0.lock();
        let current = state.dequeue_connection == connection;
        let dequeued_frames = if current { state.dequeued_frames } else { 0 };
        let now = Instant::now();
        let oldest_ms = state.queued_at.front().map(|at| now.duration_since(*at).as_millis() as u64);
        let max_dequeued_ms = if current { state.max_dequeued_ms } else { None };
        let slow = oldest_ms.unwrap_or(0).max(max_dequeued_ms.unwrap_or(0)) >= 100;
        let interval = Duration::from_secs(if slow { 2 } else { 10 });
        if state.last_report.is_some_and(|at| now.duration_since(at) < interval) { return None; }
        let report = Report {
            connection_id, queued_frames: state.queued_at.len(), queued_bytes: state.queued_bytes,
            oldest_ms, dequeued_frames, last_dequeued_ms: if current { state.last_dequeued_ms } else { None },
            max_dequeued_ms,
        };
        state.last_report = Some(now);
        if current { state.reset_dequeues(); }
        Some(report)
    }
}

impl Report {
    pub fn log(&self, generation: u64, mono_ms: u64) {
        let ms = |v: Option<u64>| v.map_or_else(|| "na".into(), |n| n.to_string());
        crate::emit_log(&format!(
            "VIDEO-QUEUE: gen={generation} connId={} mono_ms={mono_ms} stage=main_pump_input queued_frames={} queued_bytes={} oldest_queue_ms={} dequeued_frames={} last_dequeued_age_ms={} max_dequeued_age_ms={}",
            self.connection_id, self.queued_frames, self.queued_bytes, ms(self.oldest_ms),
            self.dequeued_frames, ms(self.last_dequeued_ms), ms(self.max_dequeued_ms),
        ));
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::video_format::{FrameOrigin, VideoCodec};
    use tokio::time::advance;

    #[tokio::test(start_paused = true)]
    async fn live_sync_preserves_control_order_and_only_needs_standalone_parameters_when_bare() {
        for (codec, config, sync, delta) in [
            (VideoCodec::H264, vec![0x67, 0x68], 0x65, 0x41),
            (VideoCodec::Hevc, vec![64, 66, 68], 38, 2),
        ] {
            for bare in [true, false] {
                let (tx, mut rx) = channel();
                let frame = |pts_us, origin, kinds: &[u8]| SourceEvent::VideoFrameTagged {
                    pts_us, origin, codec, projection_trace: 0,
                    data: kinds.iter().flat_map(|&k| [0, 0, 0, 1, k, 1, 8]).collect(),
                };
                tx.send(SourceEvent::ReplayVideoSource).unwrap();
                for &kind in &config { tx.send(frame(1, FrameOrigin::Cached, &[kind])).unwrap(); }
                tx.send(frame(2, FrameOrigin::Cached, &[sync])).unwrap();
                tx.send(SourceEvent::EncoderFrameRate(30)).unwrap();
                tx.send(frame(3, FrameOrigin::Live, &[delta])).unwrap();
                advance(MAX_AGE - Duration::from_millis(1)).await;
                let mut kinds = if bare { vec![] } else { config.clone() };
                kinds.push(sync);
                tx.send(frame(4, FrameOrigin::Live, &kinds)).unwrap();
                advance(Duration::from_millis(2)).await;
                tx.send(frame(5, FrameOrigin::Live, &[delta])).unwrap();
                drop(tx);
                let params = if bare { config.len() } else { 0 };
                let report = rx.observer().report(Some(1)).unwrap();
                assert_eq!(report.queued_frames, params + 2);
                assert_eq!(report.queued_bytes, (config.len() + 2) * 7);
                assert!(matches!(rx.recv(Some(1)).await, Some(SourceEvent::ReplayVideoSource)));
                for _ in 0..params {
                    assert!(matches!(rx.recv(Some(1)).await, Some(SourceEvent::VideoFrameTagged { pts_us: 1, .. })));
                }
                assert!(matches!(rx.recv(Some(1)).await, Some(SourceEvent::EncoderFrameRate(30))));
                for pts in [4, 5] {
                    assert!(matches!(rx.recv(Some(1)).await, Some(SourceEvent::VideoFrameTagged { pts_us, .. }) if pts_us == pts));
                }
                assert!(rx.recv(Some(1)).await.is_none());
            }
        }
    }

    #[tokio::test]
    async fn replay_replaces_pending_pictures_without_discarding_controls_or_signalling_congestion() {
        let (tx, mut rx) = channel();
        tx.send(SourceEvent::ResetVideoSource(7)).unwrap();
        for n in 0..MAX_FRAMES {
            tx.send(SourceEvent::VideoFrame { pts_us: n as u64, data: vec![0; 8] }).unwrap();
        }
        tx.send(SourceEvent::ReplayVideoSource).unwrap();
        tx.send(SourceEvent::VideoFrame { pts_us: 100, data: vec![1; 9] }).unwrap();
        let report = rx.observer().report(Some(1)).unwrap();
        assert_eq!((report.queued_frames, report.queued_bytes), (1, 9));
        assert!(rx.take_discontinuity().is_none());
        assert!(matches!(rx.recv(Some(1)).await, Some(SourceEvent::ResetVideoSource(7))));
        assert!(matches!(rx.recv(Some(1)).await, Some(SourceEvent::ReplayVideoSource)));
        assert!(matches!(rx.recv(Some(1)).await, Some(SourceEvent::VideoFrame { pts_us: 100, .. })));
    }

    #[tokio::test(start_paused = true)]
    async fn stale_backlog_drops_video_preserves_controls_and_accepts_fresh_frames() {
        let (tx, mut rx) = channel();
        tx.send(SourceEvent::VideoFrame { pts_us: 1, data: vec![1; 8] }).unwrap();
        tx.send(SourceEvent::EncoderResolution { width: 1280, height: 720, carwith: false, source_epoch: None }).unwrap();
        advance(Duration::from_millis(350)).await;
        tx.send(SourceEvent::VideoFrame { pts_us: 2, data: vec![2; 9] }).unwrap();
        assert!(matches!(rx.recv(Some(1)).await, Some(SourceEvent::VideoBacklogDropped { frames: 1, bytes: 8, .. })));
        assert!(matches!(rx.recv(Some(1)).await, Some(SourceEvent::EncoderResolution { width: 1280, height: 720, .. })));
        assert!(matches!(rx.recv(Some(1)).await, Some(SourceEvent::VideoFrame { pts_us: 2, .. })));
    }

    #[tokio::test]
    async fn producer_caps_video_bytes_and_count_even_during_a_pending_write() {
        let (tx, mut rx) = channel();
        for n in 0..96 {
            tx.send(SourceEvent::VideoFrame { pts_us: n, data: vec![0; 8] }).unwrap();
        }
        assert!(rx.observer().report(Some(1)).unwrap().queued_frames <= 32);
        assert!(matches!(rx.recv(Some(1)).await, Some(SourceEvent::VideoBacklogDropped { frames: 64, .. })));
        tx.send(SourceEvent::VideoFrame { pts_us: 2, data: vec![0; 16 * 1024 * 1024] }).unwrap();
        tx.send(SourceEvent::VideoFrame { pts_us: 3, data: vec![1] }).unwrap();
        assert!(rx.observer().0.lock().queued_bytes <= 16 * 1024 * 1024);
    }

    #[tokio::test(start_paused = true)]
    async fn source_frame_residence_survives_report_and_excludes_control_events() {
        let (tx, mut rx) = channel();
        tx.send(SourceEvent::VideoFrame { pts_us: 0, data: vec![1] }).unwrap();
        advance(Duration::from_millis(70)).await;
        tx.send(SourceEvent::VideoFrame { pts_us: 0, data: vec![2] }).unwrap();
        tx.send(SourceEvent::ResetVideoSource(1)).unwrap();
        advance(Duration::from_millis(10)).await;
        rx.recv(Some(7)).await.unwrap();
        assert_eq!(rx.last_dequeue_age_ms(), Some(80));
        rx.recv(Some(7)).await.unwrap();
        let report = rx.observer().report(Some(7)).unwrap();
        assert_eq!(report.max_dequeued_ms, Some(80));
        assert_eq!(rx.last_dequeue_age_ms(), Some(10));
        rx.recv(Some(7)).await.unwrap();
        assert_eq!(rx.last_dequeue_age_ms(), None);
    }

    #[tokio::test(start_paused = true)]
    async fn stalled_pump_reports_payload_bytes_and_oldest_monotonic_age() {
        let (tx, mut rx) = channel();
        let observer = rx.observer();
        tx.send(SourceEvent::VideoFrame { pts_us: 0, data: vec![1; 7] }).unwrap();
        tx.send(SourceEvent::ResetVideoSource(1)).unwrap();
        advance(Duration::from_millis(140)).await;
        tx.clone().send(SourceEvent::VideoFrameTagged {
            pts_us: 9000, codec: VideoCodec::H264, origin: FrameOrigin::Cached, data: vec![2; 3], projection_trace: 0,
        }).unwrap();
        advance(Duration::from_millis(60)).await;

        let sample = observer.report(Some(42)).expect("queued frames visible while pump stalls");
        assert_eq!((sample.queued_frames, sample.queued_bytes, sample.oldest_ms), (2, 10, Some(200)));
        assert!(matches!(rx.recv(Some(42)).await, Some(SourceEvent::VideoFrame { .. })));
        assert!(matches!(rx.recv(Some(42)).await, Some(SourceEvent::ResetVideoSource(1))));
        advance(Duration::from_secs(2)).await;
        let sample = observer.report(Some(42)).unwrap();
        assert_eq!((sample.queued_frames, sample.queued_bytes, sample.oldest_ms), (1, 3, Some(2060)));
        assert_eq!((sample.dequeued_frames, sample.max_dequeued_ms), (1, Some(200)));

        assert!(matches!(rx.recv(Some(42)).await, Some(SourceEvent::VideoBacklogDropped { frames: 1, .. })));
        assert!(observer.report(Some(42)).is_none(), "samples must be rate limited");
        advance(Duration::from_secs(10)).await;
        let sample = observer.report(Some(42)).unwrap();
        assert_eq!((sample.queued_frames, sample.queued_bytes, sample.oldest_ms), (0, 0, None));
        assert_eq!((sample.dequeued_frames, sample.max_dequeued_ms), (0, None));
        drop(tx);
        assert!(rx.recv(Some(42)).await.is_none());
    }

    #[tokio::test(start_paused = true)]
    async fn current_connection_does_not_report_a_previous_senders_dequeues() {
        let (tx, mut rx) = channel();
        let observer = rx.observer();
        tx.send(SourceEvent::VideoFrame { pts_us: 0, data: vec![1] }).unwrap();
        advance(Duration::from_millis(200)).await;
        rx.recv(Some(1)).await.unwrap();
        assert!(observer.report(None).is_none());
        let idle = observer.report(Some(2)).expect("active main TCP still reports an empty FIFO");
        assert_eq!(idle.connection_id, 2);
        assert_eq!((idle.queued_frames, idle.queued_bytes, idle.oldest_ms), (0, 0, None));
        assert_eq!((idle.dequeued_frames, idle.max_dequeued_ms, idle.last_dequeued_ms), (0, None, None));
        tx.send(SourceEvent::VideoFrame { pts_us: 0, data: vec![2] }).unwrap();
        advance(Duration::from_millis(15)).await;
        rx.recv(Some(2)).await.unwrap();
        tx.send(SourceEvent::VideoFrame { pts_us: 0, data: vec![] }).unwrap();
        rx.recv(Some(2)).await.unwrap();
        assert!(observer.report(Some(2)).is_none());
        advance(Duration::from_secs(10)).await;
        let sample = observer.report(Some(2)).unwrap();
        assert_eq!((sample.dequeued_frames, sample.max_dequeued_ms, sample.last_dequeued_ms), (2, Some(15), Some(0)));
    }

    fn h264_idr_with_config() -> Vec<u8> {
        vec![0, 0, 0, 1, 0x67, 0x42, 0, 0, 0, 1, 0x68, 0xce, 0, 0, 0, 1, 0x65, 0x88]
    }

    fn h264_p_frame() -> Vec<u8> {
        vec![0, 0, 0, 1, 0x41, 0x9a, 0x11, 0x22]
    }

    #[tokio::test(start_paused = true)]
    async fn overflow_preserves_latest_complete_h264_keyframe_and_following_frames() {
        let (tx, mut rx) = channel();
        for n in 0..25 {
            tx.send(SourceEvent::VideoFrame { pts_us: n, data: h264_p_frame() }).unwrap();
        }
        tx.send(SourceEvent::VideoFrame { pts_us: 25, data: h264_idr_with_config() }).unwrap();
        for n in 26..32 {
            tx.send(SourceEvent::VideoFrame { pts_us: n, data: h264_p_frame() }).unwrap();
        }
        // Frame 32 triggers MAX_FRAMES=32 overflow; frames 0..25 drop while IDR@25..32 stay intact.
        tx.send(SourceEvent::VideoFrame { pts_us: 32, data: h264_p_frame() }).unwrap();
        assert!(matches!(
            rx.recv(Some(1)).await,
            Some(SourceEvent::VideoBacklogDropped { frames: 25, retained_live_keyframe: true, .. })
        ));
        assert!(matches!(rx.recv(Some(1)).await, Some(SourceEvent::VideoFrame { pts_us: 25, .. })));
        for expected in 26..=32 {
            assert!(matches!(rx.recv(Some(1)).await, Some(SourceEvent::VideoFrame { pts_us, .. }) if pts_us == expected));
        }
    }

    #[tokio::test(start_paused = true)]
    async fn overflow_does_not_preserve_keyframe_across_generation_boundary() {
        let (tx, mut rx) = channel();
        tx.send(SourceEvent::VideoFrame { pts_us: 1, data: h264_idr_with_config() }).unwrap();
        tx.send(SourceEvent::EncoderResolution { width: 2736, height: 800, carwith: true, source_epoch: Some(1) }).unwrap();
        for n in 2..=32 {
            tx.send(SourceEvent::VideoFrame { pts_us: n, data: h264_p_frame() }).unwrap();
        }
        // Keyframe pts=1 was before EncoderResolution, so overflow must discard all 32 frames and keep the control event.
        tx.send(SourceEvent::VideoFrame { pts_us: 33, data: h264_p_frame() }).unwrap();
        assert!(matches!(
            rx.recv(Some(1)).await,
            Some(SourceEvent::VideoBacklogDropped { frames: 32, retained_live_keyframe: false, .. })
        ));
        assert!(matches!(rx.recv(Some(1)).await, Some(SourceEvent::EncoderResolution { width: 2736, height: 800, .. })));
        assert!(matches!(rx.recv(Some(1)).await, Some(SourceEvent::VideoFrame { pts_us: 33, .. })));
    }
}
