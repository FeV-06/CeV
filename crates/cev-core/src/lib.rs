use std::collections::{HashSet, VecDeque};
use std::io::{Read, Write};
use std::net::{Shutdown, SocketAddr, TcpStream, ToSocketAddrs, UdpSocket};
use std::os::fd::AsRawFd;
use std::sync::atomic::{AtomicBool, AtomicI32, AtomicU32, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock, RwLock, mpsc};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use cev_proto::crypto::{
    Direction, FLAG_DATA, ReplayWindow, SessionCipher, X25519PublicKey, ct_eq, decode_hex_32,
    derive_pairing_key, encode_hex, new_ephemeral_keypair, open_psk_grant, pairing_mac,
    random_bytes,
};
use cev_proto::keycode::android_keycode_to_evdev;
use cev_proto::niri::NiriActionId;
use cev_proto::wire::{
    DISCOVERY_MAGIC, Frame, MediaCmd, MouseButton, VIDEO_CHUNK_MAX, VIDEO_CODEC_H264,
    VIDEO_CODEC_HEVC,
};
use cev_proto::{DISCOVERY_PORT, MAX_PACKET_SIZE, PROTO_VERSION};
use jni::EnvUnowned;
use jni::errors::ThrowRuntimeExAndDefault;
use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jint};
use serde::{Deserialize, Serialize};

const PAIR_MAGIC: u8 = 0xCE;
const PAIR_INIT: u8 = 0x01;
const PAIR_CHALLENGE: u8 = 0x02;
const PAIR_CONFIRM: u8 = 0x03;
const PAIR_GRANT: u8 = 0x04;
const PAIR_ERR: u8 = 0xFF;

const WAKE_SENTINEL: &str = "__CEV_WAKE__";
const MOTION_COALESCE_MS: u64 = 6;
const MAX_PENDING_ITEMS: usize = 64;
const DISCRETE_QUEUE_TTL: Duration = Duration::from_secs(5);
const MOTION_QUEUE_TTL: Duration = Duration::from_secs(2);

enum TcpOut {
    Inline { len: u8, data: [u8; 128] },
    Heap(Vec<u8>),
    Shutdown,
}

impl TcpOut {
    #[inline]
    fn as_slice(&self) -> &[u8] {
        match self {
            TcpOut::Inline { len, data } => &data[..*len as usize],
            TcpOut::Heap(v) => v.as_slice(),
            TcpOut::Shutdown => &[],
        }
    }
}

struct EventFd(libc::c_int);

impl EventFd {
    fn new() -> Option<Self> {
        let fd = unsafe { libc::eventfd(0, libc::EFD_NONBLOCK | libc::EFD_CLOEXEC) };
        if fd >= 0 { Some(Self(fd)) } else { None }
    }

    fn signal(&self) {
        let val: u64 = 1;
        unsafe {
            let _ = libc::write(self.0, &val as *const u64 as *const libc::c_void, 8);
        }
    }
}

impl Drop for EventFd {
    fn drop(&mut self) {
        unsafe {
            libc::close(self.0);
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
enum OwnedFrame {
    MouseMove { dx_q4: i32, dy_q4: i32 },
    MouseScroll { dx_hi: i32, dy_hi: i32 },
    MouseButton { button: MouseButton, pressed: bool },
    KeyEvent { code: u16, state: u8 },
    KeyCombo { mods: u8, count: u8, codes: [u16; 4] },
    TextInput { text: String },
    NiriAction { action: NiriActionId, arg_i32: i32, arg_str: String },
    MacroTrigger { name: String },
    MediaControl { cmd: MediaCmd, value: u8 },
    CenterCursor,
    PullText,
    MoveCursor { delta: i32 },
    PinchZoom { delta_hi: i32, phase: u8 },
    Touch { phase: u8, slot: u8, x: u16, y: u16 },
}

impl OwnedFrame {
    fn ttl(&self) -> Duration {
        match self {
            OwnedFrame::MouseMove { .. } | OwnedFrame::MouseScroll { .. } => MOTION_QUEUE_TTL,
            _ => DISCRETE_QUEUE_TTL,
        }
    }

    fn is_motion(&self) -> bool {
        matches!(
            self,
            OwnedFrame::MouseMove { .. } | OwnedFrame::MouseScroll { .. }
        )
    }

    fn as_frame(&self) -> Frame<'_> {
        match self {
            OwnedFrame::MouseMove { dx_q4, dy_q4 } => Frame::MouseMove {
                dx_q4: (*dx_q4).clamp(i16::MIN as i32, i16::MAX as i32) as i16,
                dy_q4: (*dy_q4).clamp(i16::MIN as i32, i16::MAX as i32) as i16,
            },
            OwnedFrame::MouseScroll { dx_hi, dy_hi } => Frame::MouseScroll {
                dx_hi: (*dx_hi).clamp(i16::MIN as i32, i16::MAX as i32) as i16,
                dy_hi: (*dy_hi).clamp(i16::MIN as i32, i16::MAX as i32) as i16,
            },
            OwnedFrame::MouseButton { button, pressed } => Frame::MouseButton {
                button: *button,
                pressed: *pressed,
            },
            OwnedFrame::KeyEvent { code, state } => Frame::KeyEvent {
                code: *code,
                state: *state,
            },
            OwnedFrame::KeyCombo { mods, count, codes } => Frame::KeyCombo {
                mods: *mods,
                count: *count,
                codes: *codes,
            },
            OwnedFrame::TextInput { text } => Frame::TextInput { text },
            OwnedFrame::NiriAction {
                action,
                arg_i32,
                arg_str,
            } => Frame::NiriAction {
                action: *action,
                arg_i32: *arg_i32,
                arg_str,
            },
            OwnedFrame::MacroTrigger { name } => Frame::MacroTrigger { name },
            OwnedFrame::MediaControl { cmd, value } => Frame::MediaControl {
                cmd: *cmd,
                value: *value,
            },
            OwnedFrame::CenterCursor => Frame::CenterCursor,
            OwnedFrame::PullText => Frame::PullText,
            OwnedFrame::MoveCursor { delta } => Frame::MoveCursor { delta: *delta },
            OwnedFrame::PinchZoom { delta_hi, phase } => Frame::PinchZoom {
                delta_hi: (*delta_hi).clamp(i16::MIN as i32, i16::MAX as i32) as i16,
                phase: *phase,
            },
            OwnedFrame::Touch {
                phase,
                slot,
                x,
                y,
            } => Frame::Touch {
                phase: *phase,
                slot: *slot,
                x: *x,
                y: *y,
            },
        }
    }
}

struct PendingQueue {
    items: VecDeque<(Instant, OwnedFrame)>,
}

impl PendingQueue {
    fn new() -> Self {
        Self {
            items: VecDeque::with_capacity(16),
        }
    }

    fn clear(&mut self) {
        self.items.clear();
    }

    fn prune(&mut self, now: Instant) {
        self.items
            .retain(|(ts, frame)| now.saturating_duration_since(*ts) <= frame.ttl());
    }

    fn push(&mut self, now: Instant, frame: OwnedFrame) {
        self.prune(now);
        if let Some((last_ts, last_frame)) = self.items.back_mut() {
            match (last_frame, &frame) {
                (
                    OwnedFrame::MouseMove {
                        dx_q4: lx,
                        dy_q4: ly,
                    },
                    OwnedFrame::MouseMove { dx_q4, dy_q4 },
                ) => {
                    *lx = lx.saturating_add(*dx_q4);
                    *ly = ly.saturating_add(*dy_q4);
                    *last_ts = now;
                    return;
                }
                (
                    OwnedFrame::MouseScroll {
                        dx_hi: lx,
                        dy_hi: ly,
                    },
                    OwnedFrame::MouseScroll { dx_hi, dy_hi },
                ) => {
                    *lx = lx.saturating_add(*dx_hi);
                    *ly = ly.saturating_add(*dy_hi);
                    *last_ts = now;
                    return;
                }
                (
                    OwnedFrame::MediaControl {
                        cmd: MediaCmd::SetVolume,
                        value: lv,
                    },
                    OwnedFrame::MediaControl {
                        cmd: MediaCmd::SetVolume,
                        value,
                    },
                ) => {
                    *lv = *value;
                    *last_ts = now;
                    return;
                }
                (
                    OwnedFrame::MoveCursor { delta: ld },
                    OwnedFrame::MoveCursor { delta },
                ) => {
                    *ld = ld.saturating_add(*delta);
                    *last_ts = now;
                    return;
                }
                (
                    OwnedFrame::PinchZoom {
                        delta_hi: ld,
                        phase: 0,
                    },
                    OwnedFrame::PinchZoom {
                        delta_hi,
                        phase: 0,
                    },
                ) => {
                    *ld = ld.saturating_add(*delta_hi);
                    *last_ts = now;
                    return;
                }
                _ => {}
            }
        }

        if self.items.len() >= MAX_PENDING_ITEMS {
            if let Some(pos) = self.items.iter().position(|(_, f)| f.is_motion()) {
                self.items.remove(pos);
            } else {
                self.items.pop_front();
            }
        }
        self.items.push_back((now, frame));
    }

    fn drain_valid(&mut self, now: Instant) -> Vec<OwnedFrame> {
        self.prune(now);
        self.items.drain(..).map(|(_, f)| f).collect()
    }
}

struct ClientSession {
    cipher: SessionCipher,
    udp: Option<UdpSocket>,
    udp_wake: Option<EventFd>,
    tcp_tx: mpsc::Sender<TcpOut>,
    tcp_shutdown: Option<TcpStream>,
    tcp_only_mode: bool,
    use_udp_motion: AtomicBool,
    udp_errs: AtomicU32,
    udp_unanswered_since_ms: AtomicU64,
    alive: AtomicBool,
    last_rtt_us: AtomicU64,
    event_tx: mpsc::Sender<String>,
    pending_dx_q4: AtomicI32,
    pending_dy_q4: AtomicI32,
    pending_sx_hi: AtomicI32,
    pending_sy_hi: AtomicI32,
    motion_thread: OnceLock<std::thread::Thread>,
    pending_touch: Mutex<VecDeque<TouchEvent>>,
    touch_thread: OnceLock<std::thread::Thread>,
}

#[derive(Clone, Copy)]
struct TouchEvent {
    phase: u8,
    slot: u8,
    x: u16,
    y: u16,
}

const TOUCH_QUEUE_MAX: usize = 64;

static SESSION: OnceLock<RwLock<Option<Arc<ClientSession>>>> = OnceLock::new();
static EVENT_CHANNEL: OnceLock<(mpsc::Sender<String>, Mutex<mpsc::Receiver<String>>)> =
    OnceLock::new();
static VIDEO_CHANNEL: OnceLock<(mpsc::SyncSender<VideoFrame>, Mutex<mpsc::Receiver<VideoFrame>>)> =
    OnceLock::new();
static VIDEO_ASSEMBLER: OnceLock<Mutex<Vec<VideoAssembler>>> = OnceLock::new();

struct VideoFrame {
    seq: u32,
    flags: u8,
    codec: u8,
    data: Vec<u8>,
}

struct VideoAssembler {
    seq: u32,
    flags: u8,
    codec: u8,
    chunk_count: u16,
    parts: Vec<Option<Vec<u8>>>,
    received: usize,
}

impl VideoAssembler {
    fn new(seq: u32, flags: u8, codec: u8, chunk_count: u16) -> Self {
        Self {
            seq,
            flags,
            codec,
            chunk_count,
            parts: vec![None; chunk_count as usize],
            received: 0,
        }
    }

    fn push(&mut self, chunk_index: u16, payload: &[u8]) {
        if let Some(slot) = self.parts.get_mut(chunk_index as usize) {
            if slot.is_none() {
                *slot = Some(payload.to_vec());
                self.received += 1;
            }
        }
    }

    fn complete(&self) -> bool {
        self.received == self.chunk_count as usize
    }

    fn finish(&mut self) -> Option<VideoFrame> {
        if !self.complete() {
            return None;
        }
        let total: usize = self
            .parts
            .iter()
            .map(|p| p.as_ref().map(|v| v.len()).unwrap_or(0))
            .sum();
        let mut data = Vec::with_capacity(total);
        for part in self.parts.iter_mut() {
            if let Some(bytes) = part.take() {
                data.extend_from_slice(&bytes);
            }
        }
        Some(VideoFrame {
            seq: self.seq,
            flags: self.flags,
            codec: self.codec,
            data,
        })
    }
}

fn video_channel() -> &'static (mpsc::SyncSender<VideoFrame>, Mutex<mpsc::Receiver<VideoFrame>>) {
    VIDEO_CHANNEL.get_or_init(|| {
        let (tx, rx) = mpsc::sync_channel(4);
        (tx, Mutex::new(rx))
    })
}

fn video_assembler() -> &'static Mutex<Vec<VideoAssembler>> {
    VIDEO_ASSEMBLER.get_or_init(|| Mutex::new(Vec::with_capacity(3)))
}

