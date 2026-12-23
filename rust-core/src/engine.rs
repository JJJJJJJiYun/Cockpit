//! 引擎编排：**本机自绘界面（自采自编）→ AirPlay 推流** 的粘合层。
//!
//! 数据面：
//!  - 视频：Kotlin 侧 MediaCodec 出来的 H.264 Annex B（nativePushVideoFrame）→ ScreenSender
//!  - 音频：Kotlin 侧采集的 PCM（nativePushAudioPcm）→ 重采样 48kHz 立体声 → RTP
//!
//! 控制面：Kotlin 交来「已连上车机 AirPlay 端口的 control FD」+ socket 供给器，
//! 其余协商（/info、pair-verify、SETUP、RECORD、三条心跳）全部在本层闭环。
//!
//! 任务拓扑（单分发器 → 双泵，避免多消费者抢同一接收器）：
//!   nativePush* ─events─▶ demux ─video─▶ video pump ─▶ ScreenSender
//!                         └──audio─▶ audio pump ─▶ AudioOut(RTP)

use std::collections::VecDeque;
use std::io;
use std::sync::Arc;
use std::time::Duration;

use parking_lot::Mutex;
use tokio::sync::{mpsc, Notify};

use crate::airplay::{self, AirplayParams, SocketProvider, TouchInput};
use crate::audio_out::AudioOut;
use crate::audio_resource::PlaybackIntent;
use crate::audio_resample::PcmToStereo;
use crate::screen::ScreenSender;
use crate::video_format::FrameOrigin;
use crate::{emit_log, emit_stats, emit_state};

const RESOURCE_SNAPSHOT_BUDGET_MS: u64 = 250;
pub(crate) const MEDIA_SHUTDOWN_BUDGET_MS: u64 = crate::aux_audio::Controller::SHUTDOWN_BUDGET_MS
    + AudioPumpThread::STOP_BUDGET_MS + EngineTasks::SHUTDOWN_BUDGET_MS + RESOURCE_SNAPSHOT_BUDGET_MS;

async fn request_host_ui(control: &crate::rtsp::RtspChannel) -> Result<(), String> {
    let body = crate::bplist::encode(&crate::bplist::Value::dict(vec![
        ("type", crate::bplist::Value::str("requestUI")),
    ]));
    let reply = control.request("POST", "/command", &body, "application/x-apple-binary-plist", &[], Duration::from_secs(3)).await?;
    crate::resource_trace::validate_ack("REQUEST_UI", &reply)
}

/// 外部（Kotlin 侧）投喂给引擎的数据事件。
pub enum SourceEvent {
    CarWithTouch(TouchInput),
    RequestCarWithKeyFrame,
    EncoderFrameRate(u32),
    ResetVideoSource(u64),
    ReplayVideoSource,
    VideoBacklogDropped { frames: usize, bytes: usize, oldest_ms: u64, retained_live_keyframe: bool },
    RequestHostUi,
    RequestViewArea(crate::display_layout::ViewRequest),
    OfferFocus(crate::receiver_ui::FocusOffer),
    CancelSelfAsr(u64),
    RequestAudioOwnership(PlaybackIntent, std::time::Instant),
    PhoneMediaPlayback { playing: bool, at: std::time::Instant },
    PhoneMediaBoundary { at: std::time::Instant },
    MediaBoundary { generation: u64, at: std::time::Instant },
    /// 视频编码器产出一帧（H.264 Annex B，可能含 SPS/PPS/IDR）。
    VideoFrameTagged {
        pts_us: u64, data: Vec<u8>, codec: crate::video_format::VideoCodec, origin: FrameOrigin, projection_trace: u64,
        // Capture time for JNI input or original FIFO entry time for converted output.
        source_at: Option<tokio::time::Instant>,
    },
    /// 编码器画布尺寸变化（对齐 AirPlay VideoConfig 宽高）。
    EncoderResolution { width: u32, height: u32, carwith: bool, source_epoch: Option<u64> },
    /// 音频流开始（tts=true 表示提示音，参与闪避混音）。
    AudioInit { tts: bool, rate: u32, channels: u8 },
    VoiceAudioInit { rate:u32, channels:u8, generation:Option<u64> },
    VoiceAudioData { rate:u32, channels:u8, data:Vec<u8> },
    VoiceAudioStop,
    ResetNavigationAudio,
    NavigationRouteStarted,
    NavigationRouteEnded,
    AuxFallback { kind:crate::aux_setup::Kind, samples:Vec<i16> },
    /// 音频流停止。
    AudioStop { tts: bool },
    /// 一包 PCM（16-bit 小端，交错）。
    AudioData { tts: bool, rate: u32, channels: u8, data: Vec<u8>, received_at: std::time::Instant, capture_nanos: Option<u64>, media_lane: Option<MediaArrival> },
    MediaTransportState { lane: u64, active: bool },
}

#[cfg(test)]
impl SourceEvent {
    pub(crate) fn h264(pts_us: u64, data: Vec<u8>) -> Self {
        Self::VideoFrameTagged {
            pts_us, data, codec: crate::video_format::VideoCodec::H264, origin: FrameOrigin::Live,
            projection_trace: 0, source_at: None,
        }
    }
}

/// 引擎配置（SettingsStore.engineConfigJson 的反序列化目标）。
#[derive(Debug, Clone, serde::Deserialize)]
pub struct EngineConfig {
    pub device_id: String,
    #[serde(default)]
    pub wifi_mac_address: Option<String>,
    #[serde(default)]
    pub device_name: String,
    pub car_ip: String,
    pub airplay_port: u16,
    pub width: u32,
    pub height: u32,
    pub fps: u32,
    #[serde(default = "default_true")]
    pub enable_audio: bool,
    #[serde(default)]
    pub independent_navigation_audio: bool,
    #[serde(default)]
    pub software_aac_encoder: bool,
    #[serde(default)]
    pub audio_codec: String,
    #[serde(default)]
    pub video_codec: String,
    #[serde(default)]
    pub bmw_capabilities: bool,
    #[serde(default)]
    pub microphone_probe: bool,
    #[serde(default)]
    pub self_microphone_asr: bool,
    #[serde(skip)]
    pub input_generation: u64,
    #[serde(default)]
    pub carwith_microphone: bool,
    #[serde(default)]
    pub keep_alive_stats: bool,
    #[serde(default)]
    pub request_receiver_stats: bool,
    #[serde(default)]
    pub bmw_box_bootstrap: bool,
    #[serde(default)]
    pub skip_bluetooth_handoff: bool,
    #[serde(default)]
    pub cadillac_bluetooth_handoff: bool,
    #[serde(default)]
    pub m2pro_bluetooth_handoff: bool,
    #[serde(default)]
    pub m2pro_can_learn: bool,
    #[serde(default)]
    pub denso_outback_hint: bool,
    #[serde(default)]
    pub head_unit_profile: String,
    #[serde(default)]
    pub bmw_id85_siri_prewarm: bool,
    #[serde(default)]
    pub mbux_screen_bootstrap: bool,
    #[serde(default)]
    pub id9_screen_bootstrap: bool,
    #[serde(default)]
    pub nbt_audio_first: bool,
    #[serde(default)]
    pub mbux_media_compat: bool,
    /// CarWith 模式（2026-11-03）：视频/音频改由本机 CarLife（CarWith）的 H.264/PCM 提供，
    /// 不再使用自绘 UI 的编码器帧。
    #[serde(default)]
    pub carlife_source: bool,
    #[serde(default)]
    pub system_carlife_source: bool,
    #[serde(default)]
    pub system_carlife_call_audio: bool,
    #[serde(default, alias = "bmw_id85_self_call_audio")]
    pub self_call_audio: bool,
    #[serde(default)]
    pub hu_bt_address: String,
    #[serde(default)]
    pub hu_bt_name: String,
    #[serde(default)]
    pub hu_manufacturer: String,
    #[serde(default)]
    pub hu_model: String,
    #[serde(default)]
    pub carwith_source_owner: u64,
    #[serde(default)]
    pub carlife_receiver_theme: bool,
    #[serde(default)]
    pub bmw_disable_cluster_probe: bool,
    #[serde(default)]
    pub carwith_cached_canvas: bool,
    #[serde(default)]
    pub carwith_cached_max_fps: Option<u32>,
    #[serde(default)]
    pub carwith_recover_missing_first_frame: bool,
    #[serde(default)]
    pub carwith_source_max_edge: Option<u32>,
    #[serde(default)]
    pub carwith_navigation_token: u64,
    #[serde(default)]
    pub carwith_navigation_enabled: bool,
    #[serde(default)]
    pub carwith_stretch: bool,
    #[serde(default)]
    pub screen_resource_lifecycle: bool,
    #[serde(default)]
    pub desktop_receiver: bool,
    pub identity_path: String,
    #[serde(default)]
    pub receiver_id: Option<String>,
    #[serde(default)]
    pub receiver_model: Option<String>,
    #[serde(default)]
    pub receiver_previously_connected: bool,
    /// 接收端 `/info` 报 0x0 时的**触摸显示空间**宽/高（0 = 用协商的屏幕尺寸）。
    ///
    /// 旧接收端未上报有效像素尺寸时，HID 坐标按其配置的窗口空间换算
    /// （实测 2732x794）；不指定就会整体缩放偏移，表现为「按钮很难点上」。
    #[serde(default)]
    pub touch_display_w: u32,
    #[serde(default)]
    pub touch_display_h: u32,
    /// PC 接收端窗口在桌面上的矩形（HID 全局坐标），用于 /info 报 0x0 的情况。
    #[serde(default)]
    pub touch_left: u32,
    #[serde(default)]
    pub touch_top: u32,
    #[serde(default)]
    pub touch_right: u32,
    #[serde(default)]
    pub touch_bottom: u32,
}

impl EngineConfig {
    pub(crate) fn carwith_fps(&self) -> u32 {
        self.fps.clamp(1, 60)
    }

    pub(crate) fn carwith_source_max_edge(&self) -> Option<u32> {
        self.carwith_source_max_edge.filter(|edge| {
            self.carlife_source && !self.system_carlife_source && !self.denso_outback_hint &&
                (640..=1920).contains(edge)
        })
    }

    fn carlife_call_audio_enabled(&self) -> bool {
        self.carlife_source && (!self.system_carlife_source || self.system_carlife_call_audio)
    }

    fn call_audio_enabled(&self) -> bool {
        self.carlife_call_audio_enabled() || (!self.carlife_source && self.self_call_audio)
    }
}

#[cfg(test)]
#[test]
fn carlife_call_audio_is_opt_in_for_the_system_source() {
    let mut json = serde_json::json!({
        "device_id": "test", "car_ip": "127.0.0.1", "airplay_port": 7000,
        "width": 1920, "height": 720, "fps": 60, "identity_path": "unused",
    });
    let enabled = |json: &serde_json::Value| {
        serde_json::from_value::<EngineConfig>(json.clone())
            .unwrap()
            .call_audio_enabled()
    };
    assert!(!enabled(&json));
    json["system_carlife_call_audio"] = true.into();
    assert!(!enabled(&json));
    json["carlife_source"] = true.into();
    json.as_object_mut().unwrap().remove("system_carlife_call_audio");
    assert!(enabled(&json));
    json["system_carlife_source"] = true.into();
    assert!(!enabled(&json));
    json["system_carlife_call_audio"] = false.into();
    assert!(!enabled(&json));
    json["system_carlife_call_audio"] = true.into();
    assert!(enabled(&json));
    json["carlife_source"] = false.into();
    json["bmw_id85_self_call_audio"] = true.into();
    assert!(enabled(&json));
    json.as_object_mut().unwrap().remove("bmw_id85_self_call_audio");
    json["self_call_audio"] = true.into();
    assert!(enabled(&json));
    json["carlife_source"] = true.into();
    json["system_carlife_call_audio"] = false.into();
    assert!(!enabled(&json));
}

fn default_true() -> bool {
    true
}

pub(crate) fn route_display_key<T>(
    gateway: Option<(&crate::carlife::CarLifeHub, &Arc<crate::shutdown::EngineShutdown>)>,
    input: impl Into<crate::media_key::QueuedKey<T>>,
    local_key: impl FnOnce(crate::media_key::QueuedKey<T>),
) {
    let input = input.into();
    let key = input.usage;
    if let Some(code) = crate::media_key::skip::hard_key(key) {
        if let Some((hub, engine)) = gateway {
            let route = hub.track_key(engine, code, input.received_at, input.source);
            crate::emit_hid_log(&format!("MEDIA-KEY: native source={:?} key={code} route={route}", input.source));
        } else if input.source == crate::media_key::skip::Source::Hid {
            // Local iAP2 already goes to MusicBridge. A gateway key cannot fall through here.
            local_key(input);
        }
        return;
    }
    let hub = gateway.map(|(hub, _)| hub);
    if let Some(phone) = crate::consumer_hid::carwith_phone_key(key) {
        if input.expires.is_some_and(|at| std::time::Instant::now() >= at) {
            return;
        }
        if input.call_epoch.is_some_and(|epoch| epoch != crate::current_phone_call_epoch()) {
            return;
        }
        if let Some(hub) = hub.filter(|hub| !hub.is_system_source()) {
            hub.handle_phone_key_guarded(phone, input.expires, input.call_epoch);
        }
        return;
    }
    if crate::consumer_hid::is_phone_key(key) {
        if let Some(hub) = hub.filter(|hub| !hub.is_system_source()) { hub.handle_phone_key(key); }
        else { local_key(input); }
        return;
    }
    if !hub.is_some_and(|hub| hub.handle_console_key(key)) {
        local_key(input);
    }
}

#[cfg(test)]
pub(crate) fn route_display_key_guarded(
    gateway: Option<(&crate::carlife::CarLifeHub, &Arc<crate::shutdown::EngineShutdown>)>,
    key: u32,
    expires: Option<std::time::Instant>,
    call_epoch: Option<u64>,
    local_key: impl FnOnce(u32),
) {
    let mut queued = crate::media_key::QueuedKey::<()>::from(key);
    queued.expires = expires;
    queued.call_epoch = call_epoch;
    route_display_key(gateway, queued, |k| local_key(k.usage));
}

#[cfg(test)]
#[test]
fn phone_hid_reaches_local_call_control_and_retains_its_usage_page() {
    for key in [crate::consumer_hid::PHONE_HOOK, crate::consumer_hid::PHONE_DROP] {
        let mut received = None;
        route_display_key::<()>(None, key, |key| received = Some(key.usage));
        assert_eq!(received, Some(key));
    }
    for key in [crate::consumer_hid::CARWITH_PHONE_HOOK, crate::consumer_hid::CARWITH_PHONE_DROP] {
        let mut received = None;
        route_display_key::<()>(None, key, |key| received = Some(key.usage));
        assert_eq!(received, None, "CarWith-only phone fallback must never invoke local call control");
    }
}

const TARGET_RATE: u32 = 48_000;
const SPF: usize = 352; // AirPlay 每包样本帧（512 在真车无声）

fn session_auxiliary_input(cfg: &EngineConfig) -> crate::aux_audio::Input {
    // BMW MGU-77 iDrive 8.5 Path A (independent_navigation_audio=true):
    // Keep `retain_navigation = true` (zero-PCM filter, quiet tail, silence timeout, route-end drain,
    // and full call guards) and `box_prompt_teardown = true` so each prompt follows the BMW box (xiap2)
    // sequence: pre-SETUP `duckAudio` (0.0 dB when CarPlay owns main audio so local media stays at 100%
    // with `skip_local_duck=true`, or -12.0 dB when car FM owns main audio) -> `SETUP type=101` ->
    // `unduckAudio` -> `TEARDOWN type=101` -> 100ms call-guarded `unduckAudio` reassert.
    let bmw_box_navigation = cfg.head_unit_profile == "bmw_id85" && cfg.independent_navigation_audio;
    crate::aux_audio::Input::for_session(
        cfg.carlife_source && !cfg.system_carlife_source,
        bmw_box_navigation,
    )
    .with_box_prompt_teardown(bmw_box_navigation)
    .with_bmw_mixed_nav_balance(cfg.bmw_capabilities)
}

/// 引擎主入口：control FD → AirPlay 协商 → 双向泵。
///
/// 数据来源由 Kotlin 侧主动投喂（`nativePushVideoFrame` / `nativePushAudioPcm`），
/// 本层不再起任何随车 App 的回环网关：帧与音频都由 Kotlin 侧投喂。
#[allow(clippy::too_many_arguments)]
pub async fn run_engine(
    cfg: EngineConfig,
    control_stream: tokio::net::TcpStream,
    factory: Arc<dyn SocketProvider>,
    touch_tx: mpsc::UnboundedSender<TouchInput>,
    key_tx: mpsc::UnboundedSender<crate::media_key::QueuedKey>,
    mut key_rx: mpsc::UnboundedReceiver<crate::media_key::QueuedKey>,
    mut source_rx: mpsc::UnboundedReceiver<SourceEvent>,
    ring_state: tokio::sync::watch::Receiver<i64>,
    shutdown: Arc<crate::shutdown::EngineShutdown>,
    touch_size: Arc<Mutex<(u32, u32)>>,
    pipeline: Arc<Mutex<crate::pipeline::Pipeline>>,
    receiver_audio_generation: Arc<std::sync::atomic::AtomicU64>,
) -> Result<(), String> {
    let stop = shutdown.signal.clone();
    let mut tasks = EngineTasks::default();
    pipeline.lock().video_requested_fps = cfg.carwith_fps();
    emit_state("negotiating", "AirPlay 会话启动");
    // 触摸/按键通道：CarPlay 事件通道把车机操作送到这里，P1 起交给自绘 UI 处理。
    let _ = (&touch_tx, &key_tx);

    // ---- 分发器：外部事件 → 视频泵 / 音频泵 ----
    let (host_ui_tx, mut host_ui_rx) = mpsc::channel::<()>(1);
    let (focus_tx, mut focus_rx) = mpsc::channel(1);
    let (view_tx, view_rx) = mpsc::channel::<crate::display_layout::ViewRequest>(1);
    let (audio_claim_tx, mut audio_claim_rx) = mpsc::channel::<(PlaybackIntent, std::time::Instant)>(4);
    let (video_tx, video_rx) = crate::video_queue::channel();
    let video_queue_observer = video_rx.observer();
    let (audio_tx, audio_rx) = mpsc::unbounded_channel::<SourceEvent>();
    let fallback_audio_tx=audio_tx.clone();
    let auxiliary_input = Arc::new(session_auxiliary_input(&cfg));

    // ---- CarWith 模式：把本机 CarLife（CarWith）的 H.264 / PCM 灌进同一条事件流 ----
    // 与自绘 UI 的区别只在"源"：视频帧来源换成 CarLife 的 8240 通道，音频换成 9240/9241/9242。
    // 引擎下游（screen/audio pump、触摸反向）完全复用，不需要第二套实现。
    // The connection attempt owns the source; a media retry only replaces its subscriber.
    let prepared = if cfg.carlife_source {Some(crate::carwith_source::attach(cfg.carwith_source_owner)?)} else {None};
    let carwith_media_rate = prepared.as_ref().map(|source|source.media_rate.clone());
    pipeline.lock().source_cadence = prepared.as_ref().and_then(|source| source.cadence.clone());
    let carwith_display = prepared.as_ref().map(|source|source.display.clone());
    let carlife_theme = prepared.as_ref().and_then(|source| source.theme.clone());
    let microphone_probe = if cfg.carlife_source {
        prepared.as_ref().and_then(|source|source.microphone.clone())
    } else if cfg.self_microphone_asr {
        Some(Arc::new(crate::mic_probe::ProbeControl::for_self_asr(cfg.input_generation)))
    } else { cfg.microphone_probe.then(|| Arc::new(crate::mic_probe::ProbeControl::new())) };
    let mut carwith_hub = None;
    pipeline.lock().screen_source = prepared.as_ref().map(|source| Arc::downgrade(&source.hub));
    if let Some(source) = prepared {
            {
                let hub = source.hub;
                let mut life_events = source.events;
                carwith_hub = Some(hub.clone());
                let carwith_touch_size = touch_size.clone();
                let vtx = video_tx.clone();
                let atx = audio_tx.clone();
                let voice_keys = key_tx.clone();
                let carwith_ui = host_ui_tx.clone();
                let navigation_token = cfg.carwith_navigation_token;
                let carwith = !cfg.system_carlife_source;
                let source_pipeline = pipeline.clone();
                tasks.spawn(async move {
                    // Keep channel senders and the hub alive for the entire source task.
                    let _input = crate::carwith_source::InputLease(hub);
                    while let Some((ev, origin)) = life_events.recv().await {
                        match ev {
                            CarLifeEvent::GoToDesktop => {
                                let queued = carwith_ui.try_send(()).is_ok();
                                emit_log(&format!("CARWITH-UI: GO_TO_DESKTOP -> AirPlay requestUI queued={queued}"));
                            }
                            CarLifeEvent::SourceReset { .. } => {
                                let epoch = source_pipeline.lock().invalidate_external_video();
                                *carwith_touch_size.lock() = (0, 0);
                                crate::emit_carlife_media("");
                                crate::emit_carwith_navigation(navigation_token, None, true, None);
                                let _ = voice_keys.send(crate::voice_key::RESET.into());
                                let _ = vtx.send(SourceEvent::ResetVideoSource(epoch));
                                let _=atx.send(SourceEvent::AudioStop{tts:false});
                                let _=atx.send(SourceEvent::ResetNavigationAudio);
                                let _=atx.send(SourceEvent::VoiceAudioStop);
                            }
                            CarLifeEvent::VideoTransportRetired => {
                                let epoch = source_pipeline.lock().invalidate_external_video();
                                *carwith_touch_size.lock() = (0, 0);
                                let _ = vtx.send(SourceEvent::ResetVideoSource(epoch));
                            }
                            CarLifeEvent::VideoReplay => {let _=vtx.send(SourceEvent::ReplayVideoSource);}
                            CarLifeEvent::MediaInfo(json) => crate::emit_carlife_media(&json),
                            CarLifeEvent::NavigationReset => {
                                // The command connection closed, including retries of the same source.
                                crate::emit_carlife_media("");
                                crate::emit_carwith_navigation(navigation_token, None, true, None);
                            }
                            CarLifeEvent::NavigationAudioReset => { let _ = atx.send(SourceEvent::ResetNavigationAudio); }
                            CarLifeEvent::NavigationReplay(replay) => {
                                replay.with_current(|update, sampled_at| crate::emit_carwith_navigation(navigation_token, Some(update), false, Some(sampled_at)));
                            }
                            CarLifeEvent::Navigation(update) => {
                                match update.as_ref().map(|update| update.action) {
                                    Some(1) => { let _ = atx.send(SourceEvent::NavigationRouteStarted); }
                                    Some(3) => { let _ = atx.send(SourceEvent::NavigationRouteEnded); }
                                    _ => (),
                                }
                                crate::emit_carwith_navigation(navigation_token, update.as_ref(), false, None);
                            }
                            CarLifeEvent::VideoFrame { pts_us, data } => {
                                let _ = vtx.send(SourceEvent::VideoFrameTagged { pts_us, data, codec:crate::video_format::VideoCodec::H264, origin, projection_trace: 0, source_at: None });
                            }
                            CarLifeEvent::VideoFrameTagged { pts_us, data, codec } => {
                                let _=vtx.send(SourceEvent::VideoFrameTagged {pts_us,data,codec,origin,projection_trace:0,source_at:None});
                            }
                            CarLifeEvent::EncoderFrameRate(fps) => { let _ = vtx.send(SourceEvent::EncoderFrameRate(fps)); }
                            CarLifeEvent::EncoderResolution { width, height } => {
                                let size = (width, height);
                                let changed = *carwith_touch_size.lock() != size;
                                let source_epoch = {
                                    let mut pipeline = source_pipeline.lock();
                                    if changed { pipeline.invalidate_external_video() } else { pipeline.external_video_epoch }
                                };
                                *carwith_touch_size.lock() = size;
                                let _ = vtx.send(SourceEvent::EncoderResolution { width, height, carwith, source_epoch: Some(source_epoch) });
                            }
                            CarLifeEvent::VoiceAudioInit {rate,channels,generation} => {
                                let _=atx.send(SourceEvent::VoiceAudioInit {rate,channels,generation});
                            }
                            CarLifeEvent::VoiceAudioData {rate,channels,data} => {
                                let _=atx.send(SourceEvent::VoiceAudioData {rate,channels,data});
                            }
                            CarLifeEvent::VoiceAudioStop => {let _=atx.send(SourceEvent::VoiceAudioStop);}
                            CarLifeEvent::AudioInit { tts, rate, channels } => {
                                let _ = atx.send(SourceEvent::AudioInit { tts, rate, channels });
                            }
                            CarLifeEvent::AudioStop { tts } => {
                                let _ = atx.send(SourceEvent::AudioStop { tts });
                            }
                            CarLifeEvent::AudioData { tts, rate, channels, data, received_at, media_lane } => {
                                let _ = atx.send(SourceEvent::AudioData { tts, rate, channels, data, received_at, capture_nanos: None, media_lane });
                            }
                            CarLifeEvent::MediaTransportState { lane, active } => {
                                let _ = atx.send(SourceEvent::MediaTransportState { lane, active });
                            }
                            CarLifeEvent::Handshake => emit_log("CARLIFE: 握手完成（CarWith）"),
                            CarLifeEvent::ClientLeft { video } => {
                                emit_log(&format!("CARLIFE: 源端断开 video={video}"));
                            }
                        }
                    }
                });
            }
    }
    let voice_probe = if cfg.carlife_source { None } else { microphone_probe.clone() };
    let key_engine = shutdown.clone();
    let input_hub=carwith_hub.clone();
    let carwith_voice=cfg.carlife_source;
    let system_voice_enabled=cfg.carlife_source && cfg.system_carlife_source;
    let bmw_id85_siri_prewarm = cfg.bmw_id85_siri_prewarm;
    let voice_auxiliary_input=auxiliary_input.clone();
    tasks.spawn(async move {
        let mut voice=crate::voice_key::VoiceKey::default();
        let mut system_voice=crate::voice_key::system::SystemVoiceKey::default();
        let mut voice_epoch=None;
        let system_clock=tokio::time::Instant::now();
        let send_system_voice=|epoch:Option<u64>,keys:Vec<u64>| {
            for key in keys {
                let Some(epoch)=epoch else {return false};
                let queued=input_hub.as_ref().is_some_and(|hub| hub.system_voice_key_for_epoch(epoch,key));
                if !queued {return false;}
                if key==0x21 {voice_auxiliary_input.mark_user_intent();}
            }
            true
        };
        let clock=std::time::Instant::now();
        loop {
            let deadline=system_voice.deadline().map(|at|system_clock+Duration::from_millis(at));
            tokio::select! {
                biased;
                _=key_engine.wait()=>return,
                key=key_rx.recv()=>match key {
                    Some(key) if key.usage == crate::voice_key::RESET=>{voice.reset();system_voice.reset();voice_epoch=None;},
                    Some(key)=>{
                        if let Some(event)=crate::voice_key::event(key.usage) {
                            if system_voice_enabled {
                                let epoch=input_hub.as_ref().and_then(|hub|hub.system_voice_epoch());
                                if epoch!=voice_epoch {system_voice.reset();voice_epoch=epoch;}
                                if epoch.is_none() {continue;}
                                let keys=system_voice.receive(event,system_clock.elapsed().as_millis() as u64,bmw_id85_siri_prewarm);
                                if !send_system_voice(epoch,keys) {system_voice.reset();}
                            } else if voice.receive(event,clock.elapsed().as_millis() as u64) {
                                crate::emit_hid_log(&format!("VOICE-KEY: action=Start source={}",if voice_probe.is_some() {"car-microphone-probe"} else if carwith_voice {"CarWith"} else {"phone-assistant"}));
                                if let Some(probe) = voice_probe.as_ref() {
                                    probe.toggle();
                                } else if carwith_voice {
                                    if let Some(hub)=input_hub.as_ref(){voice_auxiliary_input.mark_user_intent();hub.voice_start();}
                                } else {crate::emit_voice_assistant();}
                            }
                        } else {
                            let gateway = input_hub.as_deref().map(|hub| (hub, &key_engine));
                            route_display_key(gateway, key, |key| {
                                key.dispatch(crate::emit_media_key, crate::run_media_key);
                            });
                        }
                    },
                    None=>return,
                },
                _=async {tokio::time::sleep_until(deadline.unwrap()).await}, if deadline.is_some()=>{
                    let epoch=input_hub.as_ref().and_then(|hub|hub.system_voice_epoch());
                    if epoch!=voice_epoch {system_voice.reset();voice_epoch=epoch;continue;}
                    let keys=system_voice.advance(system_clock.elapsed().as_millis() as u64);
                    if !send_system_voice(epoch,keys) {system_voice.reset();}
                }
            }
        }
    });
    {
        let stop_d = stop.clone();
        let claims = audio_claim_tx.clone();
        let playback_input = auxiliary_input.clone();
        let microphone_cancel=microphone_probe.clone();
        tasks.spawn(async move {
            loop {
                tokio::select! {
                    _ = stop_d.notified() => return,
                    ev = source_rx.recv() => match ev {
                        Some(SourceEvent::RequestCarWithKeyFrame) => {
                            if let Some(hub) = &carwith_hub { hub.request_keyframe(); }
                        }
                        Some(SourceEvent::CarWithTouch(t)) => {
                            if let Some(hub) = &carwith_hub { hub.inject_touch_report(&t); }
                        }
                        Some(SourceEvent::CancelSelfAsr(id)) => {
                            if let Some(mic)=&microphone_cancel {mic.cancel_asr(id);}
                        }
                        Some(SourceEvent::RequestHostUi) => { let _ = host_ui_tx.try_send(()); }
                        Some(SourceEvent::OfferFocus(offer)) => { let _ = focus_tx.try_send(offer); }
                        Some(SourceEvent::RequestViewArea(request)) => { let _ = view_tx.try_send(request); }
                        Some(SourceEvent::RequestAudioOwnership(intent, at)) => {
                            if let Err(error) = claims.try_send((intent, at)) {
                                emit_log(&format!("AUDIO-RESOURCE: claim user=true queue rejected: {error}"));
                            }
                        }
                        Some(SourceEvent::PhoneMediaPlayback { playing, at }) => {
                            playback_input.observe_phone_playback(playing, at);
                            if !playing {
                                if let Some(generation) = playback_input.playback_boundary(at) {
                                    let _ = audio_tx.send(SourceEvent::MediaBoundary { generation, at });
                                }
                            }
                        }
                        Some(SourceEvent::PhoneMediaBoundary { at }) => {
                            if let Some(generation) = playback_input.playback_boundary(at) {
                                let _ = audio_tx.send(SourceEvent::MediaBoundary { generation, at });
                            }
                        }
                        Some(ev) => {
                            let to_audio = matches!(
                                ev,
                                SourceEvent::AudioInit { .. }
                                    | SourceEvent::VoiceAudioInit { .. }
                                    | SourceEvent::VoiceAudioData { .. }
                                    | SourceEvent::VoiceAudioStop
                                    | SourceEvent::ResetNavigationAudio
                                    | SourceEvent::NavigationRouteStarted | SourceEvent::NavigationRouteEnded
                                    | SourceEvent::AuxFallback{..}
                                    | SourceEvent::AudioStop { .. }
                                    | SourceEvent::AudioData { .. }
                            );
                            if to_audio {
                                if audio_tx.send(ev).is_err() { return; }
                            } else if video_tx.send(ev).is_err() {
                                return;
                            }
                        }
                        None => return,
                    },
                }
            }
        });
    }

    // ---- 视频泵 ----
    let (screen_ready_tx, screen_ready_rx) = mpsc::channel::<crate::screen_session::ScreenCommand>(2);
    let video_stats = Arc::new(Mutex::new(PumpStat::default()));
    tasks.spawn(video_pump(stop.clone(), video_stats.clone(), cfg.screen_resource_lifecycle,
        pipeline.clone(), screen_ready_rx, video_rx, cfg.carlife_source.then(|| cfg.head_unit_profile.clone()), cfg.carwith_fps(),
        cfg.carlife_source.then_some(cfg.carwith_source_owner), cfg.carwith_source_max_edge()));

    // ---- 音频泵：重采样 + 闪避混音 + RTP ----
    let (audio_out_tx, audio_out_rx) = tokio::sync::oneshot::channel::<AudioOut>();
    let audio_stats = Arc::new(Mutex::new(AudioPumpStat::default()));
    let (main_audio_tx, main_audio_rx) = mpsc::unbounded_channel();
    let audio_task = AudioPumpThread::start(shutdown.clone(), audio_pump(stop.clone(), audio_stats.clone(), audio_claim_tx.clone(),
        audio_out_rx, audio_rx, main_audio_rx, auxiliary_input.clone(), pipeline.clone()))
        .await.map_err(|error| format!("audio pump thread: {error}"))?;

    // ---- AirPlay 协商（控制 FD 已连接车机端口）----
    {
        let health=pipeline.clone(); let vs=video_stats.clone(); let aus=audio_stats.clone(); let signal=stop.clone();
        tasks.spawn(async move {
            let mut last_key=String::new();
            let mut last_video_sample = None;
            let mut last_audio_bytes=0u64;
            let mut last_audio_tick=tokio::time::Instant::now();
            let mut last_log=tokio::time::Instant::now()-Duration::from_secs(10);
            loop {
                let (packets, signal_packets, payload_bytes) = {
                    let audio = aus.lock();
                    (audio.packets, audio.signal_packets, audio.payload_bytes)
                };
                let (mut snapshot, queue_report) = {
                    let mut health = health.lock();
                    // The route-change diagnostic reads these same session totals.
                    health.audio_packets_written = packets;
                    health.audio_signal_packets = signal_packets;
                    let report = video_queue_observer.report(health.video_tcp.as_ref().map(|tcp| tcp.connection_id));
                    (health.snapshot(), report)
                };
                { let v=vs.lock(); snapshot.video_source_units=v.source_units; snapshot.video_frames_written=v.frames; }
                let now = tokio::time::Instant::now();
                if let Some((then, previous)) = last_video_sample.replace((now, snapshot.video_frames_written)) {
                    snapshot.video_actual_fps = Some(snapshot.video_frames_written.saturating_sub(previous) as f64 /
                        now.duration_since(then).as_secs_f64().max(0.001));
                }
                snapshot.audio_kbps=(payload_bytes.saturating_sub(last_audio_bytes) as f64 * 8.0 /
                    last_audio_tick.elapsed().as_secs_f64().max(0.001) / 1000.0).round() as u64;
                last_audio_bytes=payload_bytes;
                last_audio_tick=tokio::time::Instant::now();
                snapshot.wifi_iap2=crate::wifi_iap2::phase(snapshot.wifi_id);
                let now_ms=crate::timing::monotonic_nanos()/1_000_000;
                if let Some(report) = queue_report { report.log(snapshot.generation, now_ms); }
                if let Some(stats) = &snapshot.source_cadence {
                    let connection = snapshot.video_tcp.as_ref().map(|tcp| tcp.connection_id);
                    let report = stats.lock().report(connection, std::time::Instant::now());
                    if let Some(report) = report {
                        emit_log(&format!("CARWITH-CADENCE: gen={} monoMs={now_ms} {report}", snapshot.generation));
                    }
                }
                snapshot.timing.refresh_age(now_ms);
                if let Some(tcp)=snapshot.video_tcp.as_mut() {tcp.age_ms=now_ms.saturating_sub(tcp.sampled_ms);}
                if let Ok(json)=serde_json::to_string(&snapshot) { crate::emit_pipeline(&json); }
                let key=snapshot.stage_key();
                if key!=last_key || last_log.elapsed()>=Duration::from_secs(10) {
                    emit_log(&snapshot.summary()); last_key=key; last_log=tokio::time::Instant::now();
                }
                tokio::select! { _=signal.notified()=>return, _=tokio::time::sleep(Duration::from_secs(1))=>{} }
            }
        });
    }
    emit_state("negotiating", "AirPlay 协商开始");
    crate::traffic_qos::configure_control_cs6(&control_stream, "control");
    let (ctrl_r, ctrl_w) = control_stream.into_split();
    // 编码画布尺寸：/info 报到车机真实尺寸后写入，编码器回报后覆盖
    let encoder_size: Arc<Mutex<(u32, u32)>> =
        Arc::new(Mutex::new((cfg.width.max(2), cfg.height.max(2))));
    crate::aac::set_software_aac_enabled(cfg.software_aac_encoder);
    let call_audio_enabled = cfg.call_audio_enabled();
    let params = AirplayParams {
        car_ip: cfg.car_ip.clone(),
        airplay_port: cfg.airplay_port,
        device_id: cfg.device_id.clone(),
        wifi_mac_address: cfg.wifi_mac_address.clone(),
        device_name: if cfg.device_name.trim().is_empty() { "Cockpit".into() } else { cfg.device_name.clone() },
        identity_path: cfg.identity_path.clone(),
        receiver_id: cfg.receiver_id.clone(),
        receiver_model: cfg.receiver_model.clone(),
        receiver_previously_connected: cfg.receiver_previously_connected,
        enable_audio: cfg.enable_audio,
        call_audio_enabled,
        independent_navigation_audio: cfg.independent_navigation_audio,
        audio_codec: cfg.audio_codec.clone(),
        video_codec: cfg.video_codec.clone(),
        bmw_capabilities: cfg.bmw_capabilities,
        microphone_probe,
        keep_alive_stats: cfg.keep_alive_stats,
        request_receiver_stats: cfg.request_receiver_stats,
        bmw_box_bootstrap: cfg.bmw_box_bootstrap,
        skip_bluetooth_handoff: cfg.skip_bluetooth_handoff,
        cadillac_bluetooth_handoff: cfg.cadillac_bluetooth_handoff,
        m2pro_bluetooth_handoff: cfg.m2pro_bluetooth_handoff,
        m2pro_can_learn: cfg.m2pro_can_learn,
        denso_outback_hint: cfg.denso_outback_hint,
        head_unit_profile: cfg.head_unit_profile.clone(),
        mbux_screen_bootstrap: cfg.mbux_screen_bootstrap,
        id9_screen_bootstrap: cfg.id9_screen_bootstrap,
        nbt_audio_first: cfg.nbt_audio_first,
        mbux_media_compat: cfg.mbux_media_compat,
        desktop_receiver: cfg.desktop_receiver,
        width: cfg.width,
        height: cfg.height,
        // 接收端 /info 报 0x0 时的触摸显示空间（PC 侧联调用 --touch-display 指定）
        touch_display: match (cfg.touch_display_w, cfg.touch_display_h) {
            (w, h) if w > 0 && h > 0 => Some((w, h)),
            _ => None,
        },
        touch_rect: if cfg.touch_right > cfg.touch_left && cfg.touch_bottom > cfg.touch_top {
            Some((cfg.touch_left, cfg.touch_top, cfg.touch_right, cfg.touch_bottom))
        } else {
            None
        },
        // 与编码侧共用：/info 报到车机真实尺寸后写入，编码器回报后再覆盖
        encoder_size: encoder_size.clone(),
        touch_size: touch_size.clone(),
        carwith_display,
        carlife_theme,
        bmw_disable_cluster_probe: cfg.bmw_disable_cluster_probe,
        carwith_media_rate,
        carwith_stretch: cfg.carlife_source && cfg.carwith_stretch,
        system_carlife_source: system_voice_enabled,
        screen_resource_lifecycle: cfg.screen_resource_lifecycle,
        pipeline: pipeline.clone(),
    };
    let mut pending_cleanup = None;
    let outcome = tokio::select! {
        biased;
        _ = shutdown.wait() => {
            let iap_deadline = tokio::time::Instant::now() + crate::wifi_iap2::WifiIap2::DRAIN_BUDGET;
            audio_task.stop().await;
            if let Some(mut cleanup) = pending_cleanup {
                if shutdown.graceful() {
                    if let Some(iap) = cleanup.wifi_iap2.as_mut() { iap.drain_until(iap_deadline).await; }
                }
                cleanup.stop(shutdown.graceful()).await;
            }
            return Ok(());
        },
        result = airplay::negotiate(
        ctrl_r,
        ctrl_w,
        &params,
        factory,
        touch_tx,
        key_tx,
        shutdown.clone(),
        screen_ready_tx,
        &mut pending_cleanup,
        receiver_audio_generation.clone(),
        auxiliary_input.clone(),
        ) => match result {
            Ok(outcome) => outcome,
            Err(error) => {
                audio_task.stop().await;
                return Err(error);
            }
        },
    };

    drop(pending_cleanup); // The negotiated outcome now owns both channels.
    // Requests share the encrypted control channel, with their own CSeq; feedback continues independently.
    let mut auxiliary=outcome.aux_audio.map(|session| {
        let mut controller = crate::aux_audio::Controller::spawn(session,auxiliary_input.clone(),main_audio_tx.clone(),fallback_audio_tx,shutdown.clone());
        controller.arm_ringtone(main_audio_tx.clone(), ring_state);
        if call_audio_enabled { controller.arm_calls(main_audio_tx); }
        controller
    });
    let mut keepalive = outcome.keepalive;
    let mut teardown = outcome.teardown_streams;
    let resource_session = outcome.resource_session;
    let audio_stream_type = outcome.audio.as_ref().map(|audio| audio.stream_type());
    let had_audio = audio_stream_type.is_some();
    let audio_resource = outcome.audio_resource;
    let stop_audio_claim = stop.clone();
    tasks.spawn(async move {
        loop {
            tokio::select! {
                _ = stop_audio_claim.notified() => return,
                request = audio_claim_rx.recv() => {
                    let Some(first) = request else { return; };
                    let intent = fresh_audio_claim(first, &mut audio_claim_rx, &receiver_audio_generation);
                    if let Some((claim, at)) = intent.filter(|_| had_audio) {
                        let granted = tokio::select! {
                            _ = stop_audio_claim.notified() => {
                                emit_log(&format!("AUDIO-RESOURCE: claim {claim:?} cancelled by session stop"));
                                return;
                            }
                            granted = audio_resource.request(claim) => granted,
                        };
                        if granted { auxiliary_input.media_granted(); }
                        if matches!(claim, PlaybackIntent::Play(_)) && claim.is_current(&receiver_audio_generation) {
                            auxiliary_input.retry_rejected_media_on_playback_at(at);
                        }
                    } else if let Some((claim, _)) = intent {
                        emit_log(&format!("AUDIO-RESOURCE: claim {claim:?} skipped: no negotiated main audio"));
                    }
                }
            }
        }
    });
    let control = outcome.control;
    let view_control = control.clone();
    let view_stop = stop.clone();
    tasks.spawn(async move {
        tokio::select! {
            _ = view_stop.notified() => {}
            _ = crate::display_layout::send_requests(view_control, view_rx) => {}
        }
    });
    let close_control = control.clone();
    let stop_ui = stop.clone();
    tasks.spawn(async move {
        loop {
            tokio::select! {
                _ = stop_ui.notified() => return,
                offer = focus_rx.recv() => {
                    let Some(offer) = offer else { return; };
                    if let Some(session) = control.focus_transfer.get() { session.send(&control, offer).await; }
                }
                request = host_ui_rx.recv() => {
                    if request.is_none() { return; }
                    match request_host_ui(&control).await {
                        Ok(()) => emit_log("AIRPLAY: requestUI accepted; CarPlay session/audio retained"),
                        Err(e) => emit_log(&format!("AIRPLAY: requestUI failed: {e}")),
                    }
                }
            }
        }
    });

    // 屏幕/音频发送器交给泵
    if let Some(audio) = outcome.audio {
        let _ = audio_out_tx.send(audio);
    }

    // ---- 统计心跳（1s）----
    {
        let stop_s = stop.clone();
        let vstats = video_stats.clone();
        let astats = audio_stats.clone();
        tasks.spawn(async move {
            let mut last_frames = 0u64;
            let mut last_bytes = 0u64;
            let mut last_tick = tokio::time::Instant::now();
            loop {
                tokio::select! {
                    _ = stop_s.notified() => return,
                    _ = tokio::time::sleep(Duration::from_secs(1)) => {}
                }
                let (frames, bytes) = { let s = vstats.lock(); (s.frames, s.bytes) };
                let dt = last_tick.elapsed().as_secs_f64().max(0.001);
                let fps = ((frames - last_frames) as f64 / dt).round() as i64;
                let kbps = (((bytes - last_bytes) * 8) as f64 / dt / 1000.0).round() as i64;
                last_frames = frames;
                last_bytes = bytes;
                last_tick = tokio::time::Instant::now();
                publish_audio_flags(&astats, |playing, ducking| {
                    emit_stats(fps.max(0) as i32, frames as i64, kbps.max(0) as i64, playing, ducking);
                });
            }
        });
    }

    // 等待停止信号
    shutdown.wait().await;
    let iap_deadline = tokio::time::Instant::now() + crate::wifi_iap2::WifiIap2::DRAIN_BUDGET;
    emit_state("stopping", "引擎停止");
    // 停媒体泵后才发业务 TEARDOWN，控制通道保留到应答/超时，最后再解绑网络。
    let remaining_auxiliary=if let Some(auxiliary)=auxiliary.as_mut() {auxiliary.shutdown().await} else {Vec::new()};
    let final_audio_type = auxiliary.as_ref().map_or(audio_stream_type, |aux| aux.media_stream_type());
    if final_audio_type != audio_stream_type {
        teardown.retain(|entry| entry.get("type").and_then(crate::bplist::Value::as_int) != audio_stream_type);
        if let Some(kind) = final_audio_type { merge_auxiliary_teardown(&mut teardown, &[kind]); }
    }
    audio_task.stop().await;
    tasks.shutdown().await;
    if shutdown.graceful() {
        // The iAP writer drains concurrently with the media workers. Keep their existing
        // shutdown budget and do not extend the subsequent RTSP teardown deadlines.
        keepalive.drain_iap2_until(iap_deadline).await;
    }
    drop(keepalive);
    if let Some(session) = resource_session {
        if let Ok(current) = tokio::time::timeout(Duration::from_millis(RESOURCE_SNAPSHOT_BUDGET_MS), session.resource_teardown(final_audio_type)).await {
            teardown = current;
        }
    }
    merge_auxiliary_teardown(&mut teardown, &remaining_auxiliary);
    airplay::finish_session(&close_control, &teardown, shutdown.graceful()).await;
    drop(outcome.event);
    Ok(())
}

