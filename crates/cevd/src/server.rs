use std::collections::{HashMap, HashSet};
use std::io::{BufRead, BufReader, IoSlice, Read, Write};
use std::net::{SocketAddr, TcpListener, TcpStream, UdpSocket};
use std::os::fd::AsRawFd;
use std::os::unix::net::{UnixListener, UnixStream};
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::mpsc::RecvTimeoutError;
use std::sync::{Arc, Condvar, Mutex, mpsc};
use std::time::{Duration, Instant};

use cev_proto::crypto::{
    CryptoError, Direction, FLAG_DATA, ReplayWindow, SessionCipher, X25519PublicKey, ct_eq,
    derive_pairing_key, encode_hex, new_ephemeral_keypair, pairing_mac, random_bytes,
    seal_psk_grant,
};
use cev_proto::wire::{
    DISCOVERY_MAGIC, Frame, VIDEO_CHUNK_MAX, VIDEO_FLAG_KEYFRAME, VIDEO_UDP_CHUNK_MAX,
};
use cev_proto::{MAX_PACKET_SIZE, PROTO_VERSION};
use serde::Serialize;

use crate::compositor::{
    CompositorClient, detect_wayland_display, find_in_path, spawn_compositor_watcher,
};
use crate::config::{CeVConfig, MacroAction, MacroDef, control_socket_path};
use crate::input_watch::{spawn_physical_input_watcher, spawn_wayland_im_watcher};
use crate::media::{execute_media_control, spawn_media_watcher};
use crate::niri_ipc::{pack_center_norm, unpack_center_norm};
use crate::uinput_dev::{VirtualInput, parse_combo_string};

pub const PAIR_MAGIC: u8 = 0xCE;
pub const PAIR_INIT: u8 = 0x01;
pub const PAIR_CHALLENGE: u8 = 0x02;
pub const PAIR_CONFIRM: u8 = 0x03;
pub const PAIR_GRANT: u8 = 0x04;
pub const PAIR_ERR: u8 = 0xFF;

pub struct PairingWindow {
    pub pin: String,
    qr_key: [u8; 32],
    pub expires_at: Instant,
    pub attempts_left: u8,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum StreamTransport {
    Tcp,
    Udp,
}

impl StreamTransport {
    pub fn as_str(self) -> &'static str {
        match self {
            StreamTransport::Tcp => "tcp",
            StreamTransport::Udp => "udp",
        }
    }
}

pub struct TcpClientEntry {
    pub id: u64,
    pub sid: u32,
    pub active: bool,
    pub tx: mpsc::Sender<Vec<u8>>,
    pub queued_bytes: Arc<AtomicUsize>,
    pub kernel_outq: Arc<AtomicUsize>,
    pub udp_peer: Option<SocketAddr>,
    pub is_tailscale: bool,
    pub cipher: Option<Arc<SessionCipher>>,

    pub resume_epoch: u64,
    pub device_id: Option<[u8; 32]>,
}

pub struct VideoStreamSession {
    pub stream: crate::video_stream::VideoStream,
    pub owner_sid: u32,
    pub owner_device: [u8; 32],
    pub preset: &'static str,
    pub transport: StreamTransport,
    pub backlog_ms: u32,
}

pub struct SharedState {
    pub cfg: CeVConfig,
    pub psk: [u8; 32],
    pub cipher: SessionCipher,
    pub uinput: Mutex<VirtualInput>,
    pub compositor: CompositorClient,
    pub macros: HashMap<String, MacroDef>,
    pub latest_niri_json: Arc<Mutex<String>>,
    pub latest_media_json: Arc<Mutex<String>>,
    pub media_wake: Arc<(Mutex<bool>, Condvar)>,
    pub cached_center: Arc<AtomicU64>,
    pub has_active_clients: Arc<AtomicBool>,
    pub tcp_clients: Mutex<Vec<TcpClientEntry>>,
    pub udp_sessions: Mutex<HashMap<u32, ReplayWindow>>,
    pub udp_tx: Mutex<Option<UdpSocket>>,
    pub next_client_id: AtomicU64,
    pub pairing: Mutex<Option<PairingWindow>>,
    pub hostname: String,
    pub device_registry_path: std::path::PathBuf,
    pub pairing_enrollment: Mutex<()>,
    pub tcp_send_order: Mutex<()>,
    pub remote_display: Mutex<crate::remote_display::RemoteDisplay>,
    pub video_stream: Mutex<Option<VideoStreamSession>>,
    /// Wayland socket name of the active display view (nested Niri / existing Wayland); None for X11/none.
    pub active_view_wayland: Mutex<Option<String>>,
    pub couch: crate::couch::Controller,
    pub lens: crate::couch::lens::Lens,
    /// Cached device registry (mtime-checked) so hot paths never read the file per event.
    pub registry_cache: Mutex<RegistryCache>,
    /// EMA of host-side touch receive→uinput inject latency, in microseconds.
    pub touch_inject_us: AtomicU64,
}

#[derive(Default)]
pub struct RegistryCache {
    checked_at: Option<Instant>,
    stamp: Option<(std::time::SystemTime, u64)>,
    registry: Option<crate::device_store::Registry>,
}

impl SharedState {
    /// Authorization check backed by a cached registry. The file is re-read at most every
    /// 250 ms or when its mtime/length changes, so revocation still takes effect quickly
    /// without a disk read per touch event or video frame.
    pub fn device_authorized(&self, id: &[u8; 32]) -> bool {
        let Ok(mut cache) = self.registry_cache.lock() else {
            return false;
        };
        let fresh = cache
            .checked_at
            .is_some_and(|t| t.elapsed() < Duration::from_millis(250));
        if !fresh {
            let stamp = std::fs::metadata(&self.device_registry_path)
                .ok()
                .and_then(|m| m.modified().ok().map(|t| (t, m.len())));
            cache.checked_at = Some(Instant::now());
            if cache.stamp != stamp || cache.registry.is_none() {
                cache.registry =
                    crate::device_store::Registry::load(&self.device_registry_path).ok();
                cache.stamp = stamp;
            }
        }
        cache.registry.as_ref().is_some_and(|r| r.authorize(id))
    }
}

impl SharedState {
    pub fn open_pairing_window(&self, ttl_secs: u64) -> Result<String, String> {
        let rnd = random_bytes::<4>().map_err(|e| format!("rng: {e:?}"))?;
        let num = u32::from_le_bytes(rnd) % 1_000_000;
        let pin = format!("{num:06}");
        let mut g = self.pairing.lock().unwrap();
        *g = Some(PairingWindow {
            pin: pin.clone(),
            qr_key: random_bytes::<32>().map_err(|e| format!("QR randomness: {e:?}"))?,
            expires_at: Instant::now() + Duration::from_secs(ttl_secs),
            attempts_left: 5,
        });
        Ok(pin)
    }

    fn qr_key(&self) -> Result<[u8; 32], String> {
        self.pairing
            .lock()
            .unwrap()
            .as_ref()
            .filter(|w| w.expires_at > Instant::now() && w.attempts_left > 0)
            .map(|w| w.qr_key)
            .ok_or_else(|| "Pairing window closed".into())
    }
    fn enroll_qr(&self, id: [u8; 32]) -> Result<(), String> {
        let _guard = self
            .pairing_enrollment
            .try_lock()
            .map_err(|_| "Pairing in progress")?;
        let mut window = self.pairing.lock().unwrap();
        let w = window
            .as_ref()
            .filter(|w| {
                w.expires_at > Instant::now()
                    && w.attempts_left > 0
                    && cev_proto::crypto::device_key_id(&w.qr_key) == id
            })
            .ok_or("Pairing window closed")?;
        let _lock = crate::device_store::lock(&self.device_registry_path)?;
        let mut registry = crate::device_store::Registry::load(&self.device_registry_path)?;
        registry.enroll_credential(w.qr_key)?;
        registry.save(&self.device_registry_path)?;
        *window = None;
        Ok(())
    }
    pub fn is_pairing_active(&self) -> bool {
        let mut g = self.pairing.lock().unwrap();
        if let Some(w) = g.as_ref() {
            if Instant::now() < w.expires_at && w.attempts_left > 0 {
                return true;
            }
            *g = None;
        }
        false
    }

    pub fn broadcast_state_sync(&self, json: &str) {
        self.broadcast_frame(&Frame::StateSync { json }, 3 + json.len());
    }

    pub fn broadcast_media_sync(&self, json: &str) {
        self.broadcast_frame(&Frame::MediaSync { json }, 3 + json.len());
    }

    pub fn broadcast_text_sync(&self, json: &str) {
        self.broadcast_frame(&Frame::TextSync { json }, 3 + json.len());
    }

    fn send_display_owner_text(&self, json: &str) {
        let owner = self.remote_display.lock().ok().and_then(|d| d.owner());
        let Some(owner) = owner else { return; };
        let allowed = crate::device_store::Registry::load(&self.device_registry_path)
            .map(|registry| registry.authorize(&owner)).unwrap_or(false);
        if !allowed { return; }
        let targets: Vec<_> = self.tcp_clients.lock().unwrap().iter()
            .filter(|c| c.active && c.device_id == Some(owner) && c.cipher.is_some() && c.resume_epoch == crate::resume::epoch().load(Ordering::SeqCst))
            .map(|c| (c.sid, c.tx.clone())).collect();
        for (sid, tx) in targets { self.send_text_sync_to(sid, Some(&tx), json); }
    }

    pub fn focused_window_meta(&self) -> (u64, String) {
        let raw = self.latest_niri_json.lock().unwrap().clone();
        if let Ok(v) = serde_json::from_str::<serde_json::Value>(&raw) {
            if let Some(fw) = v.get("focused_window") {
                let id = fw.get("id").and_then(|x| x.as_u64()).unwrap_or(0);
                let app_id = fw
                    .get("app_id")
                    .and_then(|x| x.as_str())
                    .unwrap_or("")
                    .to_string();
                return (id, app_id);
            }
        }
        (0, String::new())
    }

    pub fn emit_desync(&self, reason: &str) {
        let (window_id, app_id) = self.focused_window_meta();
        let json = serde_json::json!({
            "kind": "desync",
            "reason": reason,
            "window_id": window_id,
            "app_id": app_id,
        })
        .to_string();
        self.broadcast_text_sync(&json);
    }

