//! Low-latency hardware screen streaming for the physical or nested Wayland output.
//! wlr-screencopy (wl_shm, pipelined) -> raw bgr0 -> ffmpeg NVENC H.264 Annex-B -> access units.
use std::fs::File;
use std::io::{Read, Write};
use std::os::fd::{AsRawFd, BorrowedFd, FromRawFd};
use std::os::unix::net::UnixStream;
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::mpsc::{Receiver, RecvTimeoutError, SyncSender, TrySendError, sync_channel};
use std::sync::{Arc, Mutex};
use std::thread::JoinHandle;
use std::time::{Duration, Instant};

use cev_proto::wire::{VIDEO_CODEC_H264, VIDEO_CODEC_HEVC};
use wayland_client::backend::WaylandError;
use wayland_client::protocol::{wl_buffer, wl_output, wl_registry, wl_shm, wl_shm_pool};
use wayland_client::{Connection, Dispatch, QueueHandle, WEnum};
use wayland_protocols_wlr::screencopy::v1::client::{
    zwlr_screencopy_frame_v1, zwlr_screencopy_manager_v1,
};

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum VideoCodec {
    H264,
    Hevc,
}

impl VideoCodec {
    pub fn as_str(self) -> &'static str {
        match self {
            VideoCodec::H264 => "h264",
            VideoCodec::Hevc => "hevc",
        }
    }

    pub fn wire_id(self) -> u8 {
        match self {
            VideoCodec::H264 => VIDEO_CODEC_H264,
            VideoCodec::Hevc => VIDEO_CODEC_HEVC,
        }
    }
}

#[derive(Clone, Copy, Debug)]
pub struct StreamOptions {
    pub fps: u32,
    pub bitrate_kbps: u32,
    /// Maximum encoded output width (0 = native output resolution).
    pub max_width: u32,
    /// Keyframe interval in frames (0 = default fps / 2).
    pub gop_frames: u32,
    pub codec: VideoCodec,
}

/// One encoded access unit (Annex-B) produced by the encoder.
#[derive(Clone)]
pub struct EncodedFrame {
    pub seq: u32,
    pub keyframe: bool,
    pub codec: VideoCodec,
    pub data: Vec<u8>,
}

#[derive(Default)]
pub struct StreamStats {
    pub captured: AtomicU64,
    pub capture_dropped: AtomicU64,
    pub access_units: AtomicU64,
    pub keyframes: AtomicU64,
    pub encoded_bytes: AtomicU64,
    pub encode_dropped: AtomicU64,
}

struct ShmRegion {
    file: File,
    ptr: *mut u8,
    len: usize,
}

impl ShmRegion {
    fn new(len: usize) -> Result<Self, String> {
        let fd = unsafe {
            libc::memfd_create(
                b"cev-video\0".as_ptr() as *const libc::c_char,
                libc::MFD_CLOEXEC,
            )
        };
        if fd < 0 {
            return Err("memfd_create failed".into());
        }
        let file = unsafe { File::from_raw_fd(fd) };
        file.set_len(len as u64).map_err(|e| e.to_string())?;
        let ptr = unsafe {
            libc::mmap(
                std::ptr::null_mut(),
                len,
                libc::PROT_READ | libc::PROT_WRITE,
                libc::MAP_SHARED,
                file.as_raw_fd(),
                0,
            )
        };
        if ptr == libc::MAP_FAILED {
            return Err("shm mmap failed".into());
        }
        Ok(Self {
            file,
            ptr: ptr as *mut u8,
            len,
        })
    }
    fn slice(&self) -> &[u8] {
        unsafe { std::slice::from_raw_parts(self.ptr, self.len) }
    }
}

impl Drop for ShmRegion {
    fn drop(&mut self) {
        unsafe {
            libc::munmap(self.ptr as *mut libc::c_void, self.len);
        }
    }
}

struct CaptureBuffer {
    buffer: wl_buffer::WlBuffer,
    released: bool,
    busy: bool,
}

struct CaptureState {
    manager: Option<zwlr_screencopy_manager_v1::ZwlrScreencopyManagerV1>,
    output: Option<wl_output::WlOutput>,
    shm: Option<wl_shm::WlShm>,
    regions: Vec<ShmRegion>,
    pools: Vec<wl_shm_pool::WlShmPool>,
    buffers: Vec<CaptureBuffer>,
    slots: usize,
    frame_size: usize,
    width: u32,
    height: u32,
    stride: u32,
    in_flight: usize,
    next_slot: usize,
    completed: u64,
    failures: u64,
    frame_tx: Option<SyncSender<Vec<u8>>>,
    free_rx: Option<Receiver<Vec<u8>>>,
    stats: Arc<StreamStats>,
    error: Option<String>,
}