fn merge_auxiliary_teardown(streams: &mut Vec<crate::bplist::Value>, pending: &[i64]) {
    use crate::bplist::Value;
    for &kind in pending {
        if !streams.iter().any(|s| s.get("type").and_then(Value::as_int) == Some(kind)) {
            streams.push(Value::dict(vec![("type", Value::int(kind))]));
        }
    }
}

pub use crate::aux_audio::MainCommand;
use crate::aux_audio::RealtimeReplacement;

fn main_pcm_ownership(output: Option<&AudioOut>, auxiliary: &crate::aux_audio::Input)
    -> Option<crate::buffered_ownership::Ownership> {
    output.and_then(AudioOut::rtp_ownership)
        .or_else(|| auxiliary.buffered_owner.get().map(|owner| *owner.borrow()))
}

fn carlink_scope(output: Option<&AudioOut>, ownership: Option<crate::buffered_ownership::Ownership>,
                 auxiliary: &crate::aux_audio::Input, paused: bool, source: u64)
    -> Option<crate::audio_pacing::CarLinkScope> {
    let sender = output.filter(|out| !paused && matches!(out.stream_type(), 100 | 102))?;
    let grant = ownership.filter(|owner| owner.owned)?.losses;
    let id = sender.pacing_id?;
    Some(crate::audio_pacing::CarLinkScope {
        rtsp: id.rtsp, stream: id.stream_id, kind: sender.stream_type(), rate: sender.sample_rate(),
        grant, source, playback: auxiliary.flush_playback_generation()?,
    })
}

fn refresh_main_pcm_ownership(
    output: Option<&AudioOut>, auxiliary: &crate::aux_audio::Input, mixed_generation: &mut Option<u64>,
    media_mix: &mut VecDeque<i16>, media_remain: &mut PcmToStereo,
    media_queue_trace: &mut crate::audio_pacing::MediaQueueTrace,
    carlink_cushion: &mut CarLinkJitterCushion,
) -> Option<crate::buffered_ownership::Ownership> {
    let state = main_pcm_ownership(output, auxiliary)?;
    // First SETUP can adopt media prepared at the same mixer rate. A prior
    // take, including one before SETUP, invalidates both queued PCM and its resampler.
    if !state.owned || mixed_generation.map_or(state.losses != 0, |old| old != state.losses) {
        clear_media_pcm(media_mix, media_remain, media_queue_trace, carlink_cushion);
    }
    *mixed_generation = Some(state.losses);
    Some(state)
}

/// 实时 CarLink/CarWith 媒体抖动缓冲与欠载防爆音状态机。
/// 起播或欠载后先蓄水 220ms（最长等待 260ms 不拖慢短提示音），吸收 ColorOS 切微信等重型 App 时的
/// Car+ 瞬时音频断档（实车观测约 214ms）；运行中遇局部欠载时在尾段最多 128 帧施加平滑淡出后重新蓄水，
/// 避免硬填 (0, 0) 静音造成的阶跃咔哒杂音。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum BacklogAction {
    None,
    SmoothResample,
    HardDrop(usize),
}

struct CarLinkJitterCushion {
    priming: bool,
    repriming: bool,
    prime_started: Option<std::time::Instant>,
    high_backlog_since: Option<std::time::Instant>,
    extreme_backlog_since: Option<std::time::Instant>,
    converging: bool,
    converge_phase: f64,
    converge_absorbed_frames: u64,
    clear_epoch: u64,
}

impl CarLinkJitterCushion {
    const TARGET_MS: u64 = 220;
    const MAX_PRIME_MS: u64 = 260;
    /// 稳态播放中途欠载后的快速恢复短蓄水（45ms ≈ 6 拍），避免再憋 220ms 人为静音黑洞。
    const REPRIME_TARGET_MS: u64 = 45;
    const MAX_REPRIME_MS: u64 = 80;
    const UNDERRUN_FADE_FRAMES: usize = 128;
    /// 稳态持续超过 320ms 满 1.5s 启动 +1.5% 线性微变速平滑消化回 220ms（无硬切破音）。
    const SMOOTH_HIGH_WATER_MS: usize = 320;
    const CONVERGE_TARGET_MS: usize = 220;
    /// 仅极端积压（>800ms 持续 1.5s）保留硬切安全阀。
    const HARD_DROP_WATER_MS: usize = 800;
    const CONVERGE_SUSTAIN: Duration = Duration::from_millis(1500);
    const SMOOTH_STEP: f64 = 1.015;
    const SMOOTH_EXIT_PHASE_EPS: f64 = 0.05;

    fn new() -> Self {
        Self {
            priming: true,
            repriming: false,
            prime_started: None,
            high_backlog_since: None,
            extreme_backlog_since: None,
            converging: false,
            converge_phase: 0.0,
            converge_absorbed_frames: 0,
            clear_epoch: 0,
        }
    }

    fn reset(&mut self) {
        self.priming = true;
        self.repriming = false;
        self.prime_started = None;
        self.high_backlog_since = None;
        self.extreme_backlog_since = None;
        self.converging = false;
        self.converge_phase = 0.0;
        self.converge_absorbed_frames = 0;
    }

    fn arm_underrun_reprime(&mut self) {
        self.priming = true;
        self.repriming = true;
        self.prime_started = None;
        self.high_backlog_since = None;
        self.extreme_backlog_since = None;
        self.converging = false;
        self.converge_phase = 0.0;
        self.converge_absorbed_frames = 0;
    }

    fn note_media_cleared(&mut self) {
        self.clear_epoch = self.clear_epoch.wrapping_add(1);
    }

    fn clear_epoch(&self) -> u64 {
        self.clear_epoch
    }

    /// 稳态高水位积压收敛状态机：
    /// - 极端积压（>800ms 持续 1.5s）：返回 `HardDrop` 安全阀；
    /// - 常规积压（>320ms 持续 1.5s）：切入 `SmoothResample`（+1.5% 线性微变速平滑抽帧），
    ///   直到队列降至 <=220ms 且相位 <0.05 样本时无痕退出。
    fn update_backlog_convergence(
        &mut self,
        eligible: bool,
        ready_media: usize,
        sample_rate: u32,
        now: std::time::Instant,
    ) -> (BacklogAction, Option<u64>, bool) {
        let smooth_high_frames = (sample_rate as usize * Self::SMOOTH_HIGH_WATER_MS / 1000).max(SPF * 4);
        let hard_drop_frames = (sample_rate as usize * Self::HARD_DROP_WATER_MS / 1000).max(SPF * 8);
        let target_frames = (sample_rate as usize * Self::CONVERGE_TARGET_MS / 1000).max(SPF * 2);

        if !eligible {
            self.high_backlog_since = None;
            self.extreme_backlog_since = None;
            let finished = if self.converging {
                self.converging = false;
                self.converge_phase = 0.0;
                Some(std::mem::take(&mut self.converge_absorbed_frames))
            } else {
                None
            };
            return (BacklogAction::None, finished, false);
        }

        if ready_media > hard_drop_frames {
            let since = *self.extreme_backlog_since.get_or_insert(now);
            if now.saturating_duration_since(since) >= Self::CONVERGE_SUSTAIN {
                self.extreme_backlog_since = None;
                self.high_backlog_since = None;
                self.converging = false;
                self.converge_phase = 0.0;
                self.converge_absorbed_frames = 0;
                let excess = ready_media.saturating_sub(target_frames);
                if excess > 0 {
                    return (BacklogAction::HardDrop(excess), None, false);
                }
            }
        } else {
            self.extreme_backlog_since = None;
        }

        if self.converging {
            if ready_media <= target_frames && self.converge_phase < Self::SMOOTH_EXIT_PHASE_EPS {
                self.converging = false;
                self.converge_phase = 0.0;
                self.high_backlog_since = None;
                let absorbed = std::mem::take(&mut self.converge_absorbed_frames);
                return (BacklogAction::None, Some(absorbed), false);
            }
            return (BacklogAction::SmoothResample, None, false);
        }

        if ready_media > smooth_high_frames {
            let since = *self.high_backlog_since.get_or_insert(now);
            if now.saturating_duration_since(since) >= Self::CONVERGE_SUSTAIN {
                self.high_backlog_since = None;
                self.converging = true;
                self.converge_phase = 0.0;
                self.converge_absorbed_frames = 0;
                return (BacklogAction::SmoothResample, None, true);
            }
        } else {
            self.high_backlog_since = None;
        }
        (BacklogAction::None, None, false)
    }

    /// 每次微变速输出 1 帧立体声样本，返回 `(left, right, consumed_source_frames)`。
    /// 调用方须确保 `media_mix` 至少剩余 2 帧（4 个 i16）。
    #[inline]
    fn take_smooth_stereo_frame(&mut self, media_mix: &mut VecDeque<i16>) -> (i16, i16, usize) {
        let l0 = media_mix[0];
        let r0 = media_mix[1];
        let l1 = media_mix[2];
        let r1 = media_mix[3];
        let t = self.converge_phase as f32;
        let l = (f32::from(l0) + (f32::from(l1) - f32::from(l0)) * t)
            .round()
            .clamp(i16::MIN as f32, i16::MAX as f32) as i16;
        let r = (f32::from(r0) + (f32::from(r1) - f32::from(r0)) * t)
            .round()
            .clamp(i16::MIN as f32, i16::MAX as f32) as i16;
        self.converge_phase += Self::SMOOTH_STEP;
        let advance = self.converge_phase.floor() as usize;
        self.converge_phase -= advance as f64;
        for _ in 0..advance {
            let _ = media_mix.pop_front();
            let _ = media_mix.pop_front();
        }
        (l, r, advance)
    }

    fn note_smooth_absorbed(&mut self, extra_frames: u64) {
        self.converge_absorbed_frames = self.converge_absorbed_frames.saturating_add(extra_frames);
    }

    /// 返回 `(effective_ready, just_released, underrun_fade, holding_prime)`。
    fn evaluate(
        &mut self,
        ready_media: usize,
        block_frames: usize,
        sample_rate: u32,
        now: std::time::Instant,
    ) -> (usize, bool, bool, bool) {
        let (target_ms, max_wait_ms) = if self.repriming {
            (Self::REPRIME_TARGET_MS, Self::MAX_REPRIME_MS)
        } else {
            (Self::TARGET_MS, Self::MAX_PRIME_MS)
        };
        let target_frames = ((u64::from(sample_rate) * target_ms) / 1_000) as usize;
        if self.priming {
            if ready_media == 0 {
                self.prime_started = None;
                return (0, false, false, false);
            }
            let started = *self.prime_started.get_or_insert(now);
            if ready_media >= target_frames
                || now.saturating_duration_since(started) >= Duration::from_millis(max_wait_ms)
            {
                let short_tail = ready_media < block_frames;
                self.priming = short_tail;
                if !short_tail {
                    self.repriming = false;
                }
                self.prime_started = None;
                return (ready_media, true, short_tail, false);
            }
            return (0, false, false, true);
        }
        if ready_media == 0 {
            self.arm_underrun_reprime();
            return (0, false, false, false);
        }
        if ready_media < block_frames {
            self.arm_underrun_reprime();
            return (ready_media, false, true, false);
        }
        (ready_media, false, false, false)
    }

    #[inline]
    fn underrun_fade_gain(frame_index: usize, effective_ready: usize) -> f32 {
        let fade_len = effective_ready.min(Self::UNDERRUN_FADE_FRAMES);
        let fade_start = effective_ready.saturating_sub(fade_len);
        if frame_index < fade_start || fade_len == 0 {
            1.0
        } else {
            let remaining = effective_ready - frame_index;
            remaining as f32 / (fade_len + 1) as f32
        }
    }
}

fn clear_media_pcm(
    queue: &mut VecDeque<i16>,
    resampler: &mut PcmToStereo,
    trace: &mut crate::audio_pacing::MediaQueueTrace,
    carlink_cushion: &mut CarLinkJitterCushion,
) {
    queue.clear();
    resampler.clear();
    trace.clear();
    carlink_cushion.reset();
    carlink_cushion.note_media_cleared();
}

fn is_current_media_boundary(input: &crate::aux_audio::Input, generation: u64, at: std::time::Instant,
    local_only_setup_at: Option<std::time::Instant>, initial_output: bool, last_cut: Option<std::time::Instant>) -> bool {
    if let Some(setup_at) = local_only_setup_at {
        // The queued cut is still needed locally if playback has already resumed.
        // The initial sender can inherit music from before SETUP; a replacement starts clean.
        (initial_output || at >= setup_at) && last_cut.is_none_or(|last| at > last)
    } else {
        input.boundary_guard(generation).is_some()
    }
}

fn select_audio_clock(window:&mut crate::audio_clock::ClockWindow, output:Option<&AudioOut>,paused:bool,
    source_epoch:u64,source_frames:&mut crate::audio_clock::SourceFrames,queue:crate::audio_clock::MediaQueue) {
    let scope=output.and_then(|sender|sender.clock_scope(paused,source_epoch));
    if window.scope()!=scope {
        source_frames.reset_remainder();
        match output.and_then(|sender|sender.clock_observation(paused,source_epoch,source_frames.total,queue)) {
            Some((scope,snapshot))=>window.select(Some(scope),Some(snapshot)),
            None=>window.select(None,None),
        }
    }
}