    fn handle_display_request(&self, sid: u32, tx: Option<&mpsc::Sender<Vec<u8>>>, request: &str) {
        let Some(tx) = tx else {
            return;
        };
        // Authenticated enrollment is the trust boundary, not an IP address.
        let device = self.tcp_clients.lock().ok().and_then(|c| {
            c.iter()
                .find(|c| {
                    c.sid == sid
                        && sid != 0
                        && c.cipher.is_some()
                        && c.resume_epoch == crate::resume::epoch().load(Ordering::SeqCst)
                        && (c.active || request == "cev.display.pause")
                })
                .and_then(|c| c.device_id)
        });
        let permitted = device.is_some_and(|id| self.device_authorized(&id));
        if let Some(value) = request.strip_prefix("cev.display.touch:") {
            if permitted {
                if let (Some(device_id), Ok(mut display)) = (device, self.remote_display.lock()) {
                    let _ = display
                        .authorize_owner(device_id, false)
                        .and_then(|()| display.touch(value));
                }
            }
            // High-rate touch stream: no TextSync reply per event.
            return;
        }
        if request == "cev.display.stats" {
            let (queued, kernel_outq, is_ts, has_udp) = self
                .tcp_clients
                .lock()
                .ok()
                .and_then(|c| {
                    c.iter().find(|c| c.sid == sid).map(|c| {
                        (
                            c.queued_bytes.load(Ordering::Relaxed),
                            c.kernel_outq.load(Ordering::Relaxed),
                            c.is_tailscale,
                            c.udp_peer.is_some(),
                        )
                    })
                })
                .unwrap_or((0, 0, false, false));
            let (active, fps, bitrate, width, height, preset, transport, codec, cap_drop, enc_drop) =
                self.video_stream
                    .lock()
                    .ok()
                    .and_then(|g| {
                        g.as_ref().map(|s| {
                            let tr = if s.transport == StreamTransport::Udp && has_udp {
                                "udp"
                            } else {
                                "tcp"
                            };
                            (
                                true,
                                s.stream.fps,
                                s.stream.bitrate_kbps,
                                s.stream.width,
                                s.stream.height,
                                s.preset,
                                tr,
                                s.stream.codec.as_str(),
                                s.stream.stats.capture_dropped.load(Ordering::Relaxed),
                                s.stream.stats.encode_dropped.load(Ordering::Relaxed),
                            )
                        })
                    })
                    .unwrap_or((false, 0, 0, 0, 0, "", "", "", 0, 0));
            let json = serde_json::json!({
                "kind": "display_stats",
                "inject_us": self.touch_inject_us.load(Ordering::Relaxed),
                "queued": queued.saturating_add(kernel_outq),
                "user_queued": queued,
                "kernel_outq": kernel_outq,
                "active": active,
                "fps": fps,
                "bitrate": bitrate,
                "width": width,
                "height": height,
                "preset": preset,
                "transport": transport,
                "codec": codec,
                "cap_drop": cap_drop,
                "enc_drop": enc_drop,
                "is_tailscale": is_ts,
            })
            .to_string();
            self.send_text_sync_to(sid, Some(tx), &json);
            return;
        }
        if let Some(op) = request.strip_prefix("cev.display.lens:") {            let result = if permitted {
                self.lens.request(sid, op, |v| {
                    self.send_text_sync_to(sid, Some(tx), &v.to_string())
                })
            } else {
                Err(
                    "Lens requires an active, paired device. For old shared QR codes, pair once with a new QR or PIN.".to_string(),
                )
            };
            if let Err(error) = result {
                self.lens.clear(sid);
                let token = op.split(':').next().and_then(|n| n.parse::<u64>().ok());
                let reply = serde_json::json!({"kind":"lens","error":error,"token":token});
                self.send_text_sync_to(sid, Some(tx), &reply.to_string());
            }
            return;
        }
        if request == "cev.display.workspaces" {
            let result: Result<Vec<serde_json::Value>, String> = if !permitted {
                Err(
                    "remote desktop permission denied; check pairing or use a fresh QR or PIN"
                        .to_owned(),
                )
            } else {
                (|| {
                    let mut display = self
                        .remote_display
                        .lock()
                        .map_err(|_| "display state poisoned".to_string())?;
                    display.authorize_owner(device.ok_or("missing device identity")?, false)?;
                    display.workspaces()
                })()
            };
            let json = match result {
                Ok(list) => {
                    serde_json::json!({"kind":"display_workspaces","workspaces":list}).to_string()
                }
                Err(error) => {
                    serde_json::json!({"kind":"display_workspaces","error":error}).to_string()
                }
            };
            self.send_text_sync_to(sid, Some(tx), &json);
            return;
        }
        if let Some(arg) = request.strip_prefix("cev.display.stream:") {
            let reply = if !permitted {
                Err("remote desktop permission denied; check pairing or use a fresh QR or PIN"
                    .to_owned())
            } else {
                (|| -> Result<serde_json::Value, String> {
                    let device_id = device.ok_or("missing device identity")?;
                    let mut parts = arg.split(':');
                    let mode = parts.next().unwrap_or("");
                    let profile = parts.next().unwrap_or("auto");
                    let transport_override = parts.next().unwrap_or("auto");
                    let codec_override = parts.next().unwrap_or("auto");
                    if mode == "stop" {
                        self.stop_video_stream();
                        return Ok(
                            serde_json::json!({"kind":"display_stream","active":false}),
                        );
                    }
                    let existing = match mode {
                        "existing" => true,
                        "remote" => false,
                        _ => return Err("unknown stream mode".into()),
                    };
                    let (is_tailscale, has_udp) = self
                        .tcp_clients
                        .lock()
                        .ok()
                        .and_then(|c| {
                            c.iter()
                                .find(|c| c.sid == sid)
                                .map(|c| (c.is_tailscale, c.udp_peer.is_some()))
                        })
                        .unwrap_or((false, false));
                    let preset = resolve_stream_preset(
                        profile,
                        transport_override,
                        codec_override,
                        is_tailscale,
                    );
                    let (display_name, runtime) = {
                        let mut display = self
                            .remote_display
                            .lock()
                            .map_err(|_| "display state poisoned")?;
                        if let Some(owner) = display.owner() {
                            let still_allowed = self.device_authorized(&owner);
                            if !still_allowed {
                                display.end()?;
                            }
                        }
                        if existing {
                            display.claim_existing(device_id)?;
                        } else {
                            display.authorize_owner(device_id, false)?;
                        }
                        display.stream_target(existing)?
                    };
                    self.stop_video_stream();
                    let mut opts = crate::video_stream::StreamOptions {
                        fps: preset.fps,
                        bitrate_kbps: preset.bitrate_kbps,
                        max_width: preset.max_width,
                        gop_frames: preset.gop_frames,
                        codec: preset.codec,
                    };
                    let stream = match crate::video_stream::VideoStream::start(
                        &display_name,
                        &runtime,
                        opts,
                    ) {
                        Ok(s) => s,
                        Err(_e)
                            if codec_override.eq_ignore_ascii_case("auto")
                                && opts.codec == crate::video_stream::VideoCodec::Hevc =>
                        {
                            opts.codec = crate::video_stream::VideoCodec::H264;
                            crate::video_stream::VideoStream::start(&display_name, &runtime, opts)?
                        }
                        Err(e) => return Err(e),
                    };
                    let effective_transport =
                        if preset.transport == StreamTransport::Udp && has_udp {
                            "udp"
                        } else {
                            "tcp"
                        };
                    let info = serde_json::json!({
                        "kind":"display_stream",
                        "active":true,
                        "codec":stream.codec.as_str(),
                        "width":stream.width,
                        "height":stream.height,
                        "fps":stream.fps,
                        "profile":preset.name,
                        "preset":preset.name,
                        "transport":effective_transport,
                        "bitrate":stream.bitrate_kbps,
                        "is_tailscale":is_tailscale,
                    });
                    let mut slot = self
                        .video_stream
                        .lock()
                        .map_err(|_| "video stream state poisoned")?;
                    *slot = Some(VideoStreamSession {
                        stream,
                        owner_sid: sid,
                        owner_device: device_id,
                        preset: preset.name,
                        transport: preset.transport,
                        backlog_ms: preset.backlog_ms,
                    });
                    Ok(info)
                })()
            };
            let json = match reply {
                Ok(info) => info.to_string(),
                Err(error) => serde_json::json!({
                    "kind":"display_stream",
                    "active":false,
                    "error":error,
                })
                .to_string(),
            };
            self.send_text_sync_to(sid, Some(tx), &json);
            self.sync_active_view_wayland();
            return;
        }
        let result = if !permitted {
            Err(
                "remote desktop permission denied; check pairing or use a fresh QR or PIN"
                    .to_owned(),
            )
        } else {
            (|| -> Result<Vec<u8>, String> {
                let mut display = self
                    .remote_display
                    .lock()
                    .map_err(|_| "display state poisoned")?;
                if let Some(owner) = display.owner() {
                    let still_allowed = self.device_authorized(&owner);
                    if !still_allowed {
                        self.stop_video_stream();
                        display.end()?;
                    }
                }
                let device_id = device;
                if request != "cev.display.pause"
                    && request != "cev.display.existing"
                    && request != "cev.display.video-existing"
                    && request != "cev.display.start"
                {
                    display.authorize_owner(device_id.ok_or("missing device identity")?, false)?;
                }
                if request == "cev.display.start" {
                    display.authorize_owner(device_id.ok_or("missing device identity")?, true)?;
                }
                if request == "cev.display.existing" || request == "cev.display.video-existing" {
                    display.claim_existing(device_id.ok_or("missing device identity")?)?;
                }
                if request == "cev.display.pause"
                    && display.owner().is_some_and(|owner| device_id != Some(owner))
                {
                    return Err("remote desktop belongs to another device".into());
                }
                if let Some(value) = request.strip_prefix("cev.display.drag:") {
                    display.drag(value)?;
                    return Ok(Vec::new());
                }
                if let Some(value) = request.strip_prefix("cev.display.scroll:") {
                    display.scroll(value)?;
                    return Ok(Vec::new());
                }
                if let Some(value) = request.strip_prefix("cev.display.click:") {
                    display.click(value)?;
                    return Ok(Vec::new());
                }
                if let Some(value) = request.strip_prefix("cev.display.rclick:") {
                    display.right_click_at(value)?;
                    return Ok(Vec::new());
                }
                if let Some(value) = request.strip_prefix("cev.display.zoom:") {
                    display.zoom(value)?;
                    return Ok(Vec::new());
                }
                if let Some(value) = request.strip_prefix("cev.display.move-to:") {
                    display.move_to(value)?;
                    return Ok(Vec::new());
                }
                if let Some(value) = request.strip_prefix("cev.display.move:") {
                    display.move_pointer(value)?;
                    return Ok(Vec::new());
                }
                if let Some(value) = request.strip_prefix("cev.display.input:") {
                    display.input(value)?;
                    return Ok(Vec::new());
                }
                if let Some(value) = request.strip_prefix("cev.display.hold:") {
                    display.hold(value)?;
                    return Ok(Vec::new());
                }
                if let Some(value) = request.strip_prefix("cev.display.key:") {
                    display.key_combo(value)?;
                    return Ok(Vec::new());
                }
                if let Some(value) = request.strip_prefix("cev.display.action:") {
                    display.action(value)?;
                    return Ok(Vec::new());
                }
                match request {
                    "cev.display.right-click" => {
                        display.right_click()?;
                        Ok(Vec::new())
                    }
                    "cev.display.left-click" => {
                        display.left_click()?;
                        Ok(Vec::new())
                    }
                    "cev.display.start" => {
                        display.start()?;
                        display.authorize_owner(device.ok_or("missing device identity")?, true)?;
                        Ok(Vec::new())
                    }
                    "cev.display.end" => {
                        self.stop_video_stream();
                        display.end()?;
                        Ok(Vec::new())
                    }
                    "cev.display.pause" => {
                        self.stop_video_stream();
                        display.stop_video();
                        display.release_existing();
                        Ok(Vec::new())
                    }
                    "cev.display.video" => display.video_frame(false),
                    "cev.display.video-existing" => display.video_frame(true),
                    "cev.display.frame" => display.capture(false),
                    "cev.display.existing" => display.capture(true),
                    _ => Err("unknown display command".into()),
                }
            })()
        };
        match result {
            Ok(bytes) => {
                if bytes.is_empty() {
                    self.send_text_sync_to(sid, Some(tx), "{\"kind\":\"display\",\"ok\":true}");
                } else {
                    let hex = encode_hex(&bytes);
                    let chunks: Vec<_> = hex.as_bytes().chunks(32000).collect();
                    let count = chunks.len();
                    for (index, chunk) in chunks.iter().enumerate() {
                        let data = std::str::from_utf8(chunk).unwrap();
                        let json=serde_json::json!({"kind":"display_frame","index":index,"count":count,"hex":data}).to_string();
                        self.send_text_sync_to(sid, Some(tx), &json);
                    }
                }
            }
            Err(error) => {
                let json =
                    serde_json::json!({"kind":"display","ok":false,"error":error}).to_string();
                self.send_text_sync_to(sid, Some(tx), &json);
            }
        }
        self.sync_active_view_wayland();
    }

    fn session_cipher(&self, sid: u32) -> Option<Arc<SessionCipher>> {
        self.tcp_clients
            .lock()
            .ok()?
            .iter()
            .find(|c| c.sid == sid)
            .and_then(|c| c.cipher.clone())
    }

    fn stop_video_stream(&self) {
        if let Ok(mut slot) = self.video_stream.lock() {
            if let Some(mut session) = slot.take() {
                session.stream.stop();
            }
        }
    }

    /// Mirror the active display view's Wayland socket so the `zwp_input_method_v2`
    /// watcher can emit `text_focus` (auto-open live IME / auto-zoom) for it.
    fn sync_active_view_wayland(&self) {
        let wl = self
            .remote_display
            .lock()
            .ok()
            .and_then(|d| d.active_wayland_display());
        if let Ok(mut g) = self.active_view_wayland.lock() {
            *g = wl;
        }
    }

    fn send_frame_counted_to(
        &self,
        session_id: u32,
        tx: &mpsc::Sender<Vec<u8>>,
        frame: &Frame<'_>,
        cap: usize,
        queued: &Arc<AtomicUsize>,
    ) {
        let mut plain = vec![0u8; cap];
        let Ok(plen) = frame.encode(&mut plain) else {
            return;
        };
        let mut sealed = vec![0u8; plen + 32];
        let _order = self.tcp_send_order.lock().unwrap();
        let device_cipher = self.session_cipher(session_id);
        let cipher = device_cipher.as_deref().unwrap_or(&self.cipher);
        if let Ok(slen) = cipher.seal_into_session(
            Direction::ServerToClient,
            session_id,
            FLAG_DATA,
            &plain[..plen],
            &mut sealed,
        ) {
            sealed.truncate(slen);
            let sealed_len = sealed.len();
            queued.fetch_add(sealed_len, Ordering::Relaxed);
            if tx.send(sealed).is_err() {
                let _ = queued.fetch_update(Ordering::Relaxed, Ordering::Relaxed, |v| {
                    Some(v.saturating_sub(sealed_len))
                });
            }
        }
    }

    fn send_frame_to(
        &self,
        session_id: u32,
        tx: &mpsc::Sender<Vec<u8>>,
        frame: &Frame<'_>,
        cap: usize,
    ) {
        let mut plain = vec![0u8; cap];
        let Ok(plen) = frame.encode(&mut plain) else {
            return;
        };
        let mut sealed = vec![0u8; plen + 32];
        let _order = self.tcp_send_order.lock().unwrap();
        let device_cipher = self.session_cipher(session_id);
        let cipher = device_cipher.as_deref().unwrap_or(&self.cipher);
        if let Ok(slen) = cipher.seal_into_session(
            Direction::ServerToClient,
            session_id,
            FLAG_DATA,
            &plain[..plen],
            &mut sealed,
        ) {
            sealed.truncate(slen);
            let queued = self.tcp_clients.lock().ok().and_then(|c| {
                c.iter()
                    .find(|c| c.sid == session_id)
                    .map(|c| c.queued_bytes.clone())
            });
            if let Some(queued) = queued.as_ref() {
                queued.fetch_add(sealed.len(), Ordering::Relaxed);
            }
            if tx.send(sealed).is_err() {
                if let Some(queued) = queued.as_ref() {
                    let _ = queued.fetch_update(Ordering::Relaxed, Ordering::Relaxed, |v| {
                        Some(v.saturating_sub(plen))
                    });
                }
            }
        }
    }

    fn send_text_sync_to(
        &self,
        session_id: u32,
        reply_tx: Option<&mpsc::Sender<Vec<u8>>>,
        json: &str,
    ) {
        let Some(tx) = reply_tx else {
            self.broadcast_text_sync(json);
            return;
        };
        self.send_frame_to(session_id, tx, &Frame::TextSync { json }, 3 + json.len());
    }

    fn send_cached_snapshots_to(&self, session_id: u32, tx: &mpsc::Sender<Vec<u8>>) {
        let snap = self.latest_niri_json.lock().unwrap().clone();
        if !snap.is_empty() {
            self.send_frame_to(
                session_id,
                tx,
                &Frame::StateSync { json: &snap },
                3 + snap.len(),
            );
        }
        let msnap = self.latest_media_json.lock().unwrap().clone();
        if !msnap.is_empty() {
            self.send_frame_to(
                session_id,
                tx,
                &Frame::MediaSync { json: &msnap },
                3 + msnap.len(),
            );
        }
    }

    fn set_client_active(&self, session_id: u32, active: bool) -> bool {
        let mut became_active = false;
        let mut any_active = false;
        {
            let mut clients = self.tcp_clients.lock().unwrap();
            for c in clients.iter_mut() {
                if c.sid == session_id {
                    if !c.active && active {
                        became_active = true;
                    }
                    c.active = active;
                }
                if c.active {
                    any_active = true;
                }
            }
        }
        self.has_active_clients.store(any_active, Ordering::Relaxed);
        became_active
    }

    fn broadcast_frame(&self, frame: &Frame<'_>, cap: usize) {
        let _order = self.tcp_send_order.lock().unwrap();
        let mut plain = vec![0u8; cap];
        let Ok(plen) = frame.encode(&mut plain) else {
            return;
        };

        let mut clients = self.tcp_clients.lock().unwrap();
        clients.retain(|c| {
            if c.resume_epoch != crate::resume::epoch().load(Ordering::SeqCst) {
                return false;
            }
            if let Some(id) = c.device_id {
                if !crate::device_store::Registry::load(&self.device_registry_path)
                    .ok()
                    .map(|r| {
                        r.devices
                            .iter()
                            .any(|d| cev_proto::crypto::decode_hex_32(&d.id) == Some(id))
                    })
                    .unwrap_or(false)
                {
                    return false;
                }
            }
            if c.sid == 0 || !c.active {
                return true;
            }
            let mut sealed = vec![0u8; plen + 32];
            let cipher = c.cipher.as_deref().unwrap_or(&self.cipher);
            let Ok(slen) = cipher.seal_into_session(
                Direction::ServerToClient,
                c.sid,
                FLAG_DATA,
                &plain[..plen],
                &mut sealed,
            ) else {
                return true;
            };
            sealed.truncate(slen);
            let sealed_len = sealed.len();
            c.queued_bytes.fetch_add(sealed_len, Ordering::Relaxed);
            if c.tx.send(sealed).is_err() {
                let _ = c.queued_bytes.fetch_update(Ordering::Relaxed, Ordering::Relaxed, |v| {
                    Some(v.saturating_sub(sealed_len))
                });
                return false;
            }
            true
        });
    }

    fn type_text_nonblocking(&self, text: &str) {
        let has_wtype = self.uinput.lock().map(|ui| ui.has_wtype()).unwrap_or(false);
        let mut ascii_buf = String::new();
        for ch in text.chars() {
            if cev_proto::keycode::ascii_to_evdev(ch).is_some() {
                ascii_buf.push(ch);
            } else {
                if !ascii_buf.is_empty() {
                    if let Ok(mut ui) = self.uinput.lock() {
                        let _ = ui.type_ascii_fast(&ascii_buf);
                    }
                    ascii_buf.clear();
                }
                let mut used_wtype = false;
                if has_wtype {
                    let mut buf = [0u8; 4];
                    let s = ch.encode_utf8(&mut buf);
                    let mut cmd = std::process::Command::new("wtype");
                    cmd.arg("--").arg(s);
                    if std::env::var_os("WAYLAND_DISPLAY").is_none() {
                        if let Some(disp) = detect_wayland_display() {
                            cmd.env("WAYLAND_DISPLAY", disp);
                        }
                    }
                    if let Ok(st) = cmd.status() {
                        used_wtype = st.success();
                    }
                }
                if !used_wtype {
                    if let Ok(mut ui) = self.uinput.lock() {
                        let _ = ui.type_unicode_fallback(ch);
                    }
                }
            }
        }
        if !ascii_buf.is_empty() {
            if let Ok(mut ui) = self.uinput.lock() {
                let _ = ui.type_ascii_fast(&ascii_buf);
            }
        }
    }