impl CaptureState {
    fn new(
        slots: usize,
        frame_tx: Option<SyncSender<Vec<u8>>>,
        free_rx: Option<Receiver<Vec<u8>>>,
        stats: Arc<StreamStats>,
    ) -> Self {
        Self {
            manager: None,
            output: None,
            shm: None,
            regions: Vec::new(),
            pools: Vec::new(),
            buffers: Vec::new(),
            slots,
            frame_size: 0,
            width: 0,
            height: 0,
            stride: 0,
            in_flight: 0,
            next_slot: 0,
            completed: 0,
            failures: 0,
            frame_tx,
            free_rx,
            stats,
            error: None,
        }
    }
    fn free_slot(&mut self) -> Option<usize> {
        let count = self.buffers.len();
        if count == 0 {
            return None;
        }
        for offset in 0..count {
            let index = (self.next_slot + offset) % count;
            if !self.buffers[index].busy && self.buffers[index].released {
                self.next_slot = (index + 1) % count;
                return Some(index);
            }
        }
        None
    }
    fn allocate(&mut self, qh: &QueueHandle<Self>, width: u32, height: u32, stride: u32) -> Result<(), String> {
        if width == 0 || height == 0 || stride < width * 4 || width > 8192 || height > 8192 {
            return Err("unsupported capture dimensions".into());
        }
        let frame_size = stride as usize * height as usize;
        let shm = self.shm.as_ref().ok_or("wl_shm unavailable")?;
        for slot in 0..self.slots {
            let region = ShmRegion::new(frame_size)?;
            let fd = unsafe { BorrowedFd::borrow_raw(region.file.as_raw_fd()) };
            let pool = shm.create_pool(fd, frame_size as i32, qh, ());
            let buffer = pool.create_buffer(
                0,
                width as i32,
                height as i32,
                stride as i32,
                wl_shm::Format::Xrgb8888,
                qh,
                slot,
            );
            self.pools.push(pool);
            self.regions.push(region);
            self.buffers.push(CaptureBuffer {
                buffer,
                released: true,
                busy: false,
            });
        }
        self.frame_size = frame_size;
        self.width = width;
        self.height = height;
        self.stride = stride;
        Ok(())
    }
}

impl Dispatch<wl_registry::WlRegistry, ()> for CaptureState {
    fn event(
        state: &mut Self,
        registry: &wl_registry::WlRegistry,
        event: wl_registry::Event,
        _: &(),
        _: &Connection,
        qh: &QueueHandle<Self>,
    ) {
        if let wl_registry::Event::Global {
            name,
            interface,
            version,
        } = event
        {
            if interface == "zwlr_screencopy_manager_v1" && state.manager.is_none() {
                state.manager = Some(registry.bind(name, version.min(3), qh, ()));
            } else if interface == "wl_output" && state.output.is_none() {
                state.output = Some(registry.bind(name, version.min(4), qh, ()));
            } else if interface == "wl_shm" && state.shm.is_none() {
                state.shm = Some(registry.bind(name, version.min(1), qh, ()));
            }
        }
    }
}

impl Dispatch<wl_output::WlOutput, ()> for CaptureState {
    fn event(
        _: &mut Self,
        _: &wl_output::WlOutput,
        _: wl_output::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
    }
}

impl Dispatch<wl_shm::WlShm, ()> for CaptureState {
    fn event(
        _: &mut Self,
        _: &wl_shm::WlShm,
        _: wl_shm::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
    }
}

impl Dispatch<wl_shm_pool::WlShmPool, ()> for CaptureState {
    fn event(
        _: &mut Self,
        _: &wl_shm_pool::WlShmPool,
        _: wl_shm_pool::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
    }
}

impl Dispatch<wl_buffer::WlBuffer, usize> for CaptureState {
    fn event(
        state: &mut Self,
        _: &wl_buffer::WlBuffer,
        event: wl_buffer::Event,
        slot: &usize,
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        if let wl_buffer::Event::Release = event {
            if let Some(buffer) = state.buffers.get_mut(*slot) {
                buffer.released = true;
            }
        }
    }
}

impl Dispatch<zwlr_screencopy_manager_v1::ZwlrScreencopyManagerV1, ()> for CaptureState {
    fn event(
        _: &mut Self,
        _: &zwlr_screencopy_manager_v1::ZwlrScreencopyManagerV1,
        _: zwlr_screencopy_manager_v1::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
    }
}