async fn audio_pump(
    stop_a:Arc<Notify>, stats:Arc<Mutex<AudioPumpStat>>, claims:mpsc::Sender<(PlaybackIntent,std::time::Instant)>,
    audio_out_rx:tokio::sync::oneshot::Receiver<AudioOut>, audio_rx:mpsc::UnboundedReceiver<SourceEvent>,
    mut commands:mpsc::UnboundedReceiver<MainCommand>, auxiliary:Arc<crate::aux_audio::Input>,
    pipeline: Arc<Mutex<crate::pipeline::Pipeline>>,
) {
    let mut out: Option<AudioOut> = None;
    let mut levels = crate::audio_levels::MainAudioLevels::default();
    let mut navigation_levels = crate::audio_levels::NavigationMediaLevels::default();
    let mut paused = false;
    let mut hold_mixed_voice = false;
    let mut commands_open = true;
    let mut pending_events = VecDeque::new();
    let mut ready = Some(audio_out_rx);
    let mut initial_output = false;
    let mut inherit_startup_media = false;
    let mut realtime_startup_at = None;
    let mut audio_rx = audio_rx;
    // 源格式余数缓冲（媒体流使用 8-tap Lanczos-4 高保真重采样；48kHz 同采样率零损直通）
    let mut media_remain = PcmToStereo::lanczos();
    let mut carlink_cushion = CarLinkJitterCushion::new();
    let mut tts_remain = PcmToStereo::default();
    let mut media_fmt: (u32, u8) = (44_100, 2);
    let mut tts_fmt: (u32, u8) = (16_000, 1);
    // Interleaved stereo in the negotiated main stream clock.
    let mut media_mix: VecDeque<i16> = VecDeque::with_capacity(48_000 * 2);
    let mut tts_mix: VecDeque<i16> = VecDeque::with_capacity(48_000 * 2);
    let mut voice = VoicePcm::default();
    let mut duck_hold: u32 = 0;
    let mut voice_duck_hold: u32 = 0;
    let mut last_audio_at: Option<std::time::Instant> = None;
    let mut gain: f32 = 1.0;
    // Skip elapsed send slots. Queued music is consumed one block per tick.
    let mut mix_rate = TARGET_RATE;
    let mut tick = crate::audio_pacing::interval(mix_rate);
    let mut sync_tick = tokio::time::interval(Duration::from_secs(1));
    sync_tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    // 发包速率自测：每秒记一行，联调时能直接看出节拍对不对。
    let mut sent_packets: u64 = 0;
    let mut audio_errors: u64 = 0;
    let mut mixed_generation = None;
    let mut rate_mark = std::time::Instant::now();
    const MAX_TICK_SAMPLES: usize = SPF * 2 * (1 + crate::audio_pacing::AAC_MAX_RECOVERY_BLOCKS);
    let mut mixed = vec![0i16; MAX_TICK_SAMPLES];
    let mut media_splice_gains = vec![1.0f32; MAX_TICK_SAMPLES / 2];
    let mut pacing = crate::audio_pacing::PacingTrace::new();
    let mut carlink = crate::audio_pacing::CarLinkContinuity::default();
    let mut media_queue_trace = crate::audio_pacing::MediaQueueTrace::default();
    let mut media_source_spans = Vec::new();
    let mut clock_window=crate::audio_clock::ClockWindow::default();
    let mut clock_source_frames = crate::audio_clock::SourceFrames::default();
    let mut clock_source_epoch=0u64;
    let mut clock_source_changed_ns = 0;
    let mut media_boundary_at = None;
    let mut navigation_probe: Option<crate::nav_media_diagnostics::MediaProbe> = None;
    let mut realtime_flush_ack = auxiliary.realtime_flush_ack.subscribe();
    // 优先抽干已到达 audio_rx 的 PCM，但设单轮上限（32 包 ≈ 680ms Car+ 音频），防止极端洪泛饿死节拍。
    const MAX_CONSECUTIVE_EVENTS_BEFORE_TICK: usize = 32;
    let mut consecutive_events: usize = 0;
    loop {
        let sender_id = out.as_ref().and_then(|a| a.pacing_id);
        let rtsp = sender_id.map(|id| id.rtsp).or_else(|| pipeline.lock().control_trace_id);
        if let Some(probe) = navigation_probe.as_ref() {
            let scope = out.as_ref().and_then(|sender| sender.clock_scope(paused, clock_source_epoch));
            let current = probe.is_current(scope, auxiliary.navigation_source_epoch());
            if !current || crate::timing::monotonic_nanos() >= probe.deadline_ns() {
                let mut probe = navigation_probe.take().unwrap();
                let aac = out.as_mut().and_then(|sender| {
                    probe.observe_feedback(sender.navigation_feedback(probe.generation()));
                    sender.finish_navigation_diagnostics(probe.ack_ns())
                });
                let scope = out.as_ref().and_then(|sender| sender.clock_scope(paused, clock_source_epoch));
                if current && probe.is_current(scope, auxiliary.navigation_source_epoch()) && probe.call_current() {
                    emit_log(&probe.report(aac));
                }
            }
        }
        // Pacing's optional retirement log does not indicate whether its stream changed.
        levels.select_stream(rtsp, sender_id.map(|id| id.stream_id));
        let ownership = main_pcm_ownership(out.as_ref(), &auxiliary);
        levels.select_ownership(ownership.map(|state| (state.losses, state.owned)), paused);
        if let Some(line) = pacing.select_stream(rtsp, sender_id.map(|id| id.stream_id)) {
            crate::media_log::offer(line);
        }
        if let Some(rate) = out.as_ref().map(AudioOut::sample_rate).filter(|&rate| rate != mix_rate) {
            mix_rate = rate;
            emit_log(&format!("AUDIO: mixer clock set to negotiated {rate}Hz"));
            tick = crate::audio_pacing::interval(rate);
            // Samples prepared before SETUP belong to the previous clock.
            clear_media_pcm(&mut media_mix, &mut media_remain, &mut media_queue_trace, &mut carlink_cushion);
            tts_mix.clear(); tts_remain.clear();
            voice.mix.clear(); voice.remain.clear();
            if let Some(sender) = out.as_mut() { sender.invalidate_pcm_auxiliary_retry(); }
            duck_hold = 0;
            voice_duck_hold = 0;
        }
        if std::mem::take(&mut inherit_startup_media) {
            if out.as_ref().is_some_and(AudioOut::supports_main_recovery) {
                let now = std::time::Instant::now();
                realtime_startup_at = Some(now);
                let discarded = media_queue_trace.expire_startup_media(&mut media_mix, now);
                pacing.expired_media += discarded as u64;
            }
        }
        select_audio_clock(&mut clock_window,out.as_ref(),paused,clock_source_epoch,&mut clock_source_frames,
            crate::audio_clock::MediaQueue { generation: mixed_generation, rate: mix_rate, frames: media_mix.len()/2 });
        // An installed stream can inherit PCM already queued at the same mixer rate.
        if !media_mix.is_empty() { pacing.note_media_queued(); }
        tokio::select! {
            biased;
            _ = stop_a.notified() => { navigation_levels.select(None); return; },
            command = commands.recv(), if commands_open => {
                consecutive_events = 0;
                match command {
                Some(MainCommand::ObserveNavigationTeardown(marker)) => {
                    let Some(sender) = out.as_mut() else { continue; };
                    let scope = sender.clock_scope(paused, clock_source_epoch);
                    if let Some(probe) = crate::nav_media_diagnostics::MediaProbe::open(marker, scope,
                        clock_source_changed_ns, auxiliary.navigation_source_epoch(), crate::timing::monotonic_nanos()) {
                        sender.arm_navigation_diagnostics(probe.ack_ns(), probe.deadline_ns());
                        navigation_probe = Some(probe);
                    }
                }
                Some(MainCommand::Pause { reply, hold_mixed_voice: hold_voice }) => {
                    if reply.is_closed() {continue;}
                    if let Some(sender)=out.as_mut() {sender.invalidate_media_diagnostics();}
                    // The transition drops the old sender before remote TEARDOWN.
                    // Publish invalidation with the ACK so recovery cannot see the old
                    // failure after the caller releases the transition lock.
                    let mut acknowledged = false;
                    if let Some(sender) = out.as_mut() { sender.invalidate_pcm_auxiliary_retry(); }
                    auxiliary.buffered_failed.send_if_modified(|failed| {
                        let mut pipeline = pipeline.lock();
                        if let Some(sender) = &out { sender.set_resend_active(false); }
                        if let Err(sender) = reply.send(out.take()) {
                            if let Some(sender) = &sender { sender.set_resend_active(true); }
                            out = sender;
                            return false;
                        }
                        pipeline.observe_main_sender(None);
                        acknowledged = true;
                        failed.take().is_some()
                    });
                    if !acknowledged { continue; }
                    paused = true;
                    hold_mixed_voice = hold_voice;
                    clear_media_pcm(&mut media_mix, &mut media_remain, &mut media_queue_trace, &mut carlink_cushion);
                    // Retire queued main media but preserve assistant/navigation boundaries.
                    while let Ok(event)=audio_rx.try_recv() {
                        if !matches!(event, SourceEvent::AudioInit{tts:false,..}|SourceEvent::AudioData{tts:false,..}) {
                            pending_events.push_back(event);
                        }
                    }
                    emit_log("AUDIO-RESOURCE: main sender released; pause acknowledged");
                }
                Some(MainCommand::Install(next)) => {
                    auxiliary.clear_buffered_failure();
                    ready = None;
                    initial_output = false;
                    realtime_startup_at = None;
                    clear_media_pcm(&mut media_mix, &mut media_remain, &mut media_queue_trace, &mut carlink_cushion);
                    if next.is_none() && hold_mixed_voice {
                        voice.discard_reply();
                        hold_mixed_voice = false;
                    }
                    {
                        let mut pipeline = pipeline.lock();
                        if pipeline.rejected_audio_recovery.is_some() { pipeline.audio_ready = next.is_some(); }
                        pipeline.observe_main_sender(next.as_ref());
                    }
                    out=next; paused=false;
                    if let Some(sender) = &out { sender.set_resend_active(true); }
                }
                Some(MainCommand::RetireRejectedRealtime { target, grant, reply }) => {
                    let modes = grant.modes.lock();
                    let mut pipeline = pipeline.lock();
                    let same_sender = pipeline.main_audio_feedback.as_ref().is_some_and(|source| source.target == target)
                        && out.as_ref().and_then(|audio| audio.pacing_id)
                            .is_some_and(|id| id.rtsp == target.rtsp && id.stream_id == target.stream_id);
                    if reply.is_closed() || !same_sender || !grant.is_current(&modes) { continue; }
                    let old = out.take();
                    if let Some(sender) = &old { sender.set_resend_active(false); }
                    if reply.send(()).is_err() {
                        if let Some(sender) = &old { sender.set_resend_active(true); }
                        out = old;
                        continue;
                    }
                    drop(old);
                    paused = true;
                    clear_media_pcm(&mut media_mix, &mut media_remain, &mut media_queue_trace, &mut carlink_cushion);
                    pipeline.observe_main_sender(None);
                    pipeline.audio_ready = false;
                    pipeline.rejected_audio_recovery = Some(crate::pipeline::RejectedAudioRecovery {
                        retired: target, cleanup_stream: Some(target.stream_id),
                    });
                }
                Some(MainCommand::ReplaceRealtime { output, grant, replacement, reply }) => {
                    let modes = grant.modes.lock();
                    let mut pipeline = pipeline.lock();
                    let live_replacement = || out.as_ref().is_some_and(|old|
                        old.stream_type() == 102 && old.sample_rate() == output.sample_rate()
                        && old.owns_audio() && old.pacing_id.zip(output.pacing_id)
                            .is_some_and(|(old, new)| old.rtsp == new.rtsp && old.stream_id != new.stream_id));
                    let same_main_stream = match replacement {
                        RealtimeReplacement::Legacy => live_replacement(),
                        RealtimeReplacement::Pending { pending, .. } => {
                            !pending.after_switch && pipeline.pending_aac_replacement == Some(pending) && live_replacement()
                                && out.as_ref().and_then(|old| old.pacing_id)
                                    .is_some_and(|id| id.rtsp == pending.active.rtsp && id.stream_id == pending.active.stream_id)
                                && output.pacing_id.is_some_and(|id| id.stream_id == pending.stream)
                        }
                        RealtimeReplacement::Retired { target, .. } => {
                            paused && out.is_none()
                                && output.stream_type() == target.stream_type && output.sample_rate() == target.rate
                                && pipeline.rejected_audio_recovery.is_some_and(|recovery| recovery.retired == target
                                    && output.pacing_id.is_some_and(|id| id.rtsp == target.rtsp
                                        && id.stream_id != target.stream_id && recovery.cleanup_stream == Some(id.stream_id)))
                        }
                    };
                    if reply.is_closed() || !same_main_stream || !grant.is_current(&modes) {
                        continue;
                    }
                    let _playback = match replacement {
                        RealtimeReplacement::Legacy => None,
                        RealtimeReplacement::Pending { generation, .. } | RealtimeReplacement::Retired { generation, .. } => {
                            let Some(state) = auxiliary.playback_guard(generation) else { continue; };
                            Some(state)
                        }
                    };
                    let reply_after_install = if !matches!(replacement, RealtimeReplacement::Legacy) {
                        if reply.send(()).is_err() { continue; }
                        None
                    } else { Some(reply) };
                    pipeline.observe_main_sender(Some(&output));
                    if let RealtimeReplacement::Pending { pending, .. } = replacement {
                        // Publish the displaced stream before the next call can take the media slot.
                        pipeline.pending_aac_replacement = Some(pending.after_switch());
                    }
                    if matches!(replacement, RealtimeReplacement::Retired { .. }) { pipeline.audio_ready = true; paused = false; }
                    out = Some(output);
                    initial_output = false;
                    if let Some(sender) = &out { sender.set_resend_active(true); }
                    if let Some(reply) = reply_after_install { let _ = reply.send(()); }
                }
                None => commands_open=false,
                }
            },
            r = async {
                match ready.as_mut() {
                    Some(rx) => Some(rx.await.ok()),
                    None => std::future::pending().await,
                }
            } => {
                consecutive_events = 0;
                if let Some(a) = r.flatten() {
                    if !paused {
                        // A player cut is published before its mixer event is queued. Apply
                        // an unhandled cut now so a ready tick cannot send inherited PCM.
                        if a.suppresses_buffered_player_flush() {
                            if let Some(cut) = auxiliary.latest_media_boundary()
                                .filter(|cut| media_boundary_at.is_none_or(|last| *cut > last)) {
                                media_boundary_at = Some(cut);
                                clear_media_pcm(&mut media_mix, &mut media_remain, &mut media_queue_trace, &mut carlink_cushion);
                                clock_source_epoch = clock_source_epoch.wrapping_add(1);
                                clock_source_changed_ns = crate::timing::monotonic_at(cut);
                            }
                        }
                        pipeline.lock().observe_main_sender(Some(&a));
                        out = Some(a);
                        initial_output = true;
                        inherit_startup_media = true;
                        if let Some(sender) = &out { sender.set_resend_active(true); }
                    }
                }
                ready = None;
            }
            ev = async { if let Some(event)=pending_events.pop_front() {Some(event)} else {audio_rx.recv().await} }, if consecutive_events < MAX_CONSECUTIVE_EVENTS_BEFORE_TICK => {
                consecutive_events += 1;
                match ev {
                Some(SourceEvent::AuxFallback{kind,samples}) => {
                    if kind == crate::aux_setup::Kind::Speech && voice.discarded_reply { continue; }
                    let limit = if kind == crate::aux_setup::Kind::Speech {
                        voice.queue_limit(mix_rate, hold_mixed_voice)
                    } else {
                        tts_mixed_limit(mix_rate, auxiliary.box_prompt_teardown, true, tts_mix.len())
                    };
                    let queue=if kind==crate::aux_setup::Kind::Speech {&mut voice.mix} else {&mut tts_mix};
                    // A failed independent setup hands us one buffered 48 kHz stereo clip.
                    if mix_rate == 48000 { queue.extend(samples); }
                    else {
                        let pcm: Vec<_> = samples.into_iter().flat_map(i16::to_le_bytes).collect();
                        PcmToStereo::default().push(&pcm,48000,2,mix_rate,queue);
                    }
                    let overflow = trim_mixed_pcm(queue, limit);
                    if overflow != 0 {
                        if let Some(sender) = out.as_mut() { sender.invalidate_pcm_auxiliary_retry(); }
                    }
                    match kind {
                        crate::aux_setup::Kind::Navigation => pacing.dropped.tts_overflow += overflow as u64,
                        crate::aux_setup::Kind::Speech => pacing.dropped.voice_overflow += overflow as u64,
                    }
                }
                Some(SourceEvent::VoiceAudioInit {rate,channels,generation}) => {
                    auxiliary.init_at(crate::aux_setup::Kind::Speech,rate,channels,generation);
                    voice.init(rate,channels);
                    if let Some(sender) = out.as_mut() { sender.invalidate_pcm_auxiliary_retry(); }
                    emit_log(&format!("VOICE-AUDIO: initialized {rate}Hz {channels}ch; independent PCM lane, media resource unchanged"));
                }
                Some(SourceEvent::VoiceAudioData {rate,channels,data}) => {
                    let accepted=match auxiliary.push(crate::aux_setup::Kind::Speech,rate,channels,&data) {
                        crate::aux_audio::Route::Mix => {
                            let overflow = voice.push(rate, channels, &data, mix_rate, hold_mixed_voice);
                            if overflow.is_some_and(|frames| frames != 0) {
                                if let Some(sender) = out.as_mut() { sender.invalidate_pcm_auxiliary_retry(); }
                            }
                            pacing.dropped.voice_overflow += overflow.unwrap_or_default() as u64;
                            overflow.is_some()
                        }
                        crate::aux_audio::Route::Independent=>true,
                        crate::aux_audio::Route::Drop=>false,
                    };
                    if accepted && pcm_has_signal(&data) {
                        stats.lock().playing=true;
                        last_audio_at=Some(std::time::Instant::now());
                    }
                }
                Some(SourceEvent::VoiceAudioStop) => {
                    auxiliary.stop(crate::aux_setup::Kind::Speech);
                    voice.stop();
                    emit_log(&format!("VOICE-AUDIO: input ended; queued={}ms tail retained",voice.mix.len()*1000/mix_rate as usize/2));
                }
                Some(SourceEvent::AudioInit { tts, rate, channels }) => {
                    // A new source session may reclaim only an ANYTIME grant. TTS and
                    // continuous PCM never masquerade as a user-initiated media request.
                    if !tts {
                        clock_source_epoch=clock_source_epoch.wrapping_add(1);
                        clock_source_changed_ns = crate::timing::monotonic_nanos();
                        auxiliary.media_restart();
                        if let Err(error) = claims.try_send((PlaybackIntent::MediaInit, std::time::Instant::now())) {
                            emit_log(&format!("AUDIO-RESOURCE: claim user=false queue rejected: {error}"));
                        }
                    }
                    if tts {
                        auxiliary.init(crate::aux_setup::Kind::Navigation,rate,channels);
                        tts_remain.clear();
                        tts_fmt = (rate.max(1), channels.max(1));
                    }
                    else {
                        media_remain.clear();
                        media_queue_trace.clear_resampler_history();
                        media_queue_trace.retire_unqueued_splice();
                        if let Some(sender) = out.as_mut() {
                            sender.clear_pcm_splice_fade();
                            sender.clear_aac_media_splice();
                        }
                        media_fmt = (rate.max(1), channels.max(1));
                        if out.is_some() { emit_log(&format!("AUDIO: MEDIA_INIT={rate}Hz mix={mix_rate}Hz")); }
                    }
                    stats.lock().playing = true;
                }
                Some(end @ (SourceEvent::AudioStop { tts: true } | SourceEvent::ResetNavigationAudio)) => {
                    tts_remain.clear();
                    // Normal STOP closes input. Completed stereo frames still belong to this source.
                    if matches!(end, SourceEvent::ResetNavigationAudio) {
                        auxiliary.reset_navigation_source();
                        tts_mix.clear();
                        if let Some(sender) = out.as_mut() { sender.invalidate_pcm_auxiliary_retry(); }
                    } else {
                        auxiliary.stop(crate::aux_setup::Kind::Navigation);
                    }
                }
                Some(SourceEvent::NavigationRouteStarted) => auxiliary.begin_navigation_route(),
                Some(SourceEvent::NavigationRouteEnded) => auxiliary.end_navigation_route(),
                Some(SourceEvent::MediaBoundary { generation, at }) => {
                    let local_only_setup_at = out.as_ref().filter(|sender| sender.suppresses_buffered_player_flush())
                        .and_then(|sender| sender.pacing_id.map(|id| id.setup_accepted_at));
                    if !is_current_media_boundary(&auxiliary, generation, at, local_only_setup_at, initial_output, media_boundary_at) { continue; }
                    media_boundary_at = Some(at);
                    clear_media_pcm(&mut media_mix, &mut media_remain, &mut media_queue_trace, &mut carlink_cushion);
                    clock_source_epoch = clock_source_epoch.wrapping_add(1);
                    clock_source_changed_ns = crate::timing::monotonic_at(at);
                    if let Some(sender) = out.as_mut() {
                        sender.invalidate_media_diagnostics();
                        sender.clear_pcm_splice_fade();
                        sender.clear_aac_media_splice();
                        let auxiliary_active = !tts_mix.is_empty() || !voice.mix.is_empty() || duck_hold > 0;
                        sender.flush_media_boundary(&auxiliary, generation, at, auxiliary_active);
                    }
                }
                Some(SourceEvent::AudioStop { tts: false }) => {
                    clock_source_epoch=clock_source_epoch.wrapping_add(1);
                    clock_source_changed_ns = crate::timing::monotonic_nanos();
                    if let Some(sender)=out.as_mut() {sender.invalidate_media_diagnostics();}
                    auxiliary.media_stopped();
                    clear_media_pcm(&mut media_mix, &mut media_remain, &mut media_queue_trace, &mut carlink_cushion);
                    if let Some(sender) = out.as_mut() {
                        sender.clear_media_recovery_fade();
                        sender.clear_pcm_splice_fade();
                        sender.clear_aac_media_splice();
                    }
                    if tts_mix.is_empty() && voice.mix.is_empty() { last_audio_at = None; }
                }
                Some(SourceEvent::MediaTransportState { lane, active }) => carlink.set_lane(lane, active),
                Some(SourceEvent::AudioData { tts, rate, channels, data, received_at, capture_nanos, media_lane }) => {
                    let intake = std::time::Instant::now();
                    let intake_ns = crate::timing::monotonic_nanos();
                    let fallback_fmt = if tts { tts_fmt } else { media_fmt };
                    let incoming_fmt = (if rate > 0 { rate } else { fallback_fmt.0 },
                        if (1..=2).contains(&channels) { channels } else { fallback_fmt.1 });
                    let mut media_signal = None;
                    if tts {
                        let route=auxiliary.push(crate::aux_setup::Kind::Navigation,rate,channels,&data);
                        if route!=crate::aux_audio::Route::Drop && pcm_has_signal(&data) {
                            stats.lock().playing=true;last_audio_at=Some(std::time::Instant::now());
                        }
                        if route!=crate::aux_audio::Route::Mix {continue;}
                    } else {
                        if media_boundary_at.is_some_and(|boundary| received_at < boundary ||
                            capture_nanos.is_some_and(|stamp| stamp < crate::timing::monotonic_at(boundary))) {
                            continue;
                        }
                        // Observe at dequeue. The take and return may both occur
                        // while select is suspended, with old audio still in transit.
                        let ownership = refresh_main_pcm_ownership(out.as_ref(), &auxiliary,
                            &mut mixed_generation, &mut media_mix, &mut media_remain, &mut media_queue_trace, &mut carlink_cushion);
                        levels.select_ownership(ownership.map(|state| (state.losses, state.owned)), paused);
                        let accepted = !paused && ownership.is_none_or(|state| state.accepts_pcm(received_at));
                        if !accepted {
                            levels.observe_media(&data, false);
                            continue;
                        }
                        // The grant can change while select waits for PCM. Establish the
                        // new clock baseline before counting its first eligible event.
                        select_audio_clock(&mut clock_window, out.as_ref(), paused, clock_source_epoch, &mut clock_source_frames,
                            crate::audio_clock::MediaQueue { generation: mixed_generation, rate: mix_rate, frames: media_mix.len()/2 });
                        if clock_window.scope().is_none_or(|scope| scope.owned && mixed_generation == Some(scope.generation)) {
                            clock_source_frames.observe_pcm(data.len(), incoming_fmt, mix_rate);
                        }
                        let dispatch_age = intake.saturating_duration_since(received_at);
                        pacing.costs.pcm_dispatch.observe(crate::audio_pacing::StageSpan::from_end(
                            intake_ns, dispatch_age.as_nanos(), crate::audio_pacing::thread_id()));
                        let is_realtime_aac = out.as_ref().is_some_and(AudioOut::uses_realtime_aac_worker);
                        let expired = if is_realtime_aac {
                            crate::audio_pacing::realtime_aac_media_expired(intake, received_at)
                        } else {
                            crate::audio_pacing::realtime_media_expired(intake, received_at)
                                && out.as_ref().is_some_and(AudioOut::supports_main_recovery)
                        };
                        if let Some(arrival) = media_lane.filter(|event| carlink.accepts_lane(event.lane)) {
                            if incoming_fmt != media_fmt { carlink.select(None, intake_ns); }
                            let scope = carlink_scope(out.as_ref(), ownership, &auxiliary, paused, clock_source_epoch);
                            carlink.select(scope, intake_ns);
                            if scope.is_some() && sender_id.is_some_and(|id| arrival.at >= id.setup_accepted_at) {
                                media_signal = (!expired).then(|| pcm_has_signal(&data));
                                carlink.packet(arrival.at, data.len(), media_signal.unwrap_or(false));
                            }
                        }
                        if expired {
                            let (source_rate, source_channels) = incoming_fmt;
                            pacing.note_expired_ingress(clock_source_epoch,
                                ownership.map(|grant| grant.losses), incoming_fmt, data.len());
                            if !data.is_empty() && (1..=2).contains(&source_channels) {
                                media_fmt = incoming_fmt;
                                media_remain.skip_input(data.len(), source_rate, source_channels, mix_rate);
                                media_queue_trace.clear_resampler_history();
                                media_queue_trace.note_splice();
                            }
                            continue;
                        }
                        levels.observe_media(&data, true);
                        if let Some(probe) = &mut navigation_probe {
                            probe.observe_input(crate::timing::monotonic_at(received_at), capture_nanos, &data);
                        }
                    }
                    let (fmt, remain, mix) = if tts {
                        (&mut tts_fmt, &mut tts_remain, &mut tts_mix)
                    } else {
                        (&mut media_fmt, &mut media_remain, &mut media_mix)
                    };
                    if !tts && incoming_fmt != *fmt { media_queue_trace.clear_resampler_history(); }
                    *fmt = incoming_fmt;
                    // 采集流在暂停/静音时仍会持续送 0 PCM；只有真有信号才刷新
                    // “播放中”，否则 3s 后自动回待机，音频芯片不会卡在播放中。
                    if media_signal.unwrap_or_else(|| pcm_has_signal(&data)) {
                        stats.lock().playing = true;
                        last_audio_at = Some(std::time::Instant::now());
                    }
                    let queued_before = mix.len();
                    let mut converted_frames = 0;
                    if tts {
                        remain.push(&data, fmt.0, fmt.1, mix_rate, mix);
                    } else {
                        remain.push_timed(&data, fmt.0, fmt.1, mix_rate, mix, received_at, &mut media_source_spans);
                        converted_frames = (mix.len() - queued_before) / 2;
                        // Retain resampler phase across SETUP. Drop any later output that
                        // still depends on a source fragment expired at installation.
                        if let Some(setup) = realtime_startup_at {
                            let discarded = crate::audio_pacing::expire_appended_media(mix, queued_before / 2,
                                &mut media_source_spans, setup);
                            pacing.expired_media += discarded as u64;
                        }
                    }
                    // Half a second of interleaved stereo at the negotiated rate, or up to 2 s while draining BMW nav fallback.
                    let cap = if tts {
                        tts_mixed_limit(mix_rate, auxiliary.box_prompt_teardown, false, mix.len())
                    } else {
                        mix_rate as usize
                    };
                    let overflow = trim_mixed_pcm(mix, cap);
                    if tts {
                        pacing.dropped.tts_overflow += overflow as u64;
                        if overflow != 0 {
                            if let Some(sender) = out.as_mut() { sender.invalidate_pcm_auxiliary_retry(); }
                        }
                    } else {
                        media_queue_trace.observe_timed_push(queued_before / 2, &media_source_spans, converted_frames, overflow,
                            received_at, capture_nanos, sender_id.map(|id| id.setup_accepted_at), &mut pacing.dropped);
                        let span = crate::audio_pacing::StageSpan::since(intake_ns);
                        pacing.costs.pcm_enqueue.observe(span);
                    }
                }
                Some(_) => {}
                None => { navigation_levels.select(None); return; },
                }
            },
            _ = sync_tick.tick() => {
                consecutive_events = 0;
                if let (Some(probe), Some(sender)) = (&mut navigation_probe, &out) {
                    probe.observe_feedback(sender.navigation_feedback(probe.generation()));
                }
                // 2s 没有新 PCM 就回待机，避免停止播放后芯片一直显示播放中
                if last_audio_at.map(|t| t.elapsed() >= Duration::from_secs(3)).unwrap_or(true) {
                    stats.lock().playing = false;
                }
                // RTP↔NTP 同步包（每秒；缺它车机照收 UDP 但喇叭无声）。
                // 时间基与 TimingServer 的 timesync 应答同源（进程级单调钟）。
                if let Some(a) = out.as_mut() {
                    let started = std::time::Instant::now();
                    let _ = a.send_main_periodic_sync().await;
                    pacing.costs.sync_us = pacing.costs.sync_us.max(started.elapsed().as_micros());
                }
            }
            scheduled = tick.tick() => {
                consecutive_events = 0;
                if let Some(sender) = out.as_mut().filter(|sender|
                    initial_output && sender.suppresses_buffered_player_flush() && sender.packets_sent() == 0) {
                    // A cut can arrive after sender installation, while the mixer event
                    // is still queued behind the first encode or send tick.
                    if let Some(cut) = auxiliary.latest_media_boundary()
                        .filter(|cut| media_boundary_at.is_none_or(|last| *cut > last)) {
                        media_boundary_at = Some(cut);
                        clear_media_pcm(&mut media_mix, &mut media_remain, &mut media_queue_trace, &mut carlink_cushion);
                        clock_source_epoch = clock_source_epoch.wrapping_add(1);
                        clock_source_changed_ns = crate::timing::monotonic_at(cut);
                        sender.retire_queued_media_aac();
                    }
                    sender.guard_first_buffered_record(&auxiliary, media_boundary_at);
                }
                let ownership = refresh_main_pcm_ownership(out.as_ref(), &auxiliary,
                    &mut mixed_generation, &mut media_mix, &mut media_remain, &mut media_queue_trace, &mut carlink_cushion);
                levels.select_ownership(ownership.map(|state| (state.losses, state.owned)), paused);
                let generation = ownership.map(|state| state.losses);
                // Keep this snapshot through mixing and encoding, including any awaits.
                let rtp_generation = ownership.filter(|state| state.owned).map(|state| state.losses);
                let playback_generation = out.as_ref().filter(|audio| audio.realtime_flush_enabled)
                    .and_then(|_| auxiliary.flush_playback_generation());
                let now=tokio::time::Instant::now();
                let main_owned = out.as_ref().is_some_and(AudioOut::owns_audio);
                let defer_voice = hold_mixed_voice && !main_owned;
                let voice_was_retired = voice.discarded_reply;
                voice.update_hold(now, defer_voice);
                if !voice_was_retired && voice.discarded_reply {
                    if let Some(sender) = out.as_mut() { sender.invalidate_pcm_auxiliary_retry(); }
                }
                let wake_ns = crate::timing::monotonic_nanos();
                let missed=crate::audio_pacing::missed_source_frames(scheduled,now,mix_rate);
                let late = now.saturating_duration_since(scheduled);
                let realtime = out.as_ref().is_some_and(|a| matches!(a.stream_type(), 100 | 102));
                let mut ready_media = media_mix.len() / 2;
                let current_due = crate::audio_pacing::current_pcm_due(scheduled.into_std(), missed, mix_rate);
                let nbt_handover_gap = ownership.and_then(|state| out.as_ref()?.nbt_regained_at(state))
                    .is_some_and(|regained| scheduled.into_std() < regained);
                let (recovery_window, recovery_max_blocks) = if out.as_ref().is_some_and(|a| a.stream_type() == 102) {
                    (crate::audio_pacing::AAC_RECOVERY_DEADLINE, crate::audio_pacing::AAC_MAX_RECOVERY_BLOCKS)
                } else {
                    (crate::audio_pacing::RECOVERY_DEADLINE, crate::audio_pacing::MAX_RECOVERY_BLOCKS)
                };
                let (recovered, skipped, discard, first_due) = if missed > 0 && nbt_handover_gap {
                    // The fresh queue belongs to the new grant. Skip the old slots
                    // without consuming the current block as catch-up for the borrow.
                    (0, missed, ready_media.saturating_sub(SPF), current_due)
                } else if missed > 0 &&
                    out.as_ref().is_some_and(|audio| audio.supports_main_recovery() && audio.owns_audio()) {
                    let recent = if crate::audio_pacing::needs_recent_recovery_scan_for(late, missed, recovery_window, recovery_max_blocks) {
                        media_queue_trace.recent_frames_within(ready_media, now.into_std(), recovery_window)
                    } else { 0 };
                    let plan = crate::audio_pacing::plan_recovery_for_stream(
                        scheduled.into_std(), now.into_std(), mix_rate, ready_media, recent, recovery_window, recovery_max_blocks);
                    (plan.recovered, plan.skipped, plan.discard, plan.first_due)
                } else { (0, missed, missed.min(ready_media as u64) as usize, current_due) };
                let recovery_deadline = (recovered != 0).then(|| first_due + recovery_window);
                pacing.costs.wake.observe(crate::audio_pacing::StageSpan::from_end(
                    wake_ns, late.as_nanos(), crate::audio_pacing::thread_id()));
                pacing.recovered += recovered as u64;
                let mut dropped_media = false;
                let is_realtime_aac = out.as_ref().is_some_and(|a| a.stream_type() == 102);
                if skipped>0 {
                    if realtime {
                        media_mix.drain(..discard * 2);
                        media_queue_trace.discard_front(discard, None);
                        // 仅对实时 AAC 路径补队头 5ms 淡入；type=100 PCM 保留自有 50ms 防重复淡入保护
                        if discard > 0 && is_realtime_aac {
                            media_queue_trace.note_head_splice();
                        }
                        ready_media -= discard;
                        pacing.expired_media += discard as u64;
                        dropped_media = discard != 0;
                    }
                    // A missed media slot advances the RTP clock. Mixed navigation and
                    // speech still play from their queue heads on the next available slot.
                    if let Some(a)=out.as_mut() {
                        if a.skip_source_frames(skipped) {
                            let started = std::time::Instant::now();
                            let _ = a.send_main_gap_sync(first_due, rtp_generation).await;
                            pacing.costs.sync_us = pacing.costs.sync_us.max(started.elapsed().as_micros());
                        }
                    }
                }
                // Smoothly converge persistent post-stall media_mix backlog (>320ms sustained >=1.5s)
                // back to 220ms via +1.5% linear fractional resampling (~15ms/s, zero hard-cut click);
                // keep hard drop strictly as an extreme safety valve (>800ms sustained >=1.5s).
                let converge_eligible = missed == 0 && realtime && main_owned && !paused && carlink.active();
                let (backlog_action, finished_smooth, started_smooth) = carlink_cushion.update_backlog_convergence(
                    converge_eligible,
                    ready_media,
                    mix_rate,
                    now.into_std(),
                );
                if started_smooth {
                    emit_log(&format!(
                        "AUDIO: starting smooth media_mix convergence backlog_ms={} target_ms={} rate=1.015x",
                        ready_media * 1000 / (mix_rate as usize).max(1),
                        CarLinkJitterCushion::CONVERGE_TARGET_MS
                    ));
                }
                if let Some(absorbed) = finished_smooth {
                    if absorbed > 0 {
                        emit_log(&format!(
                            "AUDIO: finished smooth media_mix convergence absorbed_frames={absorbed} remaining_ms={}",
                            ready_media * 1000 / (mix_rate as usize).max(1)
                        ));
                    }
                }
                if let BacklogAction::HardDrop(excess) = backlog_action {
                    media_mix.drain(..excess * 2);
                    media_queue_trace.discard_front(excess, None);
                    media_queue_trace.note_head_splice();
                    ready_media -= excess;
                    pacing.expired_media += excess as u64;
                    emit_log(&format!(
                        "AUDIO: extreme media_mix hard-drop fallback dropped_frames={excess} remaining_ms={}",
                        ready_media * 1000 / (mix_rate as usize).max(1)
                    ));
                }
                let mix_started = crate::timing::monotonic_nanos();
                let mix_cpu = crate::audio_pacing::thread_cpu_ns();
                let navigation_independent = auxiliary.independent(crate::aux_setup::Kind::Navigation);
                let (clear_mixed_voice, tail) = auxiliary.speech_mix_tick();
                if let Some(mut tail) = tail.filter(|_| !voice.discarded_reply) {
                    if mix_rate == 48000 {
                        voice.mix.append(&mut tail);
                    } else {
                        let pcm: Vec<_> = tail.into_iter().flat_map(i16::to_le_bytes).collect();
                        PcmToStereo::default().push(&pcm, 48000, 2, mix_rate, &mut voice.mix);
                    }
                    let limit = voice.queue_limit(mix_rate, hold_mixed_voice);
                    pacing.dropped.voice_overflow += trim_mixed_pcm(&mut voice.mix, limit) as u64;
                }
                if navigation_independent && !tts_mix.is_empty() || clear_mixed_voice && !voice.mix.is_empty() {
                    if let Some(sender) = out.as_mut() { sender.invalidate_pcm_auxiliary_retry(); }
                }
                if navigation_independent {tts_mix.clear();tts_remain.clear();}
                if clear_mixed_voice {voice.mix.clear();voice.remain.clear();}
                let aux_without_media = if ready_media != 0 {
                    None
                } else if !defer_voice && !voice.mix.is_empty() {
                    Some(crate::aux_setup::Kind::Speech)
                } else if !tts_mix.is_empty() {
                    Some(crate::aux_setup::Kind::Navigation)
                } else {
                    None
                };
                pacing.observe_tick(missed, skipped, late, aux_without_media);
                // Keep silent frames for pacing, but don't let digital silence renew ducking.
                // Look only at this tick (including catch-up), not future queued prompts.
                let auxiliary_queued = !tts_mix.is_empty() || !voice.mix.is_empty();
                let voice_active = !voice.mix.is_empty();
                duck_hold = mixed_duck_hold(duck_hold, &tts_mix, SPF + recovered, voice_active);
                voice_duck_hold = if voice_active { 40 } else { voice_duck_hold.saturating_sub(1) };
                let navigation_gain = auxiliary.navigation_gain_scope();
                navigation_levels.select(navigation_gain.map(|scope| (scope, sender_id.map(|id| id.stream_id), generation)));
                let navigation_duck = main_owned && navigation_gain.is_some_and(|scope| scope.local_duck);
                let ducking = duck_hold > 0 || navigation_duck;
                // On BMW M2 mixed nav, keep music at 100% (never crush to 25%) and scale separated TTS to 0.45
                // so a sudden separated CarLife TTS stream never jumps +19 dB over music; voice assistant &
                // independent local_duck still duck music to 0.25. Generic profiles stay unchanged.
                let mixed_nav_voice_gain = if auxiliary.bmw_mixed_nav_balance { 0.45f32 } else { 1.0f32 };
                let target = if voice_duck_hold > 0 || navigation_duck {
                    0.25f32
                } else if duck_hold > 0 {
                    if auxiliary.bmw_mixed_nav_balance { 1.0f32 } else { 0.25f32 }
                } else {
                    1.0f32
                };
                gain += (target - gain) * 0.15;

                let mixed = &mut mixed[..(SPF + recovered) * 2];
                let (effective_ready, underrun_fade, holding_prime) = if carlink.active() && realtime && main_owned && !paused {
                    let (eff, just_released, fade, holding) =
                        carlink_cushion.evaluate(ready_media, SPF + recovered, mix_rate, now.into_std());
                    if just_released { media_queue_trace.note_head_splice(); }
                    (eff, fade, holding)
                } else {
                    carlink_cushion.reset();
                    (ready_media, false, false)
                };
                let media_clock = out.as_ref().filter(|sender| sender.scheduled_main_clock && effective_ready > 0)
                    .and_then(|_| media_queue_trace.head_clock(media_mix.len() / 2, mix_rate));
                let aac_probe = navigation_probe.as_ref().filter(|_| !auxiliary_queued && effective_ready > 0 &&
                    out.as_ref().is_some_and(AudioOut::uses_realtime_aac_worker))
                    .and_then(|probe| {
                        let frames = SPF + recovered;
                        media_queue_trace.diagnostic_pcm_since(media_mix.len() / 2, frames, probe.ack_ns())
                            .then(|| probe.ack_ns())
                    });
                if carlink.active() {
                    let scope = carlink_scope(out.as_ref(), ownership, &auxiliary, paused, clock_source_epoch);
                    carlink.select(scope, mix_started);
                    if !holding_prime {
                        carlink.mix(effective_ready, SPF + recovered);
                    }
                }
                let splice_gains = &mut media_splice_gains[..effective_ready.min(SPF + recovered)];
                media_queue_trace.take_splice_gains(splice_gains, mix_rate);
                let defer_media_mix = main_owned && out.as_ref().is_some_and(AudioOut::supports_main_recovery);
                let mut media_fade = out.as_mut().and_then(|sender| {
                    sender.observe_media_tick(rtp_generation, missed != 0, dropped_media);
                    if defer_media_mix { None } else { sender.media_recovery_fade() }
                });
                let measure_navigation_gain = navigation_levels.active() && main_owned;
                let out_frames = mixed.len() / 2;
                let min_smooth_source = ((out_frames as f64) * CarLinkJitterCushion::SMOOTH_STEP).ceil() as usize + 2;
                let use_smooth_resample = backlog_action == BacklogAction::SmoothResample
                    && !holding_prime
                    && !underrun_fade
                    && effective_ready >= out_frames
                    && media_mix.len() / 2 >= min_smooth_source
                    && splice_gains.iter().all(|&g| (g - 1.0).abs() < f32::EPSILON);
                let mut smooth_consumed_frames = 0usize;
                for i in 0..out_frames {
                    // 混音队列里是**交错立体声**（每帧含 L、R 两个样本）。
                    // 之前每帧只取一个样本再左右都填它——只消费了一半数据、还把立体声
                    // 压成单声道，听感就是沙沙声 + 断续（现场 2026-10-23 23:10 定位）。
                    let (ml, mr, media_gain) = if i < effective_ready {
                        let recovery_gain = media_fade.as_deref_mut().map_or(1.0, |fade| fade.gain());
                        let (raw_l, raw_r) = if use_smooth_resample {
                            let (l, r, adv) = carlink_cushion.take_smooth_stereo_frame(&mut media_mix);
                            smooth_consumed_frames += adv;
                            (l, r)
                        } else {
                            (take_or_zero(&mut media_mix), take_or_zero(&mut media_mix))
                        };
                        // 欠载尾段淡出直接施加在媒体样本上，确保 defer_media_mix（实时 AAC worker / 实时 PCM）
                        // 与直混路径在叠加导航/语音前均真实衰减媒体波形且不误伤导航/语音。
                        let (l, r) = if underrun_fade {
                            let tail = CarLinkJitterCushion::underrun_fade_gain(i, effective_ready);
                            ((raw_l as f32 * tail).round() as i16, (raw_r as f32 * tail).round() as i16)
                        } else {
                            (raw_l, raw_r)
                        };
                        (l, r, gain * recovery_gain.min(splice_gains[i]))
                    } else {
                        (0, 0, gain)
                    };
                    if measure_navigation_gain && !defer_media_mix && i < effective_ready {
                        navigation_levels.observe(ml, media_gain);
                        navigation_levels.observe(mr, media_gain);
                    }
                    if defer_media_mix {
                        // The sender applies the media fade before adding navigation and speech.
                        mixed[i * 2] = ml;
                        mixed[i * 2 + 1] = mr;
                    } else if !main_owned {
                        mixed[i * 2] = mix_audio_sample(ml, 0, 0, media_gain);
                        mixed[i * 2 + 1] = mix_audio_sample(mr, 0, 0, media_gain);
                    } else {
                        let raw_tl = take_or_zero(&mut tts_mix);
                        let raw_tr = take_or_zero(&mut tts_mix);
                        let (tl, tr) = if (mixed_nav_voice_gain - 1.0).abs() < f32::EPSILON {
                            (raw_tl, raw_tr)
                        } else {
                            (
                                (f32::from(raw_tl) * mixed_nav_voice_gain).round().clamp(i16::MIN as f32, i16::MAX as f32) as i16,
                                (f32::from(raw_tr) * mixed_nav_voice_gain).round().clamp(i16::MIN as f32, i16::MAX as f32) as i16,
                            )
                        };
                        let (vl, vr) = if defer_voice { (0, 0) } else {
                            (take_or_zero(&mut voice.mix), take_or_zero(&mut voice.mix))
                        };
                        mixed[i * 2] = mix_audio_sample(ml,tl,vl,media_gain);
                        mixed[i * 2 + 1] = mix_audio_sample(mr,tr,vr,media_gain);
                    }
                }
                if use_smooth_resample {
                    let extra = smooth_consumed_frames.saturating_sub(out_frames);
                    if extra > 0 {
                        media_queue_trace.discard_front(extra, None);
                        carlink_cushion.note_smooth_absorbed(extra as u64);
                    }
                }
                hold_mixed_voice = defer_voice;
                stats.lock().ducking = ducking;
                levels.observe_prepared(mixed, gain, defer_media_mix, defer_media_mix);
                let mix = crate::audio_pacing::StageSpan::since(mix_started);
                let cpu_ns = mix_cpu.and_then(|start| crate::audio_pacing::thread_cpu_ns()?.checked_sub(start));
                pacing.costs.observe_mix(mix, cpu_ns);
                if let Some(a) = out.as_mut() {
                    a.main_playback_generation = playback_generation;
                    a.main_media_epoch = carlink_cushion.clear_epoch();
                    if a.realtime_flush_enabled && realtime_flush_ack.has_changed().unwrap_or(false) {
                        if let Some(cut) = *realtime_flush_ack.borrow_and_update() {
                            if auxiliary.flush_playback_generation() == Some(cut.playback_generation) { a.confirm_realtime_flush(cut); }
                        }
                    }
                    a.main_pcm_capture_nanos = media_clock.and_then(|clock| clock.1);
                    a.main_aac_probe = aac_probe;
                    // 静音时也发包：保持 RTP 时钟连续（车机按包排播）
                    let before = a.packets_sent();
                    let send_started = std::time::Instant::now();
                    a.io_costs = Some(Default::default());
                    let result = if a.buffered_failed() {
                        Err(std::io::Error::other("buffered playback control failed"))
                    } else {
                        a.mixed_nav_gain = mixed_nav_voice_gain;
                        let aux_mix = defer_media_mix.then(|| crate::audio_out::MainAudioMix {
                            navigation: &mut tts_mix, speech: (!defer_voice).then_some(&mut voice.mix),
                            media_gain: gain,
                            media_splice_gains: splice_gains,
                            navigation_levels: measure_navigation_gain.then_some((&mut navigation_levels, effective_ready)),
                        });
                        a.send_main_tick_with_recovery(mixed, generation, recovery_deadline, current_due, rtp_generation, aux_mix).await
                    };
                    if a.realtime_flush_enabled {
                        let current_playback = if result.is_ok() && !ducking { auxiliary.flush_playback_generation() } else { None };
                        if let Some(cut) = a.take_realtime_flush(current_playback) {
                            auxiliary.realtime_flush.send_replace(Some(cut));
                        }
                    }
                    let send_elapsed_us = send_started.elapsed().as_micros();
                    pacing.costs.send_us = pacing.costs.send_us.max(send_elapsed_us);
                    if let Some(costs) = a.io_costs.take() {
                        if send_elapsed_us >= 40_000 {
                            emit_log(&format!(
                                "AUDIO-SEND-SLOW: type={} elapsedUs={send_elapsed_us} aacUs={} udpUs={} recovered={} skipped={} mediaMs={}",
                                a.stream_type(),
                                costs.aac.duration_ns() / 1_000,
                                costs.udp.duration_ns() / 1_000,
                                recovered,
                                skipped,
                                media_mix.len() / 2 * 1_000 / (mix_rate as usize).max(1),
                            ));
                        }
                        pacing.costs.aac.merge(costs.aac);
                        pacing.costs.udp.merge(costs.udp);
                    }
                    pacing.expired_aac += std::mem::take(&mut a.expired_aac_frames);
                    pacing.aac_input_overflow += std::mem::take(&mut a.aac_queue_dropped_frames);
                    pacing.expired_media += std::mem::take(&mut a.expired_pcm_frames);
                    if let Err(error)=result {
                        if a.stream_type() == 103 {
                            let failed = a.pacing_id;
                            emit_log(&format!("BUFFERED-AUDIO: type103 sender retired error={error}; requesting type102 fallback"));
                            drop(out.take());
                            paused = true;
                            clear_media_pcm(&mut media_mix, &mut media_remain, &mut media_queue_trace, &mut carlink_cushion);
                            pipeline.lock().observe_main_sender(None);
                            auxiliary.buffered_failed.send_replace(failed);
                            continue;
                        }
                        audio_errors+=1;
                        if audio_errors==1 || audio_errors%100==0 { emit_log(&format!("AUDIO: RTP write failed count={audio_errors}: {error}")); }
                    }
                    let written=a.packets_sent().saturating_sub(before);
                    sent_packets += written;
                    let mut counters=stats.lock();
                    counters.packets += written;
                    counters.payload_bytes = a.payload_bytes_sent();
                    counters.signal_packets += a.tick_signal_packets(mixed, written);
                }
                pacing.media_queue_ms = (media_mix.len() * 1000 / (mix_rate as usize).max(1) / 2) as u32;
                if let Some(line) = pacing.periodic() {
                    crate::media_log::offer(line);
                    // Ownership may change during a send await. Do not label an old window
                    // with the current grant or carry it over a quick take/return.
                    let report_ownership = main_pcm_ownership(out.as_ref(), &auxiliary);
                    if carlink.active() {
                        let now_ns = crate::timing::monotonic_nanos();
                        carlink.select(carlink_scope(out.as_ref(), report_ownership, &auxiliary, paused, clock_source_epoch), now_ns);
                        if let Some(line) = carlink.report(now_ns) { crate::media_log::offer(line); }
                    }
                    levels.select_ownership(report_ownership.map(|state| (state.losses, state.owned)), paused);
                    let report_owned = report_ownership.map_or_else(|| out.as_ref().is_some_and(AudioOut::owns_audio), |state| state.owned);
                    // This is the prepared block, not receiver playback or a successful RTP write.
                    crate::media_log::offer(format!("AUDIO-LEVEL: RTSP#{} stream={:?} type={:?} {} owner_phone={report_owned} stage=prepared_not_receiver mono_ns={}",
                        rtsp.unwrap_or(0), sender_id.map(|id| id.stream_id), out.as_ref().map(AudioOut::stream_type),
                        levels.take_report(),
                        crate::timing::monotonic_nanos()));
                    if let Some(line) = out.as_mut().and_then(AudioOut::take_sent_pcm_report) { crate::media_log::offer(line); }
                    if let Some(line) = out.as_mut().and_then(AudioOut::take_aac_level_report) { crate::media_log::offer(line); }
                    let queue = crate::audio_clock::MediaQueue { generation: mixed_generation, rate: mix_rate, frames: media_mix.len()/2 };
                    if let Some((scope,snapshot))=out.as_ref().and_then(|sender|sender.clock_observation(paused,clock_source_epoch,clock_source_frames.total,queue)) {
                        if clock_window.scope()!=Some(scope) {
                            clock_source_frames.reset_remainder();
                            clock_window.select(Some(scope),Some(snapshot));
                        }
                        else if let Some(line)=clock_window.report(snapshot) {crate::media_log::offer(line);}
                    }
                    if let Some(line)=out.as_mut().and_then(AudioOut::take_aac_selfcheck_report) {crate::media_log::offer(line);}
                    if let (Some(id), Some(anchor)) = (sender_id, out.as_ref().and_then(AudioOut::main_audio_anchor)) {
                        let video_clock = pipeline.lock().main_video_clock;
                        if let Some((conn, video_pts_us, video_write_ns)) = video_clock {
                            let head = media_queue_trace.head_clock(media_mix.len() / 2, mix_rate);
                            crate::media_log::offer(format!("AV-CLOCK: RTSP#{} audio_stream={} rtp={} sample_ns={} capture_ns={:?} pcm_head_ingress_ns={:?} video_conn={} video_pts_us={} video_write_ns={} receiver_presentation=unknown",
                                id.rtsp, id.stream_id, anchor.rtp, anchor.nanos, anchor.capture_nanos, head.map(|clock| clock.0),
                                conn, video_pts_us, video_write_ns));
                        }
                    }
                }
                // 每秒报一次实际发包速率：48000/352 ≈ 136/s。低于它就是漏拍，
                // 接收端会表现为 late/discontinuity 增长、听感断续。
                if rate_mark.elapsed() >= Duration::from_secs(1) {
                    let secs = rate_mark.elapsed().as_secs_f64().max(0.001);
                    if let Some(report) = out.as_mut().and_then(|audio| audio.take_udp_drop_report()) {
                        // Keep the existing UDP congestion recovery dispatcher on the ordinary callback.
                        emit_log(&report);
                    }
                    if let Some(report) = out.as_mut().and_then(|audio| audio.take_pcm_retry_report()) {
                        crate::media_log::offer(report);
                    }
                    crate::media_log::offer(format!(
                        "AUDIO: 发包 {:.0}/s（应 {:.0}/s） 队列 media={}ms tts={}ms vr={}ms owner_phone={} blocked_samples={} udp_congestion_drops={} aac_queue_dropped_frames={}",
                        sent_packets as f64 / secs,
                        out.as_ref().map_or(mix_rate as f64 / SPF as f64, |a| a.sample_rate() as f64 / a.samples_per_packet() as f64),
                        media_mix.len() * 1000 / (mix_rate as usize).max(1) / 2,
                        tts_mix.len() * 1000 / (mix_rate as usize).max(1) / 2,
                        voice.mix.len() * 1000 / mix_rate as usize / 2,
                        out.as_ref().map(|a| a.owns_audio()).unwrap_or(false),
                        out.as_ref().map(|a| a.blocked_samples()).unwrap_or(0),
                        out.as_ref().map_or(0, |a| a.congestion_drops),
                        pacing.aac_input_overflow
                    ));
                    sent_packets = 0;
                    rate_mark = std::time::Instant::now();
                }
            }
        }
    }
}