    /// Low-latency touch lane: no string parsing, no registry disk read per event.
    /// Authorization is the cached device grant plus display ownership.
    fn handle_touch(&self, sid: u32, phase: u8, slot: u8, x: u16, y: u16) {
        let device = self.tcp_clients.lock().ok().and_then(|c| {
            c.iter()
                .find(|c| {
                    c.sid == sid
                        && sid != 0
                        && c.cipher.is_some()
                        && c.active
                        && c.resume_epoch == crate::resume::epoch().load(Ordering::SeqCst)
                })
                .and_then(|c| c.device_id)
        });
        let Some(device) = device else { return };
        if !self.device_authorized(&device) {
            return;
        }
        let started = Instant::now();
        if let Ok(mut display) = self.remote_display.lock() {
            let _ = display
                .authorize_owner(device, false)
                .and_then(|()| display.touch_raw(phase, slot, x, y));
        }
        let us = started.elapsed().as_micros().min(u64::MAX as u128) as u64;
        let prev = self.touch_inject_us.load(Ordering::Relaxed);
        // EMA (alpha = 1/8) so the HUD shows a stable host inject figure.
        let next = if prev == 0 { us } else { prev - prev / 8 + us / 8 };
        self.touch_inject_us.store(next, Ordering::Relaxed);
    }

    pub fn handle_frame(
        self: &Arc<Self>,
        session_id: u32,
        frame: Frame<'_>,
        reply_tx: Option<&mpsc::Sender<Vec<u8>>>,
        udp_reply: Option<(&UdpSocket, SocketAddr)>,
    ) {
        match frame {
            Frame::MouseMove { dx_q4, dy_q4 } => {
                if let Ok(mut ui) = self.uinput.lock() {
                    let _ = ui.move_mouse_q4(dx_q4, dy_q4);
                }
            }
            Frame::MouseButton { button, pressed } => {
                if let Ok(mut ui) = self.uinput.lock() {
                    let _ = ui.mouse_button(button, pressed);
                }
            }
            Frame::MouseScroll { dx_hi, dy_hi } => {
                if let Ok(mut ui) = self.uinput.lock() {
                    let _ = ui.scroll_hi(dx_hi, dy_hi);
                }
            }
            Frame::KeyEvent { code, state } => {
                if let Ok(mut ui) = self.uinput.lock() {
                    let _ = ui.key_event(code, state);
                }
            }
            Frame::KeyCombo { mods, count, codes } => {
                if let Ok(mut ui) = self.uinput.lock() {
                    let _ = ui.key_combo(mods, count, &codes);
                }
            }
            Frame::Touch {
                phase,
                slot,
                x,
                y,
            } => {
                self.handle_touch(session_id, phase, slot, x, y);
            }
            Frame::TextInput { text } => {
                self.type_text_nonblocking(text);
            }
            Frame::NiriAction {
                action,
                arg_i32,
                arg_str,
            } => {
                if let Err(e) = self.compositor.execute_id(action, arg_i32, arg_str) {
                    eprintln!("[cevd] wm action {action:?} failed: {e}");
                }
            }
            Frame::MacroTrigger { name } => {
                if let Some(op) = name.strip_prefix("cev.couch.") {
                    let allowed = self.tcp_clients.lock().unwrap().iter().any(|c| {
                        c.sid == session_id
                            && (c.active || op == "status" || op == "zoom:0")
                            && c.cipher.is_some()
                    });
                    if let Some(tx) = reply_tx
                        && allowed
                    {
                        let reply = self.couch.reply(session_id, op);
                        self.send_text_sync_to(session_id, Some(tx), &reply.to_string());
                    }
                    return;
                }
                if name.starts_with("cev.display.") {
                    self.handle_display_request(session_id, reply_tx, name);
                    return;
                }
                if let Some(m) = self.macros.get(name) {
                    match &m.action {
                        MacroAction::Niri { action, arg } => {
                            if let Err(e) = self.compositor.execute_named(action, arg.as_deref()) {
                                eprintln!("[cevd] macro {name} wm failed: {e}");
                            }
                        }
                        MacroAction::Combo { keys } => {
                            if let Some((mods, count, codes)) = parse_combo_string(keys) {
                                if let Ok(mut ui) = self.uinput.lock() {
                                    let _ = ui.key_combo(mods, count, &codes);
                                }
                            }
                        }
                        MacroAction::SpawnSh { cmd } => {
                            if let Err(e) = self.compositor.spawn_sh(cmd) {
                                eprintln!("[cevd] macro {name} spawn_sh failed: {e}");
                            }
                        }
                        MacroAction::Hypr { dispatcher, arg } => {
                            if let Err(e) =
                                self.compositor.dispatch_hypr(dispatcher, arg.as_deref())
                            {
                                eprintln!("[cevd] macro {name} hypr failed: {e}");
                            }
                        }
                        MacroAction::Text { text } => {
                            self.type_text_nonblocking(text);
                        }
                    }
                }
            }
            Frame::Ping { client_ts_us } => {
                let caps = if self.compositor.is_available() { 1 } else { 0 };
                let mut plain = [0u8; 16];
                if let Ok(plen) = (Frame::Pong { client_ts_us, caps }).encode(&mut plain) {
                    let mut sealed = [0u8; 64];
                    let _order = self.tcp_send_order.lock().unwrap();
                    let device_cipher = self.session_cipher(session_id);
                    let cipher = device_cipher.as_deref().unwrap_or(&self.cipher);
                    if let Ok(slen) = cipher.seal_into_session(
                        Direction::ServerToClient,
                        session_id,
                        FLAG_DATA,
                        &plain[..plen],
                        &mut sealed,
                    ) {
                        if let Some((sock, addr)) = udp_reply {
                            let _ = sock.send_to(&sealed[..slen], addr);
                        } else if let Some(tx) = reply_tx {
                            let _ = tx.send(sealed[..slen].to_vec());
                        }
                    }
                }
            }
            Frame::Hello {
                proto_ver: _,
                client_name,
            } => {
                eprintln!("[cevd] client hello: {client_name} (sid={session_id:#x})");
                if let Some(tx) = reply_tx {
                    let caps = if self.compositor.is_available() { 1 } else { 0 };
                    let mut plain = [0u8; 300];
                    if let Ok(plen) = (Frame::Welcome {
                        server_name: &self.hostname,
                        niri_available: self.compositor.is_available(),
                        caps,
                    })
                    .encode(&mut plain)
                    {
                        let mut sealed = vec![0u8; plen + 32];
                        let _order = self.tcp_send_order.lock().unwrap();
                        let device_cipher = self.session_cipher(session_id);
                        let cipher = device_cipher.as_deref().unwrap_or(&self.cipher);
                        if let Ok(slen) = cipher.seal_into_session(
                            Direction::ServerToClient,
                            session_id,
                            FLAG_DATA,
                            &plain[..plen],
                            &mut sealed,
                        ) {
                            sealed.truncate(slen);
                            let _ = tx.send(sealed);
                        }
                    }
                    self.send_cached_snapshots_to(session_id, tx);
                }
            }
            Frame::ClientState { active } => {
                if !active && reply_tx.is_some() {
                    self.stop_video_stream();
                    self.couch.release(session_id);
                    self.lens.clear(session_id);
                }
                let became_active = self.set_client_active(session_id, active);
                if became_active {
                    let (lock, cvar) = &*self.media_wake;
                    if let Ok(mut g) = lock.lock() {
                        *g = true;
                        cvar.notify_one();
                    }
                    if let Some(tx) = reply_tx {
                        self.send_cached_snapshots_to(session_id, tx);
                    }
                }
            }
            Frame::PinchZoom { delta_hi, phase } => {
                if let Ok(mut ui) = self.uinput.lock() {
                    let _ = ui.pinch_zoom(delta_hi, phase);
                }
            }
            Frame::MediaControl { cmd, value } => {
                execute_media_control(cmd, value);
                let (lock, cvar) = &*self.media_wake;
                if let Ok(mut g) = lock.lock() {
                    *g = true;
                    cvar.notify_one();
                }
            }
            Frame::ReleaseAll => {
                if let Ok(mut ui) = self.uinput.lock() {
                    let _ = ui.release_all();
                }
            }
            Frame::CenterCursor => {
                let (nx, ny) = unpack_center_norm(self.cached_center.load(Ordering::Relaxed));
                if let Ok(mut ui) = self.uinput.lock() {
                    let _ = ui.warp_abs(nx, ny);
                }
            }
            Frame::MoveCursor { delta } => {
                let clamped = delta.clamp(-2000, 2000);
                if clamped != 0 {
                    let code = if clamped < 0 {
                        cev_proto::keycode::KEY_LEFT
                    } else {
                        cev_proto::keycode::KEY_RIGHT
                    };
                    let steps = clamped.unsigned_abs();
                    for i in 0..steps {
                        if let Ok(mut ui) = self.uinput.lock() {
                            let _ = ui.key_step(code);
                        }
                        if i + 1 < steps {
                            std::thread::sleep(Duration::from_micros(400));
                        }
                    }
                }
            }
            Frame::PullText => {
                let st = self.clone();
                let tx = reply_tx.cloned();
                std::thread::Builder::new()
                    .name("cev-pull-text".into())
                    .spawn(move || {
                        st.pull_focused_gui_text(session_id, tx.as_ref());
                    })
                    .ok();
            }
            Frame::Pong { .. }
            | Frame::Welcome { .. }
            | Frame::StateSync { .. }
            | Frame::MediaSync { .. }
            | Frame::TextSync { .. }
            | Frame::VideoChunk { .. } => {}
        }
    }

    fn pull_focused_gui_text(&self, session_id: u32, reply_tx: Option<&mpsc::Sender<Vec<u8>>>) {
        let (window_id, app_id) = self.focused_window_meta();
        if is_terminal_app_id(&app_id) {
            let json = serde_json::json!({
                "kind": "pull",
                "ok": false,
                "error": "Terminal prompt cannot be pulled",
                "window_id": window_id,
                "app_id": app_id,
            })
            .to_string();
            self.send_text_sync_to(session_id, reply_tx, &json);
            return;
        }

        let wayland_disp = if std::env::var_os("WAYLAND_DISPLAY").is_none() {
            detect_wayland_display()
        } else {
            None
        };

        let mut paste_prev = std::process::Command::new("wl-paste");
        paste_prev.arg("--no-newline");
        if let Some(ref d) = wayland_disp {
            paste_prev.env("WAYLAND_DISPLAY", d);
        }
        let prev_clip = paste_prev
            .output()
            .ok()
            .filter(|o| o.status.success())
            .map(|o| o.stdout);

        let mut clear_cmd = std::process::Command::new("wl-copy");
        clear_cmd
            .arg("--clear")
            .stdout(std::process::Stdio::null())
            .stderr(std::process::Stdio::null());
        if let Some(ref d) = wayland_disp {
            clear_cmd.env("WAYLAND_DISPLAY", d);
        }
        let clear_ok = clear_cmd.status().map(|s| s.success()).unwrap_or(false);

        if !clear_ok {
            let json = serde_json::json!({
                "kind": "pull",
                "ok": false,
                "error": "wl-clipboard unavailable",
                "window_id": window_id,
                "app_id": app_id,
            })
            .to_string();
            self.send_text_sync_to(session_id, reply_tx, &json);
            return;
        }

        {
            let Ok(mut ui) = self.uinput.lock() else {
                return;
            };
            let _ = ui.key_combo(
                cev_proto::keycode::MOD_LCTRL,
                1,
                &[cev_proto::keycode::KEY_A, 0, 0, 0],
            );
        }
        std::thread::sleep(Duration::from_millis(25));
        {
            let Ok(mut ui) = self.uinput.lock() else {
                return;
            };
            let _ = ui.key_combo(
                cev_proto::keycode::MOD_LCTRL,
                1,
                &[cev_proto::keycode::KEY_C, 0, 0, 0],
            );
        }

        let mut pulled = String::new();
        for _ in 0..10 {
            std::thread::sleep(Duration::from_millis(15));
            let mut paste_cmd = std::process::Command::new("wl-paste");
            paste_cmd.arg("--no-newline");
            if let Some(ref d) = wayland_disp {
                paste_cmd.env("WAYLAND_DISPLAY", d);
            }
            if let Ok(out) = paste_cmd.output() {
                if out.status.success() {
                    pulled = String::from_utf8_lossy(&out.stdout).into_owned();
                    break;
                }
            }
        }

        if !pulled.is_empty() {
            if let Ok(mut ui) = self.uinput.lock() {
                let _ = ui.key_step(cev_proto::keycode::KEY_RIGHT);
            }
        }

        if let Some(bytes) = prev_clip {
            let mut restore_cmd = std::process::Command::new("wl-copy");
            restore_cmd
                .stdin(std::process::Stdio::piped())
                .stdout(std::process::Stdio::null())
                .stderr(std::process::Stdio::null());
            if let Some(ref d) = wayland_disp {
                restore_cmd.env("WAYLAND_DISPLAY", d);
            }
            if let Ok(mut child) = restore_cmd.spawn() {
                if let Some(mut stdin) = child.stdin.take() {
                    let _ = stdin.write_all(&bytes);
                }
                let _ = child.wait();
            }
        }

        let json = serde_json::json!({
            "kind": "pull",
            "ok": true,
            "text": pulled,
            "window_id": window_id,
            "app_id": app_id,
        })
        .to_string();
        self.send_text_sync_to(session_id, reply_tx, &json);
    }
}

pub fn is_terminal_app_id(app_id: &str) -> bool {
    matches!(
        app_id.trim().to_ascii_lowercase().as_str(),
        "foot"
            | "footclient"
            | "kitty"
            | "alacritty"
            | "wezterm"
            | "org.wezfurlong.wezterm"
            | "ghostty"
            | "com.mitchellh.ghostty"
            | "konsole"
            | "org.kde.konsole"
            | "gnome-terminal"
            | "org.gnome.terminal"
            | "xterm"
            | "st"
            | "rio"
            | "tilix"
            | "terminator"
    )
}

pub fn find_adb_bin() -> Option<std::path::PathBuf> {
    if let Some(p) = find_in_path("adb") {
        return Some(p);
    }
    if let Some(home) = std::env::var_os("HOME") {
        let sdk_adb = std::path::PathBuf::from(home).join("Android/Sdk/platform-tools/adb");
        if sdk_adb.exists() {
            return Some(sdk_adb);
        }
    }
    let sys_adb = std::path::PathBuf::from("/usr/bin/adb");
    if sys_adb.exists() {
        return Some(sys_adb);
    }
    None
}

fn read_sysfs_usb_serials() -> Vec<String> {
    let mut serials = Vec::new();
    let Ok(entries) = std::fs::read_dir("/sys/bus/usb/devices") else {
        return serials;
    };
    for entry in entries.flatten() {
        let p = entry.path().join("serial");
        if let Ok(s) = std::fs::read_to_string(p) {
            let trimmed = s.trim();
            if !trimmed.is_empty() && !trimmed.contains(':') {
                serials.push(trimmed.to_string());
            }
        }
    }
    serials.sort();
    serials
}