fn clear_video_pipeline() {
    if let Ok(mut g) = video_assembler().lock() {
        g.clear();
    }
    if let Ok(rx) = video_channel().1.lock() {
        while rx.try_recv().is_ok() {}
    }
}

/// Push one video chunk into the bounded 3-slot assembler ring (handles minor UDP reordering).
fn push_video_chunk(
    slots: &mut Vec<VideoAssembler>,
    seq: u32,
    flags: u8,
    codec: u8,
    chunk_index: u16,
    chunk_count: u16,
    payload: &[u8],
) -> Option<VideoFrame> {
    let idx = if let Some(pos) = slots.iter().position(|a| {
        a.seq == seq && a.flags == flags && a.codec == codec && a.chunk_count == chunk_count
    }) {
        pos
    } else {
        if slots.len() >= 3 {
            // Evict the oldest in-flight frame (wrapping u32 seq).
            if let Some(oldest) = slots
                .iter()
                .enumerate()
                .min_by(|(_, a), (_, b)| (a.seq.wrapping_sub(b.seq) as i32).cmp(&0))
                .map(|(i, _)| i)
            {
                slots.remove(oldest);
            }
        }
        slots.push(VideoAssembler::new(seq, flags, codec, chunk_count));
        slots.len() - 1
    };
    slots[idx].push(chunk_index, payload);
    if slots[idx].complete() {
        let mut done = slots.swap_remove(idx);
        // Drop strictly older incomplete frames so stale partial frames never leak or finish late.
        slots.retain(|a| (a.seq.wrapping_sub(seq) as i32) > 0);
        return done.finish();
    }
    None
}
static PENDING_ACTIONS: OnceLock<Mutex<PendingQueue>> = OnceLock::new();
static AUTO_QUEUE_ENABLED: AtomicBool = AtomicBool::new(true);

fn session_lock() -> &'static RwLock<Option<Arc<ClientSession>>> {
    SESSION.get_or_init(|| RwLock::new(None))
}

fn event_channel() -> &'static (mpsc::Sender<String>, Mutex<mpsc::Receiver<String>>) {
    EVENT_CHANNEL.get_or_init(|| {
        let (tx, rx) = mpsc::channel();
        (tx, Mutex::new(rx))
    })
}

fn pending_actions() -> &'static Mutex<PendingQueue> {
    PENDING_ACTIONS.get_or_init(|| Mutex::new(PendingQueue::new()))
}

fn current_session() -> Option<Arc<ClientSession>> {
    session_lock().read().ok().and_then(|g| g.clone())
}

fn now_us() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_micros() as u64)
        .unwrap_or(0)
}

fn now_ms() -> u64 {
    now_us() / 1000
}