/// Optional screen lifecycle commands are a separate control plane. Its producer may finish after
/// negotiation with resource lifecycle disabled; that does not end the active media source/stream.
pub(crate) async fn video_pump(
    stop_v: Arc<Notify>,
    stats: Arc<Mutex<PumpStat>>,
    resource_lifecycle: bool,
    video_pipeline: Arc<Mutex<crate::pipeline::Pipeline>>,
    mut screen_ready_rx: mpsc::Receiver<crate::screen_session::ScreenCommand>,
    video_rx: crate::video_queue::Receiver,
    carwith_profile: Option<String>, fps:u32, source_owner:Option<u64>,
    carwith_source_max_edge: Option<u32>,
) {
    use crate::pipeline::VideoOutputMode;
    let diagnostic_phase = VideoLogLease(source_owner.and_then(crate::carwith_source::diagnostic_phase));
    let transcode = carwith_profile.is_some();
    let mut converter = crate::video_transcode::Router::for_carwith_profile(
        carwith_profile.as_deref(), fps, crate::video_transcode::hardware_factory(),
    );
    converter.source_max_edge = carwith_source_max_edge;
    let source_budget = source_owner.and_then(crate::carwith_source::observe_source_budget);
    let mut converted=std::collections::VecDeque::new();
    let mut sender: Option<ScreenSender> = None;
    let mut last_projection_trace_written = 0;
    let mut commands_open = true;
    let mut slow_writes = crate::screen_write::SlowWriteTrace::default();
    // 屏幕流就绪前收到的编码尺寸先存着，就绪时补上
    let mut pending_size: Option<(u32, u32)> = None;
    // 编码器真实尺寸（最后一次 EncoderResolution）。VideoConfig/画布都以它为准；
    // /info 可能先写入车机尺寸，编码器回报后覆盖。
    let mut encoder_size: Option<(u32, u32)> = None;
    let mut before_ready_units = 0u64;
    let mut video_rx = video_rx;
    let mut recovering_backlog = false;
    let mut waiting_for_live_sync = false;
    let mut last_backlog_request = None;
    let mut defer_backlog_idr_until: Option<tokio::time::Instant> = None;
    let mut observed_viewport_revision = 0;
    let mut applied_source_epoch = 0;
    // 16ms tick：仅用于 keepAlive 节拍（真帧由视频泵推送）
    let mut tick = tokio::time::interval(Duration::from_millis(16));
    loop {
        let (viewport_revision, viewport_projection) = {
            // Keep the RTSP readers runnable while waiting for the viewport. No
            // command or video frame has been dequeued at this point.
            let Some(mut pipeline) = video_pipeline.try_lock() else {
                tokio::select! {
                    _ = stop_v.notified() => return,
                    _ = tokio::time::sleep(Duration::from_millis(1)) => continue,
                }
            };
            if pipeline.viewport_revision == observed_viewport_revision {
                let failed = sender.is_some() && converter.viewport_failed();
                if failed && !pipeline.video_projection_failed {
                    pipeline.withdraw_viewport();
                    pipeline.set_screen_config_size(None);
                }
                pipeline.video_projection_failed = failed;
            }
            (pipeline.viewport_revision, pipeline.viewport_projection)
        };
        if observed_viewport_revision != viewport_revision {
            observed_viewport_revision = viewport_revision;
            if !converter.set_viewport_projection(viewport_projection) { converter.reset(); }
            converted.clear();
            if let Some(s) = &mut sender {
                s.set_viewport_revision(viewport_revision);
                s.reset_source();
                if let Some(owner) = source_owner { crate::carwith_source::request_fresh_video(owner); }
                else { crate::emit_force_keyframe(); }
            }
        }
        if converter.take_viewport_retry() && sender.is_some() {
            video_pipeline.lock().withdraw_viewport();
            if let Some(owner) = source_owner { crate::carwith_source::request_fresh_video(owner); }
            else { crate::emit_force_keyframe(); }
        }
        let backlog_idr_ready = defer_backlog_idr_until
            .is_none_or(|until| tokio::time::Instant::now() >= until);
        if recovering_backlog
            && backlog_idr_ready
            && last_backlog_request.is_none_or(|at: tokio::time::Instant| at.elapsed() >= Duration::from_secs(3)) {
            if let Some(s) = &sender {
                defer_backlog_idr_until = None;
                last_backlog_request = Some(tokio::time::Instant::now());
                s.note_keyframe_request("backlog_recovery");
                if let Some(owner) = source_owner { crate::carwith_source::request_fresh_video(owner); }
                else { crate::emit_force_keyframe(); }
            }
        }
        let mut preview = false;
        tokio::select! {
            _ = stop_v.notified() => return,
            command = screen_ready_rx.recv(), if commands_open => match command {
                Some(crate::screen_session::ScreenCommand::Install(mut s)) => {
                    diagnostic_phase.set_streaming(false);
                    video_pipeline.lock().withdraw_viewport();
                    converter.set_target(s.receiver_size(), video_pipeline.lock().display_max_fps);
                    s.set_viewport_revision(viewport_revision);
                    converted.clear();
                    if let Some((w, h)) = pending_size.take() {
                        s.set_size(w, h);
                    }
                    s.activate_keyframe_trace();
                    s.note_keyframe_request("install");
                    sender = Some(s);
                    recovering_backlog = false;
                    waiting_for_live_sync = false;
                    last_backlog_request = None;
                    defer_backlog_idr_until = None;
                    if let Some(owner)=source_owner {crate::carwith_source::replay(owner);}
                    else { crate::emit_force_keyframe(); }
                    emit_log(&format!("VIDEO: sender ready; discarded_before_ready_units={before_ready_units}; request fresh SPS/PPS/IDR"));
                }
                Some(crate::screen_session::ScreenCommand::InstallIfOwned { sender: mut next, modes, revision, returning, reply }) => {
                    let accepted = {
                        let state = modes.lock();
                        if state.can_open_main(revision) && next.session_is_live() {
                            diagnostic_phase.set_streaming(false);
                            let mut p = video_pipeline.lock();
                            p.withdraw_viewport();
                            converter.set_target(next.receiver_size(), p.display_max_fps);
                            next.set_viewport_revision(viewport_revision);
                            converted.clear();
                            next.set_resource_grant(modes.clone(), revision, state.m2pro_transport());
                            if let Some((w,h)) = pending_size.take() { next.set_size(w,h); }
                            p.video_stream="READY".into();
                            if returning {
                                // Screen return after receiver Take/TEARDOWN: advance CarLife parser
                                // revision and fence pre-return queued frames so stale GOP pictures
                                // cannot briefly flash before the new live IDR arrives.
                                if let Some(hub) = p.screen_source.as_ref().and_then(|hub| hub.upgrade()) {
                                    hub.mark_screen_returned();
                                }
                                next.set_return_window(crate::screen::keyframe::ReturnWindow::new(
                                    revision, p.screen_source.is_some(),
                                ));
                            }
                            drop(p);
                            next.activate_keyframe_trace();
                            sender = Some(next);
                            true
                        } else { false }
                    };
                    let _ = reply.send(accepted);
                    emit_log(&format!("SCREEN-LIFECYCLE: video pump install revision={revision} returning={returning} accepted={accepted}"));
                    if accepted {
                        recovering_backlog = false;
                        waiting_for_live_sync = false;
                        last_backlog_request = None;
                        defer_backlog_idr_until = None;
                        if let Some(s) = &sender { s.note_keyframe_request("resume"); }
                        if let Some(owner)=source_owner {
                            if returning { crate::carwith_source::request_fresh_video(owner); }
                            else { crate::carwith_source::replay(owner); }
                        } else { crate::emit_force_keyframe(); }
                    }
                }
                Some(crate::screen_session::ScreenCommand::Pause(reply)) => {
                    diagnostic_phase.set_streaming(false);
                    video_pipeline.lock().withdraw_viewport();
                    converter.pause(); converted.clear();
                    drop(sender.take());
                    recovering_backlog = false;
                    waiting_for_live_sync = false;
                    last_backlog_request = None;
                    defer_backlog_idr_until = None;
                    let _=reply.send(());
                    emit_log("VIDEO: old sender released; screen lifecycle pause acknowledged");
                }
                None => {
                    commands_open = false;
                    emit_log("VIDEO: screen command channel closed; keep current stream/source and keepAlive active");
                },
            },
            ev = async {
                if !converted.is_empty() {
                    if let Some(gap) = video_rx.take_discontinuity() { (None, Some(gap)) }
                    else if let Some(unit) = converted.pop_front() {
                        let crate::video_transcode::Unit { pts, data, codec, origin, transcoded, viewport_content, queued_at } = unit;
                        let mode = if transcoded { VideoOutputMode::Transcoded } else { VideoOutputMode::Passthrough };
                        (Some((mode, viewport_content)), Some(SourceEvent::VideoFrameTagged { pts_us: pts, data, codec, origin, projection_trace: 0, source_at: queued_at }))
                    } else { (None, None) }
                } else if let Some((pts_us, data)) = sender.as_mut().and_then(|s| s.take_m2pro_preview(&video_rx)) {
                    // Already encoded for this sender. Bypass both the source queue and converter.
                    preview = true;
                    let p = video_pipeline.lock();
                    let mode = p.video_output_mode.unwrap_or(VideoOutputMode::SelfDrawn);
                    (Some((mode, p.viewport_presented)), Some(SourceEvent::VideoFrameTagged {
                        pts_us, data, codec: crate::video_format::VideoCodec::H264, origin: FrameOrigin::Cached, projection_trace: 0, source_at: None,
                    }))
                } else {
                    let connection = sender.as_ref().and_then(ScreenSender::connection_id);
                    (None,video_rx.recv(connection).await)
                }
            } => { let (output_mode,ev)=ev; match ev {
                Some(SourceEvent::VideoBacklogDropped { frames, bytes, oldest_ms, retained_live_keyframe }) => {
                    if viewport_projection.is_some() { video_pipeline.lock().withdraw_viewport(); }
                    converted.clear();
                    converter.discard_backlog();
                    recovering_backlog = sender.is_some();
                    waiting_for_live_sync = recovering_backlog;
                    defer_backlog_idr_until = (recovering_backlog && retained_live_keyframe)
                        .then(|| tokio::time::Instant::now() + Duration::from_millis(120));
                    if let Some(s) = sender.as_mut() {
                        s.reset_source();
                        emit_log(&format!("VIDEO-QUEUE: recovery conn={:?} dropped_frames={frames} dropped_bytes={bytes} oldest_ms={oldest_ms} retained_idr={retained_live_keyframe}; waiting for live sync", s.connection_id()));
                    }
                }
                Some(event @ (SourceEvent::ResetVideoSource(_) | SourceEvent::ReplayVideoSource)) => {
                    if viewport_projection.is_some() { video_pipeline.lock().withdraw_viewport(); }
                    encoder_size = None; pending_size = None;
                    let fresh_source = if let SourceEvent::ResetVideoSource(epoch) = event {
                        applied_source_epoch = epoch;
                        converter.reset_source();
                        true
                    } else {
                        converter.reset();
                        false
                    };
                    converted.clear();
                    waiting_for_live_sync = recovering_backlog;
                    defer_backlog_idr_until = None;
                    if let Some(s) = sender.as_mut() { s.reset_source(); }
                    let path = if fresh_source { "fresh source round" } else { "cached replay in current source round" };
                    emit_log(&format!("CARWITH-VIDEO: {path}; waiting for current configuration and IDR"));
                }
                Some(SourceEvent::EncoderFrameRate(rate)) => converter.set_source_fps(Some(rate)),
                Some(SourceEvent::EncoderResolution { width, height, carwith, source_epoch }) => {
                    // 手机回报实际编码尺寸 → 同步 AirPlay 画布（VideoConfig 宽高）。
                    // 必须在首帧引出 VideoConfig 之前生效，否则车机按旧画布解码。
                    if viewport_projection.is_some() && encoder_size != Some((width, height)) {
                        video_pipeline.lock().withdraw_viewport();
                    }
                    if let Some(epoch) = source_epoch.filter(|&epoch| epoch != applied_source_epoch) {
                        applied_source_epoch = epoch;
                        let request_idr = encoder_size.is_some() || converter.output_size().is_some();
                        converter.reset();
                        converted.clear();
                        if let Some(s) = sender.as_mut() { s.reset_source(); }
                        if request_idr {
                            if let Some(owner) = source_owner { crate::carwith_source::request_fresh_video(owner); }
                            else { crate::emit_force_keyframe(); }
                        }
                    }
                    if carwith { converter.set_source_canvas((width, height)); }
                    encoder_size = Some((width, height));
                    if let Some(s) = sender.as_mut() {
                        if converter.output_size().is_none() {
                            s.set_size(width, height);
                        }
                    } else {
                        pending_size = Some((width, height));
                    }
                }
                Some(SourceEvent::VideoFrameTagged { pts_us, data, codec, origin, projection_trace, source_at }) => {
                    if transcode {
                        let pipeline = video_pipeline.lock();
                        if pipeline.viewport_revision != viewport_revision || pipeline.external_video_epoch != applied_source_epoch {
                            continue;
                        }
                    }
                    // Only the screen return gate needs the earlier capture time. Queue age and
                    // backlog limits must continue to measure time spent in the FIFO itself.
                    let frame_at = if output_mode.is_some() {
                        // An unmapped encoder output must not inherit an unrelated input's time.
                        source_at
                    } else {
                        video_rx.last_queued_at.map(|queued| source_at.map_or(queued, |at| at.min(queued)))
                    };
                    // Only an explicit preview of this sender's own committed
                    // temporary picture may bypass the live-source time floor.
                    if !preview && sender.as_ref().is_some_and(|s| s.stale_for_return(frame_at, pts_us, origin, codec, &data)) {
                        continue;
                    }
                    if output_mode.is_none() {
                        stats.lock().source_units += 1;
                        if recovering_backlog && (waiting_for_live_sync || origin == FrameOrigin::Cached) {
                            match crate::screen::recovery_access_unit(codec, &data, origin) {
                                crate::screen::RecoveryAccessUnit::Sync => waiting_for_live_sync = false,
                                crate::screen::RecoveryAccessUnit::Parameters => {}
                                crate::screen::RecoveryAccessUnit::Skip => continue,
                            }
                        }
                        if let (Some(budget), Some(s)) = (&source_budget, sender.as_mut()) {
                            let selected = *budget.borrow();
                            if converter.set_source_budget(selected) {
                                s.reset_source();
                                if origin == FrameOrigin::Live {
                                    s.note_keyframe_request("source_budget");
                                    if let Some(owner) = source_owner { crate::carwith_source::request_fresh_video(owner); }
                                }
                            }
                        }
                        if let Some(s) = &sender {
                            s.observe_source_sync(&data, pts_us, codec, origin, video_rx.last_dequeue_age_ms());
                        }
                        if transcode {
                            // Do not initialize a codec until the current screen transport is installed.
                            let Some(s) = &sender else { before_ready_units += 1; continue; };
                            let returning = s.connection_id().zip(s.fresh_return_grant(frame_at, pts_us, origin));
                            converted.extend(converter.input_at(s.hevc_allowed(), pts_us, data, codec, origin, frame_at, returning));
                            if let Some(grant) = converter.take_return_retry() {
                                s.retry_return_sync(grant, frame_at, pts_us, origin);
                            }
                            continue;
                        }
                    }
                    if let Some(s) = sender.as_mut() {
                        if let Err(error)=s.set_video_codec(codec) {
                            // CarWith has no evidenced source codec request. Do not silently
                            // keep a black screen or invent a transcoding fallback.
                            emit_log(&format!("VIDEO-CODEC: rejected {}: {error}",codec.as_str()));
                            emit_state("ended", "视频源为 HEVC，但本次车机会话未允许 HEVC；请改用 H.264 视频源，或选择 HEVC 优先后重新连接");
                            return;
                        }
                        let before_frames = s.frames_sent();
                        let before_bytes = s.bytes_per_second();
                        let trace_sync_before = (projection_trace > last_projection_trace_written).then(|| s.written_sync_count());
                        // 编码尺寸变化时先切画布，保证随后 send_config 标注正确。
                        let output_size = converter.output_size().or(encoder_size);
                        if let Some((w, h)) = output_size {
                            if s.size() != (w, h) {
                                s.set_size(w, h);
                            }
                        }
                        // 上游时间戳可能为 0/非单调，为 0 时用本机单调钟
                        // 直接当 PTS 会让车机按 0 排播 → 卡顿/丢帧。为 0 时用本机单调钟。
                        let pts = if pts_us == 0 {
                            crate::timing::monotonic_nanos() / 1_000
                        } else {
                            pts_us
                        };
                        let content = output_mode.and_then(|(_, rect)| rect);
                        if transcode {
                            let mut pipeline = video_pipeline.lock();
                            if !s.connection_id().is_some_and(|id| pipeline.video_frame_is_current(id, viewport_revision, applied_source_epoch)) {
                                continue;
                            }
                            if pipeline.viewport_presented != content {
                                pipeline.withdraw_viewport();
                            }
                        }
                        let connection = s.connection_id();
                        let check = |write: &mut dyn FnMut() -> io::Result<usize>| {
                            let pipeline = video_pipeline.lock();
                            connection.is_some_and(|id| pipeline.video_frame_is_current(id, viewport_revision, applied_source_epoch))
                                .then(write)
                        };
                        let written = slow_writes.write(connection, "frame", &video_pipeline, resource_lifecycle, async {
                            if preview {
                                s.send_m2pro_preview(&data, pts, &check).await.map(|_| ())
                            } else {
                                s.send_main_video(&data, pts, origin, frame_at, transcode.then_some(&check)).await
                            }
                        }).await;
                        if let Err(error) = written {
                            emit_log(&format!("VIDEO: write failed: {error}; {}; tcp_at_failure=[{}]", s.diagnostics(),s.transport_diagnostics()));
                            video_pipeline.lock().video_stream="FAILED".into();
                            if resource_lifecycle {
                                diagnostic_phase.set_streaming(false);
                                video_pipeline.lock().retire_video_tcp();
                                s.report_transport_failure(&error);
                                drop(sender.take());
                                continue;
                            }
                            emit_state("ended", "屏幕流写失败（请检查网络及车机会话）");
                            return;
                        }
                        let written_frames = s.frames_sent() - before_frames;
                        if written_frames > 0 {
                            let mut trace_socket = None;
                            let mut updated_content = None;
                            {
                                let mut pipeline = video_pipeline.lock();
                                if let Some(conn) = s.connection_id() {
                                    if pipeline.video_frame_is_current(conn, viewport_revision, applied_source_epoch) &&
                                        pipeline.main_video_connection.as_ref().is_some_and(|current| current.id == conn) {
                                        // Event-close diagnostics read the shared pipeline, not the periodic stats clone.
                                        if pipeline.m2pro_verified { pipeline.video_frames_written += written_frames; }
                                        pipeline.main_video_clock = Some((conn, pts, crate::timing::monotonic_nanos()));
                                        pipeline.video_output_mode = Some(output_mode.map_or(VideoOutputMode::SelfDrawn, |(mode, _)| mode));
                                        let target_confirmed = !transcode ||
                                            encoder_size.is_some_and(|(width, height)| width >= 2 && height >= 2);
                                        if target_confirmed && (pipeline.viewport_projection.is_none() || content.is_some()) {
                                            pipeline.set_screen_config_size(s.written_header_size());
                                            if let Some(rect) = content {
                                                if pipeline.present_viewport(rect) { updated_content = Some(rect); }
                                            }
                                        }
                                    }
                                    if trace_sync_before.is_some_and(|previous| s.written_sync_count() > previous) {
                                        if pipeline.video_tcp.as_ref().is_some_and(|tcp| tcp.connection_id == conn) {
                                            pipeline.main_video_projection_trace = Some(projection_trace);
                                        }
                                        trace_socket = Some((pipeline.generation, pipeline.control_trace_id, conn));
                                    }
                                }
                            }
                            if let Some(content) = updated_content {
                                crate::media_log::offer(format!("CARWITH-VIEWPORT: conn={:?} revision={viewport_revision} pts_us={pts} content={content:?}",
                                    s.connection_id()));
                            }
                            if let Some((generation, rtsp, conn)) = trace_socket {
                                last_projection_trace_written = projection_trace;
                                let mono_ms = crate::timing::monotonic_nanos() / 1_000_000;
                                crate::media_log::offer(format!("MAIN-FIRST-FRAME: trace={projection_trace} stage=tcp_written gen={generation} RTSP#{} streamConnectionID={conn} monoMs={mono_ms} ptsUs={pts} frames={} receiver_display=unknown",
                                    rtsp.unwrap_or(0), s.frames_sent()));
                            }
                            diagnostic_phase.set_streaming(true);
                            if recovering_backlog {
                                recovering_backlog = false;
                                last_backlog_request = None;
                                defer_backlog_idr_until = None;
                                emit_log(&format!("VIDEO-QUEUE: recovered conn={:?} first_frame_pts_us={pts}", s.connection_id()));
                            }
                        }
                        let mut st = stats.lock();
                        let first_write = written_frames > 0 && st.frames == 0;
                        st.frames += written_frames;
                        st.bytes += s.bytes_per_second() - before_bytes;
                        drop(st);
                        if first_write {
                            crate::emit_media_trace(crate::timing::monotonic_nanos() / 1_000_000,
                                "first_video_written", "socket_write");
                        }
                    } else {
                        before_ready_units += 1;
                        if before_ready_units == 1 {
                            emit_log("VIDEO: source arrived before screen TCP sender ready; discarding until ready");
                        }
                    }
                }
                Some(_) => {}
                None => return,
            }},
            _ = tick.tick() => {
                if transcode && sender.is_some() {
                    converted.extend(converter.poll());
                }
                // 屏幕流 keepAlive 帧（明文、1s 节流；缺它 Audi MMI 3315 10.2s 拆轮）
                if let Some(s) = sender.as_mut() {
                    let written = slow_writes.write(s.connection_id(), "keepalive", &video_pipeline,
                        resource_lifecycle, s.maybe_send_keep_alive()).await;
                    if let Err(error) = written {
                        emit_log(&format!("VIDEO: keepAlive failed: {error}; {}; tcp_at_failure=[{}]", s.diagnostics(),s.transport_diagnostics()));
                        video_pipeline.lock().video_stream="FAILED".into();
                        if resource_lifecycle {
                            diagnostic_phase.set_streaming(false);
                            video_pipeline.lock().retire_video_tcp();
                            s.report_transport_failure(&error);
                            drop(sender.take());
                            continue;
                        }
                        emit_state("ended", "屏幕保活写失败");
                        return;
                    }
                }
            }
        }
    }
}