fn spawn_auto_adb_watcher(port: u16) {
    std::thread::Builder::new()
        .name("cev-auto-adb".into())
        .spawn(move || {
            let adb = find_adb_bin();
            let mut active_serials: HashSet<String> = HashSet::new();
            let mut last_usb_serials: Vec<String> = Vec::new();
            let mut last_full_check = Instant::now() - Duration::from_secs(60);
            let spec = format!("tcp:{port}");
            loop {
                let Some(ref adb_bin) = adb else {
                    std::thread::sleep(Duration::from_secs(10));
                    continue;
                };
                let usb_serials = read_sysfs_usb_serials();
                let usb_changed = usb_serials != last_usb_serials;
                let periodic_due = last_full_check.elapsed() >= Duration::from_secs(30);

                if usb_changed || periodic_due {
                    last_usb_serials = usb_serials;
                    last_full_check = Instant::now();
                    if let Ok(out) = std::process::Command::new(adb_bin).arg("devices").output() {
                        if out.status.success() {
                            let text = String::from_utf8_lossy(&out.stdout);
                            let mut current = HashSet::new();
                            for line in text.lines().skip(1) {
                                let mut parts = line.split_whitespace();
                                if let (Some(serial), Some(state)) = (parts.next(), parts.next()) {
                                    if state == "device" {
                                        current.insert(serial.to_string());
                                    }
                                }
                            }
                            for serial in &current {
                                let needs_reverse = !active_serials.contains(serial) || {
                                    std::process::Command::new(adb_bin)
                                        .args(["-s", serial, "reverse", "--list"])
                                        .output()
                                        .map(|o| {
                                            !String::from_utf8_lossy(&o.stdout).contains(&spec)
                                        })
                                        .unwrap_or(false)
                                };
                                if needs_reverse {
                                    if let Ok(res) = std::process::Command::new(adb_bin)
                                        .args(["-s", serial, "reverse", &spec, &spec])
                                        .output()
                                    {
                                        if res.status.success() {
                                            eprintln!(
                                                "[cevd] auto-adb reverse {spec} active for {serial}"
                                            );
                                        }
                                    }
                                }
                            }
                            active_serials = current;
                        }
                    }
                }
                std::thread::sleep(Duration::from_millis(2000));
            }
        })
        .ok();
}

pub fn read_hostname() -> String {
    std::fs::read_to_string("/etc/hostname")
        .ok()
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| "arch-niri".to_string())
}

pub fn run_server(
    cfg: CeVConfig,
    psk: [u8; 32],
    open_pair: bool,
    auto_adb: bool,
) -> Result<(), String> {
    let uinput = VirtualInput::new(
        cfg.mouse_sensitivity,
        cfg.scroll_sensitivity,
        cfg.natural_scroll,
    )
    .map_err(|e| format!("failed to open /dev/uinput: {e} (is user in `input` group?)"))?;
    let compositor = CompositorClient::new();
    let mut macros = HashMap::new();
    for m in &cfg.macros {
        macros.insert(m.name.clone(), m.clone());
    }

    let latest_niri_json = Arc::new(Mutex::new(String::new()));
    let latest_media_json = Arc::new(Mutex::new(String::new()));
    let media_wake = Arc::new((Mutex::new(false), Condvar::new()));
    let cached_center = Arc::new(AtomicU64::new(pack_center_norm(32767, 32767)));
    let has_active_clients = Arc::new(AtomicBool::new(false));
    let state = Arc::new(SharedState {
        cfg: cfg.clone(),
        psk,
        cipher: SessionCipher::new(&psk, 2),
        uinput: Mutex::new(uinput),
        compositor,
        macros,
        latest_niri_json: latest_niri_json.clone(),
        latest_media_json: latest_media_json.clone(),
        media_wake: media_wake.clone(),
        cached_center: cached_center.clone(),
        has_active_clients: has_active_clients.clone(),
        tcp_clients: Mutex::new(Vec::new()),
        udp_sessions: Mutex::new(HashMap::new()),
        udp_tx: Mutex::new(None),
        next_client_id: AtomicU64::new(1),
        pairing: Mutex::new(None),
        hostname: read_hostname(),
        pairing_enrollment: Mutex::new(()),
        tcp_send_order: Mutex::new(()),
        remote_display: Mutex::new(crate::remote_display::RemoteDisplay::new()),
        video_stream: Mutex::new(None),
        active_view_wayland: Mutex::new(None),
        couch: Default::default(),
        lens: Default::default(),
        registry_cache: Mutex::new(RegistryCache::default()),
        touch_inject_us: AtomicU64::new(0),
        device_registry_path: crate::config::config_dir().join("devices.json"),
    });

    if open_pair {
        let pin = state.open_pairing_window(300)?;
        print_pairing_banner(&state.hostname, cfg.port, &state.qr_key()?, Some(&pin));
    } else {
        eprintln!(
            "[cevd] listening on 0.0.0.0:{} (UDP+TCP), discovery={}, wm={}, auto_adb={}",
            cfg.port,
            if cfg.discoverable {
                format!("udp:{}", cfg.discovery_port)
            } else {
                "off".into()
            },
            state.compositor.active_kind().as_str(),
            auto_adb
        );
    }

    // Compositor live state watcher (Niri or Hyprland)
    {
        let st = state.clone();
        spawn_compositor_watcher(
            cfg.macros.clone(),
            latest_niri_json,
            cached_center,
            Arc::new(move |json| {
                st.broadcast_state_sync(json);
            }),
        );
    }

    // Hardware video stream pump (Wayland screencopy -> NVENC -> VideoChunk)
    spawn_video_pump(state.clone());

    // PipeWire + MPRIS live media watcher
    {
        let st = state.clone();
        spawn_media_watcher(
            latest_media_json,
            media_wake,
            has_active_clients,
            Arc::new(move |json| {
                st.broadcast_media_sync(json);
            }),
        );
    }

    // Physical desktop input + Wayland text-box switch desync watchers
    {
        let st = state.clone();
        spawn_physical_input_watcher(Arc::new(move |reason| {
            if st.has_active_clients.load(Ordering::Relaxed) {
                st.emit_desync(reason);
            }
        }));
    }
    {
        let st_target = state.clone();
        let st_desync = state.clone();
        let st_focus = state.clone();
        let st_empty = state.clone();
        spawn_wayland_im_watcher(
            Arc::new(move || {
                let name = st_target
                    .active_view_wayland
                    .lock()
                    .ok()
                    .and_then(|g| g.clone())?;
                let runtime = std::env::var_os("XDG_RUNTIME_DIR")
                    .map(std::path::PathBuf::from)
                    .unwrap_or_else(|| {
                        std::path::PathBuf::from(format!("/run/user/{}", unsafe { libc::getuid() }))
                    });
                Some((runtime.join(&name), format!("view:{name}")))
            }),
            Arc::new(move |reason| {
                if st_desync.has_active_clients.load(Ordering::Relaxed) {
                    st_desync.emit_desync(reason);
                }
            }),
            Arc::new(move |active| {
                let wayland_view = st_focus
                    .active_view_wayland
                    .lock()
                    .ok()
                    .and_then(|g| g.clone())
                    .is_some();
                if !wayland_view {
                    return;
                }
                let json = serde_json::json!({"kind": "text_focus", "active": active}).to_string();
                st_focus.send_display_owner_text(&json);
            }),
            Arc::new(move |empty| {
                let json = serde_json::json!({"kind":"text_empty", "empty":empty}).to_string();
                st_empty.send_display_owner_text(&json);
            }),
        );
    }

    // Auto-ADB reverse watcher
    if auto_adb {
        spawn_auto_adb_watcher(cfg.port);
    }

    // Control Unix socket for `cevd pair` / `cevd status`
    spawn_control_socket(state.clone());

    // LAN discovery responder
    if cfg.discoverable {
        spawn_discovery_responder(state.clone());
    }

    // UDP hot-path thread
    spawn_udp_loop(state.clone())?;

    // TCP listener on main thread
    let tcp_addr = format!("0.0.0.0:{}", cfg.port);
    let listener = TcpListener::bind(&tcp_addr).map_err(|e| format!("bind TCP {tcp_addr}: {e}"))?;

    for stream in listener.incoming() {
        match stream {
            Ok(stream) => {
                let st = state.clone();
                std::thread::Builder::new()
                    .name("cev-tcp-client".into())
                    .spawn(move || handle_tcp_client(st, stream))
                    .ok();
            }
            Err(e) => {
                eprintln!("[cevd] tcp accept error: {e}");
            }
        }
    }
    Ok(())
}

fn spawn_udp_loop(state: Arc<SharedState>) -> Result<(), String> {
    let addr = format!("0.0.0.0:{}", state.cfg.port);
    let sock = UdpSocket::bind(&addr).map_err(|e| format!("bind UDP {addr}: {e}"))?;
    unsafe {
        let fd = sock.as_raw_fd();
        let rcvbuf: libc::c_int = 262_144;
        libc::setsockopt(
            fd,
            libc::SOL_SOCKET,
            libc::SO_RCVBUF,
            &rcvbuf as *const _ as *const libc::c_void,
            std::mem::size_of::<libc::c_int>() as libc::socklen_t,
        );
        let sndbuf: libc::c_int = 524_288;
        libc::setsockopt(
            fd,
            libc::SOL_SOCKET,
            libc::SO_SNDBUF,
            &sndbuf as *const _ as *const libc::c_void,
            std::mem::size_of::<libc::c_int>() as libc::socklen_t,
        );
        let tos: libc::c_int = 0x10; // IPTOS_LOWDELAY
        libc::setsockopt(
            fd,
            libc::IPPROTO_IP,
            libc::IP_TOS,
            &tos as *const _ as *const libc::c_void,
            std::mem::size_of::<libc::c_int>() as libc::socklen_t,
        );
    }
    if let Ok(mut slot) = state.udp_tx.lock() {
        *slot = sock.try_clone().ok();
    }
    std::thread::Builder::new()
        .name("cev-udp".into())
        .spawn(move || {
            let mut buf = [0u8; MAX_PACKET_SIZE + 64];
            loop {
                let Ok((n, peer)) = sock.recv_from(&mut buf) else {
                    continue;
                };
                let Ok((_, sid, _)) = SessionCipher::peek_header(&buf[..n]) else {
                    continue;
                };
                if let Some(id) = state
                    .tcp_clients
                    .lock()
                    .ok()
                    .and_then(|c| c.iter().find(|c| c.sid == sid).and_then(|c| c.device_id))
                {
                    if !state.device_authorized(&id) {
                        continue;
                    }
                }
                let valid_epoch = state
                    .tcp_clients
                    .lock()
                    .ok()
                    .map(|clients| {
                        clients.iter().any(|c| {
                            c.sid == sid
                                && c.resume_epoch == crate::resume::epoch().load(Ordering::SeqCst)
                        })
                    })
                    .unwrap_or(false);
                if !valid_epoch {
                    continue;
                }
                let device_cipher = state.session_cipher(sid);
                let decoded = {
                    let mut sessions = state.udp_sessions.lock().unwrap();
                    let Some(replay) = sessions.get_mut(&sid) else {
                        continue;
                    };
                    match device_cipher
                        .as_deref()
                        .unwrap_or(&state.cipher)
                        .open_in_place_any_session(
                            Direction::ClientToServer,
                            &mut buf[..n],
                            replay,
                            false,
                        ) {
                        Ok((_flags, _sid, pt)) => Some(pt.len()),
                        Err(CryptoError::ReplayOrStale) | Err(_) => None,
                    }
                };
                if let Some(pt_len) = decoded {
                    // Remember the client's authenticated UDP peer address so low-latency
                    // video can stream directly on the same port-49152 UDP socket.
                    if let Ok(mut clients) = state.tcp_clients.lock() {
                        if let Some(c) = clients.iter_mut().find(|c| c.sid == sid) {
                            c.udp_peer = Some(peer);
                        }
                    }
                    let pt =
                        &buf[cev_proto::crypto::HEADER_LEN..cev_proto::crypto::HEADER_LEN + pt_len];
                    if let Ok(frame) = Frame::decode(pt) {
                        state.handle_frame(sid, frame, None, Some((&sock, peer)));
                    }
                }
            }
        })
        .map_err(|e| format!("spawn udp thread: {e}"))?;
    Ok(())
}

#[derive(Serialize)]
struct DiscoveryReply<'a> {
    magic: &'a str,
    name: &'a str,
    port: u16,
    niri: bool,
    pairing: bool,
    proto: u8,
}

/// True when `addr` lies in Tailscale's CGNAT range (100.64.0.0/10), including IPv4-mapped IPv6.
fn is_tailscale_ip(addr: SocketAddr) -> bool {
    let ip = match addr.ip() {
        std::net::IpAddr::V4(v4) => v4,
        std::net::IpAddr::V6(v6) => match v6.to_ipv4_mapped() {
            Some(v4) => v4,
            None => return false,
        },
    };
    let oct = ip.octets();
    oct[0] == 100 && (64..=127).contains(&oct[1])
}

#[derive(Clone, Copy, Debug)]
struct StreamPreset {
    name: &'static str,
    fps: u32,
    bitrate_kbps: u32,
    max_width: u32,
    gop_frames: u32,
    codec: crate::video_stream::VideoCodec,
    transport: StreamTransport,
    backlog_ms: u32,
}

fn stream_preset(name: &str, is_tailscale: bool) -> StreamPreset {
    use crate::video_stream::VideoCodec::{H264, Hevc};
    let lower = name.to_ascii_lowercase();
    let resolved = match lower.as_str() {
        "auto" => {
            if is_tailscale {
                "tailscale"
            } else {
                "lan"
            }
        }
        other => other,
    };
    match resolved {
        "ultra" => StreamPreset {
            name: "ultra",
            fps: 120,
            bitrate_kbps: 14_000,
            max_width: 0,
            gop_frames: 60,
            codec: Hevc,
            transport: StreamTransport::Tcp,
            backlog_ms: 120,
        },
        "high" => StreamPreset {
            name: "ultra",
            fps: 120,
            bitrate_kbps: 12_000,
            max_width: 0,
            gop_frames: 60,
            codec: H264,
            transport: StreamTransport::Tcp,
            backlog_ms: 120,
        },
        "tailscale" | "ts" => StreamPreset {
            name: "tailscale",
            fps: 60,
            bitrate_kbps: 4_500,
            max_width: 1600,
            gop_frames: 30,
            codec: Hevc,
            transport: StreamTransport::Udp,
            backlog_ms: 100,
        },
        "balanced" | "bal" => StreamPreset {
            name: "balanced",
            fps: 60,
            bitrate_kbps: 5_000,
            max_width: 1600,
            gop_frames: 30,
            codec: H264,
            transport: StreamTransport::Tcp,
            backlog_ms: 120,
        },
        "low" | "saver" => StreamPreset {
            name: "low",
            fps: 30,
            bitrate_kbps: 1_800,
            max_width: 1280,
            gop_frames: 30,
            codec: Hevc,
            transport: StreamTransport::Udp,
            backlog_ms: 100,
        },
        _ => StreamPreset {
            name: "lan",
            fps: 90,
            bitrate_kbps: 9_000,
            max_width: 1920,
            gop_frames: 45,
            codec: H264,
            transport: StreamTransport::Tcp,
            backlog_ms: 120,
        },
    }
}

fn resolve_stream_preset(
    name: &str,
    transport_override: &str,
    codec_override: &str,
    is_tailscale: bool,
) -> StreamPreset {
    let mut preset = stream_preset(name, is_tailscale);
    match transport_override.to_ascii_lowercase().as_str() {
        "tcp" => preset.transport = StreamTransport::Tcp,
        "udp" => preset.transport = StreamTransport::Udp,
        _ => {}
    }
    match codec_override.to_ascii_lowercase().as_str() {
        "h264" => preset.codec = crate::video_stream::VideoCodec::H264,
        "hevc" | "h265" => preset.codec = crate::video_stream::VideoCodec::Hevc,
        _ => {}
    }
    preset
}

/// Video backlog limit: allow at most `backlog_ms` of encoded video to sit queued across
/// userspace + kernel TCP send buffer (minimum 48 KB) so slow links never pile up seconds of lag.
fn video_backlog_limit_ms(bitrate_kbps: u32, backlog_ms: u32) -> usize {
    ((bitrate_kbps as usize) * 1000 / 8 * (backlog_ms as usize) / 1000).max(49_152)
}