impl Dispatch<zwlr_screencopy_frame_v1::ZwlrScreencopyFrameV1, usize> for CaptureState {
    fn event(
        state: &mut Self,
        frame: &zwlr_screencopy_frame_v1::ZwlrScreencopyFrameV1,
        event: zwlr_screencopy_frame_v1::Event,
        slot: &usize,
        _: &Connection,
        qh: &QueueHandle<Self>,
    ) {
        use zwlr_screencopy_frame_v1::Event;
        match event {
            Event::Buffer {
                format,
                width,
                height,
                stride,
            } => {
                let format_ok = matches!(
                    format,
                    WEnum::Value(wl_shm::Format::Xrgb8888) | WEnum::Value(wl_shm::Format::Argb8888)
                );
                if !format_ok {
                    state.error = Some("unsupported screencopy format".into());
                    frame.destroy();
                    state.in_flight = state.in_flight.saturating_sub(1);
                    if let Some(buffer) = state.buffers.get_mut(*slot) {
                        buffer.busy = false;
                        buffer.released = true;
                    }
                    return;
                }
                if state.buffers.is_empty() {
                    if let Err(e) = state.allocate(qh, width, height, stride) {
                        state.error = Some(e);
                        frame.destroy();
                        state.in_flight = state.in_flight.saturating_sub(1);
                        return;
                    }
                }
            }
            Event::BufferDone => {
                if state.buffers.is_empty() {
                    state.error = Some("screencopy buffer unavailable".into());
                    frame.destroy();
                    state.in_flight = state.in_flight.saturating_sub(1);
                    return;
                }
                if let Some(buffer) = state.buffers.get_mut(*slot) {
                    frame.copy(&buffer.buffer);
                    buffer.released = false;
                    buffer.busy = true;
                }
            }
            Event::Flags { flags } => {
                if let WEnum::Value(flags) = flags {
                    if flags.contains(zwlr_screencopy_frame_v1::Flags::YInvert) {
                        state.error = Some("y-inverted capture unsupported".into());
                    }
                }
            }
            Event::Ready { .. } => {
                if let Some(region) = state.regions.get(*slot) {
                    let src = region.slice();
                    state.stats.captured.fetch_add(1, Ordering::Relaxed);
                    if let Some(tx) = state.frame_tx.as_ref() {
                        // Reuse a pre-allocated buffer from the pool; if the encoder is still busy
                        // with all buffers, skip the copy entirely (zero heap alloc on drop).
                        let recycled = state.free_rx.as_ref().and_then(|rx| rx.try_recv().ok());
                        match recycled {
                            Some(mut buf) => {
                                if buf.len() != src.len() {
                                    buf.resize(src.len(), 0);
                                }
                                buf.copy_from_slice(src);
                                match tx.try_send(buf) {
                                    Ok(()) => {}
                                    Err(TrySendError::Full(_)) => {
                                        state.stats.capture_dropped.fetch_add(1, Ordering::Relaxed);
                                    }
                                    Err(TrySendError::Disconnected(_)) => {
                                        state.error = Some("encoder input closed".into());
                                    }
                                }
                            }
                            None if state.free_rx.is_some() => {
                                state.stats.capture_dropped.fetch_add(1, Ordering::Relaxed);
                            }
                            None => {}
                        }
                    }
                }
                frame.destroy();
                if let Some(buffer) = state.buffers.get_mut(*slot) {
                    buffer.busy = false;
                    // `ready` means the compositor finished reading the buffer; niri never
                    // sends wl_buffer.release, so allow reuse as soon as the copy completed.
                    buffer.released = true;
                }
                state.in_flight = state.in_flight.saturating_sub(1);
                state.completed += 1;
                state.failures = 0;
            }
            Event::Failed => {
                frame.destroy();
                if let Some(buffer) = state.buffers.get_mut(*slot) {
                    buffer.busy = false;
                    buffer.released = true;
                }
                state.in_flight = state.in_flight.saturating_sub(1);
                state.failures += 1;
                if state.failures > 60 {
                    state.error = Some("screencopy failed repeatedly".into());
                }
            }
            _ => {}
        }
    }
}

fn connect(display: &str, runtime: &Path, timeout: Duration) -> Result<Connection, String> {
    let socket = UnixStream::connect(runtime.join(display))
        .map_err(|e| format!("wayland connect {display}: {e}"))?;
    socket
        .set_read_timeout(Some(timeout))
        .map_err(|e| e.to_string())?;
    socket
        .set_write_timeout(Some(Duration::from_secs(3)))
        .map_err(|e| e.to_string())?;
    Connection::from_socket(socket).map_err(|e| e.to_string())
}