struct VideoLogLease(Option<Arc<crate::carlife::DiagnosticPhase>>);
impl VideoLogLease {
    fn set_streaming(&self, active: bool) {
        if let Some(phase) = &self.0 { phase.set_streaming(active); }
    }
}
impl Drop for VideoLogLease {
    fn drop(&mut self) { self.set_streaming(false); }
}

#[cfg(test)]
mod video_pump_tests {
    #[test]
    fn carwith_log_phase_quiets_on_pause_and_when_video_pump_exits() {
        let phase = Arc::new(crate::carlife::DiagnosticPhase::default());
        let lease = VideoLogLease(Some(phase.clone()));
        assert!(!phase.streaming());
        lease.set_streaming(true);
        assert!(phase.streaming());
        lease.set_streaming(false);
        assert!(!phase.streaming());
        lease.set_streaming(true);
        drop(lease);
        assert!(!phase.streaming());
    }

    use super::*;
    #[test]
    fn native_configs_accept_the_retired_instrument_probe_preference() {
        let mut json = serde_json::json!({
            "device_id":"test","car_ip":"127.0.0.1","airplay_port":7000,
            "width":1920,"height":720,"fps":60,"identity_path":"unused",
        });
        json["bmw_instrument_probe"] = serde_json::json!(false);
        let config: EngineConfig = serde_json::from_value(json).unwrap();
        assert_eq!(config.device_id, "test");
    }

    #[test]
    fn native_configs_without_navigation_audio_preference_use_mixing() {
        let mut json = serde_json::json!({
            "device_id":"test","car_ip":"127.0.0.1","airplay_port":7000,
            "width":1920,"height":720,"fps":60,"identity_path":"unused",
        });
        let config: EngineConfig = serde_json::from_value(json.clone()).unwrap();
        assert!(!config.independent_navigation_audio);
        assert!(config.enable_audio);

        json["independent_navigation_audio"] = serde_json::json!(true);
        let config: EngineConfig = serde_json::from_value(json).unwrap();
        assert!(config.independent_navigation_audio);
    }

    #[test]
    fn bmw_id85_independent_navigation_uses_prompt_scoped_box_alt_audio() {
        let base = serde_json::json!({
            "device_id":"test","car_ip":"127.0.0.1","airplay_port":7000,
            "width":2736,"height":800,"fps":60,"identity_path":"unused",
            "carlife_source":true,"head_unit_profile":"bmw_id85","independent_navigation_audio":true,
        });
        let bmw_nav: EngineConfig = serde_json::from_value(base.clone()).unwrap();
        let bmw_input = session_auxiliary_input(&bmw_nav);
        assert!(bmw_input.box_navigation);
        assert!(bmw_input.retains_navigation(), "keep zero-PCM, silence release, route-end, and call guards");
        assert!(bmw_input.box_prompt_teardown, "BMW iD8.5 must use receiver duck/unduck + per-prompt teardown");

        let mut generic = base.clone();
        generic["head_unit_profile"] = serde_json::json!("generic");
        let generic_input = session_auxiliary_input(&serde_json::from_value(generic).unwrap());
        assert!(!generic_input.box_navigation);
        assert!(generic_input.retains_navigation());
        assert!(!generic_input.box_prompt_teardown);

        let mut bmw_mixed = base;
        bmw_mixed["independent_navigation_audio"] = serde_json::json!(false);
        let mixed_input = session_auxiliary_input(&serde_json::from_value(bmw_mixed).unwrap());
        assert!(!mixed_input.box_navigation);
        assert!(mixed_input.retains_navigation());
        assert!(!mixed_input.box_prompt_teardown);
    }

    #[test]
    fn obsolete_recovery_flags_do_not_enable_the_new_experiment() {
        let mut json=serde_json::json!({
            "device_id":"test","car_ip":"127.0.0.1","airplay_port":7000,
            "width":1920,"height":720,"fps":60,"identity_path":"unused",
            "ui_retake_recovery":true,"screen_stream_recovery":true,"bmw_absolute_session_uri":false,
        });
        let config:EngineConfig=serde_json::from_value(json.clone()).unwrap();
        assert!(!config.screen_resource_lifecycle);assert!(config.enable_audio);
        assert!(!config.mbux_screen_bootstrap);
        assert!(!config.id9_screen_bootstrap);
        assert!(!config.nbt_audio_first);assert!(!config.mbux_media_compat);
        assert!(!config.self_microphone_asr);
        json["screen_resource_lifecycle"]=serde_json::json!(true);
        let config:EngineConfig=serde_json::from_value(json).unwrap();
        assert!(config.screen_resource_lifecycle);assert!(config.enable_audio);
    }
    use tokio::io::AsyncReadExt;
    async fn read_idr(car: &mut tokio::net::TcpStream, nonce: u64, tag: u8) {
        for opcode in [1, 0] {
            let (header, body) = loop {
                let mut header = [0; 128];
                car.read_exact(&mut header).await.unwrap();
                let mut body = vec![0; u32::from_le_bytes(header[..4].try_into().unwrap()) as usize];
                car.read_exact(&mut body).await.unwrap();
                if matches!(header[4], 2 | 5) { continue; }
                assert_eq!(header[4], opcode);
                break (header, body);
            };
            if opcode == 0 {
                let frame = crate::crypto::chacha_open(&[7; 32], &crate::crypto::nonce64(nonce), &body, &header).unwrap();
                assert_eq!(frame, [0, 0, 0, 2, 0x65, tag]);
            }
        }
    }

    #[tokio::test]
    async fn retained_local_screen_checks_capture_before_dispatch_without_requiring_absolute_pts() {
        use crate::screen::retained_screen_changed;
        use tokio::time::Instant;
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let phone = tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut car, _) = listener.accept().await.unwrap();
        let (commands, rx) = mpsc::channel(2);
        let (source, video_rx) = crate::video_queue::channel();
        let pipeline = Arc::new(Mutex::new(crate::pipeline::Pipeline::new()));
        pipeline.lock().control_trace_id = Some(72);
        let mut sender = ScreenSender::new(phone.into_split().1,
            crate::screen::ScreenCipher::ChaCha([7; 32]), 64, 48, false);
        sender.attach_diagnostics(pipeline.clone(), 47);
        commands.send(crate::screen_session::ScreenCommand::Install(sender)).await.unwrap();
        let pump = tokio::spawn(video_pump(Arc::new(Notify::new()), Arc::new(Mutex::new(PumpStat::default())),
            false, pipeline.clone(), rx, video_rx, None, 30, None, None));
        let sync = |pts_us, tag, at| SourceEvent::VideoFrameTagged {
            pts_us, codec: crate::video_format::VideoCodec::H264, origin: FrameOrigin::Live,
            data: vec![0,0,1,0x67,0x42,0,0x1f,0,0,1,0x68,1,0,0,1,0x65,tag],
            projection_trace: 0, source_at: Some(at),
        };
        tokio::time::timeout(Duration::from_secs(2), async {
            while pipeline.lock().keyframe_trace.upgrade().is_none() {
                tokio::task::yield_now().await;
            }
            source.send(sync(100, 1, Instant::now())).unwrap();
            read_idr(&mut car, 0, 1).await;
            retained_screen_changed(&pipeline, 72, false, 1);
            retained_screen_changed(&pipeline, 72, true, 2);
            let mut delayed = sync(0, 2, Instant::now() - Duration::from_millis(1));
            // Stale metadata must be rejected before codec selection as well.
            // This connection only permits H.264.
            if let SourceEvent::VideoFrameTagged { codec, .. } = &mut delayed {
                *codec = crate::video_format::VideoCodec::Hevc;
            }
            retained_screen_changed(&pipeline, 72, false, 3);
            retained_screen_changed(&pipeline, 72, true, 4);
            // One IDR waited in source_rx and another in MediaCodec. Both arrive
            // in the measured FIFO after grant 4, followed by a relative-PTS IDR.
            source.send(delayed).unwrap();
            let late = crate::surface_frame_time(Instant::now(), 2_000_000_000, 1_000_000);
            source.send(sync(1_000_000, 3, late)).unwrap();
            source.send(sync(123, 4, Instant::now())).unwrap();
            read_idr(&mut car, 1, 4).await;
            retained_screen_changed(&pipeline, 72, false, 5);
            retained_screen_changed(&pipeline, 72, true, 6);
            source.send(sync(0, 5, crate::surface_frame_time(Instant::now(), 3_000_000_000, 0))).unwrap();
            read_idr(&mut car, 2, 5).await;
            assert_eq!(pipeline.lock().main_video_connection.as_ref().unwrap().id, 47);
        }).await.unwrap();
        pump.abort();
    }

    #[tokio::test]
    async fn external_source_reconnect_drops_old_pictures_even_with_the_same_touch_size() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let phone = tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut car, _) = listener.accept().await.unwrap();
        let (commands, rx) = mpsc::channel(2);
        let (source, video_rx) = crate::video_queue::channel();
        let pipeline = Arc::new(Mutex::new(crate::pipeline::Pipeline::new()));
        let mut sender = ScreenSender::new(phone.into_split().1,
            crate::screen::ScreenCipher::ChaCha([7; 32]), 64, 48, false);
        sender.attach_diagnostics(pipeline.clone(), 1);
        commands.send(crate::screen_session::ScreenCommand::Install(sender)).await.unwrap();
        let pump = tokio::spawn(video_pump(Arc::new(Notify::new()), Arc::new(Mutex::new(PumpStat::default())),
            true, pipeline.clone(), rx, video_rx, Some("bmw_id9".into()), 30, None, None));
        let ack = |epoch| SourceEvent::EncoderResolution { width: 64, height: 48, carwith: true, source_epoch: Some(epoch) };
        let sync = |tag| SourceEvent::h264(1000 + u64::from(tag), vec![0,0,1,0x67,0x42,0,0x1f,0,0,1,0x68,1,0,0,1,0x65,tag]);
        tokio::time::timeout(Duration::from_secs(2), async {
            while pipeline.lock().keyframe_trace.upgrade().is_none() {
                tokio::task::yield_now().await;
            }
            let first = pipeline.lock().invalidate_external_video();
            source.send(ack(first)).unwrap();
            source.send(sync(2)).unwrap();
            read_idr(&mut car, 0, 2).await;
            assert_eq!(pipeline.lock().screen_config_size, Some((64, 48)));

            source.send(sync(3)).unwrap();
            let next = pipeline.lock().invalidate_external_video();
            assert!(pipeline.lock().screen_config_size.is_none());
            source.send(SourceEvent::ResetVideoSource(next)).unwrap();
            source.send(ack(next)).unwrap();
            source.send(sync(4)).unwrap();
            read_idr(&mut car, 1, 4).await;
            assert_eq!(pipeline.lock().screen_config_size, Some((64, 48)));
        }).await.unwrap();
        pump.abort();
    }

    #[tokio::test]
    async fn backlog_recovery_writes_fresh_sync_on_the_same_encrypted_connection() {
        use crate::pipeline::VideoOutputMode;
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let phone = tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (mut car, _) = listener.accept().await.unwrap();
        let (commands, rx) = mpsc::channel(2);
        let (source, video_rx) = crate::video_queue::channel();
        let stats = Arc::new(Mutex::new(PumpStat::default()));
        let stop = Arc::new(Notify::new());
        let pipeline = Arc::new(Mutex::new(crate::pipeline::Pipeline::new()));
        let pump = tokio::spawn(video_pump(stop, stats, true, pipeline.clone(), rx, video_rx, None, 30, None, None));
        let mut sender = ScreenSender::new(
            phone.into_split().1, crate::screen::ScreenCipher::ChaCha([7; 32]), 1920, 720, false,
        );
        sender.attach_diagnostics(pipeline.clone(), 1);
        commands.send(crate::screen_session::ScreenCommand::Install(sender)).await.unwrap();
        tokio::task::yield_now().await;
        let sync = |stamp, origin, tag| SourceEvent::VideoFrameTagged {
            pts_us: stamp, codec: crate::video_format::VideoCodec::H264, origin,
            data: vec![0,0,1,0x67,0x42,0,0x1f,0,0,1,0x68,1,0,0,1,0x65,tag],
            projection_trace: 0, source_at: None,
        };
        async fn read_frame(socket: &mut tokio::net::TcpStream, nonce: u64) -> Vec<u8> {
            let mut header = [0;128];
            socket.read_exact(&mut header).await.unwrap();
            assert_eq!(header[4], 1, "configuration must precede the new GOP");
            let mut body = vec![0; u32::from_le_bytes(header[..4].try_into().unwrap()) as usize];
            socket.read_exact(&mut body).await.unwrap();
            socket.read_exact(&mut header).await.unwrap();
            assert_eq!(header[4], 0);
            body.resize(u32::from_le_bytes(header[..4].try_into().unwrap()) as usize, 0);
            socket.read_exact(&mut body).await.unwrap();
            crate::crypto::chacha_open(&[7;32], &crate::crypto::nonce64(nonce), &body, &header).unwrap()
        }
        tokio::time::timeout(Duration::from_secs(2), async {
            assert_eq!(pipeline.lock().video_output_mode, None);
            source.send(sync(1000, FrameOrigin::Live, 2)).unwrap();
            assert_eq!(read_frame(&mut car, 0).await, [0,0,0,2,0x65,2]);
            assert_eq!(pipeline.lock().video_output_mode, Some(VideoOutputMode::SelfDrawn));
            // Fill the FIFO without yielding, as if the video pump were writing a large frame.
            for n in 0..33 {
                source.send(SourceEvent::h264(2000+n, vec![0,0,1,0x41,3])).unwrap();
            }
            source.send(sync(3000, FrameOrigin::Cached, 4)).unwrap();
            source.send(sync(4000, FrameOrigin::Live, 5)).unwrap();
            assert_eq!(read_frame(&mut car, 1).await, [0,0,0,2,0x65,5]);
            let (paused, result) = tokio::sync::oneshot::channel();
            commands.send(crate::screen_session::ScreenCommand::Pause(paused)).await.unwrap();
            result.await.unwrap();
            assert_eq!(pipeline.lock().video_output_mode, None);
        }).await.unwrap();
        pump.abort();
    }

    #[tokio::test(start_paused = true)]
    async fn backlog_recovery_keeps_requesting_sync_after_multiple_dropped_windows() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let phone = tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
        let (_car, _) = listener.accept().await.unwrap();
        let (commands, rx) = mpsc::channel(2);
        let (source, video_rx) = crate::video_queue::channel();
        let stats = Arc::new(Mutex::new(PumpStat::default()));
        let pipeline = Arc::new(Mutex::new(crate::pipeline::Pipeline::new()));
        let mut sender = ScreenSender::new(phone.into_split().1,
            crate::screen::ScreenCipher::ChaCha([7; 32]), 1920, 720, false);
        sender.attach_diagnostics(pipeline.clone(), 8);
        commands.send(crate::screen_session::ScreenCommand::Install(sender)).await.unwrap();
        let pump = tokio::spawn(video_pump(Arc::new(Notify::new()), stats.clone(), true, pipeline.clone(),
            rx, video_rx, None, 30, None, None));
        tokio::task::yield_now().await;
        let trace = pipeline.lock().keyframe_trace.upgrade().expect("installed sender trace");

        for window in 0..3 {
            for n in 0..33 {
                source.send(SourceEvent::h264(window * 100 + n, vec![0, 0, 1, 0x41, 3])).unwrap();
            }
            tokio::task::yield_now().await;
            tokio::time::advance(Duration::from_secs(3)).await;
            tokio::task::yield_now().await;
        }
        assert!(trace.pending_with_reason("backlog_recovery") >= 3);
        assert_eq!(stats.lock().frames, 0, "incremental frames must not leave the pump before sync");
        pump.abort();
    }

    #[tokio::test]
    async fn negotiation_command_sender_drop_does_not_stop_video_or_keepalive() {
        for recovery in [false,true] {
            let listener=tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
            let phone=tokio::net::TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
            let (mut car,_)=listener.accept().await.unwrap();let (_,write)=phone.into_split();
            let (commands,rx)=mpsc::channel(2);let (source,video_rx)=crate::video_queue::channel();
            let stats=Arc::new(Mutex::new(PumpStat::default()));let stop=Arc::new(Notify::new());
            let pipeline=Arc::new(Mutex::new(crate::pipeline::Pipeline::new()));
            let pump=crate::callback_context::spawn(video_pump(stop.clone(),stats.clone(),recovery,pipeline,rx,video_rx,None,30,None,None));
            commands.send(crate::screen_session::ScreenCommand::Install(ScreenSender::new(
                write,crate::screen::ScreenCipher::ChaCha([7;32]),1920,720,false,
            ))).await.unwrap();
            // Exactly the default production lifecycle: negotiate returns, its local
            // ScreenSession drops, and no experimental recovery dispatcher retains it.
            drop(commands);tokio::task::yield_now().await;
            let access_unit=vec![0,0,0,1,0x67,0x42,0,0x1f,0,0,0,1,0x68,1,0,0,0,1,0x65,2];
            source.send(SourceEvent::h264(2000, access_unit)).unwrap();
            source.send(SourceEvent::h264(3000, vec![0,0,0,1,0x41,3])).unwrap();
            let mut frames=0;let mut config=false;let mut keepalive=false;
            tokio::time::timeout(Duration::from_secs(3),async {
                while frames<2 || !keepalive {
                    let mut header=[0u8;128];car.read_exact(&mut header).await.unwrap();
                    let len=u32::from_le_bytes(header[..4].try_into().unwrap()) as usize;
                    let mut body=vec![0u8;len];car.read_exact(&mut body).await.unwrap();
                    match header[4] {
                        1=>{config=true;},
                        0=>{
                            assert!(config);
                            let plain=crate::crypto::chacha_open(&[7;32],&crate::crypto::nonce64(frames),&body,&header).unwrap();
                            assert_eq!(plain,if frames==0 {vec![0,0,0,2,0x65,2]} else {vec![0,0,0,2,0x41,3]});
                            frames+=1;
                        },
                        2=>{keepalive=true;},
                        op=>panic!("unexpected video opcode {op}"),
                    }
                }
            }).await.unwrap();
            assert_eq!(stats.lock().frames,2);assert_eq!(stats.lock().source_units,2);
            assert!(!pump.is_finished());
            stop.notify_waiters();drop(source);
            tokio::time::timeout(Duration::from_secs(1),pump).await.unwrap().unwrap();
            let mut eof=[0];assert_eq!(car.read(&mut eof).await.unwrap(),0);
        }
    }
}

#[derive(Default)]
struct EngineTasks(Vec<tokio::task::JoinHandle<()>>);

struct AudioPumpThread {
    cancel: tokio::sync::oneshot::Sender<()>,
    done: tokio::sync::oneshot::Receiver<()>,
}

impl AudioPumpThread {
    const STOP_BUDGET_MS: u64 = 500;

    async fn start(shutdown: Arc<crate::shutdown::EngineShutdown>,
        pump: impl std::future::Future<Output = ()> + Send + 'static) -> std::io::Result<Self> {
        let (cancel, cancelled) = tokio::sync::oneshot::channel();
        let (complete, done) = tokio::sync::oneshot::channel();
        let (started, ready) = tokio::sync::oneshot::channel();
        let pump = crate::callback_context::inherit(async move {
            // This future runs only on cockpit-audio, never on a shared Tokio worker.
            let prioritized = crate::audio_pacing::elevate_audio_thread_priority("cockpit-audio").is_some();
            emit_log(&format!("AUDIO-THREAD: dedicated pump tid={} priorityGranted={prioritized}", crate::audio_pacing::thread_id()));
            tokio::select! { biased; _ = cancelled => {}, _ = pump => {} }
        });
        let audio_guard = shutdown.track_audio_thread();
        std::thread::Builder::new().name("cockpit-audio".into()).spawn(move || {
            let audio_guard = audio_guard;
            match tokio::runtime::Builder::new_current_thread().enable_all().build() {
                Ok(runtime) => {
                    if started.send(Ok(())).is_ok() {
                        runtime.block_on(pump);
                    } else {
                        drop(pump);
                    }
                }
                Err(error) => {
                    drop(pump);
                    let _ = started.send(Err(error));
                }
            }
            drop(audio_guard);
            let _ = complete.send(());
        })?;
        ready.await.map_err(|_| std::io::Error::other("audio thread exited during startup"))??;
        Ok(Self { cancel, done })
    }

    async fn stop(self) {
        drop(self.cancel);
        if tokio::time::timeout(Duration::from_millis(Self::STOP_BUDGET_MS), self.done).await.is_err() {
            emit_log("SESSION-CLOSE: audio thread stop timed out; continuing control cleanup");
        }
    }
}

#[cfg(test)]
#[tokio::test]
async fn a_blocked_audio_thread_cannot_block_session_teardown() {
    let (cancel, stopped) = tokio::sync::oneshot::channel();
    let (_complete, done) = tokio::sync::oneshot::channel();
    let pump = AudioPumpThread { cancel, done };

    tokio::time::timeout(Duration::from_secs(1), pump.stop()).await
        .expect("session cleanup must continue even when the audio thread never signals completion");
    assert!(stopped.await.is_err());
}

#[cfg(test)]
#[tokio::test]
async fn audio_pump_thread_owns_its_timer_and_stops_before_returning() {
    let (started, ready) = tokio::sync::oneshot::channel();
    let (stopped, done) = tokio::sync::oneshot::channel::<()>();
    let caller = std::thread::current().id();
    let pump = AudioPumpThread::start(Arc::new(crate::shutdown::EngineShutdown::new()), async move {
        let _stopped_on_drop = stopped;
        let first = std::thread::current().id();
        tokio::time::sleep(Duration::from_millis(1)).await;
        let _ = started.send((first, std::thread::current().id()));
        std::future::pending::<()>().await;
    }).await.unwrap();
    let (before, after) = ready.await.unwrap();
    assert_ne!(caller, before);
    assert_eq!(before, after);
    pump.stop().await;
    assert!(done.await.is_err());
}

#[cfg(test)]
#[tokio::test]
async fn forced_engine_abort_keeps_completion_pending_until_audio_thread_exits() {
    let shutdown = Arc::new(crate::shutdown::EngineShutdown::new());
    let guard = crate::shutdown::CompletionGuard(shutdown.clone());
    let audio_shutdown = shutdown.clone();
    let (blocking, blocked) = tokio::sync::oneshot::channel();
    let (release, wait) = std::sync::mpsc::channel();
    let engine = tokio::spawn(async move {
        let _guard = guard;
        let _pump = AudioPumpThread::start(audio_shutdown, async move {
            let _ = blocking.send(());
            wait.recv_timeout(Duration::from_secs(2)).unwrap();
        }).await.unwrap();
        std::future::pending::<()>().await;
    });
    blocked.await.unwrap();
    engine.abort();
    assert!(engine.await.unwrap_err().is_cancelled());
    let premature = shutdown.wait_done(Duration::ZERO);
    release.send(()).unwrap();
    assert!(!premature, "the old audio thread can still own its sockets");
    assert!(shutdown.wait_done(Duration::from_secs(1)));
}

impl EngineTasks {
    const SHUTDOWN_BUDGET_MS: u64 = 250;

    fn spawn(&mut self, future: impl std::future::Future<Output = ()> + Send + 'static) {
        self.0.push(crate::callback_context::spawn(future));
    }
    async fn shutdown(&mut self) {
        for task in &self.0 { task.abort(); }
        let tasks = std::mem::take(&mut self.0);
        let _ = tokio::time::timeout(Duration::from_millis(Self::SHUTDOWN_BUDGET_MS), async {
            for task in tasks { let _ = task.await; }
        }).await;
    }
}
impl Drop for EngineTasks {
    fn drop(&mut self) { for task in &self.0 { task.abort(); } }
}

// ---------------------------------------------------------------- 音频重采样

/// 判断一段 PCM16LE 是否有实际信号（忽略采集链路的底噪/全 0 静音）。
fn mixed_duck_hold(previous: u32, navigation: &VecDeque<i16>, frames: usize, voice_active: bool) -> u32 {
    if voice_active || navigation.iter().take(frames * 2).any(|&sample| sample != 0) {
        40
    } else {
        previous.saturating_sub(1)
    }
}

fn pcm_has_signal(raw: &[u8]) -> bool {
    raw.chunks_exact(2).any(|c| {
        let s = i16::from_le_bytes([c[0], c[1]]);
        s == i16::MIN || s.unsigned_abs() > 300
    })
}

// Keep VR replies separate from navigation TTS: ending either source must not
// erase the other's queued audio. A normal VR STOP closes input, then drains.
#[derive(Default)]
struct VoicePcm {
    format:Option<(u32,u8)>,
    remain:PcmToStereo,
    mix:VecDeque<i16>,
    hold_deadline:Option<tokio::time::Instant>,
    discarded_reply:bool,
}
impl VoicePcm {
    fn init(&mut self,rate:u32,channels:u8) {
        self.format=if (4000..=96000).contains(&rate) && (1..=2).contains(&channels) {Some((rate,channels))} else {None};
        self.remain.clear(); self.mix.clear();
        self.hold_deadline=None;
        self.discarded_reply=false;
    }
    fn stop(&mut self) {self.format=None; self.remain.clear();}
    fn discard_reply(&mut self) {
        self.stop();
        self.mix.clear();
        self.hold_deadline = None;
        self.discarded_reply = true;
    }
    fn update_hold(&mut self, now: tokio::time::Instant, held: bool) {
        // Check expiry even on the tick that restores ownership.
        if self.hold_deadline.is_some_and(|deadline| now >= deadline) {
            self.discard_reply();
            crate::emit_log("VOICE-AUDIO: pending assistant reply expired waiting for main audio");
        } else if !held {
            self.hold_deadline = None;
        } else if !self.mix.is_empty() {
            self.hold_deadline.get_or_insert(now + Duration::from_secs(5));
        }
    }
    fn queue_limit(&self, mix_rate: u32, holding: bool) -> usize {
        let regular = mix_rate as usize; // Half a second of stereo.
        // Let an assistant reply collect during shared microphone cleanup. Keep
        // the larger bound while the backlog drains after media is restored.
        if holding || self.mix.len() > regular { 10 * regular } else { regular }
    }
    fn push(&mut self,rate:u32,channels:u8,data:&[u8],mix_rate:u32,holding:bool)->Option<usize> {
        if self.format!=Some((rate,channels)) {return None;}
        let limit = self.queue_limit(mix_rate, holding);
        self.remain.push(data,rate,channels,mix_rate,&mut self.mix);
        Some(trim_mixed_pcm(&mut self.mix, limit))
    }
}