enum PumpAction {
    Idle,
    Frames((u32, [u8; 32]), Vec<crate::video_stream::EncodedFrame>, usize, StreamTransport),
    Stop(u32, Option<String>),
}

fn spawn_video_pump(state: Arc<SharedState>) {
    std::thread::Builder::new()
        .name("cev-video-pump".into())
        .spawn(move || {
            let mut drop_until_keyframe = false;
            let mut last_owner: Option<(u32, [u8; 32])> = None;
            let mut udp_plain = vec![0u8; 13 + VIDEO_UDP_CHUNK_MAX];
            let mut udp_sealed = vec![0u8; 13 + VIDEO_UDP_CHUNK_MAX + 64];
            loop {
                let action = {
                    let mut guard = match state.video_stream.lock() {
                        Ok(g) => g,
                        Err(_) => {
                            std::thread::sleep(Duration::from_millis(20));
                            continue;
                        }
                    };
                    let Some(session) = guard.as_mut() else {
                        drop(guard);
                        std::thread::sleep(Duration::from_millis(20));
                        continue;
                    };
                    let owner = (session.owner_sid, session.owner_device);
                    let transport = session.transport;
                    if last_owner != Some(owner) {
                        last_owner = Some(owner);
                        drop_until_keyframe = false;
                    }
                    match session.stream.recv_timeout(Duration::from_millis(5)) {
                        Ok(first) => {
                            let limit = video_backlog_limit_ms(
                                session.stream.bitrate_kbps,
                                session.backlog_ms,
                            );
                            let mut frames = vec![first];
                            while let Ok(next) = session.stream.try_recv() {
                                frames.push(next);
                                if frames.len() >= 16 {
                                    break;
                                }
                            }
                            // Latest-wins: when a burst is already queued, jump to the newest
                            // keyframe and discard everything before it (P-frames after a gap
                            // are undecodable). If the burst has no keyframe, wait for the next.
                            if frames.len() > 1 {
                                if let Some(idx) = frames.iter().rposition(|f| f.keyframe) {
                                    frames.drain(..idx);
                                } else {
                                    drop_until_keyframe = true;
                                    frames.clear();
                                }
                            }
                            PumpAction::Frames(owner, frames, limit, transport)
                        }
                        Err(RecvTimeoutError::Timeout) => {
                            if let Some(error) = session.stream.error() {
                                PumpAction::Stop(owner.0, Some(error))
                            } else if session.stream.is_stopped() {
                                PumpAction::Stop(owner.0, Some("stream stopped".into()))
                            } else {
                                PumpAction::Idle
                            }
                        }
                        Err(RecvTimeoutError::Disconnected) => {
                            PumpAction::Stop(owner.0, Some("stream ended".into()))
                        }
                    }
                };
                match action {
                    PumpAction::Idle => {}
                    PumpAction::Stop(sid, error) => {
                        state.stop_video_stream();
                        last_owner = None;
                        if let Some(tx) = state
                            .tcp_clients
                            .lock()
                            .ok()
                            .and_then(|c| c.iter().find(|c| c.sid == sid).map(|c| c.tx.clone()))
                        {
                            let json = serde_json::json!({
                                "kind":"display_stream",
                                "active":false,
                                "error":error,
                            })
                            .to_string();
                            state.send_text_sync_to(sid, Some(&tx), &json);
                        }
                    }
                    PumpAction::Frames((sid, device), frames, backlog_limit, transport) => {
                        let authorized = state.device_authorized(&device);
                        let target = state.tcp_clients.lock().ok().and_then(|clients| {
                            clients
                                .iter()
                                .find(|c| {
                                    c.sid == sid
                                        && c.device_id == Some(device)
                                        && c.cipher.is_some()
                                        && c.active
                                        && c.resume_epoch
                                            == crate::resume::epoch().load(Ordering::SeqCst)
                                })
                                .map(|c| {
                                    (
                                        c.tx.clone(),
                                        c.queued_bytes.clone(),
                                        c.kernel_outq.clone(),
                                        c.udp_peer,
                                        c.cipher.clone(),
                                    )
                                })
                        });
                        let Some((tx, queued, kernel_outq, udp_peer, device_cipher)) =
                            target.filter(|_| authorized)
                        else {
                            state.stop_video_stream();
                            last_owner = None;
                            if let Some(tx) = state.tcp_clients.lock().ok().and_then(|c| {
                                c.iter().find(|c| c.sid == sid).map(|c| c.tx.clone())
                            }) {
                                let json = serde_json::json!({
                                    "kind":"display_stream",
                                    "active":false,
                                    "error":"owner disconnected or unauthorized",
                                })
                                .to_string();
                                state.send_text_sync_to(sid, Some(&tx), &json);
                            }
                            continue;
                        };
                        let udp_sock = if transport == StreamTransport::Udp && udp_peer.is_some() {
                            state.udp_tx.lock().ok().and_then(|g| g.as_ref().and_then(|s| s.try_clone().ok()))
                        } else {
                            None
                        };
                        let use_udp = udp_sock.is_some() && udp_peer.is_some();
                        for frame in frames {
                            if !use_udp {
                                let total_backlog = queued
                                    .load(Ordering::Relaxed)
                                    .saturating_add(kernel_outq.load(Ordering::Relaxed));
                                if total_backlog > backlog_limit {
                                    drop_until_keyframe = true;
                                }
                            }
                            if drop_until_keyframe {
                                if !frame.keyframe {
                                    continue;
                                }
                                drop_until_keyframe = false;
                            }
                            let chunk_max = if use_udp {
                                VIDEO_UDP_CHUNK_MAX
                            } else {
                                VIDEO_CHUNK_MAX
                            };
                            let chunks: Vec<&[u8]> = frame.data.chunks(chunk_max).collect();
                            let count = chunks.len();
                            if count == 0 || count > u16::MAX as usize {
                                continue;
                            }
                            let flags = if frame.keyframe {
                                VIDEO_FLAG_KEYFRAME
                            } else {
                                0
                            };
                            let codec_wire = frame.codec.wire_id();
                            if let (Some(sock), Some(peer)) = (udp_sock.as_ref(), udp_peer) {
                                let cipher = device_cipher.as_deref().unwrap_or(&state.cipher);
                                for (index, chunk) in chunks.into_iter().enumerate() {
                                    let chunk_frame = Frame::VideoChunk {
                                        seq: frame.seq,
                                        flags,
                                        codec: codec_wire,
                                        chunk_index: index as u16,
                                        chunk_count: count as u16,
                                        payload: chunk,
                                    };
                                    if let Ok(plen) = chunk_frame.encode(&mut udp_plain) {
                                        if let Ok(slen) = cipher.seal_into_session(
                                            Direction::ServerToClient,
                                            sid,
                                            FLAG_DATA,
                                            &udp_plain[..plen],
                                            &mut udp_sealed,
                                        ) {
                                            let _ = sock.send_to(&udp_sealed[..slen], peer);
                                        }
                                    }
                                }
                            } else {
                                for (index, chunk) in chunks.into_iter().enumerate() {
                                    let chunk_frame = Frame::VideoChunk {
                                        seq: frame.seq,
                                        flags,
                                        codec: codec_wire,
                                        chunk_index: index as u16,
                                        chunk_count: count as u16,
                                        payload: chunk,
                                    };
                                    state.send_frame_counted_to(
                                        sid,
                                        &tx,
                                        &chunk_frame,
                                        3 + 13 + chunk.len(),
                                        &queued,
                                    );
                                }
                            }
                        }
                    }
                }
            }
        })
        .ok();
}

fn spawn_discovery_responder(state: Arc<SharedState>) {
    let port = state.cfg.discovery_port;
    std::thread::Builder::new()
        .name("cev-disc".into())
        .spawn(move || {
            let Ok(sock) = UdpSocket::bind(("0.0.0.0", port)) else {
                eprintln!("[cevd] warning: could not bind discovery UDP :{port}");
                return;
            };
            let _ = sock.set_broadcast(true);
            let mut buf = [0u8; 128];
            loop {
                let Ok((n, peer)) = sock.recv_from(&mut buf) else {
                    continue;
                };
                if n >= DISCOVERY_MAGIC.len() && &buf[..DISCOVERY_MAGIC.len()] == DISCOVERY_MAGIC {
                    let reply = DiscoveryReply {
                        magic: "CEV_DISC_V1",
                        name: &state.hostname,
                        port: state.cfg.port,
                        niri: state.compositor.is_available(),
                        pairing: state.is_pairing_active(),
                        proto: PROTO_VERSION,
                    };
                    if let Ok(json) = serde_json::to_vec(&reply) {
                        let _ = sock.send_to(&json, peer);
                    }
                }
            }
        })
        .ok();
}

fn spawn_control_socket(state: Arc<SharedState>) {
    let path = control_socket_path();
    let _ = std::fs::remove_file(&path);
    if let Some(parent) = path.parent() {
        let _ = std::fs::create_dir_all(parent);
    }
    let Ok(listener) = UnixListener::bind(&path) else {
        return;
    };
    std::thread::Builder::new()
        .name("cev-ctl".into())
        .spawn(move || {
            for conn in listener.incoming().flatten() {
                handle_ctl_conn(&state, conn);
            }
        })
        .ok();
}

fn handle_ctl_conn(state: &SharedState, mut stream: UnixStream) {
    let mut reader = BufReader::new(stream.try_clone().unwrap());
    let mut line = String::new();
    if reader.read_line(&mut line).is_err() {
        return;
    }
    let cmd = line.trim();
    if cmd == "PAIR" {
        match state
            .open_pairing_window(180)
            .and_then(|pin| state.qr_key().map(|key| (key, pin)))
        {
            Ok((key, pin)) => {
                let resp = serde_json::json!({
                    "ok": true,
                    "pin": pin,
                    "port": state.cfg.port,
                    "hostname": state.hostname,
                    "psk_hex": encode_hex(&key),
                });
                let _ = writeln!(stream, "{resp}");
            }
            Err(e) => {
                let _ = writeln!(stream, "{{\"ok\":false,\"error\":{:?}}}", e);
            }
        }
    } else if matches!(cmd, "COUCH desk" | "COUCH status") {
        let reply = state.couch.reply(0, &cmd[6..]);
        let _ = writeln!(stream, "{reply}");
    } else if cmd == "STATUS" {
        let clients = state.tcp_clients.lock().unwrap().len();
        let resp = serde_json::json!({
            "ok": true,
            "hostname": state.hostname,
            "port": state.cfg.port,
            "niri": state.compositor.is_available(),
            "compositor": state.compositor.active_kind().as_str(),
            "tcp_clients": clients,
            "pairing": state.is_pairing_active(),
        });
        let _ = writeln!(stream, "{resp}");
    }
}

fn write_tcp_frame(stream: &mut TcpStream, payload: &[u8]) -> std::io::Result<()> {
    let len_bytes = (payload.len() as u16).to_le_bytes();
    // Write 2-byte length prefix + payload in a single vectored syscall without heap alloc.
    let mut header_off = 0usize;
    let mut payload_off = 0usize;
    while header_off < 2 || payload_off < payload.len() {
        let h = &len_bytes[header_off..];
        let p = &payload[payload_off..];
        let n = if !h.is_empty() {
            stream.write_vectored(&[IoSlice::new(h), IoSlice::new(p)])?
        } else {
            stream.write(p)?
        };
        if n == 0 {
            return Err(std::io::Error::new(
                std::io::ErrorKind::WriteZero,
                "failed to write tcp frame",
            ));
        }
        let h_rem = 2 - header_off;
        if n <= h_rem {
            header_off += n;
        } else {
            header_off = 2;
            payload_off += n - h_rem;
        }
    }
    Ok(())
}

fn tcp_kernel_outq(stream: &TcpStream) -> usize {
    let mut outq: libc::c_int = 0;
    let rc = unsafe { libc::ioctl(stream.as_raw_fd(), libc::TIOCOUTQ, &mut outq) };
    if rc == 0 && outq > 0 {
        outq as usize
    } else {
        0
    }
}

fn read_tcp_frame(stream: &mut TcpStream, buf: &mut Vec<u8>) -> std::io::Result<bool> {
    let mut len_bytes = [0u8; 2];
    match stream.read_exact(&mut len_bytes) {
        Ok(()) => {}
        Err(e) if e.kind() == std::io::ErrorKind::UnexpectedEof => return Ok(false),
        Err(e) => return Err(e),
    }
    let len = u16::from_le_bytes(len_bytes) as usize;
    if len == 0 || len > 65535 {
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidData,
            "invalid frame length",
        ));
    }
    buf.resize(len, 0);
    stream.read_exact(buf)?;
    Ok(true)
}

fn enable_tcp_keepalive(stream: &TcpStream) {
    unsafe {
        let fd = stream.as_raw_fd();
        let on: libc::c_int = 1;
        let idle: libc::c_int = 10;
        let intvl: libc::c_int = 5;
        let cnt: libc::c_int = 3;
        let len = std::mem::size_of::<libc::c_int>() as libc::socklen_t;
        libc::setsockopt(
            fd,
            libc::SOL_SOCKET,
            libc::SO_KEEPALIVE,
            &on as *const _ as *const libc::c_void,
            len,
        );
        libc::setsockopt(
            fd,
            libc::IPPROTO_TCP,
            libc::TCP_KEEPIDLE,
            &idle as *const _ as *const libc::c_void,
            len,
        );
        libc::setsockopt(
            fd,
            libc::IPPROTO_TCP,
            libc::TCP_KEEPINTVL,
            &intvl as *const _ as *const libc::c_void,
            len,
        );
        libc::setsockopt(
            fd,
            libc::IPPROTO_TCP,
            libc::TCP_KEEPCNT,
            &cnt as *const _ as *const libc::c_void,
            len,
        );
        // Mark interactive low-delay TOS and cap unsent kernel TCP bytes so Tailscale links
        // cannot accumulate megabytes of stale video frames inside the socket buffer.
        let tos: libc::c_int = 0x10; // IPTOS_LOWDELAY
        libc::setsockopt(
            fd,
            libc::IPPROTO_IP,
            libc::IP_TOS,
            &tos as *const _ as *const libc::c_void,
            len,
        );
        let lowat: libc::c_int = 32 * 1024;
        libc::setsockopt(
            fd,
            libc::IPPROTO_TCP,
            libc::TCP_NOTSENT_LOWAT,
            &lowat as *const _ as *const libc::c_void,
            len,
        );
    }
}