fn setup(
    display: &str,
    runtime: &Path,
    timeout: Duration,
    slots: usize,
    frame_tx: Option<SyncSender<Vec<u8>>>,
    free_rx: Option<Receiver<Vec<u8>>>,
    stats: Arc<StreamStats>,
) -> Result<(Connection, wayland_client::EventQueue<CaptureState>, CaptureState), String> {
    let connection = connect(display, runtime, timeout)?;
    let mut queue = connection.new_event_queue();
    let qh = queue.handle();
    connection.display().get_registry(&qh, ());
    let mut state = CaptureState::new(slots, frame_tx, free_rx, stats);
    queue.roundtrip(&mut state).map_err(|e| e.to_string())?;
    if state.manager.is_none() {
        return Err("screencopy unsupported".into());
    }
    if state.output.is_none() {
        return Err("no wayland output".into());
    }
    if state.shm.is_none() {
        return Err("wl_shm unavailable".into());
    }
    Ok((connection, queue, state))
}

/// One synchronous capture to learn the output size and validate the compositor path.
fn probe(display: &str, runtime: &Path) -> Result<(u32, u32, u32), String> {
    let stats = Arc::new(StreamStats::default());
    let (connection, mut queue, mut state) =
        setup(display, runtime, Duration::from_secs(3), 1, None, None, stats)?;
    let qh = queue.handle();
    let manager = state.manager.take().ok_or("screencopy unsupported")?;
    let output = state.output.clone().ok_or("no wayland output")?;
    let _frame = manager.capture_output(1, &output, &qh, 0usize);
    connection.flush().map_err(|e| e.to_string())?;
    let deadline = Instant::now() + Duration::from_secs(3);
    while state.completed == 0 && state.error.is_none() && Instant::now() < deadline {
        queue.roundtrip(&mut state).map_err(|e| e.to_string())?;
    }
    if let Some(error) = state.error.take() {
        return Err(error);
    }
    if state.completed == 0 {
        return Err("screencopy probe timed out".into());
    }
    Ok((state.width, state.height, state.stride))
}

struct SpawnedEncoder {
    child: Arc<Mutex<Option<Child>>>,
    stdin: std::process::ChildStdin,
    stdout: std::process::ChildStdout,
}

fn scaled_dimensions(src_w: u32, src_h: u32, max_width: u32) -> (u32, u32) {
    if max_width == 0 || src_w <= max_width {
        return (src_w, src_h);
    }
    let out_w = (max_width & !1).max(2);
    let raw_h = ((src_h as u64 * out_w as u64) / src_w.max(1) as u64) as u32;
    let out_h = (raw_h & !1).max(2);
    (out_w, out_h)
}

fn spawn_encoder(
    src_w: u32,
    src_h: u32,
    out_w: u32,
    out_h: u32,
    opts: StreamOptions,
) -> Result<SpawnedEncoder, String> {
    let fps = opts.fps.max(1);
    let kbps = opts.bitrate_kbps.max(500);
    // Tight 2-frame VBV buffer prevents giant IDR micro-bursts over Tailscale's 1280-byte MTU
    // while keeping frame quality smooth (empirically verified: I-frame ~2x P-frame).
    let bufsize = ((kbps * 2) / fps).max(120);
    let gop = if opts.gop_frames > 0 {
        opts.gop_frames
    } else {
        (fps / 2).max(1)
    };
    let (encoder, bsf, format) = match opts.codec {
        VideoCodec::H264 => ("h264_nvenc", "h264_metadata=aud=insert", "h264"),
        VideoCodec::Hevc => ("hevc_nvenc", "hevc_metadata=aud=insert", "hevc"),
    };
    let src_size = format!("{src_w}x{src_h}");
    let fps_s = fps.to_string();
    let bitrate_s = format!("{kbps}k");
    let bufsize_s = format!("{bufsize}k");
    let gop_s = gop.to_string();
    let mut args: Vec<String> = vec![
        "-hide_banner",
        "-loglevel",
        "error",
        "-f",
        "rawvideo",
        "-pix_fmt",
        "bgr0",
        "-s",
        &src_size,
        "-r",
        &fps_s,
        "-i",
        "pipe:0",
        "-an",
    ]
    .into_iter()
    .map(String::from)
    .collect();
    if out_w != src_w || out_h != src_h {
        args.push("-sws_flags".into());
        args.push("fast_bilinear".into());
        args.push("-vf".into());
        args.push(format!("scale={out_w}:{out_h}:flags=fast_bilinear"));
    }
    args.extend(
        [
            "-c:v",
            encoder,
            "-preset",
            "p1",
            "-tune",
            "ull",
            "-rc",
            "cbr",
            "-b:v",
            &bitrate_s,
            "-maxrate",
            &bitrate_s,
            "-bufsize",
            &bufsize_s,
            "-g",
            &gop_s,
            "-bf",
            "0",
            "-zerolatency",
            "1",
            "-rc-lookahead",
            "0",
            "-delay",
            "0",
            "-forced-idr",
            "1",
            "-no-scenecut",
            "1",
            "-strict_gop",
            "1",
            "-bsf:v",
            bsf,
            "-f",
            format,
            "-flush_packets",
            "1",
            "pipe:1",
        ]
        .into_iter()
        .map(String::from),
    );
    let mut command = Command::new("ffmpeg");
    command
        .args(&args)
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::null());
    let mut child = command
        .spawn()
        .map_err(|e| format!("ffmpeg spawn failed: {e}"))?;
    let stdin = child.stdin.take().ok_or("ffmpeg stdin missing")?;
    let stdout = child.stdout.take().ok_or("ffmpeg stdout missing")?;
    Ok(SpawnedEncoder {
        child: Arc::new(Mutex::new(Some(child))),
        stdin,
        stdout,
    })
}