fn tts_mixed_limit(mix_rate: u32, bmw_prompt_teardown: bool, fallback_handoff: bool, queued_len: usize) -> usize {
    let regular = mix_rate as usize; // Half a second of interleaved stereo.
    // Match BMW's 2 s independent-nav opening buffer during fallback handoff and while draining.
    if bmw_prompt_teardown && (fallback_handoff || queued_len > regular) {
        4 * regular
    } else {
        regular
    }
}

// Queues are interleaved stereo. Retire whole frames and report frames, not samples.
fn trim_mixed_pcm(queue: &mut VecDeque<i16>, sample_limit: usize) -> usize {
    let overflow = (queue.len() / 2).saturating_sub(sample_limit / 2);
    if overflow != 0 { queue.drain(..overflow * 2); }
    overflow
}

fn mix_audio_sample(media:i16,tts:i16,voice:i16,gain:f32)->i16 {
    crate::audio_out::mix_media_sample(media, i32::from(tts) + i32::from(voice), gain)
}

#[cfg(test)]
mod voice_mix_tests {
    use super::*;
    #[test]
    fn silent_navigation_decays_ducking_without_cutting_quiet_speech_or_recovery() {
        let mut navigation = VecDeque::from(vec![0; SPF * 4]);
        navigation[SPF * 4 - 1] = -1;
        assert_eq!(mixed_duck_hold(0, &navigation, SPF, false), 0);
        assert_eq!(mixed_duck_hold(0, &navigation, SPF * 2, false), 40);
        assert_eq!(mixed_duck_hold(0, &navigation, SPF, true), 40);
        let mut hold = 40;
        for _ in 0..200 { hold = mixed_duck_hold(hold, &navigation, SPF, false); }
        assert_eq!(hold, 0);
        assert_eq!(navigation.len(), SPF * 4);
    }

    #[test]
    fn bmw_navigation_fallback_preserves_two_second_opening_and_returns_to_half_second_after_drain() {
        let regular = 48_000usize;
        assert_eq!(tts_mixed_limit(48_000, false, true, 0), regular);
        assert_eq!(tts_mixed_limit(48_000, true, true, 0), 4 * regular);
        assert_eq!(tts_mixed_limit(48_000, true, false, regular + 2), 4 * regular);
        assert_eq!(tts_mixed_limit(48_000, true, false, regular), regular);
    }

    #[test]
    fn mixed_queue_overflow_retires_only_the_oldest_whole_frames() {
        let mut queue = VecDeque::from([-1, 1, -2, 2, -3, 3]);
        assert_eq!(trim_mixed_pcm(&mut queue, 6), 0);
        queue.extend([-4, 4, -5, 5]);
        assert_eq!(trim_mixed_pcm(&mut queue, 6), 2);
        assert_eq!(queue, [-3, 3, -4, 4, -5, 5]);
    }
    #[test]
    fn carlife_44100_media_clock_and_waveform_are_independent_of_packet_size() {
        let raw: Vec<_> = (0..44_100).flat_map(|i| {
            let left = (i % 12000) as i16;
            [left, -left].into_iter().flat_map(i16::to_le_bytes)
        }).collect();
        let convert = |chunk: usize| {
            let mut state = PcmToStereo::default();
            let mut output = VecDeque::new();
            for part in raw.chunks(chunk) {
                state.push(part, 44_100, 2, 48_000, &mut output);
            }
            output
        };
        let whole = convert(raw.len());
        let packets = convert(1024 * 4);
        assert_eq!(packets.len(), whole.len());
        assert!((47_999..=48_000).contains(&(whole.len() / 2)));
        assert!(packets == whole);
    }

    #[test]
    fn voice_end_preserves_tail_and_new_init_cannot_replay_old_reply() {
        let mut voice=VoicePcm::default();
        let pcm=1500i16.to_le_bytes().repeat(160);
        assert_eq!(voice.push(16000,1,&pcm,48000,false), None);
        voice.init(16000,1);
        assert_eq!(voice.push(16000,1,&pcm,48000,false), Some(0));
        let queued=voice.mix.len(); assert!(queued>0);
        voice.stop();
        assert_eq!(voice.mix.len(),queued);
        assert_eq!(voice.push(16000,1,&pcm,48000,false), None);
        assert_eq!(mix_audio_sample(0,0,take_or_zero(&mut voice.mix),0.25),1500);
        voice.init(4000,1);
        assert_eq!(voice.push(4000,1,&pcm,48000,false), Some(0));
        assert!(voice.mix.len()>queued);
        voice.init(48000,2);
        assert!(voice.mix.is_empty());
        assert_eq!(voice.push(16000,1,&pcm,48000,false), None);
        assert_eq!(voice.push(48000,2,&[1;500000],48000,false), Some(101_000));
        assert_eq!(voice.mix.len(),TARGET_RATE as usize);
    }
    #[test]
    fn held_reply_expires_even_when_audio_ownership_returns_on_the_deadline() {
        let mut voice = VoicePcm::default();
        let pcm = 1500i16.to_le_bytes().repeat(160);
        let start = tokio::time::Instant::now();
        voice.init(16000, 1);
        assert_eq!(voice.push(16000, 1, &pcm, 48000, true), Some(0));
        voice.update_hold(start, true);
        voice.update_hold(start + Duration::from_secs(4), true);
        assert!(!voice.mix.is_empty());
        voice.update_hold(start + Duration::from_secs(5), false);
        assert!(voice.mix.is_empty());
        assert_eq!(voice.push(16000, 1, &pcm, 48000, false), None);
        voice.init(16000, 1);
        assert_eq!(voice.push(16000, 1, &pcm, 48000, false), Some(0));
    }
    #[test]
    fn independent_voice_is_audible_with_silent_media_and_saturates_with_tts() {
        assert_eq!(mix_audio_sample(0,0,1500,0.25),1500);
        assert_eq!(mix_audio_sample(1000,1000,1500,0.25),2750);
        assert_eq!(mix_audio_sample(32767,32767,32767,1.0),32767);
        assert_eq!(mix_audio_sample(-32768,-32768,-32768,1.0),-32768);
    }
}

fn take_or_zero(q: &mut VecDeque<i16>) -> i16 {
    q.pop_front().unwrap_or(0)
}

// ---------------------------------------------------------------- 统计

#[derive(Default)]
pub(crate) struct PumpStat {
    source_units: u64,
    frames: u64,
    bytes: u64,
}

fn publish_audio_flags(stats: &Mutex<AudioPumpStat>, publish: impl FnOnce(bool, bool)) {
    // JNI may wait for the UI or a GC. Never hold the mixer's lock across it.
    let (playing, ducking) = { let a = stats.lock(); (a.playing, a.ducking) };
    publish(playing, ducking);
}

#[derive(Default)]
struct AudioPumpStat {
    payload_bytes: u64,
    packets: u64,
    signal_packets: u64,
    playing: bool,
    ducking: bool,
}








/// CarLife（HU 侧）向引擎上报的事件（2026-11-03 从 archive 分支取回，供 CarWith 模式使用）。
#[derive(Debug, Clone)]
pub enum CarLifeEvent {
    GoToDesktop,
    MediaInfo(String),
    Navigation(Option<crate::carlife::navigation::NavigationUpdate>),
    NavigationReplay(crate::carwith_source::NavigationReplay),
    NavigationReset,
    NavigationAudioReset,
    SourceReset { cache_cleared: Option<Arc<Notify>> },
    VideoTransportRetired,
    /// Replay for a new screen transport without resetting active audio/navigation.
    VideoReplay,
    EncoderFrameRate(u32),
    Handshake,
    VideoFrame { pts_us: u64, data: Vec<u8> },
    VideoFrameTagged { pts_us:u64, data:Vec<u8>, codec:crate::video_format::VideoCodec },
    AudioInit { tts: bool, rate: u32, channels: u8 },
    VoiceAudioInit { rate:u32, channels:u8, generation:Option<u64> },
    VoiceAudioData { rate:u32, channels:u8, data:Vec<u8> },
    VoiceAudioStop,
    AudioStop { tts: bool },
    AudioData { tts: bool, rate: u32, channels: u8, data: Vec<u8>, received_at: std::time::Instant, media_lane: Option<MediaArrival> },
    MediaTransportState { lane: u64, active: bool },
    /// 手机在 VIDEO_ENCODER_INIT_DONE 里回报的实际编码分辨率。
    EncoderResolution { width: u32, height: u32 },
    ClientLeft { video: bool },
}

#[derive(Clone, Copy, Debug)]
pub struct MediaArrival {
    pub lane: u64,
    pub at: std::time::Instant,
}

fn fresh_audio_claim(
    first: (PlaybackIntent, std::time::Instant),
    pending: &mut mpsc::Receiver<(PlaybackIntent, std::time::Instant)>,
    generation: &std::sync::atomic::AtomicU64,
) -> Option<(PlaybackIntent, std::time::Instant)> {
    let mut latest_play: Option<(u64, std::time::Instant)> = None;
    let mut media_init = None;
    for (intent, at) in std::iter::once(first).chain(std::iter::from_fn(|| pending.try_recv().ok())) {
        if at.elapsed() >= Duration::from_secs(2) {
            emit_log(&format!("AUDIO-RESOURCE: claim {intent:?} expired before dispatch"));
            continue;
        }
        match intent {
            PlaybackIntent::MediaInit => media_init = Some((intent, at)),
            PlaybackIntent::Play(epoch) => {
                let play = (epoch, at);
                latest_play = Some(latest_play.map_or(play, |old| old.max(play)));
            }
        }
    }
    if let Some((epoch, at)) = latest_play {
        let play = PlaybackIntent::Play(epoch);
        if play.is_current(generation) { return Some((play, at)); }
        emit_log(&format!("AUDIO-RESOURCE: dropped superseded queued {play:?}"));
    }
    media_init
}

#[cfg(test)]
mod audio_intent_tests {
    use super::*;
    use crate::{bplist::Value, modes::Modes};

    #[test]
    fn id9_local_boundary_survives_resume_but_not_sender_replacement() {
        let input = crate::aux_audio::Input::default();
        let setup = std::time::Instant::now();
        let pause = setup + Duration::from_millis(1);
        let resume = pause + Duration::from_millis(1);
        input.observe_phone_playback(false, pause);
        let cut = input.playback_boundary(pause).unwrap();
        input.observe_phone_playback(true, resume);

        assert!(!is_current_media_boundary(&input, cut, pause, None, false, None));
        assert!(is_current_media_boundary(&input, cut, pause, Some(setup), false, None));
        assert!(!is_current_media_boundary(&input, cut, pause, Some(setup), false, Some(pause)));
        assert!(!is_current_media_boundary(&input, cut, pause, Some(resume), false, None));
        assert!(is_current_media_boundary(&input, cut, pause, Some(resume), true, None));
        assert!(!is_current_media_boundary(&input, cut, pause, Some(resume), true, Some(pause)));
    }

    fn receiver_take() -> Value {
        Value::dict(vec![("type", Value::str("changeModes")), ("params", Value::dict(vec![
            ("resources", Value::array(vec![Value::dict(vec![
                ("resourceID", Value::int(2)), ("transferType", Value::int(1)),
                ("transferPriority", Value::int(500)), ("takeConstraint", Value::int(100)),
                ("borrowConstraint", Value::int(100)),
            ])])),
        ]))])
    }

    #[test]
    fn queued_card_play_before_retake_cannot_promote_media_init() {
        let (tx, mut rx) = mpsc::channel(4);
        let generation = Default::default();
        let mut modes = Modes::initial();
        modes.response(&receiver_take(), &generation).unwrap();
        let card = (PlaybackIntent::play(&generation), std::time::Instant::now());
        modes.response(&receiver_take(), &generation).unwrap();
        tx.try_send((PlaybackIntent::MediaInit, std::time::Instant::now())).unwrap();
        assert_eq!(fresh_audio_claim(card, &mut rx, &generation).map(|(intent, _)| intent), Some(PlaybackIntent::MediaInit));
        assert!(modes.audio_claim(false).is_none());
        assert_eq!(fresh_audio_claim(card, &mut rx, &generation), None);
    }

    #[test]
    fn card_play_after_retake_survives_coalescing_and_can_claim() {
        let (tx, mut rx) = mpsc::channel(4);
        let generation = Default::default();
        let mut modes = Modes::initial();
        modes.response(&receiver_take(), &generation).unwrap();
        let old = PlaybackIntent::play(&generation);
        modes.response(&receiver_take(), &generation).unwrap();
        let card = PlaybackIntent::play(&generation);
        for intent in [card, old] { tx.try_send((intent, std::time::Instant::now())).unwrap(); }
        let first = (PlaybackIntent::MediaInit, std::time::Instant::now());
        assert_eq!(fresh_audio_claim(first, &mut rx, &generation).map(|(intent, _)| intent), Some(card));
        let (epoch, claim) = modes.audio_claim(true).unwrap();
        assert!(modes.commit_audio_claim(epoch, &claim));
        assert!(modes.audio_owned());
    }

    #[test]
    fn expired_user_action_cannot_promote_a_fresh_automatic_start() {
        let (tx, mut rx) = mpsc::channel(4);
        let generation = Default::default();
        let expired = (PlaybackIntent::play(&generation), std::time::Instant::now() - Duration::from_secs(3));
        tx.try_send((PlaybackIntent::MediaInit, std::time::Instant::now())).unwrap();
        assert_eq!(fresh_audio_claim(expired, &mut rx, &generation).map(|(intent, _)| intent), Some(PlaybackIntent::MediaInit));
        assert_eq!(fresh_audio_claim(expired, &mut rx, &generation), None);
    }
}

#[cfg(test)]
mod main_audio_command_tests {
    use super::*;
    #[test]
    fn stats_callback_never_blocks_the_mixer() {
        let stats = Mutex::new(AudioPumpStat { playing: true, ..Default::default() });
        publish_audio_flags(&stats, |playing, ducking| {
            assert!(playing && !ducking);
            stats.try_lock().expect("audio pump must be able to mix during the JNI callback").ducking = true;
        });
        assert!(stats.lock().ducking);
    }
    use tokio::net::UdpSocket;
    #[cfg(target_os = "android")]
    mod media_pacing {
        use super::*;
        use tokio::net::{TcpListener, TcpStream};

        async fn tcp_pair() -> (TcpStream, TcpStream) {
            let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
            let client = TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
            (client, listener.accept().await.unwrap().0)
        }

        async fn step_mixer(ticks: usize) {
            for _ in 0..ticks {
                // Drive virtual mixer time independently of the phone's asynchronous AAC codec.
                std::thread::sleep(Duration::from_millis(2));
                tokio::time::advance(Duration::from_millis(7)).await;
                tokio::task::yield_now().await;
            }
        }

        async fn exercise(buffered: bool, overflow: bool) {
            let encoder = crate::aac::AacEncoder::at_rate(48000).unwrap();
            let input = Arc::new(crate::aux_audio::Input::default());
            let (_data_peer, _udp_peer);
            let mut playback_started = None;
            let sender = if buffered {
                let (data, peer) = tcp_pair().await;
                _data_peer = peer;
                let (control, channel, peer) = crate::audio_out::control_pair(48000).await;
                input.buffered_owner.set(channel.buffered_ownership.subscribe()).unwrap();
                playback_started = Some(tokio::spawn(crate::audio_out::accept_start(peer)));
                AudioOut::new_buffered_aac(data, [7;32], encoder, control, 1_000_000)
            } else {
                let peer = UdpSocket::bind("127.0.0.1:0").await.unwrap();
                let socket = UdpSocket::bind("127.0.0.1:0").await.unwrap();
                socket.connect(peer.local_addr().unwrap()).await.unwrap();
                _udp_peer = peer;
                AudioOut::new_aac(socket, None, [7;32], encoder)
            };
            let stats = Arc::new(Mutex::new(AudioPumpStat::default()));
            let (ready, rx) = tokio::sync::oneshot::channel();
            let (events, audio) = mpsc::unbounded_channel();
            let (_commands, commands) = mpsc::unbounded_channel();
            let (claims, _) = mpsc::channel(4);
            assert!(ready.send(sender).is_ok());
            let worker = crate::callback_context::spawn(audio_pump(Arc::default(), stats.clone(),
                claims, rx, audio, commands, input, test_pipeline()));
            step_mixer(32).await;
            assert!(stats.lock().packets > 0, "AAC transport must be live before injecting the stall");
            if let Some(started) = playback_started { started.await.unwrap(); }

            let mut data = 900i16.to_le_bytes().repeat(4800 * 2); // 100 ms of music
            if overflow {
                // 600 ms total. Only the oldest 100 ms should be evicted.
                data.resize((4800 + 19200) * 4, 0);
                data.extend(1200i16.to_le_bytes().repeat(4800 * 2));
            }
            events.send(SourceEvent::AudioData { capture_nanos: None, media_lane: None, received_at: std::time::Instant::now(),
                tts: false, rate: 48000, channels: 2, data }).unwrap();
            for _ in 0..32 {
                if stats.lock().playing { break; }
                tokio::task::yield_now().await;
            }
            assert!(stats.lock().playing, "PCM must be queued before advancing the clock");
            tokio::time::advance(Duration::from_millis(if overflow { 650 } else { 120 })).await;
            tokio::task::yield_now().await;
            if overflow {
                step_mixer(50).await; // within the retained 400 ms of silence
                assert_eq!(stats.lock().signal_packets, 0, "expired head must be trimmed");
                step_mixer(25).await;
            } else {
                step_mixer(15).await;
            }
            if buffered {
                assert!(stats.lock().signal_packets > 0, "buffered audio retains queued music after a late tick");
            } else {
                assert_eq!(stats.lock().signal_packets, 0, "realtime music older than the recovery deadline must be retired");
            }
            worker.abort();
            let _ = worker.await;
        }

        #[tokio::test(start_paused = true)]
        async fn type102_stall_beyond_recovery_deadline() { exercise(false, false).await; }
        #[tokio::test(start_paused = true)]
        async fn type103_short_stall() { exercise(true, false).await; }
        #[tokio::test(start_paused = true)]
        async fn type102_long_backlog() { exercise(false, true).await; }
        #[tokio::test(start_paused = true)]
        async fn type103_long_backlog() { exercise(true, true).await; }

        #[tokio::test(start_paused = true)]
        async fn buffered_setup_inherits_delayed_pre_setup_media() {
            let (data, _data_peer) = tcp_pair().await;
            let (control, channel, peer) = crate::audio_out::control_pair(48000).await;
            let input = Arc::new(crate::aux_audio::Input::default());
            input.buffered_owner.set(channel.buffered_ownership.subscribe()).unwrap();
            let playback_started = tokio::spawn(crate::audio_out::accept_start(peer));
            let encoder = crate::aac::AacEncoder::at_rate(48000).unwrap();
            let sender = AudioOut::new_buffered_aac(data, [7; 32], encoder, control, 1_000_000);
            let stats = Arc::new(Mutex::new(AudioPumpStat::default()));
            let (ready, rx) = tokio::sync::oneshot::channel();
            let (events, audio) = mpsc::unbounded_channel();
            let (_commands, cmd) = mpsc::unbounded_channel();
            let (claims, mut claimed) = mpsc::channel(4);
            let worker = tokio::spawn(audio_pump(Arc::default(), stats.clone(), claims, rx, audio, cmd,
                input, test_pipeline()));
            let expired = std::time::Instant::now() - Duration::from_millis(180);
            events.send(SourceEvent::AudioData { capture_nanos: None, media_lane: None, received_at: expired, tts: false,
                rate: 48000, channels: 2, data: 900i16.to_le_bytes().repeat(4800 * 2) }).unwrap();
            events.send(SourceEvent::AudioInit { tts: false, rate: 48000, channels: 2 }).unwrap();
            assert!(matches!(claimed.recv().await, Some((PlaybackIntent::MediaInit, _))));
            assert!(ready.send(sender).is_ok());

            step_mixer(32).await;
            tokio::time::timeout(Duration::from_secs(2), playback_started).await.unwrap().unwrap();
            assert!(stats.lock().signal_packets > 0, "buffered setup must inherit pre-SETUP media");
            worker.abort();
            let _ = worker.await;
        }

        #[tokio::test(start_paused = true)]
        async fn id9_first_buffered_setup_applies_a_cut_before_delayed_event_delivery() {
            exercise_id9_first_buffered_cut(false).await;
            exercise_id9_first_buffered_cut(true).await;
        }

        async fn exercise_id9_first_buffered_cut(after_install: bool) {
            let (data, _data_peer) = tcp_pair().await;
            let (control, channel, peer) = crate::audio_out::control_pair_with_player_flush_policy(48_000, true).await;
            let input = Arc::new(crate::aux_audio::Input::default());
            input.buffered_owner.set(channel.buffered_ownership.subscribe()).unwrap();
            let playback_started = tokio::spawn(crate::audio_out::accept_start(peer));
            let encoder = crate::aac::AacEncoder::at_rate(48_000).unwrap();
            let mut sender = AudioOut::new_buffered_aac(data, [7; 32], encoder, control, 1_000_000);
            let stats = Arc::new(Mutex::new(AudioPumpStat::default()));
            let (ready, rx) = tokio::sync::oneshot::channel();
            let (events, audio) = mpsc::unbounded_channel();
            let (_commands, cmd) = mpsc::unbounded_channel();
            let (claims, mut claimed) = mpsc::channel(4);
            let pipeline = test_pipeline();
            let worker = tokio::spawn(audio_pump(Arc::default(), stats.clone(), claims, rx, audio, cmd,
                input.clone(), pipeline.clone()));
            let pcm = |value: i16| SourceEvent::AudioData { tts: false, rate: 48_000, channels: 2,
                data: value.to_le_bytes().repeat(4_800 * 2), received_at: std::time::Instant::now(),
                capture_nanos: None, media_lane: None };
            events.send(pcm(900)).unwrap();
            events.send(SourceEvent::AudioInit { tts: false, rate: 48_000, channels: 2 }).unwrap();
            assert!(matches!(claimed.recv().await, Some((PlaybackIntent::MediaInit, _))));
            let setup = std::time::Instant::now();
            let before_install = (!after_install).then(|| {
                let at = setup - Duration::from_nanos(1);
                (at, input.playback_boundary(at).unwrap())
            });
            sender.observe_main_stream(channel.trace_id(), 12, 0, setup,
                &channel.buffered_ownership, None);
            assert!(ready.send(sender).is_ok());
            let (at, cut) = if let Some(cut) = before_install {
                cut
            } else {
                // Don't advance the send clock until the sender has inherited the queue.
                while pipeline.lock().main_audio_feedback.is_none() { tokio::task::yield_now().await; }
                let at = std::time::Instant::now();
                (at, input.playback_boundary(at).unwrap())
            };

            // Leave the queued cut marker behind SETUP and the first ticks.
            step_mixer(32).await;
            assert!(stats.lock().packets > 0, "the initial stream must send continuity frames");
            assert_eq!(stats.lock().signal_packets, 0, "pre-cut PCM must not enter the first RTP");
            events.send(SourceEvent::MediaBoundary { generation: cut, at }).unwrap();
            events.send(pcm(1300)).unwrap();
            step_mixer(32).await;
            assert!(stats.lock().signal_packets > 0, "fresh track PCM must reach the same stream");
            tokio::time::timeout(Duration::from_secs(2), playback_started).await.unwrap().unwrap();
            worker.abort();
            let _ = worker.await;
        }

        #[tokio::test]
        async fn type103_failure_is_invalidated_by_acknowledged_pause() {
            let (data, _data_peer) = tcp_pair().await;
            let (control, channel, control_peer) = crate::audio_out::control_pair(48000).await;
            drop(control_peer);
            let encoder = crate::aac::AacEncoder::at_rate(48000).unwrap();
            let mut sender = AudioOut::new_buffered_aac(data, [7; 32], encoder, control, 1_000_000);
            sender.observe_main_stream(channel.trace_id(), 21, 0, std::time::Instant::now(),
                &channel.buffered_ownership, None);
            let input = Arc::new(crate::aux_audio::Input::default());
            let mut failures = input.buffered_failed.subscribe();
            let (ready, rx) = tokio::sync::oneshot::channel();
            let (_events, audio) = mpsc::unbounded_channel();
            let (commands, command_rx) = mpsc::unbounded_channel();
            let (claims, _) = mpsc::channel(4);
            assert!(ready.send(sender).is_ok());
            let worker = tokio::spawn(audio_pump(Arc::default(), Arc::default(),
                claims, rx, audio, command_rx, input, test_pipeline()));

            let failed = *tokio::time::timeout(Duration::from_secs(2), failures.wait_for(Option::is_some))
                .await.expect("control failure must retire the sender").unwrap();
            assert_eq!(failed.unwrap().stream_id, 21);

            let (reply, abandoned) = tokio::sync::oneshot::channel();
            drop(abandoned);
            commands.send(MainCommand::Pause { reply, hold_mixed_voice: false }).unwrap();
            assert!(tokio::time::timeout(Duration::from_millis(30), failures.changed()).await.is_err());

            let (reply, done) = tokio::sync::oneshot::channel();
            commands.send(MainCommand::Pause { reply, hold_mixed_voice: false }).unwrap();
            assert!(tokio::time::timeout(Duration::from_secs(1), done).await.unwrap().unwrap().is_none());
            assert!(failures.borrow().is_none());
            worker.abort();
        }
    }
    fn test_pipeline() -> Arc<Mutex<crate::pipeline::Pipeline>> {
        Arc::new(Mutex::new(crate::pipeline::Pipeline::new()))
    }
    #[tokio::test]
    async fn realtime_replacement_rejects_stale_or_foreign_stream_before_dropping_old_sender() {
        use std::sync::atomic::AtomicU64;
        async fn realtime(rtsp: u64, stream: i64) -> (AudioOut, UdpSocket, std::net::SocketAddr) {
            let peer = UdpSocket::bind("127.0.0.1:0").await.unwrap();
            let tx = UdpSocket::bind("127.0.0.1:0").await.unwrap();
            let local = tx.local_addr().unwrap();
            tx.connect(peer.local_addr().unwrap()).await.unwrap();
            let mut out = AudioOut::new(tx, None, [0; 32], 102);
            out.observe_main_stream(rtsp, stream, 0, std::time::Instant::now(), &Default::default(), None);
            (out, peer, local)
        }
        let (stop, stats) = (Arc::new(Notify::new()), Arc::new(Mutex::new(AudioPumpStat::default())));
        let (claims, _) = mpsc::channel(4);
        let (ready, rx) = tokio::sync::oneshot::channel();
        let (_events, audio) = mpsc::unbounded_channel();
        let (commands, command_rx) = mpsc::unbounded_channel();
        let pipeline = test_pipeline();
        let playback = Arc::new(crate::aux_audio::Input::default());
        let worker = crate::callback_context::spawn(audio_pump(stop, stats, claims, rx, audio, command_rx,
            playback.clone(), pipeline.clone()));
        let (first, _first_peer, old_local) = realtime(4, 21).await;
        assert!(ready.send(first).is_ok());
        let timeout = Duration::from_secs(1);
        tokio::time::timeout(timeout, async {
            while pipeline.lock().main_audio_stream_type != Some(102) { tokio::task::yield_now().await; }
        }).await.unwrap();
        let resource_generation = Arc::new(AtomicU64::new(2));
        let modes = Arc::new(Mutex::new(crate::modes::Modes::initial()));
        let shutdown = Arc::new(crate::shutdown::EngineShutdown::new());
        for (rtsp, generation, expected) in [(4, 1, false), (5, 2, false), (4, 2, true)] {
            let (output, _peer, _local) = realtime(rtsp, 22).await;
            let (reply, installed) = tokio::sync::oneshot::channel();
            commands.send(MainCommand::ReplaceRealtime {
                output, grant: crate::aux_audio::MainAudioGrant {
                    modes: modes.clone(), generation: resource_generation.clone(), expected: generation,
                    media_epoch: modes.lock().media_rebuild_epoch().unwrap(), shutdown: shutdown.clone(),
                }, replacement: RealtimeReplacement::Legacy, reply,
            }).unwrap();
            assert_eq!(tokio::time::timeout(timeout, installed).await.unwrap().is_ok(), expected);
            assert_eq!(UdpSocket::bind(old_local).await.is_ok(), expected);
        }
        let target = pipeline.lock().main_audio_feedback.as_ref().unwrap().target;
        let grant = crate::aux_audio::MainAudioGrant {
            modes: modes.clone(), generation: resource_generation, expected: 2,
            media_epoch: modes.lock().media_rebuild_epoch().unwrap(), shutdown,
        };
        for target in [crate::audio_diagnostics::ClockTarget { stream_id: 21, ..target }, target] {
            let (reply, retired) = tokio::sync::oneshot::channel();
            commands.send(MainCommand::RetireRejectedRealtime { target, grant: grant.clone(), reply }).unwrap();
            assert_eq!(tokio::time::timeout(timeout, retired).await.unwrap().is_ok(), target.stream_id == 22);
        }
        assert_eq!(pipeline.lock().rejected_audio_recovery.unwrap().retired, target);
        assert!(!pipeline.lock().audio_ready);
        pipeline.lock().rejected_audio_recovery.as_mut().unwrap().cleanup_stream = Some(23);
        let previous = playback.playing_generation().unwrap();
        let late_play = std::time::Instant::now();
        playback.media_stopped();
        playback.retry_rejected_media_on_playback_at(late_play);
        assert!(playback.playing_generation().is_none());
        playback.observe_phone_playback(true, std::time::Instant::now());
        let fresh = playback.playing_generation().unwrap();
        for (generation, expected) in [(previous, false), (fresh, true)] {
            let (output, _new_peer, _) = realtime(4, 23).await;
            let (reply, installed) = tokio::sync::oneshot::channel();
            commands.send(MainCommand::ReplaceRealtime { output, grant: grant.clone(),
                replacement: RealtimeReplacement::Retired { target, generation }, reply }).unwrap();
            assert_eq!(tokio::time::timeout(timeout, installed).await.unwrap().is_ok(), expected);
        }
        assert!(pipeline.lock().audio_ready);
        assert!(pipeline.lock().rejected_audio_recovery.is_none());
        worker.abort();
        let _ = worker.await;
    }