fn handle_tcp_client(state: Arc<SharedState>, mut stream: TcpStream) {
    let _ = stream.set_nodelay(true);
    let _ = stream.set_read_timeout(Some(Duration::from_secs(15)));
    enable_tcp_keepalive(&stream);
    let peer = stream.peer_addr().ok();

    let mut first = Vec::with_capacity(256);
    match read_tcp_frame(&mut stream, &mut first) {
        Ok(true) => {}
        _ => return,
    }

    if first.first() == Some(&PAIR_MAGIC) {
        handle_pairing_session(&state, &mut stream, &first);
        return;
    }

    // Resolve a unique device credential by authenticated decryption of Hello.
    if state
        .tcp_clients
        .lock()
        .map(|c| c.len() >= 16)
        .unwrap_or(true)
    {
        return;
    }
    let mut selected_cipher = None;
    let mut selected_device = None;
    let mut qr_pending = false;
    let mut fresh_session = false;
    if first.first() == Some(&0xCF) {
        if first.len() != 49 {
            return;
        }
        let mut id = [0u8; 32];
        id.copy_from_slice(&first[1..33]);
        let mut cn = [0u8; 16];
        cn.copy_from_slice(&first[33..49]);
        let registry = match crate::device_store::Registry::load(&state.device_registry_path) {
            Ok(r) => r,
            Err(_) => return,
        };
        let key = registry
            .devices
            .iter()
            .find(|d| cev_proto::crypto::decode_hex_32(&d.id) == Some(id))
            .and_then(|d| d.credential.as_deref())
            .and_then(cev_proto::crypto::decode_hex_32)
            .or_else(|| {
                let key = state
                    .qr_key()
                    .ok()
                    .filter(|k| cev_proto::crypto::device_key_id(k) == id)?;
                qr_pending = true;
                Some(key)
            })
            .or_else(|| {
                if cev_proto::crypto::device_key_id(&state.psk) == id {
                    Some(state.psk)
                } else {
                    None
                }
            });
        let Some(key) = key else { return };
        let Ok(sn) = random_bytes::<16>() else { return };
        let mut challenge = vec![0xCF];
        challenge.extend_from_slice(&sn);
        if write_tcp_frame(&mut stream, &challenge).is_err() {
            return;
        }
        let session_key = derive_pairing_key(&key, &cn, &sn, "cev-session-v2");
        selected_cipher = Some(Arc::new(SessionCipher::new(&session_key, 2)));
        if key != state.psk {
            selected_device = Some(id);
        }
        if !matches!(read_tcp_frame(&mut stream, &mut first), Ok(true)) {
            return;
        }
        fresh_session = true;
    }
    // Legacy shared-key input clients do not gain remote-desktop authority.
    // Unique credentials must use the fresh-key negotiation above.
    // New clients must use fresh connection keys. Shared-key legacy input is retained.
    if !fresh_session {
        selected_cipher = None;
        selected_device = None;
    }
    let client_id = state.next_client_id.fetch_add(1, Ordering::Relaxed);
    let (tx, rx) = mpsc::channel::<Vec<u8>>();
    let queued_bytes = Arc::new(AtomicUsize::new(0));
    let kernel_outq = Arc::new(AtomicUsize::new(0));
    let is_tailscale = peer.map(is_tailscale_ip).unwrap_or(false);
    {
        let mut clients = state.tcp_clients.lock().unwrap();
        clients.push(TcpClientEntry {
            id: client_id,
            sid: 0,
            active: true,
            tx: tx.clone(),
            queued_bytes: queued_bytes.clone(),
            kernel_outq: kernel_outq.clone(),
            udp_peer: None,
            is_tailscale,
            cipher: selected_cipher.clone(),
            device_id: selected_device,
            resume_epoch: crate::resume::epoch().load(Ordering::SeqCst),
        });
        state.has_active_clients.store(true, Ordering::Relaxed);
    }
    {
        let (lock, cvar) = &*state.media_wake;
        if let Ok(mut g) = lock.lock() {
            *g = true;
            cvar.notify_one();
        }
    }

    let mut writer_stream = match stream.try_clone() {
        Ok(s) => s,
        Err(_) => return,
    };
    let _ = writer_stream.set_write_timeout(Some(Duration::from_secs(5)));
    let writer_handle = std::thread::Builder::new()
        .name(format!("cev-tcp-tx-{client_id}"))
        .spawn(move || {
            while let Ok(pkt) = rx.recv() {
                let written = write_tcp_frame(&mut writer_stream, &pkt);
                let _ = queued_bytes
                    .fetch_update(Ordering::Relaxed, Ordering::Relaxed, |v| {
                        Some(v.saturating_sub(pkt.len()))
                    });
                kernel_outq.store(tcp_kernel_outq(&writer_stream), Ordering::Relaxed);
                if written.is_err() {
                    break;
                }
            }
        })
        .ok();

    let mut replay = ReplayWindow::new();
    let mut buf = first;
    let mut registered_sid: Option<u32> = None;
    let connection_epoch = crate::resume::epoch().load(Ordering::SeqCst);
    loop {
        if crate::resume::epoch().load(Ordering::SeqCst) != connection_epoch {
            break;
        }
        if let Some(id) = selected_device
            && !qr_pending
        {
            let enrolled = crate::device_store::Registry::load(&state.device_registry_path)
                .ok()
                .map(|r| {
                    r.devices
                        .iter()
                        .any(|d| cev_proto::crypto::decode_hex_32(&d.id) == Some(id))
                })
                .unwrap_or(false);
            if !enrolled {
                break;
            }
        }
        let cipher = selected_cipher.as_deref().unwrap_or(&state.cipher);
        match cipher.open_in_place_any_session(
            Direction::ClientToServer,
            &mut buf,
            &mut replay,
            true,
        ) {
            Ok((_flags, sid, pt)) => {
                if registered_sid.is_some_and(|registered| registered != sid) {
                    break;
                }
                if registered_sid.is_none()
                    && !matches!(
                        Frame::decode(pt),
                        Ok(Frame::Hello {
                            proto_ver: PROTO_VERSION,
                            ..
                        })
                    )
                {
                    break;
                }
                if registered_sid.is_none() {
                    // Do not enroll a QR merely because its public fingerprint was presented.
                    if qr_pending {
                        if selected_device.is_none_or(|id| state.enroll_qr(id).is_err()) {
                            break;
                        }
                        qr_pending = false;
                    }
                    let mut clients = state.tcp_clients.lock().unwrap();
                    if sid == 0 || clients.iter().any(|c| c.sid == sid && c.id != client_id) {
                        break;
                    }
                    let Some(client) = clients.iter_mut().find(|c| c.id == client_id) else {
                        break;
                    };
                    client.sid = sid;
                    drop(clients);
                    let _ = stream.set_read_timeout(None);
                    registered_sid = Some(sid);
                    {
                        let mut sessions = state.udp_sessions.lock().unwrap();
                        sessions.insert(sid, ReplayWindow::new());
                    }
                }
                if let Ok(frame) = Frame::decode(pt) {
                    state.handle_frame(sid, frame, Some(&tx), None);
                }
            }
            Err(e) => {
                eprintln!("[cevd] tcp auth/decode error from {peer:?}: {e:?}");
                break;
            }
        }
        match read_tcp_frame(&mut stream, &mut buf) {
            Ok(true) => {}
            _ => break,
        }
    }

    state.stop_video_stream();
    if let Ok(mut display) = state.remote_display.lock() {
        display.stop_video();
    }
    if let Some(sid) = registered_sid {
        state.couch.release(sid);
        state.lens.clear(sid);
        let mut sessions = state.udp_sessions.lock().unwrap();
        sessions.remove(&sid);
    }
    {
        let mut clients = state.tcp_clients.lock().unwrap();
        clients.retain(|c| c.id != client_id);
        state
            .has_active_clients
            .store(clients.iter().any(|c| c.active), Ordering::Relaxed);
    }
    drop(tx);
    if let Some(h) = writer_handle {
        let _ = h.join();
    }
    if let Ok(mut ui) = state.uinput.lock() {
        let _ = ui.release_all();
    }
    eprintln!("[cevd] tcp client {client_id} disconnected ({peer:?})");
}

fn send_pair_err(stream: &mut TcpStream, msg: &str) {
    let mut out = Vec::with_capacity(2 + msg.len());
    out.push(PAIR_MAGIC);
    out.push(PAIR_ERR);
    out.extend_from_slice(msg.as_bytes());
    let _ = write_tcp_frame(stream, &out);
}

fn handle_pairing_session(state: &SharedState, stream: &mut TcpStream, init_pkt: &[u8]) {
    let Ok(_enrollment_guard) = state.pairing_enrollment.try_lock() else {
        send_pair_err(stream, "Pairing already in progress");
        return;
    };
    if init_pkt.len() != 50 || init_pkt[1] != PAIR_INIT {
        send_pair_err(stream, "Malformed PairInit");
        return;
    }

    let pin = {
        let mut g = state.pairing.lock().unwrap();
        let Some(w) = g.as_mut() else {
            send_pair_err(stream, "Pairing not active on desktop (run `cevd pair`)");
            return;
        };
        if Instant::now() >= w.expires_at || w.attempts_left == 0 {
            *g = None;
            send_pair_err(stream, "Pairing window expired");
            return;
        }
        w.pin.clone()
    };

    let mut cli_pk_bytes = [0u8; 32];
    cli_pk_bytes.copy_from_slice(&init_pkt[2..34]);
    let mut cli_nonce = [0u8; 16];
    cli_nonce.copy_from_slice(&init_pkt[34..50]);

    let cli_pk = X25519PublicKey::from(cli_pk_bytes);
    let (srv_sk, srv_pk) = new_ephemeral_keypair();
    let Ok(srv_nonce) = random_bytes::<16>() else {
        send_pair_err(stream, "RNG failure");
        return;
    };

    let shared = srv_sk.diffie_hellman(&cli_pk);
    let auth_key = derive_pairing_key(shared.as_bytes(), &cli_nonce, &srv_nonce, &pin);
    let srv_mac = pairing_mac(&auth_key, b"srv", &cli_pk_bytes, srv_pk.as_bytes());

    let mut challenge = [0u8; 82];
    challenge[0] = PAIR_MAGIC;
    challenge[1] = PAIR_CHALLENGE;
    challenge[2..34].copy_from_slice(srv_pk.as_bytes());
    challenge[34..50].copy_from_slice(&srv_nonce);
    challenge[50..82].copy_from_slice(&srv_mac);
    if write_tcp_frame(stream, &challenge).is_err() {
        return;
    }

    let mut confirm = Vec::new();
    if !matches!(read_tcp_frame(stream, &mut confirm), Ok(true)) {
        return;
    }
    if confirm.len() != 34 || confirm[0] != PAIR_MAGIC || confirm[1] != PAIR_CONFIRM {
        send_pair_err(stream, "Malformed PairConfirm");
        return;
    }

    let expected_cli_mac = pairing_mac(&auth_key, b"cli", &cli_pk_bytes, srv_pk.as_bytes());
    if !ct_eq(&confirm[2..34], &expected_cli_mac) {
        let mut g = state.pairing.lock().unwrap();
        if let Some(w) = g.as_mut() {
            w.attempts_left = w.attempts_left.saturating_sub(1);
            if w.attempts_left == 0 {
                *g = None;
            }
        }
        send_pair_err(stream, "Invalid PIN");
        return;
    }

    let Ok(device_key) = random_bytes::<32>() else {
        send_pair_err(stream, "Device credential RNG failed");
        return;
    };
    let path = &state.device_registry_path;
    let enrollment = (|| -> Result<(), String> {
        let _lock = crate::device_store::lock(path)?;
        let mut registry = crate::device_store::Registry::load(&path)?;
        registry.enroll_credential(device_key)?;
        registry.save(&path)
    })();
    if enrollment.is_err() {
        send_pair_err(stream, "Device credential persistence failed");
        return;
    }
    let Ok(grant) = seal_psk_grant(&auth_key, &device_key) else {
        send_pair_err(stream, "Seal failed");
        return;
    };
    let mut resp = [0u8; 50];
    resp[0] = PAIR_MAGIC;
    resp[1] = PAIR_GRANT;
    resp[2..50].copy_from_slice(&grant);
    if write_tcp_frame(stream, &resp).is_ok() {
        eprintln!("[cevd] paired new device successfully!");
        let mut g = state.pairing.lock().unwrap();
        *g = None;
    }
}

fn is_virtual_iface(iface: &str) -> bool {
    let lower = iface.to_ascii_lowercase();
    lower == "lo"
        || lower.starts_with("docker")
        || lower.starts_with("br-")
        || lower.starts_with("veth")
        || lower.starts_with("virbr")
        || lower.starts_with("podman")
        || lower.starts_with("waydroid")
        || lower.starts_with("lxc")
        || lower.starts_with("cni")
        || lower.starts_with("flannel")
        || lower.starts_with("kube")
}

fn is_overlay_iface(iface: &str, ip: &str) -> bool {
    let lower = iface.to_ascii_lowercase();
    lower.starts_with("tailscale")
        || lower.starts_with("wg")
        || lower.starts_with("tun")
        || lower.starts_with("tap")
        || ip
            .parse::<std::net::Ipv4Addr>()
            .map(|v4| {
                let oct = v4.octets();
                oct[0] == 100 && (64..=127).contains(&oct[1])
            })
            .unwrap_or(false)
}

pub fn parse_lan_ips_from_ip_output(text: &str) -> Vec<String> {
    let mut lan = Vec::new();
    let mut overlay = Vec::new();
    for line in text.lines() {
        let parts: Vec<&str> = line.split_whitespace().collect();
        let Some(iface) = parts.get(1).copied() else {
            continue;
        };
        if is_virtual_iface(iface) {
            continue;
        }
        if let Some(idx) = parts.iter().position(|&p| p == "inet") {
            if let Some(cidr) = parts.get(idx + 1) {
                if let Some(ip) = cidr.split('/').next() {
                    if is_overlay_iface(iface, ip) {
                        if !overlay.iter().any(|x| x == ip) {
                            overlay.push(ip.to_string());
                        }
                    } else if !lan.iter().any(|x| x == ip) {
                        lan.push(ip.to_string());
                    }
                }
            }
        }
    }
    lan.extend(overlay);
    lan
}

pub fn detect_lan_ips() -> Vec<String> {
    if let Ok(out) = std::process::Command::new("ip")
        .args(["-4", "-o", "addr", "show", "scope", "global"])
        .output()
    {
        let text = String::from_utf8_lossy(&out.stdout);
        return parse_lan_ips_from_ip_output(&text);
    }
    Vec::new()
}

fn percent_encode_query(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for b in s.bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(b as char);
            }
            _ => {
                out.push('%');
                out.push_str(&format!("{b:02X}"));
            }
        }
    }
    out
}

pub fn build_pairing_uri(hostname: &str, port: u16, psk: &[u8; 32], ips: &[String]) -> String {
    let primary_ip = ips.first().map(|s| s.as_str()).unwrap_or("127.0.0.1");
    let hex = encode_hex(psk);
    let enc_name = percent_encode_query(hostname);
    if ips.len() > 1 {
        let joined = ips.join(",");
        format!("cev://{primary_ip}:{port}?k={hex}&n={enc_name}&ips={joined}")
    } else {
        format!("cev://{primary_ip}:{port}?k={hex}&n={enc_name}")
    }
}