fn kill_child(child: &Arc<Mutex<Option<Child>>>) {
    if let Ok(mut guard) = child.lock() {
        if let Some(mut process) = guard.take() {
            let _ = process.kill();
            let _ = process.wait();
        }
    }
}

fn nal_type(codec: VideoCodec, first_byte: u8) -> u8 {
    match codec {
        VideoCodec::H264 => first_byte & 0x1f,
        VideoCodec::Hevc => (first_byte >> 1) & 0x3f,
    }
}

/// Positions of every AUD start code (H.264 type 9 / HEVC type 35) in `data`.
fn aud_starts(data: &[u8], codec: VideoCodec) -> Vec<usize> {
    let aud_type = match codec {
        VideoCodec::H264 => 9,
        VideoCodec::Hevc => 35,
    };
    let mut starts = Vec::new();
    let mut i = 0;
    while i + 3 < data.len() {
        let (_, nal_pos) =
            if data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 0 && data[i + 3] == 1 {
                (4, i + 4)
            } else if data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1 {
                (3, i + 3)
            } else {
                i += 1;
                continue;
            };
        if nal_pos >= data.len() {
            break;
        }
        if nal_type(codec, data[nal_pos]) == aud_type {
            starts.push(i);
        }
        i = nal_pos + 1;
    }
    starts
}

/// Extract every complete access unit from `pending`, splitting on AUD NAL units.
fn split_access_units(pending: &mut Vec<u8>, codec: VideoCodec, eof: bool) -> Vec<Vec<u8>> {
    let starts = aud_starts(pending, codec);
    let mut out = Vec::new();
    if starts.is_empty() {
        if eof && !pending.is_empty() {
            out.push(std::mem::take(pending));
        }
        return out;
    }
    let complete = if eof { starts.len() } else { starts.len() - 1 };
    for index in 0..complete {
        let end = if index + 1 < starts.len() {
            starts[index + 1]
        } else {
            pending.len()
        };
        out.push(pending[starts[index]..end].to_vec());
    }
    let cut = if eof { pending.len() } else { starts[starts.len() - 1] };
    pending.drain(..cut);
    out
}

fn is_keyframe(access_unit: &[u8], codec: VideoCodec) -> bool {
    let mut i = 0;
    while i + 3 < access_unit.len() {
        let (_, nal_pos) = if access_unit[i] == 0
            && access_unit[i + 1] == 0
            && access_unit[i + 2] == 0
            && access_unit[i + 3] == 1
        {
            (4, i + 4)
        } else if access_unit[i] == 0 && access_unit[i + 1] == 0 && access_unit[i + 2] == 1 {
            (3, i + 3)
        } else {
            i += 1;
            continue;
        };
        if nal_pos >= access_unit.len() {
            break;
        }
        let kind = nal_type(codec, access_unit[nal_pos]);
        let key = match codec {
            VideoCodec::H264 => kind == 5 || kind == 7,
            VideoCodec::Hevc => matches!(kind, 16..=21 | 32),
        };
        if key {
            return true;
        }
        i = nal_pos + 1;
    }
    false
}

pub struct VideoStream {
    pub width: u32,
    pub height: u32,
    pub fps: u32,
    pub bitrate_kbps: u32,
    pub codec: VideoCodec,
    pub display: String,
    frames: Receiver<EncodedFrame>,
    stop: Arc<AtomicBool>,
    error: Arc<Mutex<Option<String>>>,
    child: Arc<Mutex<Option<Child>>>,
    handles: Vec<JoinHandle<()>>,
    pub stats: Arc<StreamStats>,
}