fn write_tcp_frame(stream: &mut TcpStream, payload: &[u8]) -> std::io::Result<()> {
    let len = payload.len() as u16;
    if payload.len() <= 2046 {
        let mut buf = [0u8; 2048];
        buf[..2].copy_from_slice(&len.to_le_bytes());
        buf[2..2 + payload.len()].copy_from_slice(payload);
        stream.write_all(&buf[..2 + payload.len()])
    } else {
        let mut buf = Vec::with_capacity(2 + payload.len());
        buf.extend_from_slice(&len.to_le_bytes());
        buf.extend_from_slice(payload);
        stream.write_all(&buf)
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

impl ClientSession {
    fn send_frame_tcp(&self, frame: &Frame<'_>) -> bool {
        if !self.alive.load(Ordering::Relaxed) {
            return false;
        }
        let mut plain = [0u8; 1500];
        let Ok(plen) = frame.encode(&mut plain) else {
            return false;
        };
        let needed = cev_proto::crypto::HEADER_LEN + plen + cev_proto::crypto::TAG_LEN;
        if needed <= 128 {
            let mut data = [0u8; 128];
            let Ok(slen) = self.cipher.seal_into(
                Direction::ClientToServer,
                FLAG_DATA,
                &plain[..plen],
                &mut data,
            ) else {
                return false;
            };
            return self
                .tcp_tx
                .send(TcpOut::Inline {
                    len: slen as u8,
                    data,
                })
                .is_ok();
        }
        let mut sealed = vec![0u8; needed];
        let Ok(slen) = self.cipher.seal_into(
            Direction::ClientToServer,
            FLAG_DATA,
            &plain[..plen],
            &mut sealed,
        ) else {
            return false;
        };
        sealed.truncate(slen);
        self.tcp_tx.send(TcpOut::Heap(sealed)).is_ok()
    }

    fn try_send_udp_direct(&self, frame: &Frame<'_>) -> Result<(), bool> {
        let Some(udp) = &self.udp else {
            return Err(false);
        };
        let mut plain = [0u8; 64];
        let Ok(plen) = frame.encode(&mut plain) else {
            return Err(false);
        };
        let mut sealed = [0u8; 96];
        let Ok(slen) = self.cipher.seal_into(
            Direction::ClientToServer,
            FLAG_DATA,
            &plain[..plen],
            &mut sealed,
        ) else {
            return Err(false);
        };
        match udp.send(&sealed[..slen]) {
            Ok(_) => {
                self.udp_errs.store(0, Ordering::Relaxed);
                Ok(())
            }
            Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => Err(true),
            Err(_) => {
                let errs = self.udp_errs.fetch_add(1, Ordering::Relaxed) + 1;
                if errs >= 3 && self.use_udp_motion.swap(false, Ordering::Relaxed) {
                    let _ = self.event_tx.send(
                        "{\"type\":\"connected\",\"transport\":\"TCP (UDP fallback)\"}".to_string(),
                    );
                }
                Err(false)
            }
        }
    }

    fn send_frame_fast(&self, frame: &Frame<'_>) -> bool {
        if !self.alive.load(Ordering::Relaxed) {
            return false;
        }
        if self.use_udp_motion.load(Ordering::Relaxed) && self.try_send_udp_direct(frame).is_ok() {
            return true;
        }
        self.send_frame_tcp(frame)
    }

    fn queue_motion(&self, dx_q4: i32, dy_q4: i32) {
        self.pending_dx_q4.fetch_add(dx_q4, Ordering::Relaxed);
        self.pending_dy_q4.fetch_add(dy_q4, Ordering::Relaxed);
        if let Some(t) = self.motion_thread.get() {
            t.unpark();
        }
    }

    fn queue_scroll(&self, dx_hi: i32, dy_hi: i32) {
        self.pending_sx_hi.fetch_add(dx_hi, Ordering::Relaxed);
        self.pending_sy_hi.fetch_add(dy_hi, Ordering::Relaxed);
        if let Some(t) = self.motion_thread.get() {
            t.unpark();
        }
    }

    /// Queue a touch event for the dedicated touch sender thread. Consecutive moves for the
    /// same slot are coalesced (latest position wins); down/up/cancel stay ordered.
    fn queue_touch(&self, phase: u8, slot: u8, x: u16, y: u16) {
        let ev = TouchEvent {
            phase,
            slot,
            x,
            y,
        };
        if let Ok(mut q) = self.pending_touch.lock() {
            let coalesced = phase == 1
                && q.back().is_some_and(|last| last.phase == 1 && last.slot == slot);
            if coalesced {
                if let Some(last) = q.back_mut() {
                    *last = ev;
                }
            } else {
                q.push_back(ev);
            }
            while q.len() > TOUCH_QUEUE_MAX {
                q.pop_front();
            }
        }
        if let Some(t) = self.touch_thread.get() {
            t.unpark();
        }
    }

    fn handle_server_packet(
        &self,
        pkt: &mut [u8],
        replay: &mut ReplayWindow,
        strict: bool,
        from_udp: bool,
    ) {
        let Ok((_flags, pt)) =
            self.cipher
                .open_in_place(Direction::ServerToClient, pkt, replay, strict)
        else {
            return;
        };
        let Ok(frame) = Frame::decode(pt) else {
            return;
        };
        match frame {
            Frame::Pong { client_ts_us, caps } => {
                if from_udp {
                    self.udp_unanswered_since_ms.store(0, Ordering::Relaxed);
                    if !self.tcp_only_mode && !self.use_udp_motion.swap(true, Ordering::Relaxed) {
                        let _ = self
                            .event_tx
                            .send("{\"type\":\"connected\",\"transport\":\"UDP+TCP\"}".to_string());
                    }
                }
                let rtt = now_us().saturating_sub(client_ts_us);
                self.last_rtt_us.store(rtt, Ordering::Relaxed);
                let msg = serde_json::json!({
                    "type": "rtt",
                    "us": rtt,
                    "caps": caps,
                })
                .to_string();
                let _ = self.event_tx.send(msg);
            }
            Frame::Welcome {
                server_name,
                niri_available,
                caps,
            } => {
                let msg = serde_json::json!({
                    "type": "welcome",
                    "server_name": server_name,
                    "niri_available": niri_available,
                    "caps": caps,
                })
                .to_string();
                let _ = self.event_tx.send(msg);
            }
            Frame::StateSync { json } => {
                let msg = format!("{{\"type\":\"niri\",\"state\":{json}}}");
                let _ = self.event_tx.send(msg);
            }
            Frame::MediaSync { json } => {
                let msg = format!("{{\"type\":\"media\",\"state\":{json}}}");
                let _ = self.event_tx.send(msg);
            }
            Frame::TextSync { json } => {
                let msg = format!("{{\"type\":\"text_sync\",\"state\":{json}}}");
                let _ = self.event_tx.send(msg);
            }
            Frame::VideoChunk {
                seq,
                flags,
                codec,
                chunk_index,
                chunk_count,
                payload,
            } => {
                if chunk_count == 0
                    || chunk_index >= chunk_count
                    || (codec != VIDEO_CODEC_H264 && codec != VIDEO_CODEC_HEVC)
                    || payload.len() > VIDEO_CHUNK_MAX
                {
                    return;
                }
                let Ok(mut g) = video_assembler().lock() else {
                    return;
                };
                if let Some(frame) =
                    push_video_chunk(&mut g, seq, flags, codec, chunk_index, chunk_count, payload)
                {
                    let _ = video_channel().0.try_send(frame);
                }
            }
            _ => {}
        }
    }
}

fn flush_pending_actions(sess: &ClientSession, items: Vec<OwnedFrame>) {
    for item in items {
        match item {
            OwnedFrame::MouseMove { dx_q4, dy_q4 } => {
                if dx_q4 != 0 || dy_q4 != 0 {
                    sess.queue_motion(dx_q4, dy_q4);
                }
            }
            OwnedFrame::MouseScroll { dx_hi, dy_hi } => {
                if dx_hi != 0 || dy_hi != 0 {
                    sess.queue_scroll(dx_hi, dy_hi);
                }
            }
            other => {
                let _ = sess.send_frame_tcp(&other.as_frame());
            }
        }
    }
}

fn dispatch_or_queue(frame: OwnedFrame) -> bool {
    if let Some(sess) = current_session() {
        if sess.alive.load(Ordering::Relaxed) {
            return match frame {
                OwnedFrame::MouseMove { dx_q4, dy_q4 } => {
                    sess.queue_motion(dx_q4, dy_q4);
                    true
                }
                OwnedFrame::MouseScroll { dx_hi, dy_hi } => {
                    sess.queue_scroll(dx_hi, dy_hi);
                    true
                }
                OwnedFrame::Touch {
                    phase,
                    slot,
                    x,
                    y,
                } => {
                    sess.queue_touch(phase, slot, x, y);
                    true
                }
                other => sess.send_frame_tcp(&other.as_frame()),
            };
        }
    }

    if matches!(&frame, OwnedFrame::MacroTrigger { name } if name.starts_with("cev.display.") || name.starts_with("cev.couch.")) {
        return false; // Never replay desktop control or captured text after reconnect/resume.
    }
    if matches!(&frame, OwnedFrame::Touch { .. }) {
        return false; // Never replay touch contacts after reconnect/resume.
    }
    let Ok(mut q) = pending_actions().lock() else {
        return false;
    };
    if let Some(sess) = current_session() {
        if sess.alive.load(Ordering::Relaxed) {
            return match frame {
                OwnedFrame::MouseMove { dx_q4, dy_q4 } => {
                    sess.queue_motion(dx_q4, dy_q4);
                    true
                }
                OwnedFrame::MouseScroll { dx_hi, dy_hi } => {
                    sess.queue_scroll(dx_hi, dy_hi);
                    true
                }
                OwnedFrame::Touch {
                    phase,
                    slot,
                    x,
                    y,
                } => {
                    sess.queue_touch(phase, slot, x, y);
                    true
                }
                other => sess.send_frame_tcp(&other.as_frame()),
            };
        }
    }
    if !AUTO_QUEUE_ENABLED.load(Ordering::Relaxed) {
        return false;
    }
    q.push(Instant::now(), frame);
    true
}

fn disconnect_internal(reason: &str) {
    if let Ok(mut g) = session_lock().write() {
        if let Some(sess) = g.take() {
            let _ = sess.send_frame_tcp(&Frame::ReleaseAll);
            sess.alive.store(false, Ordering::Relaxed);
            let _ = sess.tcp_tx.send(TcpOut::Shutdown);
            if let Some(ref s) = sess.tcp_shutdown {
                let _ = s.shutdown(Shutdown::Both);
            }
            if let Some(ref efd) = sess.udp_wake {
                efd.signal();
            }
            if let Some(t) = sess.motion_thread.get() {
                t.unpark();
            }
            if let Some(t) = sess.touch_thread.get() {
                t.unpark();
            }
            let _ = sess
                .event_tx
                .send(format!("{{\"type\":\"disconnected\",\"reason\":\"{reason}\"}}"));
        }
    }
    clear_video_pipeline();
}

fn enable_tcp_keepalive(stream: &TcpStream) {
    unsafe {
        let fd = stream.as_raw_fd();
        let on: libc::c_int = 1;
        let idle: libc::c_int = 10;
        let intvl: libc::c_int = 5;
        let cnt: libc::c_int = 3;
        let user_timeout_ms: libc::c_int = 15_000;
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
        libc::setsockopt(
            fd,
            libc::IPPROTO_TCP,
            libc::TCP_USER_TIMEOUT,
            &user_timeout_ms as *const _ as *const libc::c_void,
            len,
        );
        let tos: libc::c_int = 0x10; // IPTOS_LOWDELAY
        libc::setsockopt(
            fd,
            libc::IPPROTO_IP,
            libc::IP_TOS,
            &tos as *const _ as *const libc::c_void,
            len,
        );
    }
}

fn connect_internal(
    host: &str,
    port: u16,
    psk_hex: &str,
    tcp_only: bool,
    client_name: &str,
) -> Result<(), String> {
    disconnect_internal("reconnect");

    let psk = decode_hex_32(psk_hex).ok_or_else(|| "Invalid 64-char hex key".to_string())?;
    let _ = event_channel().0.send(serde_json::json!({"type":"text_sync","state":{"kind":"display_device","id":encode_hex(&cev_proto::crypto::device_key_id(&psk))}}).to_string());
    let addr_str = format!("{host}:{port}");
    let addr: SocketAddr = addr_str
        .to_socket_addrs()
        .map_err(|e| format!("resolve {addr_str}: {e}"))?
        .next()
        .ok_or_else(|| format!("no address for {addr_str}"))?;

    let mut tcp = TcpStream::connect_timeout(&addr, Duration::from_millis(1500))
        .map_err(|e| format!("TCP connect {addr}: {e}"))?;
    let _ = tcp.set_nodelay(true);
    let _ = tcp.set_read_timeout(Some(Duration::from_secs(4)));
    enable_tcp_keepalive(&tcp);

    // Fresh connection key prevents nonce reuse and cross-connection replay.
    let client_nonce = random_bytes::<16>().map_err(|e| format!("rng: {e:?}"))?;
    let mut negotiate = vec![0xCF];
    negotiate.extend_from_slice(&cev_proto::crypto::device_key_id(&psk));
    negotiate.extend_from_slice(&client_nonce);
    write_tcp_frame(&mut tcp, &negotiate).map_err(|e|format!("session negotiation: {e}"))?;
    let mut challenge = Vec::new();
    if !read_tcp_frame(&mut tcp, &mut challenge).map_err(|e|e.to_string())? || challenge.len()!=17 || challenge[0]!=0xCF {return Err("Server requires updated CeV protocol".into());}
    let mut server_nonce=[0u8;16];server_nonce.copy_from_slice(&challenge[1..]);
    let key=derive_pairing_key(&psk,&client_nonce,&server_nonce,"cev-session-v2");
    let sid_bytes = random_bytes::<4>().map_err(|e| format!("rng: {e:?}"))?;
    let session_id = u32::from_le_bytes(sid_bytes);
    let cipher = SessionCipher::new(&key, session_id);

    // Synchronous Hello -> Welcome handshake so server registers session_id before any UDP packet
    let mut hello_plain = [0u8; 300];
    let hlen = (Frame::Hello {
        proto_ver: PROTO_VERSION,
        client_name,
    })
    .encode(&mut hello_plain)
    .map_err(|e| format!("encode hello: {e:?}"))?;
    let mut hello_sealed = [0u8; 360];
    let hslen = cipher
        .seal_into(
            Direction::ClientToServer,
            FLAG_DATA,
            &hello_plain[..hlen],
            &mut hello_sealed,
        )
        .map_err(|e| format!("seal hello: {e:?}"))?;
    write_tcp_frame(&mut tcp, &hello_sealed[..hslen]).map_err(|e| format!("send hello: {e}"))?;

    let mut tcp_replay = ReplayWindow::new();
    let mut welcome_buf = Vec::with_capacity(512);
    if !read_tcp_frame(&mut tcp, &mut welcome_buf)
        .map_err(|e| format!("handshake failed (wrong key?): {e}"))?
    {
        return Err("Server closed connection during handshake (wrong key?)".into());
    }
    let (_, wpt) = cipher
        .open_in_place(
            Direction::ServerToClient,
            &mut welcome_buf,
            &mut tcp_replay,
            true,
        )
        .map_err(|_| "Authentication failed (wrong key)".to_string())?;
    let _ = Frame::decode(wpt).map_err(|_| "Invalid Welcome frame".to_string())?;
    // Blocking read with TCP_USER_TIMEOUT + SO_KEEPALIVE (zero 15s idle wakeups)
    let _ = tcp.set_read_timeout(None);

    let udp = if !tcp_only {
        let bind_addr = if addr.is_ipv6() {
            "[::]:0"
        } else {
            "0.0.0.0:0"
        };
        match UdpSocket::bind(bind_addr) {
            Ok(u) => {
                let _ = u.connect(addr);
                let _ = u.set_nonblocking(true);
                unsafe {
                    let tos: libc::c_int = 0x10; // IPTOS_LOWDELAY
                    libc::setsockopt(
                        u.as_raw_fd(),
                        libc::IPPROTO_IP,
                        libc::IP_TOS,
                        &tos as *const _ as *const libc::c_void,
                        std::mem::size_of::<libc::c_int>() as libc::socklen_t,
                    );
                    let rcvbuf: libc::c_int = 1_048_576; // 1 MB for bursty UDP video chunks
                    libc::setsockopt(
                        u.as_raw_fd(),
                        libc::SOL_SOCKET,
                        libc::SO_RCVBUF,
                        &rcvbuf as *const _ as *const libc::c_void,
                        std::mem::size_of::<libc::c_int>() as libc::socklen_t,
                    );
                }
                Some(u)
            }
            Err(_) => None,
        }
    } else {
        None
    };

    let use_udp = udp.is_some() && !tcp_only;
    let (tcp_tx, tcp_rx) = mpsc::channel::<TcpOut>();
    let event_tx = event_channel().0.clone();
    let udp_wake = if udp.is_some() { EventFd::new() } else { None };
    let tcp_shutdown = tcp.try_clone().ok();

    let sess = Arc::new(ClientSession {
        cipher,
        udp: udp.as_ref().and_then(|u| u.try_clone().ok()),
        udp_wake,
        tcp_tx,
        tcp_shutdown,
        tcp_only_mode: tcp_only,
        use_udp_motion: AtomicBool::new(use_udp),
        udp_errs: AtomicU32::new(0),
        udp_unanswered_since_ms: AtomicU64::new(0),
        alive: AtomicBool::new(true),
        last_rtt_us: AtomicU64::new(0),
        event_tx: event_tx.clone(),
        pending_dx_q4: AtomicI32::new(0),
        pending_dy_q4: AtomicI32::new(0),
        pending_sx_hi: AtomicI32::new(0),
        pending_sy_hi: AtomicI32::new(0),
        motion_thread: OnceLock::new(),
        pending_touch: Mutex::new(VecDeque::new()),
        touch_thread: OnceLock::new(),
    });

    // Dedicated lock-free coalescing motion/scroll sender thread:
    // 0ms first-sample wake, 6ms (~166Hz) steady-state coalescing, zero UI-thread socket calls.
    {
        let sess_m = sess.clone();
        let handle = std::thread::Builder::new()
            .name("cev-cli-motion".into())
            .spawn(move || {
                while sess_m.alive.load(Ordering::Relaxed) {
                    let dx = sess_m.pending_dx_q4.swap(0, Ordering::AcqRel);
                    let dy = sess_m.pending_dy_q4.swap(0, Ordering::AcqRel);
                    let sx = sess_m.pending_sx_hi.swap(0, Ordering::AcqRel);
                    let sy = sess_m.pending_sy_hi.swap(0, Ordering::AcqRel);

                    let mut sent = false;
                    if dx != 0 || dy != 0 {
                        sess_m.send_frame_fast(&Frame::MouseMove {
                            dx_q4: dx.clamp(i16::MIN as i32, i16::MAX as i32) as i16,
                            dy_q4: dy.clamp(i16::MIN as i32, i16::MAX as i32) as i16,
                        });
                        sent = true;
                    }
                    if sx != 0 || sy != 0 {
                        sess_m.send_frame_fast(&Frame::MouseScroll {
                            dx_hi: sx.clamp(i16::MIN as i32, i16::MAX as i32) as i16,
                            dy_hi: sy.clamp(i16::MIN as i32, i16::MAX as i32) as i16,
                        });
                        sent = true;
                    }

                    if sent {
                        std::thread::sleep(Duration::from_millis(MOTION_COALESCE_MS));
                    } else {
                        std::thread::park();
                    }
                }
            })
            .map_err(|e| format!("spawn motion tx: {e}"))?;
        let _ = sess.motion_thread.set(handle.thread().clone());
    }

    // Dedicated touch sender thread: drains the ordered touch queue (moves already coalesced
    // per slot by queue_touch) and writes Frame::Touch directly, outside the UI thread.
    {
        let sess_t = sess.clone();
        let handle = std::thread::Builder::new()
            .name("cev-cli-touch".into())
            .spawn(move || {
                let mut batch: Vec<TouchEvent> = Vec::new();
                while sess_t.alive.load(Ordering::Relaxed) {
                    batch.clear();
                    if let Ok(mut q) = sess_t.pending_touch.lock() {
                        batch.extend(q.drain(..));
                    }
                    if batch.is_empty() {
                        std::thread::park();
                        continue;
                    }
                    for ev in &batch {
                        sess_t.send_frame_tcp(&Frame::Touch {
                            phase: ev.phase,
                            slot: ev.slot,
                            x: ev.x,
                            y: ev.y,
                        });
                    }
                }
            })
            .map_err(|e| format!("spawn touch tx: {e}"))?;
        let _ = sess.touch_thread.set(handle.thread().clone());
    }

    // TCP writer thread (blocking recv, zero idle wakeups, batches queued frames)
    let mut tcp_writer = tcp.try_clone().map_err(|e| format!("tcp clone: {e}"))?;
    let _ = tcp_writer.set_write_timeout(Some(Duration::from_secs(2)));
    let sess_w = sess.clone();
    std::thread::Builder::new()
        .name("cev-cli-tcp-tx".into())
        .spawn(move || {
            let mut batch = Vec::with_capacity(4096);
            while sess_w.alive.load(Ordering::Relaxed) {
                match tcp_rx.recv() {
                    Ok(TcpOut::Shutdown) | Err(_) => break,
                    Ok(pkt) => {
                        batch.clear();
                        let s = pkt.as_slice();
                        let len = s.len() as u16;
                        batch.extend_from_slice(&len.to_le_bytes());
                        batch.extend_from_slice(s);
                        let mut shutdown_after = false;
                        while batch.len() < 4096 {
                            match tcp_rx.try_recv() {
                                Ok(TcpOut::Shutdown) => {
                                    shutdown_after = true;
                                    break;
                                }
                                Ok(next) => {
                                    let ns = next.as_slice();
                                    let nlen = ns.len() as u16;
                                    batch.extend_from_slice(&nlen.to_le_bytes());
                                    batch.extend_from_slice(ns);
                                }
                                Err(_) => break,
                            }
                        }
                        if tcp_writer.write_all(&batch).is_err() {
                            let _ = tcp_writer.shutdown(Shutdown::Both);
                            break;
                        }
                        if shutdown_after {
                            let _ = tcp_writer.shutdown(Shutdown::Both);
                            break;
                        }
                    }
                }
            }
            let _ = tcp_writer.shutdown(Shutdown::Both);
            let was_alive = sess_w.alive.swap(false, Ordering::Relaxed);
            if was_alive {
                let _ = sess_w
                    .event_tx
                    .send("{\"type\":\"disconnected\",\"reason\":\"write_err\"}".to_string());
            }
            clear_video_pipeline();
        })
        .map_err(|e| format!("spawn tcp tx: {e}"))?;

    // TCP reader thread (blocking read, unblocked via shutdown on disconnect)
    let mut tcp_reader = tcp;
    let sess_r = sess.clone();
    std::thread::Builder::new()
        .name("cev-cli-tcp-rx".into())
        .spawn(move || {
            let mut buf = Vec::with_capacity(4096);
            let mut replay = tcp_replay;
            while sess_r.alive.load(Ordering::Relaxed) {
                match read_tcp_frame(&mut tcp_reader, &mut buf) {
                    Ok(true) => {
                        sess_r.handle_server_packet(&mut buf, &mut replay, true, false);
                    }
                    Ok(false) => break,
                    Err(e)
                        if e.kind() == std::io::ErrorKind::WouldBlock
                            || e.kind() == std::io::ErrorKind::TimedOut =>
                    {
                        continue;
                    }
                    Err(_) => break,
                }
            }
            let was_alive = sess_r.alive.swap(false, Ordering::Relaxed);
            if was_alive {
                let _ = sess_r
                    .event_tx
                    .send("{\"type\":\"disconnected\",\"reason\":\"eof\"}".to_string());
            }
            clear_video_pipeline();
        })
        .map_err(|e| format!("spawn tcp rx: {e}"))?;

    // UDP reader thread (eventfd-woken infinite poll, zero idle wakeups)
    if let Some(udp_rx) = udp {
        let sess_u = sess.clone();
        std::thread::Builder::new()
            .name("cev-cli-udp-rx".into())
            .spawn(move || {
                let mut buf = [0u8; MAX_PACKET_SIZE + 64];
                let mut replay = ReplayWindow::new();
                let wake_fd = sess_u.udp_wake.as_ref().map(|e| e.0).unwrap_or(-1);
                let mut pfds = [
                    libc::pollfd {
                        fd: udp_rx.as_raw_fd(),
                        events: libc::POLLIN,
                        revents: 0,
                    },
                    libc::pollfd {
                        fd: wake_fd,
                        events: libc::POLLIN,
                        revents: 0,
                    },
                ];
                let nfds: libc::nfds_t = if wake_fd >= 0 { 2 } else { 1 };
                let timeout_ms: libc::c_int = if wake_fd >= 0 { -1 } else { 500 };
                while sess_u.alive.load(Ordering::Relaxed) {
                    pfds[0].revents = 0;
                    pfds[1].revents = 0;
                    let rc = unsafe { libc::poll(pfds.as_mut_ptr(), nfds, timeout_ms) };
                    if rc < 0 {
                        let err = std::io::Error::last_os_error();
                        if err.kind() == std::io::ErrorKind::Interrupted {
                            continue;
                        }
                        break;
                    }
                    if rc == 0 {
                        continue;
                    }
                    if wake_fd >= 0 && (pfds[1].revents & libc::POLLIN) != 0 {
                        break;
                    }
                    if (pfds[0].revents & libc::POLLIN) != 0 {
                        loop {
                            match udp_rx.recv(&mut buf) {
                                Ok(n) => {
                                    sess_u.handle_server_packet(
                                        &mut buf[..n],
                                        &mut replay,
                                        false,
                                        true,
                                    );
                                }
                                Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => break,
                                Err(_) => return,
                            }
                        }
                    }
                }
            })
            .ok();
    }

    // Atomically flush queued wake-up actions and install SESSION so ordering is race-free
    {
        let mut q = pending_actions()
            .lock()
            .map_err(|_| "pending queue poisoned".to_string())?;
        let queued = q.drain_valid(Instant::now());
        if let Ok(mut s_slot) = session_lock().write() {
            *s_slot = Some(sess.clone());
        }
        flush_pending_actions(&sess, queued);
    }

    // Initial Ping (Hello already completed synchronously)
    if use_udp {
        let _ = sess
            .udp_unanswered_since_ms
            .compare_exchange(0, now_ms(), Ordering::Relaxed, Ordering::Relaxed);
    }
    sess.send_frame_fast(&Frame::Ping {
        client_ts_us: now_us(),
    });

    let _ = event_tx.send(
        serde_json::json!({
            "type": "connected",
            "host": host,
            "port": port,
            "transport": if use_udp { "UDP+TCP" } else { "TCP (USB)" },
        })
        .to_string(),
    );

    Ok(())
}

#[derive(Deserialize)]
struct DiscReplyRaw {
    magic: String,
    name: String,
    port: u16,
    niri: bool,
    pairing: bool,
}

#[derive(Serialize)]
struct DiscHost {
    ip: String,
    name: String,
    port: u16,
    niri: bool,
    pairing: bool,
}

fn discover_internal(timeout_ms: u64, extra_broadcasts: &str) -> Vec<DiscHost> {
    let Ok(sock) = UdpSocket::bind("0.0.0.0:0") else {
        return vec![];
    };
    let _ = sock.set_broadcast(true);
    let _ = sock.set_read_timeout(Some(Duration::from_millis(80)));

    let mut targets = vec![format!("255.255.255.255:{DISCOVERY_PORT}")];
    for b in extra_broadcasts
        .split(',')
        .map(|s| s.trim())
        .filter(|s| !s.is_empty())
    {
        targets.push(format!("{b}:{DISCOVERY_PORT}"));
    }
    for t in &targets {
        let _ = sock.send_to(DISCOVERY_MAGIC, t);
    }

    let deadline = Instant::now() + Duration::from_millis(timeout_ms.clamp(150, 3000));
    let mut seen = HashSet::new();
    let mut out = Vec::new();
    let mut buf = [0u8; 512];

    while Instant::now() < deadline {
        match sock.recv_from(&mut buf) {
            Ok((n, peer)) => {
                if let Ok(raw) = serde_json::from_slice::<DiscReplyRaw>(&buf[..n]) {
                    if raw.magic == "CEV_DISC_V1" {
                        let ip = peer.ip().to_string();
                        if seen.insert((ip.clone(), raw.port)) {
                            out.push(DiscHost {
                                ip,
                                name: raw.name,
                                port: raw.port,
                                niri: raw.niri,
                                pairing: raw.pairing,
                            });
                        }
                    }
                }
            }
            Err(_) => continue,
        }
    }
    out
}

fn pair_with_pin_internal(host: &str, port: u16, pin: &str) -> Result<String, String> {
    let addr_str = format!("{host}:{port}");
    let addr: SocketAddr = addr_str
        .to_socket_addrs()
        .map_err(|e| format!("resolve {addr_str}: {e}"))?
        .next()
        .ok_or_else(|| format!("no address for {addr_str}"))?;

    let mut stream = TcpStream::connect_timeout(&addr, Duration::from_secs(5))
        .map_err(|e| format!("connect {addr}: {e}"))?;
    let _ = stream.set_nodelay(true);
    let _ = stream.set_read_timeout(Some(Duration::from_secs(5)));

    let (cli_sk, cli_pk) = new_ephemeral_keypair();
    let cli_nonce = random_bytes::<16>().map_err(|e| format!("rng: {e:?}"))?;

    let mut init = [0u8; 50];
    init[0] = PAIR_MAGIC;
    init[1] = PAIR_INIT;
    init[2..34].copy_from_slice(cli_pk.as_bytes());
    init[34..50].copy_from_slice(&cli_nonce);
    write_tcp_frame(&mut stream, &init).map_err(|e| format!("send PairInit: {e}"))?;

    let mut ch = Vec::new();
    if !read_tcp_frame(&mut stream, &mut ch).map_err(|e| format!("read PairChallenge: {e}"))? {
        return Err("Server closed connection".into());
    }
    if ch.len() >= 2 && ch[0] == PAIR_MAGIC && ch[1] == PAIR_ERR {
        return Err(String::from_utf8_lossy(&ch[2..]).to_string());
    }
    if ch.len() != 82 || ch[0] != PAIR_MAGIC || ch[1] != PAIR_CHALLENGE {
        return Err("Invalid PairChallenge".into());
    }

    let mut srv_pk_bytes = [0u8; 32];
    srv_pk_bytes.copy_from_slice(&ch[2..34]);
    let mut srv_nonce = [0u8; 16];
    srv_nonce.copy_from_slice(&ch[34..50]);
    let mut srv_mac = [0u8; 32];
    srv_mac.copy_from_slice(&ch[50..82]);

    let srv_pk = X25519PublicKey::from(srv_pk_bytes);
    let shared = cli_sk.diffie_hellman(&srv_pk);
    let auth_key = derive_pairing_key(shared.as_bytes(), &cli_nonce, &srv_nonce, pin.trim());
    let expected_srv_mac = pairing_mac(&auth_key, b"srv", cli_pk.as_bytes(), &srv_pk_bytes);
    if !ct_eq(&srv_mac, &expected_srv_mac) {
        return Err("Wrong PIN".into());
    }

    let cli_mac = pairing_mac(&auth_key, b"cli", cli_pk.as_bytes(), &srv_pk_bytes);
    let mut confirm = [0u8; 34];
    confirm[0] = PAIR_MAGIC;
    confirm[1] = PAIR_CONFIRM;
    confirm[2..34].copy_from_slice(&cli_mac);
    write_tcp_frame(&mut stream, &confirm).map_err(|e| format!("send PairConfirm: {e}"))?;

    let mut grant = Vec::new();
    if !read_tcp_frame(&mut stream, &mut grant).map_err(|e| format!("read PairGrant: {e}"))? {
        return Err("Server closed connection".into());
    }
    if grant.len() >= 2 && grant[0] == PAIR_MAGIC && grant[1] == PAIR_ERR {
        return Err(String::from_utf8_lossy(&grant[2..]).to_string());
    }
    if grant.len() != 50 || grant[0] != PAIR_MAGIC || grant[1] != PAIR_GRANT {
        return Err("Invalid PairGrant".into());
    }

    let mut enc_psk = [0u8; 48];
    enc_psk.copy_from_slice(&grant[2..50]);
    let psk =
        open_psk_grant(&auth_key, &enc_psk).map_err(|_| "Failed to decrypt PSK".to_string())?;
    Ok(encode_hex(&psk))
}

// ======================== JNI EXPORTS ========================

fn jstr_to_string(env: &jni::Env<'_>, s: &JString<'_>) -> jni::errors::Result<String> {
    if s.is_null() {
        return Ok(String::new());
    }
    Ok(s.mutf8_chars(env)?.to_str().into_owned())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fev_cev_nativecore_NativeCore_nativeConnect<'caller>(
    mut unowned_env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
    host: JString<'caller>,
    port: jint,
    psk_hex: JString<'caller>,
    tcp_only: jboolean,
    client_name: JString<'caller>,
) -> JString<'caller> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JString<'caller>> {
            let host_s = jstr_to_string(env, &host)?;
            let psk_s = jstr_to_string(env, &psk_hex)?;
            let name_s = jstr_to_string(env, &client_name)?;
            let res = match connect_internal(&host_s, port as u16, &psk_s, tcp_only, &name_s) {
                Ok(()) => "{\"ok\":true}".to_string(),
                Err(e) => serde_json::json!({"ok": false, "error": e}).to_string(),
            };
            JString::from_str(env, res)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fev_cev_nativecore_NativeCore_nativeDisconnect<'caller>(
    _unowned_env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
) {
    AUTO_QUEUE_ENABLED.store(false, Ordering::Relaxed);
    if let Ok(mut q) = pending_actions().lock() {
        q.clear();
    }
    disconnect_internal("manual");
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fev_cev_nativecore_NativeCore_nativeDisconnectIdle<'caller>(
    _unowned_env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
) {
    disconnect_internal("idle");
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fev_cev_nativecore_NativeCore_nativeSetAutoQueue<'caller>(
    _unowned_env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
    enabled: jboolean,
) {
    AUTO_QUEUE_ENABLED.store(enabled, Ordering::Relaxed);
    if !enabled {
        if let Ok(mut q) = pending_actions().lock() {
            q.clear();
        }
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fev_cev_nativecore_NativeCore_nativeClearPendingActions<'caller>(
    _unowned_env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
) {
    if let Ok(mut q) = pending_actions().lock() {
        q.clear();
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fev_cev_nativecore_NativeCore_nativeWakeEventPoller<'caller>(
    _unowned_env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
) {
    let _ = event_channel().0.send(WAKE_SENTINEL.to_string());
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fev_cev_nativecore_NativeCore_nativeIsConnected<'caller>(
    _unowned_env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
) -> jboolean {
    current_session()
        .map(|s| s.alive.load(Ordering::Relaxed))
        .unwrap_or(false)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fev_cev_nativecore_NativeCore_nativeDiscover<'caller>(
    mut unowned_env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
    timeout_ms: jint,
    extra_broadcasts: JString<'caller>,
) -> JString<'caller> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JString<'caller>> {
            let extra = jstr_to_string(env, &extra_broadcasts)?;
            let hosts = discover_internal(timeout_ms.max(150) as u64, &extra);
            let json = serde_json::to_string(&hosts).unwrap_or_else(|_| "[]".into());
            JString::from_str(env, json)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fev_cev_nativecore_NativeCore_nativePairWithPin<'caller>(
    mut unowned_env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
    host: JString<'caller>,
    port: jint,
    pin: JString<'caller>,
) -> JString<'caller> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JString<'caller>> {
            let host_s = jstr_to_string(env, &host)?;
            let pin_s = jstr_to_string(env, &pin)?;
            let json = match pair_with_pin_internal(&host_s, port as u16, &pin_s) {
                Ok(psk_hex) => serde_json::json!({"ok": true, "psk_hex": psk_hex}).to_string(),
                Err(e) => serde_json::json!({"ok": false, "error": e}).to_string(),
            };
            JString::from_str(env, json)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fev_cev_nativecore_NativeCore_nativePollEvent<'caller>(
    mut unowned_env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
    timeout_ms: jint,
) -> JString<'caller> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JString<'caller>> {
            let msg = {
                let (_, rx_lock) = event_channel();
                if let Ok(rx) = rx_lock.lock() {
                    rx.recv_timeout(Duration::from_millis(timeout_ms.clamp(10, 30_000) as u64))
                        .ok()
                        .filter(|s| s != WAKE_SENTINEL)
                } else {
                    None
                }
            };
            match msg {
                Some(s) => JString::from_str(env, s),
                None => Ok(JString::null()),
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fev_cev_nativecore_NativeCore_nativePollVideo<'caller>(
    mut unowned_env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
    timeout_ms: jint,
) -> jni::sys::jbyteArray {
    unowned_env
        .with_env(|env| -> jni::errors::Result<jni::sys::jbyteArray> {
            let msg = {
                let (_, rx_lock) = video_channel();
                if let Ok(rx) = rx_lock.lock() {
                    rx.recv_timeout(Duration::from_millis(timeout_ms.clamp(0, 2000) as u64))
                        .ok()
                } else {
                    None
                }
            };
            match msg {
                Some(frame) => {
                    let mut out = Vec::with_capacity(10 + frame.data.len());
                    out.extend_from_slice(&frame.seq.to_le_bytes());
                    out.push(frame.flags);
                    out.push(frame.codec);
                    out.extend_from_slice(&(frame.data.len() as u32).to_le_bytes());
                    out.extend_from_slice(&frame.data);
                    let arr = env.byte_array_from_slice(&out)?;
                    Ok(arr.into_raw() as jni::sys::jbyteArray)
                }
                None => Ok(std::ptr::null_mut()),
            }
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fev_cev_nativecore_NativeCore_nativeSendMouseDelta<'caller>(
    _unowned_env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
    dx_q4: jint,
    dy_q4: jint,
) {
    if let Some(sess) = current_session() {
        if sess.alive.load(Ordering::Relaxed) {
            sess.queue_motion(dx_q4, dy_q4);
            return;
        }
    }
    let _ = dispatch_or_queue(OwnedFrame::MouseMove { dx_q4, dy_q4 });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fev_cev_nativecore_NativeCore_nativeSendScroll<'caller>(
    _unowned_env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
    dx_hi: jint,
    dy_hi: jint,
) {
    if let Some(sess) = current_session() {
        if sess.alive.load(Ordering::Relaxed) {
            sess.queue_scroll(dx_hi, dy_hi);
            return;
        }
    }
    let _ = dispatch_or_queue(OwnedFrame::MouseScroll { dx_hi, dy_hi });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fev_cev_nativecore_NativeCore_nativeSendMouseButton<'caller>(
    _unowned_env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
    button: jint,
    pressed: jboolean,
) {
    if let Some(btn) = MouseButton::from_u8(button as u8) {
        let _ = dispatch_or_queue(OwnedFrame::MouseButton {
            button: btn,
            pressed,
        });
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fev_cev_nativecore_NativeCore_nativeSendKey<'caller>(
    _unowned_env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
    evdev_code: jint,
    state: jint,
) {
    let _ = dispatch_or_queue(OwnedFrame::KeyEvent {
        code: evdev_code as u16,
        state: state as u8,
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fev_cev_nativecore_NativeCore_nativeSendAndroidKey<'caller>(
    _unowned_env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
    android_keycode: jint,
    state: jint,
) -> jboolean {
    if let Some(evdev_code) = android_keycode_to_evdev(android_keycode) {
        return dispatch_or_queue(OwnedFrame::KeyEvent {
            code: evdev_code,
            state: state as u8,
        });
    }
    false
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fev_cev_nativecore_NativeCore_nativeSendCombo<'caller>(
    _unowned_env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
    mods: jint,
    code1: jint,
    code2: jint,
) {
    let mut codes = [0u16; 4];
    let mut count = 0u8;
    if code1 > 0 {
        codes[0] = code1 as u16;
        count += 1;
    }
    if code2 > 0 {
        codes[count as usize] = code2 as u16;
        count += 1;
    }
    let _ = dispatch_or_queue(OwnedFrame::KeyCombo {
        mods: mods as u8,
        count,
        codes,
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fev_cev_nativecore_NativeCore_nativeSendText<'caller>(
    mut unowned_env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
    text: JString<'caller>,
) {
    unowned_env
        .with_env(|env| -> jni::errors::Result<()> {
            let s = jstr_to_string(env, &text)?;
            if !s.is_empty() {
                let _ = dispatch_or_queue(OwnedFrame::TextInput { text: s });
            }
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fev_cev_nativecore_NativeCore_nativeSendNiriAction<'caller>(
    mut unowned_env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
    action_id: jint,
    arg_i32: jint,
    arg_str: JString<'caller>,
) {
    unowned_env
        .with_env(|env| -> jni::errors::Result<()> {
            let s = jstr_to_string(env, &arg_str)?;
            if let Some(action) = NiriActionId::from_u16(action_id as u16) {
                let _ = dispatch_or_queue(OwnedFrame::NiriAction {
                    action,
                    arg_i32,
                    arg_str: s,
                });
            }
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fev_cev_nativecore_NativeCore_nativeSendMacro<'caller>(
    mut unowned_env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
    name: JString<'caller>,
) {
    unowned_env
        .with_env(|env| -> jni::errors::Result<()> {
            let s = jstr_to_string(env, &name)?;
            if !s.is_empty() {
                let _ = dispatch_or_queue(OwnedFrame::MacroTrigger { name: s });
            }
            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fev_cev_nativecore_NativeCore_nativeReleaseAll<'caller>(
    _unowned_env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
) {
    if let Some(sess) = current_session() {
        sess.send_frame_tcp(&Frame::ReleaseAll);
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fev_cev_nativecore_NativeCore_nativePing<'caller>(
    _unowned_env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
) {
    if let Some(sess) = current_session() {
        let now = now_ms();
        if !sess.tcp_only_mode {
            let pending_since = sess.udp_unanswered_since_ms.load(Ordering::Relaxed);
            let udp_stale = pending_since != 0 && now.saturating_sub(pending_since) > 3000;
            if udp_stale && sess.use_udp_motion.swap(false, Ordering::Relaxed) {
                let _ = sess.event_tx.send(
                    "{\"type\":\"connected\",\"transport\":\"TCP (UDP fallback)\"}".to_string(),
                );
            }
            // Probe UDP directly so it auto-recovers if UDP opens up
            if let Some(udp) = &sess.udp {
                let mut plain = [0u8; 16];
                if let Ok(plen) = (Frame::Ping {
                    client_ts_us: now_us(),
                })
                .encode(&mut plain)
                {
                    let mut sealed = [0u8; 64];
                    if let Ok(slen) = sess.cipher.seal_into(
                        Direction::ClientToServer,
                        FLAG_DATA,
                        &plain[..plen],
                        &mut sealed,
                    ) {
                        if udp.send(&sealed[..slen]).is_ok() {
                            let _ = sess.udp_unanswered_since_ms.compare_exchange(
                                0,
                                now,
                                Ordering::Relaxed,
                                Ordering::Relaxed,
                            );
                        }
                    }
                }
            }
        }
        if !sess.use_udp_motion.load(Ordering::Relaxed) {
            sess.send_frame_tcp(&Frame::Ping {
                client_ts_us: now_us(),
            });
        }
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fev_cev_nativecore_NativeCore_nativeSendMediaControl<'caller>(
    _unowned_env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
    cmd: jint,
    value: jint,
) {
    if let Some(c) = MediaCmd::from_u8(cmd as u8) {
        let _ = dispatch_or_queue(OwnedFrame::MediaControl {
            cmd: c,
            value: value.clamp(0, 150) as u8,
        });
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fev_cev_nativecore_NativeCore_nativeCenterCursor<'caller>(
    _unowned_env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
) {
    if let Some(sess) = current_session() {
        if sess.alive.load(Ordering::Relaxed) {
            sess.pending_dx_q4.store(0, Ordering::Relaxed);
            sess.pending_dy_q4.store(0, Ordering::Relaxed);
            sess.send_frame_fast(&Frame::CenterCursor);
            return;
        }
    }
    let _ = dispatch_or_queue(OwnedFrame::CenterCursor);
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fev_cev_nativecore_NativeCore_nativeMoveTextCursor<'caller>(
    _unowned_env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
    delta: jint,
) {
    if delta != 0 {
        let _ = dispatch_or_queue(OwnedFrame::MoveCursor { delta });
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fev_cev_nativecore_NativeCore_nativePullText<'caller>(
    _unowned_env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
) {
    let _ = dispatch_or_queue(OwnedFrame::PullText);
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fev_cev_nativecore_NativeCore_nativeSendClientState<'caller>(
    _unowned_env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
    active: jboolean,
) {
    if let Some(sess) = current_session() {
        if sess.alive.load(Ordering::Relaxed) {
            sess.send_frame_tcp(&Frame::ClientState { active });
        }
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fev_cev_nativecore_NativeCore_nativeSendPinchZoom<'caller>(
    _unowned_env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
    delta_hi: jint,
    phase: jint,
) {
    let _ = dispatch_or_queue(OwnedFrame::PinchZoom {
        delta_hi,
        phase: phase.clamp(0, 2) as u8,
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fev_cev_nativecore_NativeCore_nativeSendTouch<'caller>(
    _unowned_env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
    phase: jint,
    slot: jint,
    x: jint,
    y: jint,
) {
    if !(0..=3).contains(&phase) || !(0..10).contains(&slot) {
        return;
    }
    let _ = dispatch_or_queue(OwnedFrame::Touch {
        phase: phase as u8,
        slot: slot as u8,
        x: x.clamp(0, 65535) as u16,
        y: y.clamp(0, 65535) as u16,
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_fev_cev_nativecore_NativeCore_nativeProbeTcp<'caller>(
    _unowned_env: EnvUnowned<'caller>,
    _class: JClass<'caller>,
) {
    if let Some(sess) = current_session() {
        sess.send_frame_tcp(&Frame::Ping {
            client_ts_us: now_us(),
        });
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pending_queue_coalesces_and_expires() {
        let mut q = PendingQueue::new();
        let t0 = Instant::now();

        q.push(t0, OwnedFrame::MouseMove { dx_q4: 10, dy_q4: -5 });
        q.push(
            t0 + Duration::from_millis(10),
            OwnedFrame::MouseMove { dx_q4: 6, dy_q4: 15 },
        );
        q.push(
            t0 + Duration::from_millis(20),
            OwnedFrame::MediaControl {
                cmd: MediaCmd::SetVolume,
                value: 40,
            },
        );
        q.push(
            t0 + Duration::from_millis(30),
            OwnedFrame::MediaControl {
                cmd: MediaCmd::SetVolume,
                value: 75,
            },
        );
        q.push(
            t0 + Duration::from_millis(40),
            OwnedFrame::NiriAction {
                action: NiriActionId::ToggleOverview,
                arg_i32: 0,
                arg_str: String::new(),
            },
        );

        let drained = q.drain_valid(t0 + Duration::from_millis(50));
        assert_eq!(
            drained,
            vec![
                OwnedFrame::MouseMove { dx_q4: 16, dy_q4: 10 },
                OwnedFrame::MediaControl {
                    cmd: MediaCmd::SetVolume,
                    value: 75
                },
                OwnedFrame::NiriAction {
                    action: NiriActionId::ToggleOverview,
                    arg_i32: 0,
                    arg_str: String::new(),
                },
            ]
        );

        // Motion expires after 2s while discrete action survives up to 5s
        q.push(t0, OwnedFrame::MouseMove { dx_q4: 5, dy_q4: 5 });
        q.push(t0, OwnedFrame::PullText);
        let after_3s = q.drain_valid(t0 + Duration::from_secs(3));
        assert_eq!(after_3s, vec![OwnedFrame::PullText]);

        // Everything expires after 6s
        q.push(t0, OwnedFrame::PullText);
        let after_6s = q.drain_valid(t0 + Duration::from_secs(6));
        assert!(after_6s.is_empty());
    }

    #[test]
    fn video_chunks_reassemble_with_reordering() {
        let mut slots = Vec::new();
        assert!(push_video_chunk(&mut slots, 9, 1, VIDEO_CODEC_H264, 2, 3, &[3, 4]).is_none());
        // Packet 0 of frame 10 arrives before frame 9 finishes (UDP reorder).
        assert!(push_video_chunk(&mut slots, 10, 0, VIDEO_CODEC_H264, 0, 2, &[7]).is_none());
        assert!(push_video_chunk(&mut slots, 9, 1, VIDEO_CODEC_H264, 0, 3, &[1]).is_none());
        let f9 = push_video_chunk(&mut slots, 9, 1, VIDEO_CODEC_H264, 1, 3, &[2])
            .expect("frame 9 complete");
        assert_eq!(f9.seq, 9);
        assert_eq!(f9.flags, 1);
        assert_eq!(f9.data, vec![1, 2, 3, 4]);
        // Frame 10 survived the reorder and completes cleanly.
        let f10 = push_video_chunk(&mut slots, 10, 0, VIDEO_CODEC_H264, 1, 2, &[8])
            .expect("frame 10 complete");
        assert_eq!(f10.seq, 10);
        assert_eq!(f10.data, vec![7, 8]);
        assert!(slots.is_empty());

        // Completing a newer frame evicts strictly older incomplete frames.
        assert!(push_video_chunk(&mut slots, 11, 0, VIDEO_CODEC_HEVC, 0, 2, &[1]).is_none());
        assert!(push_video_chunk(&mut slots, 12, 0, VIDEO_CODEC_HEVC, 0, 1, &[9]).is_some());
        assert!(slots.is_empty());
    }
}