pub fn print_pairing_banner(hostname: &str, port: u16, psk: &[u8; 32], pin: Option<&str>) {
    let ips = detect_lan_ips();
    let uri = build_pairing_uri(hostname, port, psk, &ips);

    println!("=== CeV Pairing: trusted devices can control and view your desktop ===");
    println!("Host: {hostname}  Port: {port}");
    if !ips.is_empty() {
        println!("IPs:  {}", ips.join(", "));
    }
    if let Some(p) = pin {
        println!("PIN:  {p}  (valid 3-5 min, 5 attempts)");
    }
    println!("URI:  {uri}");
    if let Ok(code) = qrcode::QrCode::new(uri.as_bytes()) {
        let rendered = code
            .render::<qrcode::render::unicode::Dense1x2>()
            .dark_color(qrcode::render::unicode::Dense1x2::Light)
            .light_color(qrcode::render::unicode::Dense1x2::Dark)
            .quiet_zone(true)
            .build();
        println!("{rendered}");
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use cev_proto::crypto::open_psk_grant;

    #[test]
    fn e2e_pairing_tcp_and_udp_roundtrip() {
        let psk = [0x5Au8; 32];
        let uinput = VirtualInput::new(1.0, 1.0, false).expect("uinput rw");
        let state = Arc::new(SharedState {
            cfg: CeVConfig::default(),
            psk,
            cipher: SessionCipher::new(&psk, 2),
            uinput: Mutex::new(uinput),
            compositor: CompositorClient::new(),
            macros: HashMap::new(),
            latest_niri_json: Arc::new(Mutex::new(String::new())),
            latest_media_json: Arc::new(Mutex::new(String::new())),
            media_wake: Arc::new((Mutex::new(false), Condvar::new())),
            cached_center: Arc::new(AtomicU64::new(pack_center_norm(32767, 32767))),
            has_active_clients: Arc::new(AtomicBool::new(false)),
            tcp_clients: Mutex::new(Vec::new()),
            udp_sessions: Mutex::new(HashMap::new()),
            udp_tx: Mutex::new(None),
            next_client_id: AtomicU64::new(1),
            pairing: Mutex::new(None),
            hostname: "test-host".into(),
            pairing_enrollment: Mutex::new(()),
            tcp_send_order: Mutex::new(()),
            remote_display: Mutex::new(crate::remote_display::RemoteDisplay::new()),
        video_stream: Mutex::new(None),
            active_view_wayland: Mutex::new(None),
            couch: Default::default(),
            lens: Default::default(),
            registry_cache: Mutex::new(RegistryCache::default()),
            touch_inject_us: AtomicU64::new(0),
            device_registry_path: std::env::temp_dir()
                .join(format!(
                    "cev-pairing-{}",
                    encode_hex(&random_bytes::<16>().unwrap())
                ))
                .join("devices.json"),
        });

        let pin = state.open_pairing_window(60).unwrap();

        let tcp_listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let tcp_addr = tcp_listener.local_addr().unwrap();
        let st_tcp = state.clone();
        std::thread::spawn(move || {
            for stream in tcp_listener.incoming().take(3).flatten() {
                let st = st_tcp.clone();
                std::thread::spawn(move || handle_tcp_client(st, stream));
            }
        });

        let udp_srv = UdpSocket::bind("127.0.0.1:0").unwrap();
        let udp_addr = udp_srv.local_addr().unwrap();
        let st_udp = state.clone();
        std::thread::spawn(move || {
            let mut buf = [0u8; 1500];
            for _ in 0..4 {
                if let Ok((n, peer)) = udp_srv.recv_from(&mut buf) {
                    if let Ok((_, sid, _)) = SessionCipher::peek_header(&buf[..n]) {
                        let device_cipher = st_udp.session_cipher(sid);
                        let decoded = {
                            let mut sessions = st_udp.udp_sessions.lock().unwrap();
                            sessions.get_mut(&sid).and_then(|replay| {
                                device_cipher
                                    .as_deref()
                                    .unwrap_or(&st_udp.cipher)
                                    .open_in_place_any_session(
                                        Direction::ClientToServer,
                                        &mut buf[..n],
                                        replay,
                                        false,
                                    )
                                    .ok()
                                    .map(|(_, _, pt)| pt.len())
                            })
                        };
                        if let Some(pt_len) = decoded {
                            let pt = &buf[cev_proto::crypto::HEADER_LEN
                                ..cev_proto::crypto::HEADER_LEN + pt_len];
                            if let Ok(frame) = Frame::decode(pt) {
                                st_udp.handle_frame(sid, frame, None, Some((&udp_srv, peer)));
                            }
                        }
                    }
                }
            }
        });

        // 1. Pairing handshake over TCP
        let mut pair_sock = TcpStream::connect(tcp_addr).unwrap();
        let (cli_sk, cli_pk) = new_ephemeral_keypair();
        let cli_nonce = [0x11u8; 16];
        let mut init = [0u8; 50];
        init[0] = PAIR_MAGIC;
        init[1] = PAIR_INIT;
        init[2..34].copy_from_slice(cli_pk.as_bytes());
        init[34..50].copy_from_slice(&cli_nonce);
        write_tcp_frame(&mut pair_sock, &init).unwrap();

        let mut ch = Vec::new();
        assert!(read_tcp_frame(&mut pair_sock, &mut ch).unwrap());
        assert_eq!(ch[0], PAIR_MAGIC);
        assert_eq!(ch[1], PAIR_CHALLENGE);
        let mut srv_pk_b = [0u8; 32];
        srv_pk_b.copy_from_slice(&ch[2..34]);
        let mut srv_nonce = [0u8; 16];
        srv_nonce.copy_from_slice(&ch[34..50]);
        let mut srv_mac = [0u8; 32];
        srv_mac.copy_from_slice(&ch[50..82]);

        let shared = cli_sk.diffie_hellman(&X25519PublicKey::from(srv_pk_b));
        let auth_key = derive_pairing_key(shared.as_bytes(), &cli_nonce, &srv_nonce, &pin);
        assert!(ct_eq(
            &srv_mac,
            &pairing_mac(&auth_key, b"srv", cli_pk.as_bytes(), &srv_pk_b)
        ));

        let cli_mac = pairing_mac(&auth_key, b"cli", cli_pk.as_bytes(), &srv_pk_b);
        let mut confirm = [0u8; 34];
        confirm[0] = PAIR_MAGIC;
        confirm[1] = PAIR_CONFIRM;
        confirm[2..34].copy_from_slice(&cli_mac);
        write_tcp_frame(&mut pair_sock, &confirm).unwrap();

        let mut grant = Vec::new();
        assert!(read_tcp_frame(&mut pair_sock, &mut grant).unwrap());
        assert_eq!(grant[0], PAIR_MAGIC);
        assert_eq!(grant[1], PAIR_GRANT);
        let mut enc_psk = [0u8; 48];
        enc_psk.copy_from_slice(&grant[2..50]);
        let recovered_psk = open_psk_grant(&auth_key, &enc_psk).unwrap();
        assert_ne!(recovered_psk, psk);
        let registry = crate::device_store::Registry::load(&state.device_registry_path).unwrap();
        assert_eq!(registry.devices.len(), 1);
        assert!(registry.authorize(&cev_proto::crypto::device_key_id(&recovered_psk)));

        // 2. Session 1: Fresh-key authenticated TCP Hello -> Welcome + UDP Ping -> Pong
        let mut sess_sock = TcpStream::connect(tcp_addr).unwrap();
        let cn = random_bytes::<16>().unwrap();
        let mut negotiation = vec![0xCF];
        negotiation.extend_from_slice(&cev_proto::crypto::device_key_id(&recovered_psk));
        negotiation.extend_from_slice(&cn);
        write_tcp_frame(&mut sess_sock, &negotiation).unwrap();
        let mut challenge = Vec::new();
        assert!(read_tcp_frame(&mut sess_sock, &mut challenge).unwrap());
        assert_eq!(challenge.len(), 17);
        let mut sn = [0u8; 16];
        sn.copy_from_slice(&challenge[1..]);
        let session_key = derive_pairing_key(&recovered_psk, &cn, &sn, "cev-session-v2");
        let cli_cipher = SessionCipher::new(&session_key, 0x1000_0002);
        let mut cli_replay = ReplayWindow::new();
        let mut plain = [0u8; 64];
        let plen = (Frame::Hello {
            proto_ver: PROTO_VERSION,
            client_name: "test-phone",
        })
        .encode(&mut plain)
        .unwrap();
        let mut sealed = [0u8; 128];
        let slen = cli_cipher
            .seal_into(
                Direction::ClientToServer,
                FLAG_DATA,
                &plain[..plen],
                &mut sealed,
            )
            .unwrap();
        write_tcp_frame(&mut sess_sock, &sealed[..slen]).unwrap();

        let mut welcome_pkt = Vec::new();
        assert!(read_tcp_frame(&mut sess_sock, &mut welcome_pkt).unwrap());
        let (_, wpt) = cli_cipher
            .open_in_place(
                Direction::ServerToClient,
                &mut welcome_pkt,
                &mut cli_replay,
                true,
            )
            .unwrap();
        match Frame::decode(wpt).unwrap() {
            Frame::Welcome { server_name, .. } => assert_eq!(server_name, "test-host"),
            other => panic!("unexpected frame: {other:?}"),
        }

        // Exercise scoped replies without ever capturing a physical desktop in tests.
        sess_sock
            .set_read_timeout(Some(Duration::from_secs(5)))
            .unwrap();
        for (name, kind) in [
            ("cev.couch.status", "couch"),
            ("cev.display.lens:77:tap:0:0", "lens"),
        ] {
            let n = (Frame::MacroTrigger { name }).encode(&mut plain).unwrap();
            let len = cli_cipher
                .seal_into(
                    Direction::ClientToServer,
                    FLAG_DATA,
                    &plain[..n],
                    &mut sealed,
                )
                .unwrap();
            write_tcp_frame(&mut sess_sock, &sealed[..len]).unwrap();
            let mut packet = Vec::new();
            assert!(read_tcp_frame(&mut sess_sock, &mut packet).unwrap());
            let (_, pt) = cli_cipher
                .open_in_place(
                    Direction::ServerToClient,
                    &mut packet,
                    &mut cli_replay,
                    true,
                )
                .unwrap();
            let Frame::TextSync { json } = Frame::decode(pt).unwrap() else {
                panic!("missing couch reply")
            };
            let body: serde_json::Value = serde_json::from_str(json).unwrap();
            assert_eq!(body["kind"], kind);
            if kind == "lens" {
                assert!(body["error"].is_string() && body.get("hex").is_none());
            } else {
                assert_eq!(body["op"], "status");
                println!("Couch status: {body}");
            }
        }
        let udp_cli = UdpSocket::bind("127.0.0.1:0").unwrap();
        udp_cli
            .set_read_timeout(Some(Duration::from_secs(2)))
            .unwrap();
        // Advance tx_seq on session 1 so seq > 1
        for i in 0..5 {
            let plen = (Frame::Ping {
                client_ts_us: 100 + i,
            })
            .encode(&mut plain)
            .unwrap();
            let slen = cli_cipher
                .seal_into(
                    Direction::ClientToServer,
                    FLAG_DATA,
                    &plain[..plen],
                    &mut sealed,
                )
                .unwrap();
            if i == 4 {
                udp_cli.send_to(&sealed[..slen], udp_addr).unwrap();
            }
        }

        let mut pong_buf = [0u8; 128];
        let (pn, _) = udp_cli.recv_from(&mut pong_buf).unwrap();
        let mut udp_replay = ReplayWindow::new();
        let (_, ppt) = cli_cipher
            .open_in_place(
                Direction::ServerToClient,
                &mut pong_buf[..pn],
                &mut udp_replay,
                false,
            )
            .unwrap();
        match Frame::decode(ppt).unwrap() {
            Frame::Pong { client_ts_us, .. } => assert_eq!(client_ts_us, 104),
            other => panic!("unexpected udp frame: {other:?}"),
        }
        drop(sess_sock);

        // 3. Session 2 (reconnect with tx_seq reset to 1!): UDP must work immediately!
        let mut sess_sock2 = TcpStream::connect(tcp_addr).unwrap();
        let cn2 = random_bytes::<16>().unwrap();
        let mut request2 = vec![0xCF];
        request2.extend_from_slice(&cev_proto::crypto::device_key_id(&recovered_psk));
        request2.extend_from_slice(&cn2);
        write_tcp_frame(&mut sess_sock2, &request2).unwrap();
        let mut response2 = Vec::new();
        assert!(read_tcp_frame(&mut sess_sock2, &mut response2).unwrap());
        let mut sn2 = [0u8; 16];
        sn2.copy_from_slice(&response2[1..]);
        let key2 = derive_pairing_key(&recovered_psk, &cn2, &sn2, "cev-session-v2");
        assert_ne!(key2, session_key);
        let cli_cipher2 = SessionCipher::new(&key2, 0x2000_0004);
        let mut cli_replay2 = ReplayWindow::new();
        let plen = (Frame::Hello {
            proto_ver: PROTO_VERSION,
            client_name: "test-phone-2",
        })
        .encode(&mut plain)
        .unwrap();
        let slen = cli_cipher2
            .seal_into(
                Direction::ClientToServer,
                FLAG_DATA,
                &plain[..plen],
                &mut sealed,
            )
            .unwrap();
        write_tcp_frame(&mut sess_sock2, &sealed[..slen]).unwrap();
        assert!(read_tcp_frame(&mut sess_sock2, &mut welcome_pkt).unwrap());
        let _ = cli_cipher2
            .open_in_place(
                Direction::ServerToClient,
                &mut welcome_pkt,
                &mut cli_replay2,
                true,
            )
            .unwrap();

        let plen = (Frame::Ping {
            client_ts_us: 999_999,
        })
        .encode(&mut plain)
        .unwrap();
        let slen = cli_cipher2
            .seal_into(
                Direction::ClientToServer,
                FLAG_DATA,
                &plain[..plen],
                &mut sealed,
            )
            .unwrap();
        udp_cli.send_to(&sealed[..slen], udp_addr).unwrap();
        let (pn2, _) = udp_cli.recv_from(&mut pong_buf).unwrap();
        let mut udp_replay2 = ReplayWindow::new();
        let (_, ppt2) = cli_cipher2
            .open_in_place(
                Direction::ServerToClient,
                &mut pong_buf[..pn2],
                &mut udp_replay2,
                false,
            )
            .unwrap();
        match Frame::decode(ppt2).unwrap() {
            Frame::Pong { client_ts_us, .. } => assert_eq!(client_ts_us, 999_999),
            other => panic!("unexpected udp frame on reconnect: {other:?}"),
        }
    }

    #[test]
    #[ignore = "creates isolated remote display over authenticated loopback"]
    fn paired_display_roundtrip_without_grant_or_tailnet() {
        let psk = [19; 32];
        let registry_path = std::env::temp_dir()
            .join(format!(
                "cev-live-{}",
                encode_hex(&random_bytes::<16>().unwrap())
            ))
            .join("devices.json");
        let state = Arc::new(SharedState {
            cfg: CeVConfig::default(),
            psk,
            cipher: SessionCipher::new(&psk, 2),
            uinput: Mutex::new(VirtualInput::new(1.0, 1.0, false).unwrap()),
            compositor: CompositorClient::new(),
            macros: HashMap::new(),
            latest_niri_json: Arc::new(Mutex::new(String::new())),
            latest_media_json: Arc::new(Mutex::new(String::new())),
            media_wake: Arc::new((Mutex::new(false), Condvar::new())),
            cached_center: Arc::new(AtomicU64::new(0)),
            has_active_clients: Arc::new(AtomicBool::new(false)),
            tcp_clients: Mutex::new(Vec::new()),
            udp_sessions: Mutex::new(HashMap::new()),
            udp_tx: Mutex::new(None),
            next_client_id: AtomicU64::new(1),
            pairing: Mutex::new(None),
            hostname: "live-test".into(),
            pairing_enrollment: Mutex::new(()),
            tcp_send_order: Mutex::new(()),
            remote_display: Mutex::new(crate::remote_display::RemoteDisplay::new()),
        video_stream: Mutex::new(None),
            active_view_wayland: Mutex::new(None),
            couch: Default::default(),
            lens: Default::default(),
            device_registry_path: registry_path.clone(),
            registry_cache: Mutex::new(Default::default()),
            touch_inject_us: AtomicU64::new(0),
        });
        state.open_pairing_window(60).unwrap();
        let device_key = state.qr_key().unwrap();
        assert_ne!(device_key, psk);
        let device_id = cev_proto::crypto::device_key_id(&device_key);
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let st = state.clone();
        let handler = std::thread::spawn(move || {
            let (s, _) = listener.accept().unwrap();
            handle_tcp_client(st, s);
        });
        let mut socket = TcpStream::connect(addr).unwrap();
        socket.set_nodelay(true).unwrap();
        socket
            .set_read_timeout(Some(Duration::from_secs(20)))
            .unwrap();
        let cn = random_bytes::<16>().unwrap();
        let mut hello = vec![0xCF];
        hello.extend_from_slice(&device_id);
        hello.extend_from_slice(&cn);
        write_tcp_frame(&mut socket, &hello).unwrap();
        let mut challenge = Vec::new();
        assert!(read_tcp_frame(&mut socket, &mut challenge).unwrap());
        let mut sn = [0u8; 16];
        sn.copy_from_slice(&challenge[1..]);
        let key = derive_pairing_key(&device_key, &cn, &sn, "cev-session-v2");
        assert!(!registry_path.exists());
        let cipher = SessionCipher::new(&key, 1002);
        let mut replay = ReplayWindow::new();
        let mut send = |frame: Frame<'_>| {
            let mut plain = vec![0u8; 4096];
            let len = frame.encode(&mut plain).unwrap();
            let mut encrypted = vec![0u8; len + 32];
            let size = cipher
                .seal_into(
                    Direction::ClientToServer,
                    FLAG_DATA,
                    &plain[..len],
                    &mut encrypted,
                )
                .unwrap();
            write_tcp_frame(&mut socket, &encrypted[..size]).unwrap();
        };
        send(Frame::Hello {
            proto_ver: PROTO_VERSION,
            client_name: "paired-loopback-test",
        });
        drop(send);
        let mut packet = Vec::new();
        read_tcp_frame(&mut socket, &mut packet).unwrap();
        cipher
            .open_in_place(Direction::ServerToClient, &mut packet, &mut replay, true)
            .unwrap();
        assert!(
            crate::device_store::Registry::load(&registry_path)
                .unwrap()
                .authorize(&device_id)
        );
        assert!(!state.is_pairing_active());
        let mut times = Vec::new();
        for seq in 0..500 {
            let start = Instant::now();
            let mut plain = [0u8; 64];
            let mut sealed = [0u8; 128];
            let n = Frame::Ping { client_ts_us: seq }
                .encode(&mut plain)
                .unwrap();
            let len = cipher
                .seal_into(
                    Direction::ClientToServer,
                    FLAG_DATA,
                    &plain[..n],
                    &mut sealed,
                )
                .unwrap();
            write_tcp_frame(&mut socket, &sealed[..len]).unwrap();
            assert!(read_tcp_frame(&mut socket, &mut packet).unwrap());
            let (_, pt) = cipher
                .open_in_place(Direction::ServerToClient, &mut packet, &mut replay, true)
                .unwrap();
            assert!(
                matches!(Frame::decode(pt),Ok(Frame::Pong{client_ts_us,..}) if client_ts_us==seq)
            );
            times.push(start.elapsed().as_micros());
        }
        times.sort_unstable();
        println!(
            "500 authenticated TCP loopback pings: median {} us, p95 {} us, p99 {} us, max {} us",
            times[249], times[474], times[494], times[499]
        );
        for command in [
            "cev.display.start",
            "cev.display.frame",
            "cev.display.video",
            "cev.display.pause",
            "cev.display.end",
        ] {
            let mut plain = [0u8; 256];
            let len = (Frame::MacroTrigger { name: command })
                .encode(&mut plain)
                .unwrap();
            let mut encrypted = [0u8; 512];
            let n = cipher
                .seal_into(
                    Direction::ClientToServer,
                    FLAG_DATA,
                    &plain[..len],
                    &mut encrypted,
                )
                .unwrap();
            write_tcp_frame(&mut socket, &encrypted[..n]).unwrap();
            let mut chunks = String::new();
            loop {
                assert!(read_tcp_frame(&mut socket, &mut packet).unwrap());
                let (_, pt) = cipher
                    .open_in_place(Direction::ServerToClient, &mut packet, &mut replay, true)
                    .unwrap();
                if let Frame::TextSync { json } = Frame::decode(pt).unwrap() {
                    let v: serde_json::Value = serde_json::from_str(json).unwrap();
                    assert!(v.get("error").is_none(), "{json}");
                    if v["kind"] == "display_frame" {
                        chunks.push_str(v["hex"].as_str().unwrap());
                        if v["index"].as_u64().unwrap() + 1 == v["count"].as_u64().unwrap() {
                            assert!(chunks.starts_with(if command == "cev.display.video" {
                                "ffd8"
                            } else {
                                "89504e470d0a1a0a"
                            }));
                            break;
                        }
                    } else if v["kind"] == "display" {
                        assert_eq!(v["ok"], true);
                        break;
                    }
                }
            }
        }
        let mut registry = crate::device_store::Registry::load(&registry_path).unwrap();
        registry.revoke(&device_id);
        registry.save(&registry_path).unwrap();
        let mut plain = [0u8; 128];
        let mut sealed = [0u8; 256];
        let n = Frame::MacroTrigger {
            name: "cev.display.start",
        }
        .encode(&mut plain)
        .unwrap();
        let len = cipher
            .seal_into(
                Direction::ClientToServer,
                FLAG_DATA,
                &plain[..n],
                &mut sealed,
            )
            .unwrap();
        write_tcp_frame(&mut socket, &sealed[..len]).unwrap();
        assert!(!read_tcp_frame(&mut socket, &mut packet).unwrap());
        drop(socket);
        handler.join().unwrap();
        drop(state);
        std::fs::remove_dir_all(registry_path.parent().unwrap()).unwrap();
    }

    #[test]
    fn unpaired_display_request_is_denied() {
        let psk = [9; 32];
        let state = SharedState {
            cfg: CeVConfig::default(),
            psk,
            cipher: SessionCipher::new(&psk, 2),
            uinput: Mutex::new(VirtualInput::new(1.0, 1.0, false).unwrap()),
            compositor: CompositorClient::new(),
            macros: HashMap::new(),
            latest_niri_json: Arc::new(Mutex::new(String::new())),
            latest_media_json: Arc::new(Mutex::new(String::new())),
            media_wake: Arc::new((Mutex::new(false), Condvar::new())),
            cached_center: Arc::new(AtomicU64::new(0)),
            has_active_clients: Arc::new(AtomicBool::new(false)),
            tcp_clients: Mutex::new(Vec::new()),
            udp_sessions: Mutex::new(HashMap::new()),
            udp_tx: Mutex::new(None),
            next_client_id: AtomicU64::new(1),
            pairing: Mutex::new(None),
            hostname: "test".into(),
            pairing_enrollment: Mutex::new(()),
            tcp_send_order: Mutex::new(()),
            remote_display: Mutex::new(crate::remote_display::RemoteDisplay::new()),
        video_stream: Mutex::new(None),
            active_view_wayland: Mutex::new(None),
            couch: Default::default(),
            lens: Default::default(),
            registry_cache: Mutex::new(RegistryCache::default()),
            touch_inject_us: AtomicU64::new(0),
            device_registry_path: std::env::temp_dir()
                .join(format!(
                    "cev-deny-{}",
                    encode_hex(&random_bytes::<16>().unwrap())
                ))
                .join("devices.json"),
        };
        let (tx, rx) = mpsc::channel();
        state.handle_display_request(42, Some(&tx), "cev.display.start");
        let mut packet = rx.recv_timeout(Duration::from_secs(2)).unwrap();
        let mut replay = ReplayWindow::new();
        let (_, pt) = SessionCipher::new(&psk, 42)
            .open_in_place(Direction::ServerToClient, &mut packet, &mut replay, true)
            .unwrap();
        match Frame::decode(pt).unwrap() {
            Frame::TextSync { json } => assert!(json.contains("permission denied")),
            _ => panic!("missing error"),
        }
    }

    #[test]
    fn fresh_session_keys_change_with_both_nonces_and_reject_replay() {
        let key = [7; 32];
        let a = derive_pairing_key(&key, &[1; 16], &[2; 16], "cev-session-v2");
        let b = derive_pairing_key(&key, &[1; 16], &[3; 16], "cev-session-v2");
        assert_ne!(a, b);
        let sender = SessionCipher::new(&a, 14);
        let receiver = SessionCipher::new(&b, 14);
        let mut packet = [0u8; 128];
        let n = sender
            .seal_into(Direction::ClientToServer, FLAG_DATA, b"test", &mut packet)
            .unwrap();
        assert!(
            receiver
                .open_in_place(
                    Direction::ClientToServer,
                    &mut packet[..n],
                    &mut ReplayWindow::new(),
                    true
                )
                .is_err()
        );
    }

    #[test]
    fn terminal_app_id_guard_and_move_cursor() {
        assert!(is_terminal_app_id("foot"));
        assert!(is_terminal_app_id("Kitty"));
        assert!(!is_terminal_app_id("com.nousresearch.hermes"));
        assert!(!is_terminal_app_id("Vivaldi-flatpak"));

        let mut ui = VirtualInput::new(1.0, 1.0, false).expect("uinput rw");
        ui.move_cursor_chars(0).unwrap();
        ui.move_cursor_chars(-2).unwrap();
        ui.move_cursor_chars(2).unwrap();
    }

    #[test]
    fn stream_profiles_scale_with_link() {
        let ultra = stream_preset("ultra", false);
        assert_eq!((ultra.name, ultra.fps, ultra.bitrate_kbps, ultra.max_width), ("ultra", 120, 14_000, 0));
        let high = stream_preset("high", false);
        assert_eq!((high.name, high.fps, high.bitrate_kbps), ("ultra", 120, 12_000));
        let ts = stream_preset("tailscale", false);
        assert_eq!((ts.name, ts.fps, ts.bitrate_kbps, ts.max_width, ts.transport), ("tailscale", 60, 4_500, 1600, StreamTransport::Udp));
        let auto_ts = stream_preset("auto", true);
        assert_eq!(auto_ts.name, "tailscale");
        let auto_lan = stream_preset("auto", false);
        assert_eq!(auto_lan.name, "lan");
        let bal = stream_preset("balanced", false);
        assert_eq!((bal.name, bal.fps, bal.bitrate_kbps, bal.transport), ("balanced", 60, 5_000, StreamTransport::Tcp));
        let low = stream_preset("low", false);
        assert_eq!((low.name, low.fps, low.bitrate_kbps, low.max_width), ("low", 30, 1_800, 1280));
        // Overrides win over preset defaults.
        let ov = resolve_stream_preset("tailscale", "tcp", "h264", true);
        assert_eq!(ov.transport, StreamTransport::Tcp);
        assert_eq!(ov.codec, crate::video_stream::VideoCodec::H264);
        // Tailscale CGNAT detection (100.64.0.0/10 and IPv4-mapped IPv6).
        assert!(is_tailscale_ip("100.91.156.92:49152".parse().unwrap()));
        assert!(is_tailscale_ip("100.123.255.36:49152".parse().unwrap()));
        assert!(is_tailscale_ip("[::ffff:100.91.156.92]:49152".parse().unwrap()));
        assert!(!is_tailscale_ip("192.168.1.10:49152".parse().unwrap()));
        assert!(!is_tailscale_ip("100.63.255.255:49152".parse().unwrap()));
        // Backlog is capped to budget ms with a 48 KB floor.
        assert_eq!(video_backlog_limit_ms(12_000, 120), 180_000);
        assert_eq!(video_backlog_limit_ms(4_500, 100), 56_250);
        assert_eq!(video_backlog_limit_ms(1_800, 100), 49_152);
    }

    #[test]
    fn client_state_gates_broadcasts_and_resyncs() {
        let psk = [0x42u8; 32];
        let uinput = VirtualInput::new(1.0, 1.0, false).expect("uinput rw");
        let state = Arc::new(SharedState {
            cfg: CeVConfig::default(),
            psk,
            cipher: SessionCipher::new(&psk, 2),
            uinput: Mutex::new(uinput),
            compositor: CompositorClient::new(),
            macros: HashMap::new(),
            latest_niri_json: Arc::new(Mutex::new("{\"niri_available\":true}".into())),
            latest_media_json: Arc::new(Mutex::new("{\"volume_pct\":55}".into())),
            media_wake: Arc::new((Mutex::new(false), Condvar::new())),
            cached_center: Arc::new(AtomicU64::new(pack_center_norm(32767, 32767))),
            has_active_clients: Arc::new(AtomicBool::new(true)),
            tcp_clients: Mutex::new(Vec::new()),
            udp_sessions: Mutex::new(HashMap::new()),
            udp_tx: Mutex::new(None),
            next_client_id: AtomicU64::new(1),
            pairing: Mutex::new(None),
            hostname: "test-host".into(),
            pairing_enrollment: Mutex::new(()),
            tcp_send_order: Mutex::new(()),
            remote_display: Mutex::new(crate::remote_display::RemoteDisplay::new()),
        video_stream: Mutex::new(None),
            active_view_wayland: Mutex::new(None),
            couch: Default::default(),
            lens: Default::default(),
            registry_cache: Mutex::new(RegistryCache::default()),
            touch_inject_us: AtomicU64::new(0),
            device_registry_path: std::env::temp_dir()
                .join(format!(
                    "cev-pairing-{}",
                    encode_hex(&random_bytes::<16>().unwrap())
                ))
                .join("devices.json"),
        });

        let sid = 0x1000_0002u32;
        let (tx, rx) = mpsc::channel::<Vec<u8>>();
        state.tcp_clients.lock().unwrap().push(TcpClientEntry {
            id: 1,
            sid,
            active: true,
            tx: tx.clone(),
            queued_bytes: Arc::new(AtomicUsize::new(0)),
            kernel_outq: Arc::new(AtomicUsize::new(0)),
            udp_peer: None,
            is_tailscale: false,
            cipher: None,
            device_id: None,

            resume_epoch: crate::resume::epoch().load(Ordering::SeqCst),
        });

        // Active client receives broadcasts
        state.broadcast_state_sync("{\"niri_available\":true}");
        assert!(rx.try_recv().is_ok());

        // Inactive client suppresses broadcasts and clears has_active_clients
        state.handle_frame(sid, Frame::ClientState { active: false }, Some(&tx), None);
        assert!(!state.has_active_clients.load(Ordering::Relaxed));
        state.broadcast_state_sync("{\"niri_available\":true}");
        state.broadcast_media_sync("{\"volume_pct\":60}");
        state.emit_desync("desktop_input");
        assert!(rx.try_recv().is_err());

        // Returning active restores has_active_clients and pushes cached StateSync + MediaSync
        state.handle_frame(sid, Frame::ClientState { active: true }, Some(&tx), None);
        assert!(state.has_active_clients.load(Ordering::Relaxed));
        assert!(rx.try_recv().is_ok());
        assert!(rx.try_recv().is_ok());
    }

    #[test]
    fn pinch_zoom_lifecycle_and_release_all() {
        let mut ui = VirtualInput::new(1.0, 1.0, true).expect("uinput rw");
        ui.pinch_zoom(0, 1).unwrap();
        ui.pinch_zoom(120, 0).unwrap();
        ui.pinch_zoom(-60, 0).unwrap();
        ui.pinch_zoom(0, 2).unwrap();
        // Also verify release_all cleans up an interrupted pinch cleanly
        ui.pinch_zoom(60, 1).unwrap();
        ui.release_all().unwrap();
    }

    #[test]
    fn lan_ip_filtering_and_pairing_uri_formatting() {
        let raw = "\
2: eno1    inet 192.168.1.120/24 brd 192.168.1.255 scope global dynamic eno1
3: docker0 inet 172.17.0.1/16 brd 172.17.255.255 scope global docker0
4: virbr0  inet 192.168.122.1/24 brd 192.168.122.255 scope global virbr0
5: tailscale0 inet 100.123.255.36/32 scope global tailscale0
6: br-abc123 inet 10.88.0.1/16 scope global br-abc123";

        let ips = parse_lan_ips_from_ip_output(raw);
        assert_eq!(ips, vec!["192.168.1.120", "100.123.255.36"]);

        let psk = [0xABu8; 32];
        let uri = build_pairing_uri("arch fev", 49152, &psk, &ips);
        assert!(uri.starts_with("cev://192.168.1.120:49152?k="));
        assert!(uri.contains("&n=arch%20fev"));
        assert!(uri.contains("&ips=192.168.1.120,100.123.255.36"));
    }
}