impl VideoStream {
    /// Start streaming `display` (a Wayland socket name under `runtime`).
    pub fn start(
        display: &str,
        runtime: &Path,
        mut opts: StreamOptions,
    ) -> Result<Self, String> {
        let fps = opts.fps.clamp(15, 144);
        let bitrate_kbps = opts.bitrate_kbps.max(500);
        opts.fps = fps;
        opts.bitrate_kbps = bitrate_kbps;
        let (src_w, src_h, stride) = probe(display, runtime)?;
        let (out_w, out_h) = scaled_dimensions(src_w, src_h, opts.max_width);
        let stats = Arc::new(StreamStats::default());
        let encoder = spawn_encoder(src_w, src_h, out_w, out_h, opts)?;
        let SpawnedEncoder {
            child,
            stdin,
            stdout,
        } = encoder;
        let stop = Arc::new(AtomicBool::new(false));
        let error: Arc<Mutex<Option<String>>> = Arc::new(Mutex::new(None));
        let frame_bytes = (stride as usize).saturating_mul(src_h as usize);
        let pool_depth = 3usize;
        let (raw_tx, raw_rx) = sync_channel::<Vec<u8>>(pool_depth);
        let (free_tx, free_rx) = sync_channel::<Vec<u8>>(pool_depth);
        for _ in 0..pool_depth {
            let _ = free_tx.try_send(vec![0u8; frame_bytes]);
        }
        let (au_tx, au_rx) = sync_channel::<EncodedFrame>(8);
        let codec = opts.codec;

        let mut handles = Vec::new();

        // Capture thread: pipelined wlr-screencopy into recycled raw frame pool.
        {
            let display = display.to_owned();
            let runtime = runtime.to_path_buf();
            let stop = stop.clone();
            let error = error.clone();
            let child = child.clone();
            let stats = stats.clone();
            handles.push(std::thread::spawn(move || {
                let result = (|| -> Result<(), String> {
                    let (connection, mut queue, mut state) = setup(
                        &display,
                        &runtime,
                        Duration::from_millis(2),
                        3,
                        Some(raw_tx),
                        Some(free_rx),
                        stats.clone(),
                    )?;
                    let qh = queue.handle();
                    let interval = Duration::from_secs_f64(1.0 / fps as f64);
                    let mut next_issue = Instant::now();
                    while !stop.load(Ordering::Relaxed) {
                        if let Some(err) = state.error.take() {
                            return Err(err);
                        }
                        let now = Instant::now();
                        while now >= next_issue {
                            if state.buffers.is_empty() {
                                if state.in_flight > 0 {
                                    break;
                                }
                            } else if state.in_flight >= state.slots {
                                break;
                            }
                            let slot = if state.buffers.is_empty() {
                                0
                            } else {
                                match state.free_slot() {
                                    Some(slot) => slot,
                                    None => break,
                                }
                            };
                            let Some(manager) = state.manager.as_ref() else {
                                return Err("screencopy manager lost".into());
                            };
                            let Some(output) = state.output.as_ref() else {
                                return Err("wayland output lost".into());
                            };
                            manager.capture_output(1, output, &qh, slot);
                            if !state.buffers.is_empty() {
                                state.buffers[slot].busy = true;
                            }
                            state.in_flight += 1;
                            next_issue += interval;
                            if next_issue < now {
                                next_issue = now + interval;
                            }
                        }
                        connection.flush().map_err(|e| e.to_string())?;
                        match queue.prepare_read() {
                            Some(guard) => match guard.read() {
                                Ok(_) => {}
                                Err(WaylandError::Io(io))
                                    if matches!(
                                        io.kind(),
                                        std::io::ErrorKind::WouldBlock
                                            | std::io::ErrorKind::TimedOut
                                            | std::io::ErrorKind::Interrupted
                                    ) => {}
                                Err(e) => {
                                    if stop.load(Ordering::Relaxed) {
                                        break;
                                    }
                                    return Err(format!("wayland read: {e}"));
                                }
                            },
                            None => {}
                        }
                        queue.dispatch_pending(&mut state).map_err(|e| e.to_string())?;
                    }
                    if let Some(manager) = state.manager.take() {
                        manager.destroy();
                    }
                    Ok(())
                })();
                if let Err(e) = result {
                    if !stop.load(Ordering::Relaxed) {
                        if let Ok(mut slot) = error.lock() {
                            *slot = Some(e);
                        }
                    }
                    stop.store(true, Ordering::Relaxed);
                    kill_child(&child);
                }
            }));
        }

        // Writer thread: raw frames into ffmpeg stdin, then return buffer to pool.
        {
            let stop = stop.clone();
            handles.push(std::thread::spawn(move || {
                let mut stdin = stdin;
                while !stop.load(Ordering::Relaxed) {
                    match raw_rx.recv_timeout(Duration::from_millis(100)) {
                        Ok(frame) => {
                            let ok = stdin.write_all(&frame).is_ok();
                            let _ = free_tx.try_send(frame);
                            if !ok {
                                break;
                            }
                        }
                        Err(RecvTimeoutError::Timeout) => continue,
                        Err(RecvTimeoutError::Disconnected) => break,
                    }
                }
                let _ = stdin.flush();
            }));
        }

        // Reader thread: ffmpeg stdout -> Annex-B access units.
        {
            let stop = stop.clone();
            let error = error.clone();
            let stats = stats.clone();
            let child = child.clone();
            handles.push(std::thread::spawn(move || {
                let mut stdout = stdout;
                let mut pending: Vec<u8> = Vec::with_capacity(1 << 18);
                let mut chunk = [0u8; 32 * 1024];
                let mut seq: u32 = 0;
                let mut read_error: Option<String> = None;
                loop {
                    if stop.load(Ordering::Relaxed) {
                        break;
                    }
                    match stdout.read(&mut chunk) {
                        Ok(0) => break,
                        Ok(n) => pending.extend_from_slice(&chunk[..n]),
                        Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
                        Err(e) => {
                            if !stop.load(Ordering::Relaxed) {
                                read_error = Some(format!("ffmpeg stdout: {e}"));
                            }
                            break;
                        }
                    }
                    for au in split_access_units(&mut pending, codec, false) {
                        if send_access_unit(&au, codec, &mut seq, &au_tx, &stats) {
                            // Receiver gone; stop reading.
                            stop.store(true, Ordering::Relaxed);
                            kill_child(&child);
                            return;
                        }
                    }
                }
                for au in split_access_units(&mut pending, codec, true) {
                    if send_access_unit(&au, codec, &mut seq, &au_tx, &stats) {
                        break;
                    }
                }
                if let Some(e) = read_error {
                    if let Ok(mut slot) = error.lock() {
                        if slot.is_none() {
                            *slot = Some(e);
                        }
                    }
                    stop.store(true, Ordering::Relaxed);
                    kill_child(&child);
                }
            }));
        }

        Ok(Self {
            width: out_w,
            height: out_h,
            fps,
            bitrate_kbps,
            codec,
            display: display.to_owned(),
            frames: au_rx,
            stop,
            error,
            child,
            handles,
            stats,
        })
    }