    async fn output() -> (AudioOut,UdpSocket,std::net::SocketAddr) {
        let rx=UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let tx=UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let local=tx.local_addr().unwrap();tx.connect(rx.local_addr().unwrap()).await.unwrap();
        (AudioOut::new(tx,None,[7;32],100),rx,local)
    }
    #[tokio::test]
    async fn pause_ack_releases_media_socket_and_install_resumes_with_fallback_audio() {
        let(stop,stats)=(Arc::new(Notify::new()),Arc::new(Mutex::new(AudioPumpStat::default())));
        let(claims,_)=mpsc::channel(4);let(ready,rx)=tokio::sync::oneshot::channel();
        let(events,audio)=mpsc::unbounded_channel();let(commands,command_rx)=mpsc::unbounded_channel();
        let pipeline = test_pipeline();
        let worker=crate::callback_context::spawn(audio_pump(stop,stats,claims,rx,audio,command_rx,Arc::new(crate::aux_audio::Input::default()),pipeline.clone()));
        let(first,peer,local)=output().await;assert!(ready.send(first).is_ok());
        let mut packet=[0;4096];tokio::time::timeout(Duration::from_secs(1),peer.recv(&mut packet)).await.unwrap().unwrap();
        assert_eq!(pipeline.lock().activation_snapshot("SCREEN_SETUP").unwrap().main_audio_stream_type, Some(100));
        events.send(SourceEvent::AudioData{ capture_nanos: None, media_lane: None,received_at:std::time::Instant::now(),tts:false,rate:48000,channels:2,data:10000i16.to_le_bytes().repeat(12000)}).unwrap();
        let(ack,done)=tokio::sync::oneshot::channel();
        commands.send(MainCommand::Pause { reply: ack, hold_mixed_voice: false }).unwrap();
        let outgoing = tokio::time::timeout(Duration::from_millis(250), done).await.unwrap().unwrap();
        assert!(outgoing.is_some(), "the pause owner must receive the old sender");
        drop(outgoing);
        let rebound=UdpSocket::bind(local).await;assert!(rebound.is_ok(),"pause acknowledgment must follow physical sender drop");
        assert_eq!(pipeline.lock().activation_snapshot("SCREEN_SETUP").unwrap().main_audio_stream_type, None);
        let(next,peer,_)=output().await;commands.send(MainCommand::Install(Some(next))).unwrap();
        events.send(SourceEvent::AuxFallback{kind:crate::aux_setup::Kind::Speech,samples:vec![2000;7040]}).unwrap();
        let mut heard=false;
        for _ in 0..20 {
            let n=tokio::time::timeout(Duration::from_secs(1),peer.recv(&mut packet)).await.unwrap().unwrap();
            let nonce=u64::from_le_bytes(packet[n-8..n].try_into().unwrap());
            let pcm=crate::crypto::chacha_open(&[7;32],&crate::crypto::nonce64(nonce),&packet[12..n-8],&packet[4..12]).unwrap();
            if pcm.chunks_exact(2).any(|p|i16::from_be_bytes([p[0],p[1]])!=0) {
                assert!(pcm.chunks_exact(2).all(|p|i16::from_be_bytes([p[0],p[1]])==2000),"old queued media must not survive Pause");
                heard=true;break;
            }
        }
        assert!(heard,"independent stream fallback must enter the main mix once");
        assert_eq!(pipeline.lock().activation_snapshot("SCREEN_SETUP").unwrap().main_audio_stream_type, Some(100));
        worker.abort();let _=worker.await;
    }
    #[tokio::test]
    async fn buffered_session_mixer_rejects_pcm_captured_before_regain_even_if_delivered_after() {
        let owner = crate::buffered_ownership::BufferedOwnership::default();
        owner.publish(true);
        let before_take = std::time::Instant::now() - Duration::from_millis(5);
        owner.publish(false);
        owner.publish(true);
        let input = Arc::new(crate::aux_audio::Input::default());
        assert!(input.buffered_owner.set(owner.subscribe()).is_ok());
        let (ready, rx) = tokio::sync::oneshot::channel();
        let (events, audio) = mpsc::unbounded_channel();
        let (_commands, cmd) = mpsc::unbounded_channel();
        let (claims, _) = mpsc::channel(4);
        let task = crate::callback_context::spawn(audio_pump(Arc::default(), Arc::default(), claims, rx, audio, cmd, input, test_pipeline()));
        let (out, peer, _) = output().await;
        assert!(ready.send(out).is_ok());
        let mut packet = [0;4096];
        tokio::time::timeout(Duration::from_secs(1),peer.recv(&mut packet)).await.unwrap().unwrap();
        for (received_at, sample) in [(before_take, -901i16), (std::time::Instant::now(), 300i16)] {
            events.send(SourceEvent::AudioData { capture_nanos: None, media_lane: None, tts:false, rate:48000, channels:2, received_at,
                data:sample.to_le_bytes().repeat(4096) }).unwrap();
        }
        tokio::time::timeout(Duration::from_secs(1), async {
            loop {
                let n = peer.recv(&mut packet).await.unwrap();
                let nonce = u64::from_le_bytes(packet[n-8..n].try_into().unwrap());
                let pcm = crate::crypto::chacha_open(&[7;32], &crate::crypto::nonce64(nonce),
                    &packet[12..n-8], &packet[4..12]).unwrap();
                let samples = pcm.chunks_exact(2).map(|s| i16::from_be_bytes([s[0],s[1]]));
                assert!(samples.clone().all(|s| s == 0 || s == 300), "stale music reached the replacement stream");
                if samples.into_iter().any(|s| s == 300) { break; }
            }
        }).await.expect("fresh playback must reach the receiver");
        task.abort();
        let _ = task.await;
    }

    #[tokio::test]
    async fn native_realtime_mixer_retires_queued_and_delayed_pcm_on_take_and_return() {
        use std::sync::atomic::AtomicBool;
        use std::time::Instant;

        for kind in [100, 102] {
            for queued in [true, false] {
                let peer = UdpSocket::bind("127.0.0.1:0").await.unwrap();
                let socket = UdpSocket::bind("127.0.0.1:0").await.unwrap();
                socket.connect(peer.local_addr().unwrap()).await.unwrap();
                let owner = crate::buffered_ownership::BufferedOwnership::default();
                let gate = Arc::new(AtomicBool::new(false));
                owner.publish_with_gate(&gate, true);
                let mut out = AudioOut::new(socket, None, [7; 32], kind);
                out.set_ownership(gate.clone());
                out.observe_main_stream(23, 70, 0, Instant::now(), &owner, None);
                if kind == 102 { out.echo_pcm_through_aac_worker(&owner); }
                let input = Arc::new(crate::aux_audio::Input::default());
                let (ready, rx) = tokio::sync::oneshot::channel();
                let (events, audio) = mpsc::unbounded_channel();
                let (_commands, cmd) = mpsc::unbounded_channel();
                let (claims, _claimed) = mpsc::channel(4);
                assert!(ready.send(out).is_ok());
                let task = crate::callback_context::spawn(audio_pump(Arc::default(), Arc::default(),
                    claims, rx, audio, cmd, input, test_pipeline()));
                let enqueue = |sample: i16, count, received_at| {
                    events.send(SourceEvent::AudioData { capture_nanos: None, media_lane: None, tts: false, rate: 48000, channels: 2,
                        received_at, data: sample.to_le_bytes().repeat(count) }).unwrap();
                };
                let mut wire = [0; 8192];
                let decode = |packet: &[u8]| {
                    let n = packet.len();
                    let nonce = u64::from_le_bytes(packet[n - 8..].try_into().unwrap());
                    let payload = crate::crypto::chacha_open(&[7; 32], &crate::crypto::nonce64(nonce),
                        &packet[12..n - 8], &packet[4..12]).unwrap();
                    payload.chunks_exact(2).map(|s| i16::from_be_bytes([s[0], s[1]])).collect::<Vec<_>>()
                };

                // Receive a packet from the real mixer before changing ownership. The
                // large first block leaves less than half a second queued in the mixer.
                let initial = if queued { -901 } else { 0 };
                let before = Instant::now();
                enqueue(initial, 40_000, before);
                tokio::time::timeout(Duration::from_secs(1), async {
                    loop {
                        let n = peer.recv(&mut wire).await.unwrap();
                        if decode(&wire[..n]).contains(&initial) { break; }
                    }
                }).await.expect("the pre-handover stream must reach the receiver");
                while peer.try_recv(&mut wire).is_ok() {}
                owner.publish_with_gate(&gate, false);
                owner.publish_with_gate(&gate, true);
                if !queued { enqueue(-902, 4096, before); }
                enqueue(300, 4096, Instant::now());

                tokio::time::timeout(Duration::from_secs(1), async {
                    loop {
                        let n = peer.recv(&mut wire).await.unwrap();
                        let samples = decode(&wire[..n]);
                        assert!(samples.iter().all(|&s| matches!(s, 0 | 300)),
                            "stale media reached type {kind} after handover (queued={queued})");
                        if samples.contains(&300) { break; }
                    }
                }).await.expect("fresh playback must resume");
                task.abort();
                let _ = task.await;
            }
        }
    }

    #[tokio::test]
    async fn realtime_mixer_drops_expired_media_before_resampling() {
        use std::sync::atomic::AtomicBool;
        use std::time::Instant;

        for kind in [100, 102] {
            let peer = UdpSocket::bind("127.0.0.1:0").await.unwrap();
            let socket = UdpSocket::bind("127.0.0.1:0").await.unwrap();
            socket.connect(peer.local_addr().unwrap()).await.unwrap();
            let owner = crate::buffered_ownership::BufferedOwnership::default();
            let gate = Arc::new(AtomicBool::new(false));
            owner.publish_with_gate(&gate, true);
            let mut out = AudioOut::new(socket, None, [7; 32], kind);
            out.set_ownership(gate);
            out.observe_main_stream(23, 70, 0, Instant::now(), &owner, None);
            if kind == 102 { out.echo_pcm_through_aac_worker(&owner); }
            let (ready, rx) = tokio::sync::oneshot::channel();
            let (events, audio) = mpsc::unbounded_channel();
            let (_commands, cmd) = mpsc::unbounded_channel();
            let (claims, _claimed) = mpsc::channel(4);
            assert!(ready.send(out).is_ok());
            let task = crate::callback_context::spawn(audio_pump(Arc::default(), Arc::default(),
                claims, rx, audio, cmd, Arc::default(), test_pipeline()));
            let enqueue = |sample: i16, tts, rate, received_at| {
                events.send(SourceEvent::AudioData { capture_nanos: None, media_lane: None, tts, rate, channels: 2,
                    received_at, data: sample.to_le_bytes().repeat(8192) }).unwrap();
            };
            let delayed_at = Instant::now();
            let mut wire = [0; 8192];
            tokio::time::timeout(Duration::from_secs(1), peer.recv(&mut wire)).await.unwrap().unwrap();
            let max_ingress_age = if kind == 102 {
                crate::audio_pacing::AAC_MEDIA_INGRESS_MAX_AGE
            } else {
                crate::audio_pacing::REALTIME_MEDIA_INGRESS_MAX_AGE
            };
            tokio::time::sleep(max_ingress_age + Duration::from_millis(20)).await;

            // The mixer is still ticking normally. Only the source events waited,
            // so a catch-up at the RTP scheduler cannot discard these old blocks.
            for _ in 0..3 { enqueue(-4000, false, 44_100, delayed_at); }
            events.send(SourceEvent::AudioInit { tts: true, rate: 48_000, channels: 2 }).unwrap();
            enqueue(100, true, 48_000, delayed_at);
            for minimum in [100, 200] {
                if minimum == 200 { enqueue(1000, false, 48_000, Instant::now()); }
                let heard = tokio::time::timeout(Duration::from_secs(1), async {
                    loop {
                        let n = peer.recv(&mut wire).await.unwrap();
                        let nonce = u64::from_le_bytes(wire[n - 8..n].try_into().unwrap());
                        let pcm = crate::crypto::chacha_open(&[7; 32], &crate::crypto::nonce64(nonce),
                            &wire[12..n - 8], &wire[4..12]).unwrap();
                        let mut peak = 0;
                        for pair in pcm.chunks_exact(2) {
                            let sample = i16::from_be_bytes([pair[0], pair[1]]);
                            assert!(sample >= 0, "expired media reached type {kind}: {sample}");
                            peak = peak.max(sample);
                        }
                        if peak >= minimum { return; }
                    }
                }).await;
                assert!(heard.is_ok(), "expected sample level {minimum} in type {kind}");
            }
            task.abort();
            let _ = task.await;
        }
    }

    #[tokio::test(start_paused = true)]
    async fn realtime_ingress_splices_fade_after_the_queued_pcm_and_after_each_loss() {
        use std::time::Instant;

        let (sender, peer, _) = output().await;
        let (ready, rx) = tokio::sync::oneshot::channel();
        let (events, audio) = mpsc::unbounded_channel();
        let (_commands, cmd) = mpsc::unbounded_channel();
        let (claims, _claimed) = mpsc::channel(4);
        let input = Arc::new(crate::aux_audio::Input::default());
        assert!(ready.send(sender).is_ok());
        let task = tokio::spawn(audio_pump(Arc::default(), Arc::default(),
            claims, rx, audio, cmd, input.clone(), test_pipeline()));
        let mut wire = [0; 8192];
        peer.recv(&mut wire).await.unwrap();

        let first_splice = SPF * 8 + 40;
        let second_splice = first_splice + 90;
        let fresh = Instant::now();
        let expired = fresh - (crate::audio_pacing::REALTIME_MEDIA_INGRESS_MAX_AGE + Duration::from_millis(20));
        for (sample, frames, received_at) in [(2000i16, first_splice, fresh), (-4000, 2, expired),
            (6000, 90, fresh), (-4000, 2, expired), (-4000, 2, expired), (9000, SPF * 2, fresh)] {
            events.send(SourceEvent::AudioData { tts: false, rate: 48_000, channels: 2,
                data: sample.to_le_bytes().repeat(frames * 2), capture_nanos: None, media_lane: None, received_at }).unwrap();
        }
        events.send(SourceEvent::AudioInit { tts: false, rate: 48_000, channels: 2 }).unwrap();
        events.send(SourceEvent::AudioInit { tts: true, rate: 48_000, channels: 2 }).unwrap();
        for _ in 0..32 {
            if input.navigation_source_epoch().is_some() { break; }
            tokio::task::yield_now().await;
        }
        assert!(input.navigation_source_epoch().is_some());

        let mut frames = Vec::new();
        for _ in 0..10 {
            let n = peer.recv(&mut wire).await.unwrap();
            let nonce = u64::from_le_bytes(wire[n - 8..n].try_into().unwrap());
            let pcm = crate::crypto::chacha_open(&[7; 32], &crate::crypto::nonce64(nonce),
                &wire[12..n - 8], &wire[4..12]).unwrap();
            frames.extend(pcm.chunks_exact(4).map(|frame| i16::from_be_bytes([frame[0], frame[1]])));
        }
        assert!(frames[..first_splice].iter().all(|&sample| sample == 2000));
        assert_eq!(frames[first_splice], 0);
        assert!((0..6000).contains(&frames[first_splice + 60]));
        assert_eq!(frames[second_splice], 0);
        assert_eq!(frames[second_splice + 120], 4500);
        assert_eq!(frames[second_splice + 240], 9000);
        task.abort();
        let _ = task.await;
    }

    #[tokio::test(start_paused = true)]
    async fn realtime_ingress_expiry_preserves_stereo_frame_boundaries() {
        use std::time::Instant;

        for (before_expiry, after_expiry) in [(&[11i16][..], &[][..]), (&[][..], &[12i16][..])] {
            let (sender, peer, _) = output().await;
            let (ready, rx) = tokio::sync::oneshot::channel();
            let (events, audio) = mpsc::unbounded_channel();
            let (_commands, cmd) = mpsc::unbounded_channel();
            let (claims, _claimed) = mpsc::channel(4);
            assert!(ready.send(sender).is_ok());
            let task = tokio::spawn(audio_pump(Arc::default(), Arc::default(),
                claims, rx, audio, cmd, Arc::default(), test_pipeline()));
            let mut wire = [0; 8192];
            tokio::time::timeout(Duration::from_secs(1), peer.recv(&mut wire)).await.unwrap().unwrap();
            let now = Instant::now();
            let send = |samples: &[i16], received_at| {
                events.send(SourceEvent::AudioData { capture_nanos: None, media_lane: None, tts: false, rate: 48000, channels: 2,
                    received_at, data: samples.iter().flat_map(|sample| sample.to_le_bytes()).collect() }).unwrap();
            };
            send(before_expiry, now);
            send(&[12], now - (crate::audio_pacing::REALTIME_MEDIA_INGRESS_MAX_AGE + Duration::from_millis(20)));
            let mut fresh = after_expiry.to_vec();
            fresh.extend([700, -1300].repeat(SPF * 2));
            send(&fresh, now);

            let mut heard = false;
            for _ in 0..5 {
                let n = tokio::time::timeout(Duration::from_secs(1), peer.recv(&mut wire)).await.unwrap().unwrap();
                let nonce = u64::from_le_bytes(wire[n - 8..n].try_into().unwrap());
                let pcm = crate::crypto::chacha_open(&[7; 32], &crate::crypto::nonce64(nonce),
                    &wire[12..n - 8], &wire[4..12]).unwrap();
                for frame in pcm.chunks_exact(4) {
                    let left = i16::from_be_bytes([frame[0], frame[1]]);
                    let right = i16::from_be_bytes([frame[2], frame[3]]);
                    assert!(left >= 0 && right <= 0, "wrong stereo alignment: ({left}, {right})");
                    heard |= (left, right) == (700, -1300);
                }
            }
            assert!(heard, "fresh aligned stereo must reach the receiver at its original level");
            task.abort();
            let _ = task.await;
        }
    }

    #[tokio::test(start_paused = true)]
    async fn realtime_setup_keeps_a_fresh_fragment_and_never_replays_a_stale_one() {
        use std::time::Instant;

        for stale_fragment in [true, false] {
            let (sender, peer, _) = output().await;
            let (ready, rx) = tokio::sync::oneshot::channel();
            let (events, audio) = mpsc::unbounded_channel();
            let (_commands, cmd) = mpsc::unbounded_channel();
            let (claims, _claimed) = mpsc::channel(4);
            let input = Arc::new(crate::aux_audio::Input::default());
            let task = tokio::spawn(audio_pump(Arc::default(), Arc::default(),
                claims, rx, audio, cmd, input.clone(), test_pipeline()));
            let send = |samples: &[i16], received_at| {
                events.send(SourceEvent::AudioData { capture_nanos: None, media_lane: None, tts: false, rate: 48000, channels: 2,
                    received_at, data: samples.iter().flat_map(|sample| sample.to_le_bytes()).collect() }).unwrap();
            };
            let now = Instant::now();
            let expired = now - (crate::audio_pacing::REALTIME_MEDIA_INGRESS_MAX_AGE + Duration::from_millis(20));
            if stale_fragment {
                send(&[1700], expired);
            } else {
                send(&[-4000, -4000], expired);
                events.send(SourceEvent::AudioStop { tts: false }).unwrap();
                events.send(SourceEvent::AudioInit { tts: false, rate: 48000, channels: 2 }).unwrap();
                send(&[1700], now);
            }
            // The navigation INIT marks the end of these pre-SETUP events in the mixer.
            events.send(SourceEvent::AudioInit { tts: true, rate: 48000, channels: 2 }).unwrap();
            for _ in 0..32 {
                if input.navigation_source_epoch().is_some() { break; }
                tokio::task::yield_now().await;
            }
            assert!(input.navigation_source_epoch().is_some());
            assert!(ready.send(sender).is_ok());
            let mut wire = [0; 8192];
            tokio::time::timeout(Duration::from_secs(1), peer.recv(&mut wire)).await.unwrap().unwrap();
            let mut remaining = vec![-2100];
            remaining.extend([700, -1300].repeat(SPF * 2));
            send(&remaining, Instant::now());

            let mut frames = Vec::new();
            for _ in 0..5 {
                let n = tokio::time::timeout(Duration::from_secs(1), peer.recv(&mut wire)).await.unwrap().unwrap();
                let nonce = u64::from_le_bytes(wire[n - 8..n].try_into().unwrap());
                let pcm = crate::crypto::chacha_open(&[7; 32], &crate::crypto::nonce64(nonce),
                    &wire[12..n - 8], &wire[4..12]).unwrap();
                frames.extend(pcm.chunks_exact(4).filter_map(|frame| {
                    let sample = (i16::from_be_bytes([frame[0], frame[1]]), i16::from_be_bytes([frame[2], frame[3]]));
                    (sample != (0, 0)).then_some(sample)
                }));
            }
            if stale_fragment {
                // The stale frame is gone and the first four good frames round to
                // silence during the splice ramp. The 5 ms curve keeps both channels.
                assert_eq!(frames.len(), SPF * 2 - 4);
                assert_eq!(frames[0], (0, -1));
                assert_eq!(frames[120 - 4], (350, -650));
                assert!(frames[240 - 4..].iter().all(|&frame| frame == (700, -1300)));
            } else {
                assert_eq!(frames.len(), SPF * 2 + 1);
                assert_eq!(frames[0], (1700, -2100));
                assert!(frames[1..].iter().all(|&frame| frame == (700, -1300)));
            }
            task.abort();
            let _ = task.await;
        }
    }

    #[tokio::test(start_paused = true)]
    async fn realtime_setup_inherits_only_fresh_pre_setup_media() {
        use std::time::Instant;

        let (sender, peer, _) = output().await;
        let (ready, rx) = tokio::sync::oneshot::channel();
        let (events, audio) = mpsc::unbounded_channel();
        let (_commands, cmd) = mpsc::unbounded_channel();
        let (claims, mut claimed) = mpsc::channel(4);
        let task = tokio::spawn(audio_pump(Arc::default(), Arc::default(),
            claims, rx, audio, cmd, Arc::default(), test_pipeline()));
        // Keep virtual time on the first mixer tick until SETUP is ready.
        tokio::task::yield_now().await;
        let fresh = Instant::now();
        let expired = fresh - (crate::audio_pacing::REALTIME_MEDIA_INGRESS_MAX_AGE + Duration::from_millis(20));
        events.send(SourceEvent::AudioInit { tts: true, rate: 48000, channels: 2 }).unwrap();
        for (sample, tts, received_at) in [(-4000i16, false, expired), (1000, false, fresh),
            (-4000, false, expired), (100, true, expired)] {
            events.send(SourceEvent::AudioData { capture_nanos: None, media_lane: None, tts, rate: 48000, channels: 2,
                received_at, data: sample.to_le_bytes().repeat(SPF * 2 * 4) }).unwrap();
        }
        events.send(SourceEvent::AudioInit { tts: false, rate: 48000, channels: 2 }).unwrap();
        assert!(matches!(claimed.recv().await, Some((PlaybackIntent::MediaInit, _))));
        assert!(ready.send(sender).is_ok());

        let mut wire = [0; 8192];
        let mut last_timestamp = None;
        let mut heard_fresh = false;
        let mut heard_navigation = false;
        for _ in 0..10 {
            let n = tokio::time::timeout(Duration::from_secs(1), peer.recv(&mut wire)).await.unwrap().unwrap();
            let timestamp = u32::from_be_bytes(wire[4..8].try_into().unwrap());
            if let Some(last) = last_timestamp {
                assert_eq!(timestamp, u32::wrapping_add(last, SPF as u32));
            }
            last_timestamp = Some(timestamp);
            let nonce = u64::from_le_bytes(wire[n - 8..n].try_into().unwrap());
            let pcm = crate::crypto::chacha_open(&[7; 32], &crate::crypto::nonce64(nonce),
                &wire[12..n - 8], &wire[4..12]).unwrap();
            for pair in pcm.chunks_exact(2) {
                let sample = i16::from_be_bytes([pair[0], pair[1]]);
                assert!(sample >= 0, "expired pre-SETUP media reached type100: {sample}");
                heard_fresh |= sample > 100;
                heard_navigation |= sample == 100;
            }
        }
        assert!(heard_fresh, "fresh pre-SETUP media must still reach the receiver");
        assert!(heard_navigation, "pre-SETUP navigation must keep its original level");
        task.abort();
        let _ = task.await;
    }

    #[tokio::test(start_paused = true)]
    async fn mixed_navigation_zero_fill_preserves_first_sound_and_releases_music() {
        let (sender, peer, _) = output().await;
        let (ready, rx) = tokio::sync::oneshot::channel();
        let (events, audio) = mpsc::unbounded_channel();
        let (_commands, cmd) = mpsc::unbounded_channel();
        let (claims, mut claimed) = mpsc::channel(4);
        let stats: Arc<Mutex<AudioPumpStat>> = Arc::default();
        let task = tokio::spawn(audio_pump(Arc::default(), stats.clone(), claims, rx, audio, cmd,
            Arc::default(), test_pipeline()));
        assert!(ready.send(sender).is_ok());
        let mut packet = [0; 4096];
        peer.recv(&mut packet).await.unwrap();

        events.send(SourceEvent::AudioInit { tts: true, rate: 48_000, channels: 2 }).unwrap();
        for (value, ticks) in [(0i16, 2), (1, 1), (0, 45)] {
            events.send(SourceEvent::AudioData { tts: true, rate: 48_000, channels: 2,
                data: value.to_le_bytes().repeat(SPF * 2 * ticks), capture_nanos: None, media_lane: None,
                received_at: std::time::Instant::now() }).unwrap();
        }
        events.send(SourceEvent::AudioInit { tts: false, rate: 48_000, channels: 2 }).unwrap();
        claimed.recv().await.unwrap();
        for tick in 0..48 {
            tokio::time::advance(crate::audio_pacing::period(48_000)).await;
            let n = peer.recv(&mut packet).await.unwrap();
            let nonce = u64::from_le_bytes(packet[n-8..n].try_into().unwrap());
            let pcm = crate::crypto::chacha_open(&[7; 32], &crate::crypto::nonce64(nonce),
                &packet[12..n-8], &packet[4..12]).unwrap();
            assert_eq!(i16::from_be_bytes([pcm[0], pcm[1]]), if tick == 2 { 1 } else { 0 });
            assert_eq!(stats.lock().ducking, (2..42).contains(&tick), "tick {tick}");
        }
        task.abort();
        let _ = task.await;
    }

    #[tokio::test(start_paused = true)]
    async fn mixed_navigation_drains_completed_utterances_in_order() {
        let (sender, peer, _) = output().await;
        let (ready, rx) = tokio::sync::oneshot::channel();
        let (events, audio) = mpsc::unbounded_channel();
        let (_commands, cmd) = mpsc::unbounded_channel();
        let (claims, mut claimed) = mpsc::channel(4);
        let task = tokio::spawn(audio_pump(Arc::default(), Arc::default(), claims, rx, audio, cmd,
            Arc::default(), test_pipeline()));
        assert!(ready.send(sender).is_ok());
        let mut packet = [0; 4096];
        peer.recv(&mut packet).await.unwrap();

        let pcm = |value: i16| SourceEvent::AudioData { tts: true, rate: 48_000, channels: 2,
            data: value.to_le_bytes().repeat(SPF * 2), capture_nanos: None, media_lane: None, received_at: std::time::Instant::now() };
        events.send(SourceEvent::AudioInit { tts: true, rate: 48_000, channels: 2 }).unwrap();
        events.send(pcm(9000)).unwrap();
        events.send(SourceEvent::ResetNavigationAudio).unwrap();
        for sample in [1234i16, 2345] {
            events.send(SourceEvent::AudioInit { tts: true, rate: 48_000, channels: 2 }).unwrap();
            events.send(pcm(sample)).unwrap();
            events.send(SourceEvent::AudioStop { tts: true }).unwrap();
            events.send(pcm(-1000)).unwrap(); // Late PCM after STOP must stay silent.
        }
        // The media claim confirms the pump consumed both STOPs before the next tick.
        events.send(SourceEvent::AudioInit { tts: false, rate: 48_000, channels: 2 }).unwrap();
        claimed.recv().await.unwrap();
        for expected in [1234i16, 2345, 0] {
            tokio::time::advance(crate::audio_pacing::period(48_000)).await;
            let n = peer.recv(&mut packet).await.unwrap();
            let nonce = u64::from_le_bytes(packet[n-8..n].try_into().unwrap());
            let pcm = crate::crypto::chacha_open(&[7; 32], &crate::crypto::nonce64(nonce),
                &packet[12..n-8], &packet[4..12]).unwrap();
            assert_eq!(pcm.len(), SPF * 4);
            assert!(pcm.chunks_exact(2).all(|value| value == expected.to_be_bytes()),
                "expected a full RTP packet of {expected}, got first sample {}", i16::from_be_bytes([pcm[0], pcm[1]]));
        }
        task.abort();
        let _ = task.await;
    }

    #[tokio::test]
    async fn navigation_and_speech_mix_at_both_negotiated_pcm_rates() {
        for mix_rate in [44100,48000] {
            let peer=UdpSocket::bind("127.0.0.1:0").await.unwrap();
            let socket=UdpSocket::bind("127.0.0.1:0").await.unwrap();
            socket.connect(peer.local_addr().unwrap()).await.unwrap();
            let (ready,rx)=tokio::sync::oneshot::channel();
            let (events,audio)=mpsc::unbounded_channel();
            let (_commands,cmd)=mpsc::unbounded_channel();
            let (claims,_)=mpsc::channel(4);
            let task=crate::callback_context::spawn(audio_pump(Arc::new(Notify::new()),
                Arc::new(Mutex::new(AudioPumpStat::default())),claims,rx,audio,cmd,Arc::default(),test_pipeline()));
            assert!(ready.send(AudioOut::new_pcm(socket,None,[7;32],mix_rate)).is_ok());
            let mut packet=[0;4096];
            tokio::time::timeout(Duration::from_secs(1),peer.recv(&mut packet)).await.unwrap().unwrap();
            // Left-only stereo navigation and mono speech should produce different L/R sums.
            let nav:Vec<_>=[1000i16,0].into_iter().flat_map(i16::to_le_bytes).collect();
            events.send(SourceEvent::AudioInit{tts:true,rate:24000,channels:2}).unwrap();
            events.send(SourceEvent::AudioData{ capture_nanos: None, media_lane: None,received_at:std::time::Instant::now(),tts:true,rate:24000,channels:2,data:nav.repeat(4800)}).unwrap();
            events.send(SourceEvent::VoiceAudioInit{rate:16000,channels:1, generation:None}).unwrap();
            events.send(SourceEvent::VoiceAudioData{rate:16000,channels:1,data:2000i16.to_le_bytes().repeat(3200)}).unwrap();
            tokio::time::timeout(Duration::from_secs(1),async {
                loop {
                    let n=peer.recv(&mut packet).await.unwrap();
                    let nonce=u64::from_le_bytes(packet[n-8..n].try_into().unwrap());
                    let pcm=crate::crypto::chacha_open(&[7;32],&crate::crypto::nonce64(nonce),&packet[12..n-8],&packet[4..12]).unwrap();
                    if pcm.chunks_exact(4).all(|frame| frame==[0x0b,0xb8,0x07,0xd0]) { break; }
                }
            }).await.expect("both navigation and speech must reach stereo media RTP");
            task.abort(); let _=task.await;
        }
    }

    #[tokio::test(start_paused = true)]
    async fn realtime_pcm_skip_preserves_mixed_navigation_and_speech_samples() {
        for navigation in [true, false] {
            let (sender, peer, _) = output().await;
            let (ready, rx) = tokio::sync::oneshot::channel();
            let (events, audio) = mpsc::unbounded_channel();
            let (_commands, cmd) = mpsc::unbounded_channel();
            let (claims, mut claimed) = mpsc::channel(4);
            let task = tokio::spawn(audio_pump(Arc::default(), Arc::default(), claims, rx, audio, cmd,
                Arc::default(), test_pipeline()));
            assert!(ready.send(sender).is_ok());
            let mut packet = [0; 4096];
            peer.recv(&mut packet).await.unwrap();
            let initial_ts = u32::from_be_bytes(packet[4..8].try_into().unwrap());

            let input: Vec<_> = (1000i16..1240).flat_map(i16::to_le_bytes).collect();
            let mut expected = VecDeque::new();
            let mut reference = PcmToStereo::default();
            reference.push(&input, 16_000, 1, 48_000, &mut expected);
            let init = if navigation { SourceEvent::AudioInit { tts: true, rate: 16_000, channels: 1 } }
                else { SourceEvent::VoiceAudioInit { rate: 16_000, channels: 1, generation:None} };
            let pcm = |data: &[u8]| if navigation {
                SourceEvent::AudioData { tts: true, rate: 16_000, channels: 1, data: data.to_vec(),
                    capture_nanos: None, media_lane: None, received_at: std::time::Instant::now() }
            } else {
                SourceEvent::VoiceAudioData { rate: 16_000, channels: 1, data: data.to_vec() }
            };
            events.send(init).unwrap();
            // 118 mono samples yield one RTP block and leave an interpolation
            // endpoint in the resampler for the next source packet.
            let split = 118 * size_of::<i16>();
            events.send(pcm(&input[..split])).unwrap();
            let slot = crate::audio_pacing::period(48_000);
            for (index, delay) in [Duration::from_millis(50), slot].into_iter().enumerate() {
                if index == 1 { events.send(pcm(&input[split..])).unwrap(); }
                // Synchronize with intake without adding anything to the media queue.
                events.send(SourceEvent::AudioInit { tts: false, rate: 48_000, channels: 2 }).unwrap();
                claimed.recv().await.unwrap();
                tokio::time::advance(delay).await;
                let n = peer.recv(&mut packet).await.unwrap();
                let ts = u32::from_be_bytes(packet[4..8].try_into().unwrap());
                if index == 0 {
                    assert_ne!(packet[1] & 0x80, 0, "missed slots must still produce an RTP gap");
                    assert!(ts.wrapping_sub(initial_ts) > SPF as u32);
                }
                let nonce = u64::from_le_bytes(packet[n-8..n].try_into().unwrap());
                let pcm = crate::crypto::chacha_open(&[7; 32], &crate::crypto::nonce64(nonce),
                    &packet[12..n-8], &packet[4..12]).unwrap();
                let samples: Vec<_> = pcm.chunks_exact(2).map(|bytes| i16::from_be_bytes([bytes[0], bytes[1]])).collect();
                assert_eq!(samples.len(), SPF * 2);
                for (offset, (actual, wanted)) in samples.into_iter().zip(expected.drain(..SPF * 2)).enumerate() {
                    assert_eq!(actual, wanted, "navigation={navigation}, block={index}, sample={offset}");
                }
            }
            task.abort();
            let _ = task.await;
        }
    }