    pub fn recv_timeout(&self, timeout: Duration) -> Result<EncodedFrame, RecvTimeoutError> {
        self.frames.recv_timeout(timeout)
    }

    pub fn try_recv(&self) -> Result<EncodedFrame, std::sync::mpsc::TryRecvError> {
        self.frames.try_recv()
    }

    pub fn error(&self) -> Option<String> {
        self.error.lock().ok().and_then(|e| e.clone())
    }

    pub fn is_stopped(&self) -> bool {
        self.stop.load(Ordering::Relaxed)
    }

    pub fn stop(&mut self) {
        self.stop.store(true, Ordering::Relaxed);
        kill_child(&self.child);
        for handle in self.handles.drain(..) {
            let _ = handle.join();
        }
    }
}

/// Returns true when the consumer side is gone and reading should stop.
fn send_access_unit(
    au: &[u8],
    codec: VideoCodec,
    seq: &mut u32,
    tx: &SyncSender<EncodedFrame>,
    stats: &Arc<StreamStats>,
) -> bool {
    if au.is_empty() {
        return false;
    }
    let keyframe = is_keyframe(au, codec);
    let current = *seq;
    *seq = seq.wrapping_add(1);
    match tx.try_send(EncodedFrame {
        seq: current,
        keyframe,
        codec,
        data: au.to_vec(),
    }) {
        Ok(()) => {
            stats.access_units.fetch_add(1, Ordering::Relaxed);
            if keyframe {
                stats.keyframes.fetch_add(1, Ordering::Relaxed);
            }
            stats
                .encoded_bytes
                .fetch_add(au.len() as u64, Ordering::Relaxed);
            false
        }
        Err(TrySendError::Full(_)) => {
            stats.encode_dropped.fetch_add(1, Ordering::Relaxed);
            false
        }
        Err(TrySendError::Disconnected(_)) => true,
    }
}