    #[tokio::test(start_paused = true)]
    async fn realtime_pcm_skip_fades_media_without_fading_mixed_navigation() {
        let (sender, peer, _) = output().await;
        let (ready, rx) = tokio::sync::oneshot::channel();
        let (events, audio) = mpsc::unbounded_channel();
        let (_commands, cmd) = mpsc::unbounded_channel();
        let (claims, mut claimed) = mpsc::channel(4);
        let task = tokio::spawn(audio_pump(Arc::default(), Arc::default(), claims, rx, audio, cmd,
            Arc::default(), test_pipeline()));
        assert!(ready.send(sender).is_ok());
        let mut packet = [0; 4096];
        peer.recv(&mut packet).await.unwrap();
        let refill = || {
            for (tts, sample) in [(false, 8000i16), (true, 1000)] {
                events.send(SourceEvent::AudioData { capture_nanos: None, media_lane: None, received_at: std::time::Instant::now(), tts,
                    rate: 48_000, channels: 2, data: sample.to_le_bytes().repeat(24_000) }).unwrap();
            }
            events.send(SourceEvent::AudioInit { tts: false, rate: 48_000, channels: 2 }).unwrap();
        };
        events.send(SourceEvent::AudioInit { tts: true, rate: 48_000, channels: 2 }).unwrap();
        refill();
        claimed.recv().await.unwrap();
        let recv_pcm = || async {
            let mut packet = [0; 4096];
            let n = peer.recv(&mut packet).await.unwrap();
            let nonce = u64::from_le_bytes(packet[n-8..n].try_into().unwrap());
            let pcm = crate::crypto::chacha_open(&[7;32], &crate::crypto::nonce64(nonce), &packet[12..n-8], &packet[4..12]).unwrap();
            let sample = |frame: usize| i16::from_be_bytes([pcm[frame * 4], pcm[frame * 4 + 1]]);
            (packet[1] & 0x80 != 0, [sample(0), sample(120), sample(240), sample(SPF - 1)])
        };
        let drain_catch_up = || {
            let mut wire = [0; 4096];
            while peer.try_recv(&mut wire).is_ok() {}
        };
        let slot = crate::audio_pacing::period(48_000);
        tokio::time::advance(slot * 2).await;
        for _ in 0..2 {
            let (marker, samples) = recv_pcm().await;
            assert!(!marker, "successful catch-up keeps the RTP timeline continuous");
            assert!(samples[0] > 1000 && samples.iter().all(|&value| value == samples[0]));
        }
        drain_catch_up();

        // Missed slots within 60 ms now recover continuously. Force a real gap.
        let stall = crate::audio_pacing::RECOVERY_DEADLINE + slot * 3;
        tokio::time::advance(stall).await;
        let (marker, [first, middle, end, last]) = recv_pcm().await;
        assert!(marker, "the recovered packet must follow an RTP discontinuity");
        assert_eq!(first, 1000, "navigation must retain its full level at the join");
        assert!(first < middle && middle < end);
        assert_eq!(end, last);
        drain_catch_up();

        for _ in 0..2 {
            refill();
            claimed.recv().await.unwrap();
            tokio::time::advance(stall).await;
            let (marker, samples) = recv_pcm().await;
            assert!(marker);
            assert!(samples[0] > 1000 && samples.iter().all(|&value| value == samples[0]),
                "repeated skips must not restart the fade");
            drain_catch_up();
        }
        for _ in 0..9 {
            tokio::time::advance(slot).await;
            assert!(!recv_pcm().await.0);
        }
        refill();
        claimed.recv().await.unwrap();
        tokio::time::advance(stall).await;
        let (marker, samples) = recv_pcm().await;
        assert!(marker);
        assert_eq!(samples[0], 1000, "a separate stall must fade after stable playback");
        task.abort();
    }

    #[tokio::test]
    async fn mixed_assistant_reply_waits_for_media_after_shared_microphone_pause() {
        let (ready, rx) = tokio::sync::oneshot::channel();
        let (events, audio) = mpsc::unbounded_channel();
        let (commands, cmd) = mpsc::unbounded_channel();
        let (claims, _) = mpsc::channel(4);
        let (initial, initial_peer, _) = output().await;
        let mut packet = [0; 4096];
        let task = tokio::spawn(audio_pump(Arc::default(), Arc::default(), claims, rx, audio, cmd,
            Arc::default(), test_pipeline()));
        assert!(ready.send(initial).is_ok());
        tokio::time::timeout(Duration::from_secs(1), initial_peer.recv(&mut packet)).await.unwrap().unwrap();

        let (reply, done) = tokio::sync::oneshot::channel();
        commands.send(MainCommand::Pause { reply, hold_mixed_voice: true }).unwrap();
        drop(done.await.unwrap());
        events.send(SourceEvent::VoiceAudioInit { rate: 16000, channels: 1, generation:None}).unwrap();
        events.send(SourceEvent::VoiceAudioData { rate: 16000, channels: 1,
            data: 2300i16.to_le_bytes().repeat(1600) }).unwrap();
        events.send(SourceEvent::VoiceAudioData { rate: 16000, channels: 1,
            data: 1300i16.to_le_bytes().repeat(9600) }).unwrap();
        events.send(SourceEvent::VoiceAudioStop).unwrap();
        tokio::time::sleep(Duration::from_millis(180)).await;

        let (mut restored, peer, _) = output().await;
        let owned = Arc::new(std::sync::atomic::AtomicBool::new(false));
        restored.set_ownership(owned.clone());
        commands.send(MainCommand::Install(Some(restored))).unwrap();
        tokio::time::sleep(Duration::from_millis(150)).await;
        owned.store(true, std::sync::atomic::Ordering::Release);
        let heard = tokio::time::timeout(Duration::from_millis(400), async {
            loop {
                let n = peer.recv(&mut packet).await.unwrap();
                let nonce = u64::from_le_bytes(packet[n - 8..n].try_into().unwrap());
                let pcm = crate::crypto::chacha_open(&[7; 32], &crate::crypto::nonce64(nonce),
                    &packet[12..n - 8], &packet[4..12]).unwrap();
                if pcm.chunks_exact(2).any(|p| i16::from_be_bytes([p[0], p[1]]) == 2300) { return; }
            }
        }).await;
        task.abort();
        assert!(heard.is_ok(), "mixed assistant reply must reach RTP after media is restored");
    }

    #[tokio::test]
    async fn paused_pump_drops_late_initial_sender_until_explicit_install() {
        let(claims,_)=mpsc::channel(4);let(ready,rx)=tokio::sync::oneshot::channel();
        let(_events,audio)=mpsc::unbounded_channel();let(commands,command_rx)=mpsc::unbounded_channel();
        let worker=crate::callback_context::spawn(audio_pump(Arc::new(Notify::new()),Arc::new(Mutex::new(AudioPumpStat::default())),claims,rx,audio,command_rx,Arc::new(crate::aux_audio::Input::default()),test_pipeline()));
        let(ack,done)=tokio::sync::oneshot::channel();
        commands.send(MainCommand::Pause { reply: ack, hold_mixed_voice: false }).unwrap();
        assert!(tokio::time::timeout(Duration::from_millis(250),done).await.is_ok(),"pause before negotiation must be acknowledged");
        let(initial,peer,_)=output().await;assert!(ready.send(initial).is_ok());
        assert!(tokio::time::timeout(Duration::from_millis(40),peer.recv(&mut [0;4096])).await.is_err(),"late negotiation cannot restart paused media");
        let(next,peer,_)=output().await;commands.send(MainCommand::Install(Some(next))).unwrap();
        assert!(tokio::time::timeout(Duration::from_secs(1),peer.recv(&mut [0;4096])).await.is_ok(),"explicit installation must resume media pump");
        worker.abort();let _=worker.await;
    }
    #[tokio::test]
    async fn cancelled_queued_pause_cannot_silence_a_newly_installed_sender() {
        let(claims,_)=mpsc::channel(4);let(_ready,rx)=tokio::sync::oneshot::channel();
        let(_events,audio)=mpsc::unbounded_channel();let(commands,command_rx)=mpsc::unbounded_channel();
        let(next,peer,local)=output().await;
        commands.send(MainCommand::Install(Some(next))).unwrap();
        let(ack,done)=tokio::sync::oneshot::channel();drop(done);
        commands.send(MainCommand::Pause { reply: ack, hold_mixed_voice: false }).unwrap();
        let worker=crate::callback_context::spawn(audio_pump(Arc::new(Notify::new()),Arc::new(Mutex::new(AudioPumpStat::default())),claims,rx,audio,command_rx,Arc::new(crate::aux_audio::Input::default()),test_pipeline()));
        tokio::time::sleep(Duration::from_millis(30)).await;
        assert!(UdpSocket::bind(local).await.is_err(),"cancelled pause cannot release a current sender");
        assert!(tokio::time::timeout(Duration::from_millis(100),peer.recv(&mut [0;4096])).await.is_ok(),"cancelled pause cannot stop current RTP");
        worker.abort();let _=worker.await;
    }

    #[tokio::test]
    async fn independent_lanes_do_not_duplicate_pcm_on_media_and_stops_reach_input() {
        use crate::{aux_setup::Kind,aux_audio::{Input,Route},bplist::Value};
        let input=Arc::new(Input::default());
        let info=Value::dict(vec![("audioFormats",Value::array(vec![
            Value::dict(vec![("type",Value::int(100)),("audioType",Value::str("speechRecognition")),("audioOutputFormats",Value::int(1<<29))]),
            Value::dict(vec![("type",Value::int(101)),("audioType",Value::str("default")),("audioOutputFormats",Value::int(1<<30))]),
        ]))]);
        let(claims,_)=mpsc::channel(4);let(ready,rx)=tokio::sync::oneshot::channel();
        let(events,audio)=mpsc::unbounded_channel();let(_commands,command_rx)=mpsc::unbounded_channel();
        let stats=Arc::new(Mutex::new(AudioPumpStat::default()));
        let worker=crate::callback_context::spawn(audio_pump(Arc::new(Notify::new()),stats.clone(),claims,rx,audio,command_rx,input.clone(),test_pipeline()));
        // Queue mirrored audio before capabilities arrive. The next independent tick
        // must retire these samples as well as bypassing subsequent source DATA.
        events.send(SourceEvent::VoiceAudioInit{rate:48000,channels:2, generation:None}).unwrap();
        events.send(SourceEvent::VoiceAudioData{rate:48000,channels:2,data:1000i16.to_le_bytes().repeat(12000)}).unwrap();
        events.send(SourceEvent::AudioInit{tts:true,rate:48000,channels:2}).unwrap();
        events.send(SourceEvent::AudioData{ capture_nanos: None, media_lane: None,received_at:std::time::Instant::now(),tts:true,rate:48000,channels:2,data:2000i16.to_le_bytes().repeat(12000)}).unwrap();
        tokio::time::timeout(Duration::from_secs(1),async {while !stats.lock().playing {tokio::task::yield_now().await;}}).await.unwrap();
        input.configure(&info, &[Kind::Speech,Kind::Navigation]);
        let(out,peer,_)=output().await;assert!(ready.send(out).is_ok());
        let mut packet=[0;4096];
        for _ in 0..5 {
            let n=tokio::time::timeout(Duration::from_secs(1),peer.recv(&mut packet)).await.unwrap().unwrap();
            let nonce=u64::from_le_bytes(packet[n-8..n].try_into().unwrap());
            let pcm=crate::crypto::chacha_open(&[7;32],&crate::crypto::nonce64(nonce),&packet[12..n-8],&packet[4..12]).unwrap();
            assert!(pcm.iter().all(|v|*v==0),"independent speech/navigation cannot also play in the media mix");
        }
        events.send(SourceEvent::VoiceAudioStop).unwrap();events.send(SourceEvent::AudioStop{tts:true}).unwrap();
        tokio::time::sleep(Duration::from_millis(20)).await;
        assert_eq!(input.push(Kind::Speech,48000,2,&[0;4]),Route::Drop);
        assert_eq!(input.push(Kind::Navigation,48000,2,&[0;4]),Route::Drop);
        assert!(stats.lock().playing,"independent signal still contributes to activity diagnostics");
        worker.abort();let _=worker.await;
    }
    #[test]
    fn final_teardown_keeps_screen_and_main_entries_and_deduplicates_aux_types() {
        use crate::bplist::Value;
        let mut streams = vec![
            Value::dict(vec![("type",Value::int(110)),("streamConnectionID",Value::int(42))]),
            Value::dict(vec![("type",Value::int(100))]),
        ];
        merge_auxiliary_teardown(&mut streams, &[100,101,101]);
        assert_eq!(streams.len(),3);
        assert_eq!(streams[0].get("streamConnectionID").unwrap().as_int(),Some(42));
        assert_eq!(streams.iter().map(|v|v.get("type").unwrap().as_int().unwrap()).collect::<Vec<_>>(),vec![110,100,101]);
    }

    #[test]
    fn carlink_jitter_cushion_primes_220ms_caps_at_260ms_and_fades_underrun_tail() {
        let mut cushion = CarLinkJitterCushion::new();
        let t0 = std::time::Instant::now();
        // Hold partial buffer (< 220ms = 10560 frames @ 48kHz) while priming.
        assert_eq!(cushion.evaluate(4800, SPF, 48_000, t0), (0, false, false, true));
        // Once >= 10560 frames arrive, release immediately with splice signal.
        assert_eq!(cushion.evaluate(10_560, SPF, 48_000, t0 + Duration::from_millis(120)), (10_560, true, false, false));
        // Steady playback passes full blocks without fade.
        assert_eq!(cushion.evaluate(1024, SPF, 48_000, t0 + Duration::from_millis(128)), (1024, false, false, false));
        // Partial underrun (< SPF) emits tail fade-out and arms fast re-prime (45ms / 80ms cap).
        assert_eq!(cushion.evaluate(200, SPF, 48_000, t0 + Duration::from_millis(75)), (200, false, true, false));
        assert!(CarLinkJitterCushion::underrun_fade_gain(0, 200) == 1.0);
        assert!(CarLinkJitterCushion::underrun_fade_gain(199, 200) < 0.02);
        // Fast re-prime holds brief partial (< 45ms = 2160 frames), then releases at >= 45ms with splice fade-in.
        let t1 = t0 + Duration::from_millis(85);
        assert_eq!(cushion.evaluate(1024, SPF, 48_000, t1), (0, false, false, true));
        assert_eq!(cushion.evaluate(2160, SPF, 48_000, t1 + Duration::from_millis(25)), (2160, true, false, false));
        // Another mid-stream underrun with short tail (< 45ms) releases at 80ms cap (not 260ms).
        assert_eq!(cushion.evaluate(0, SPF, 48_000, t1 + Duration::from_millis(40)), (0, false, false, false));
        let t2 = t1 + Duration::from_millis(50);
        assert_eq!(cushion.evaluate(512, SPF, 48_000, t2), (0, false, false, true));
        assert_eq!(cushion.evaluate(512, SPF, 48_000, t2 + Duration::from_millis(79)), (0, false, false, true));
        assert_eq!(cushion.evaluate(512, SPF, 48_000, t2 + Duration::from_millis(80)), (512, true, false, false));
        // Explicit reset() (track change / pause / clear) restores full 220ms / 260ms initial prime.
        cushion.reset();
        let t3 = t2 + Duration::from_millis(90);
        assert_eq!(cushion.evaluate(2160, SPF, 48_000, t3), (0, false, false, true));
        assert_eq!(cushion.evaluate(2160, SPF, 48_000, t3 + Duration::from_millis(259)), (0, false, false, true));
        assert_eq!(cushion.evaluate(2160, SPF, 48_000, t3 + Duration::from_millis(260)), (2160, true, false, false));

        // 260ms timeout release with <1 audio block (<352 frames): fade head + fade tail + re-arm priming.
        let mut short_cushion = CarLinkJitterCushion::new();
        assert_eq!(short_cushion.evaluate(160, SPF, 48_000, t0), (0, false, false, true));
        assert_eq!(short_cushion.evaluate(160, SPF, 48_000, t0 + Duration::from_millis(260)), (160, true, true, false));
        assert_eq!(short_cushion.evaluate(160, SPF, 48_000, t0 + Duration::from_millis(268)), (0, false, false, true));

        // Verify deferred-mix PCM path (used by realtime AAC worker) actually attenuates media tail
        // while leaving mixed auxiliary navigation samples completely untouched.
        let raw_media = 20_000i16;
        let nav_aux = 5_000i32;
        let effective_ready = 200usize;
        let first_tail = (raw_media as f32 * CarLinkJitterCushion::underrun_fade_gain(0, effective_ready)).round() as i16;
        let last_tail = (raw_media as f32 * CarLinkJitterCushion::underrun_fade_gain(effective_ready - 1, effective_ready)).round() as i16;
        let mixed_first = crate::audio_out::mix_media_sample(first_tail, nav_aux, 1.0);
        let mixed_last = crate::audio_out::mix_media_sample(last_tail, nav_aux, 1.0);
        assert_eq!(mixed_first, 25_000, "pre-fade portion preserves full media + navigation");
        assert!(mixed_last >= 5_000 && mixed_last < 5_400,
            "final underrun frame must decay media near 0 while keeping nav={nav_aux}, got {mixed_last}");
    }

    #[test]
    fn carlink_jitter_cushion_steady_backlog_convergence_resets_across_clear_and_track_change() {
        let mut cushion = CarLinkJitterCushion::new();
        let t0 = std::time::Instant::now();
        let backlog_400ms = 48_000 * 400 / 1000;
        let target_220ms = 48_000 * 220 / 1000;
        let extreme_900ms = 48_000 * 900 / 1000;

        // Starts timer at t0, not yet 1500ms at t0 + 1400ms.
        assert_eq!(cushion.update_backlog_convergence(true, backlog_400ms, 48_000, t0).0, BacklogAction::None);
        assert_eq!(cushion.update_backlog_convergence(true, backlog_400ms, 48_000, t0 + Duration::from_millis(1400)).0, BacklogAction::None);

        // Track change / clear_media_pcm calls reset(): timer must restart cleanly,
        // while ordinary reset() (without clear_media_pcm) must NOT advance clear_epoch.
        let epoch_before = cushion.clear_epoch();
        cushion.reset();
        assert_eq!(cushion.clear_epoch(), epoch_before, "ordinary reset() must not advance media clear_epoch");
        cushion.note_media_cleared();
        assert_eq!(cushion.clear_epoch(), epoch_before + 1, "clear_media_pcm() must advance media clear_epoch");
        assert_eq!(cushion.update_backlog_convergence(true, backlog_400ms, 48_000, t0 + Duration::from_millis(1600)).0, BacklogAction::None);
        assert_eq!(cushion.update_backlog_convergence(true, backlog_400ms, 48_000, t0 + Duration::from_millis(3000)).0, BacklogAction::None);
        // Full 1500ms sustained after reset enters smooth +1.5% resampling (NOT hard drop!).
        let (action, _, started) = cushion.update_backlog_convergence(true, backlog_400ms, 48_000, t0 + Duration::from_millis(3100));
        assert_eq!(action, BacklogAction::SmoothResample);
        assert!(started);

        // Verify take_smooth_stereo_frame consumes ~1.015x frames smoothly without discontinuities.
        let mut q: VecDeque<i16> = VecDeque::with_capacity(4000);
        for i in 0..1000i16 {
            q.push_back(i * 10);
            q.push_back(-i * 10);
        }
        let mut consumed = 0usize;
        let mut prev_l = 0i16;
        for step in 0..SPF {
            let (l, r, adv) = cushion.take_smooth_stereo_frame(&mut q);
            assert_eq!(r, -l);
            if step > 0 {
                let delta = (l - prev_l).abs();
                assert!((delta - 10).abs() <= 2, "smooth linear step must be continuous, got delta={delta}");
            }
            prev_l = l;
            consumed += adv;
        }
        assert!(consumed >= SPF + 4 && consumed <= SPF + 7, "1.015x over {SPF} frames should consume ~357, got {consumed}");

        // Once queue reaches <=220ms and phase wraps below 0.05, smooth convergence exits cleanly.
        let mut exited = false;
        for tick_idx in 0..100 {
            let (act, finished, _) = cushion.update_backlog_convergence(
                true, target_220ms, 48_000, t0 + Duration::from_millis(3200 + tick_idx * 7),
            );
            if act == BacklogAction::None && finished.is_some() {
                exited = true;
                break;
            }
            let _ = cushion.take_smooth_stereo_frame(&mut q);
        }
        assert!(exited, "smooth convergence must exit once <=220ms and phase < 0.05");

        // Extreme >800ms sustained for 1500ms still engages the hard-drop safety valve.
        assert_eq!(cushion.update_backlog_convergence(true, extreme_900ms, 48_000, t0 + Duration::from_secs(10)).0, BacklogAction::None);
        assert_eq!(
            cushion.update_backlog_convergence(true, extreme_900ms, 48_000, t0 + Duration::from_secs(12)).0,
            BacklogAction::HardDrop(extreme_900ms - target_220ms)
        );
    }

    #[tokio::test(start_paused = true)]
    async fn bmw_mixed_navigation_keeps_full_music_and_scales_tts_to_45pct() {
        let (sender, peer, _) = output().await;
        let (ready, rx) = tokio::sync::oneshot::channel();
        let (events, audio) = mpsc::unbounded_channel();
        let (_commands, cmd) = mpsc::unbounded_channel();
        let (claims, mut claimed) = mpsc::channel(4);
        let aux = Arc::new(crate::aux_audio::Input::default().with_bmw_mixed_nav_balance(true));
        let task = tokio::spawn(audio_pump(Arc::default(), Arc::default(), claims, rx, audio, cmd,
            aux, test_pipeline()));
        assert!(ready.send(sender).is_ok());
        let mut packet = [0; 4096];
        peer.recv(&mut packet).await.unwrap();

        events.send(SourceEvent::AudioInit { tts: false, rate: 48_000, channels: 2 }).unwrap();
        events.send(SourceEvent::AudioData { tts: false, rate: 48_000, channels: 2,
            data: 10_000i16.to_le_bytes().repeat(SPF * 2 * 4), capture_nanos: None, media_lane: None,
            received_at: std::time::Instant::now() }).unwrap();
        events.send(SourceEvent::AudioInit { tts: true, rate: 48_000, channels: 2 }).unwrap();
        events.send(SourceEvent::AudioData { tts: true, rate: 48_000, channels: 2,
            data: 10_000i16.to_le_bytes().repeat(SPF * 2 * 4), capture_nanos: None, media_lane: None,
            received_at: std::time::Instant::now() }).unwrap();
        claimed.recv().await.unwrap();

        tokio::time::advance(crate::audio_pacing::period(48_000)).await;
        let n = peer.recv(&mut packet).await.unwrap();
        let nonce = u64::from_le_bytes(packet[n-8..n].try_into().unwrap());
        let pcm = crate::crypto::chacha_open(&[7; 32], &crate::crypto::nonce64(nonce),
            &packet[12..n-8], &packet[4..12]).unwrap();
        let first = i16::from_be_bytes([pcm[0], pcm[1]]);
        // Music stays at 100% (10_000) and separated TTS scales to 45% (4_500) -> 14_500.
        assert_eq!(first, 14_500, "BMW mixed nav must keep music 100% and scale TTS to 45%");
        task.abort();
        let _ = task.await;
    }

    #[tokio::test(start_paused = true)]
    async fn audio_pump_drains_queued_pcm_before_overdue_tick() {
        let (sender, peer, _) = output().await;
        let (ready, rx) = tokio::sync::oneshot::channel();
        let (events, audio) = mpsc::unbounded_channel();
        let (_commands, cmd) = mpsc::unbounded_channel();
        let (claims, _claimed) = mpsc::channel(8);
        let aux = Arc::new(crate::aux_audio::Input::default());
        let task = tokio::spawn(audio_pump(Arc::default(), Arc::default(), claims, rx, audio, cmd,
            aux, test_pipeline()));
        assert!(ready.send(sender).is_ok());
        let mut packet = [0; 4096];
        // Wait for initial silent packet so sender is installed and tick is active.
        peer.recv(&mut packet).await.unwrap();

        // Repeat 8 times: make tick overdue AND enqueue fresh PCM simultaneously before yielding.
        // Biased select must always ingest queued PCM before firing tick (zero empty-queue skips).
        for round in 1..=8i16 {
            let sample_val = 2_000 + round * 500;
            // Advance virtual clock by 2 ticks (paused clock) and enqueue 1 tick of PCM before yielding
            // so tick and audio_rx become ready together; biased select must ingest PCM first.
            tokio::time::advance(crate::audio_pacing::period(48_000) * 2).await;
            events.send(SourceEvent::AudioData {
                tts: false,
                rate: 48_000,
                channels: 2,
                data: sample_val.to_le_bytes().repeat(SPF * 2),
                capture_nanos: None,
                media_lane: None,
                received_at: std::time::Instant::now(),
            }).unwrap();
            let n = peer.recv(&mut packet).await.unwrap();
            let nonce = u64::from_le_bytes(packet[n - 8..n].try_into().unwrap());
            let pcm = crate::crypto::chacha_open(&[7; 32], &crate::crypto::nonce64(nonce),
                &packet[12..n - 8], &packet[4..12]).unwrap();
            let peak = pcm.chunks_exact(2).map(|b| i16::from_be_bytes([b[0], b[1]]).abs()).max().unwrap_or(0);
            assert!(peak > 0, "round {round}: queued PCM must be ingested before overdue tick runs");
        }
        // Flood > 32 queued events (> MAX_CONSECUTIVE_EVENTS_BEFORE_TICK) with an overdue tick:
        // tick must still fire without being starved and emit audio.
        tokio::time::advance(crate::audio_pacing::period(48_000) * 2).await;
        for _ in 0..40 {
            events.send(SourceEvent::AudioData {
                tts: false,
                rate: 48_000,
                channels: 2,
                data: 3_000i16.to_le_bytes().repeat(SPF * 2),
                capture_nanos: None,
                media_lane: None,
                received_at: std::time::Instant::now(),
            }).unwrap();
        }
        let n = tokio::time::timeout(Duration::from_secs(1), peer.recv(&mut packet)).await
            .expect("flood of >32 source events must not starve audio tick").unwrap();
        let nonce = u64::from_le_bytes(packet[n - 8..n].try_into().unwrap());
        let pcm = crate::crypto::chacha_open(&[7; 32], &crate::crypto::nonce64(nonce),
            &packet[12..n - 8], &packet[4..12]).unwrap();
        let peak = pcm.chunks_exact(2).map(|b| i16::from_be_bytes([b[0], b[1]]).abs()).max().unwrap_or(0);
        assert!(peak > 0, "bounded event drain must emit ingested PCM without tick starvation");
        task.abort();
        let _ = task.await;
    }

    #[tokio::test]
    async fn software_aac_media_epoch_advances_without_debug_log_and_only_after_boundary_applied() {
        crate::aac::set_software_aac_enabled(true);
        let peer = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let data = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        data.connect(peer.local_addr().unwrap()).await.unwrap();
        let encoder = crate::aac::AacEncoder::realtime(48_000).unwrap();
        assert!(encoder.is_software());
        let owner = crate::buffered_ownership::BufferedOwnership::default();
        owner.publish(true);
        let mut sender = AudioOut::new_aac(data, None, [7; 32], encoder);
        sender.track_rtp_ownership(&owner);
        sender.offload_aac(&owner).unwrap();
        assert!(!sender.realtime_flush_enabled, "test must run with debug log / realtime_flush OFF");

        let (ready, rx) = tokio::sync::oneshot::channel();
        let (events, audio) = mpsc::unbounded_channel();
        let (_commands, cmd) = mpsc::unbounded_channel();
        let (claims, _claimed) = mpsc::channel(8);
        let aux = Arc::new(crate::aux_audio::Input::default());
        let task = tokio::spawn(audio_pump(Arc::default(), Arc::default(), claims, rx, audio, cmd,
            aux.clone(), test_pipeline()));
        assert!(ready.send(sender).is_ok());

        async fn recv_aac_aus(peer: &UdpSocket, min_count: usize, out: &mut Vec<Vec<u8>>) {
            let mut packet = [0u8; 4096];
            let deadline = tokio::time::Instant::now() + Duration::from_secs(2);
            while out.len() < min_count {
                let rem = deadline.saturating_duration_since(tokio::time::Instant::now());
                let Ok(Ok(n)) = tokio::time::timeout(rem, peer.recv(&mut packet)).await else { break; };
                if n > 20 && (packet[1] & 0x7f) == 102 {
                    let nonce = u64::from_le_bytes(packet[n - 8..n].try_into().unwrap());
                    let au = crate::crypto::chacha_open(&[7; 32], &crate::crypto::nonce64(nonce),
                        &packet[12..n - 8], &packet[4..12]).unwrap();
                    out.push(au);
                }
            }
        }

        // Track 1: loud 1 kHz stereo sine (6144 frames ~= 128ms -> ~6 AAC AUs).
        let mut loud = Vec::with_capacity(6144 * 4);
        for i in 0..6144usize {
            let s = ((std::f64::consts::TAU * 1000.0 * i as f64 / 48_000.0).sin() * 20_000.0) as i16;
            loud.extend_from_slice(&s.to_le_bytes());
            loud.extend_from_slice(&s.to_le_bytes());
        }
        events.send(SourceEvent::AudioInit { tts: false, rate: 48_000, channels: 2 }).unwrap();
        events.send(SourceEvent::AudioData {
            tts: false, rate: 48_000, channels: 2, data: loud,
            capture_nanos: None, media_lane: None, received_at: std::time::Instant::now(),
        }).unwrap();
        let mut aac_aus: Vec<Vec<u8>> = Vec::new();
        recv_aac_aus(&peer, 2, &mut aac_aus).await;
        // Mid-track AudioInit (which preserves queued media_mix) must NOT disrupt playback or clear queued audio.
        events.send(SourceEvent::AudioInit { tts: false, rate: 48_000, channels: 2 }).unwrap();
        recv_aac_aus(&peer, 4, &mut aac_aus).await;
        let track1_count = aac_aus.len();
        assert!(track1_count >= 4, "expected >=4 Track-1 AAC AUs across mid-track AudioInit, got {track1_count}");

        // Simulate producer calling aux.playback_boundary(cut_at) BEFORE audio_pump processes MediaBoundary:
        // a real mixer tick runs in between; it must still tag old PCM with the old clock_source_epoch.
        let cut_at = std::time::Instant::now();
        let cut_gen = aux.playback_boundary(cut_at).unwrap();
        tokio::time::sleep(Duration::from_millis(16)).await;

        // Now deliver MediaBoundary + silence Track 2 (with debug log / realtime_flush OFF).
        events.send(SourceEvent::MediaBoundary { generation: cut_gen, at: cut_at }).unwrap();
        let silence = vec![0u8; 6144 * 4];
        events.send(SourceEvent::AudioData {
            tts: false, rate: 48_000, channels: 2, data: silence,
            capture_nanos: None, media_lane: None, received_at: std::time::Instant::now(),
        }).unwrap();
        recv_aac_aus(&peer, track1_count + 5, &mut aac_aus).await;
        assert!(aac_aus.len() >= track1_count + 5,
            "expected >=5 Track-2 AAC AUs after boundary, total={} track1={}", aac_aus.len(), track1_count);

        // Decode entire stream continuously: Track-1 is loud, Track-2 settles cleanly to silence.
        let mut dec = oxideav_aac::decode::StreamDecoder::new();
        let mut decoded_peaks = Vec::new();
        for au in &aac_aus {
            let pcm = dec.decode_raw_data_block(2, 3, 48_000, 2, 1, au).unwrap().pcm;
            decoded_peaks.push(pcm.iter().map(|&s| i32::from(s).abs()).max().unwrap_or(0));
        }
        assert!(decoded_peaks[..track1_count].iter().any(|&p| p > 5_000),
            "Track-1 decoded AUs must contain loud tone: {decoded_peaks:?}");
        assert!(decoded_peaks.last().copied().unwrap_or(i32::MAX) <= 2,
            "Track-2 post-boundary decoded AUs must settle to silence: {decoded_peaks:?}");
        task.abort();
        let _ = task.await;
    }
}