impl Drop for VideoStream {
    fn drop(&mut self) {
        self.stop();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn splits_access_units_on_aud() {
        let mut pending = Vec::new();
        // Two H.264 AUs, each starting with a 4-byte AUD.
        pending.extend_from_slice(&[0, 0, 0, 1, 0x09, 0xf0, 0, 0, 0, 1, 0x67, 0x42]);
        pending.extend_from_slice(&[0, 0, 0, 1, 0x09, 0xf0, 0, 0, 0, 1, 0x65, 0x88]);
        let units = split_access_units(&mut pending, VideoCodec::H264, false);
        assert_eq!(units.len(), 1);
        assert!(is_keyframe(&units[0], VideoCodec::H264));
        assert_eq!(pending.len(), 12);
        let tail = split_access_units(&mut pending, VideoCodec::H264, true);
        assert_eq!(tail.len(), 1);
        assert!(is_keyframe(&tail[0], VideoCodec::H264));
        assert!(pending.is_empty());
    }

    #[test]
    fn splits_hevc_and_detects_keyframe() {
        let mut pending = Vec::new();
        // HEVC AUD (35 -> 0x46), VPS (32 -> 0x40), IDR_W_RADL (19 -> 0x26), TRAIL_R (1 -> 0x02)
        pending.extend_from_slice(&[0, 0, 0, 1, 0x46, 0x01, 0x50, 0, 0, 0, 1, 0x40, 0x01]);
        pending.extend_from_slice(&[0, 0, 0, 1, 0x46, 0x01, 0x50, 0, 0, 0, 1, 0x02, 0x01]);
        let units = split_access_units(&mut pending, VideoCodec::Hevc, false);
        assert_eq!(units.len(), 1);
        assert!(is_keyframe(&units[0], VideoCodec::Hevc));
        let tail = split_access_units(&mut pending, VideoCodec::Hevc, true);
        assert_eq!(tail.len(), 1);
        assert!(!is_keyframe(&tail[0], VideoCodec::Hevc));
    }

    #[test]
    fn scaled_dimensions_preserves_even_aspect() {
        assert_eq!(scaled_dimensions(2560, 1440, 0), (2560, 1440));
        assert_eq!(scaled_dimensions(2560, 1440, 1600), (1600, 900));
        assert_eq!(scaled_dimensions(2560, 1440, 1280), (1280, 720));
        assert_eq!(scaled_dimensions(1280, 720, 1920), (1280, 720));
    }

    #[test]
    fn detects_non_keyframe_au() {
        let au = [0, 0, 0, 1, 0x09, 0xf0, 0, 0, 0, 1, 0x41, 0x9a];
        assert!(!is_keyframe(&au, VideoCodec::H264));
    }

    #[test]
    #[ignore = "requires live Wayland display and NVENC"]
    fn live_wayland_stream() {
        let display = std::env::var("CEV_TEST_DISPLAY").unwrap_or_else(|_| "wayland-1".into());
        let runtime = PathBuf::from(
            std::env::var("XDG_RUNTIME_DIR").unwrap_or_else(|_| "/run/user/1000".into()),
        );
        let mut stream = VideoStream::start(
            &display,
            &runtime,
            StreamOptions {
                fps: 120,
                bitrate_kbps: 12_000,
                max_width: 0,
                gop_frames: 60,
                codec: VideoCodec::H264,
            },
        )
        .expect("stream start");
        let started = Instant::now();
        let mut frames: u64 = 0;
        let mut keyframes: u64 = 0;
        let mut bytes: u64 = 0;
        let mut collected: Vec<u8> = Vec::new();
        let mut captured_keys = 0;
        while started.elapsed() < Duration::from_secs(3) {
            match stream.recv_timeout(Duration::from_millis(200)) {
                Ok(frame) => {
                    frames += 1;
                    bytes += frame.data.len() as u64;
                    if frame.keyframe {
                        keyframes += 1;
                    }
                    if captured_keys < 4 && frame.keyframe {
                        collected.extend_from_slice(&frame.data);
                        captured_keys += 1;
                    }
                }
                Err(RecvTimeoutError::Timeout) => continue,
                Err(RecvTimeoutError::Disconnected) => break,
            }
        }
        let elapsed = started.elapsed().as_secs_f64();
        let fps = frames as f64 / elapsed;
        eprintln!(
            "stream {}x{}@{}, {frames} AUs ({fps:.1} fps), {keyframes} keyframes, {bytes} bytes, err={:?}",
            stream.width,
            stream.height,
            stream.fps,
            stream.error()
        );
        if let Ok(path) = std::env::var("CEV_TEST_OUT") {
            std::fs::write(&path, &collected).expect("write captured annex-b");
        }
        assert!(fps >= 100.0, "expected >= 100 fps, got {fps:.1}");
        assert!(keyframes >= 2, "expected keyframes, got {keyframes}");
        stream.stop();
    }
}
