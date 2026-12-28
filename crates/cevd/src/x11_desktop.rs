//! Physical X11/XFCE desktop capture and input for the Existing viewer.
//! Captures the real root window and injects input through XTEST on the
//! session's own DISPLAY; nothing here creates or owns a desktop.
use std::{
    process::Command,
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc, Mutex,
    },
    thread::JoinHandle,
    time::{Duration, Instant},
};
use std::os::unix::net::UnixStream;
use x11rb::{
    connection::Connection,
    protocol::{xproto::*, xtest::ConnectionExt as _},
    rust_connection::{DefaultStream, RustConnection},
};

/// Minimal Xauthority parser: MIT-MAGIC-COOKIE-1 entries for `display` (e.g. ":0").
fn auth_cookie(path: &std::path::Path, display: &str) -> Option<(Vec<u8>, Vec<u8>)> {
    fn take_u16(data: &[u8], pos: &mut usize) -> Option<u16> {
        if *pos + 2 > data.len() {
            return None;
        }
        let v = u16::from_be_bytes([data[*pos], data[*pos + 1]]);
        *pos += 2;
        Some(v)
    }
    fn string(data: &[u8], pos: &mut usize) -> Option<Vec<u8>> {
        if *pos + 2 > data.len() {
            return None;
        }
        let len = u16::from_be_bytes([data[*pos], data[*pos + 1]]) as usize;
        *pos += 2;
        if *pos + len > data.len() {
            return None;
        }
        let v = data[*pos..*pos + len].to_vec();
        *pos += len;
        Some(v)
    }
    let data = std::fs::read(path).ok()?;
    let number = display.strip_prefix(':')?;
    let mut pos = 0usize;
    while pos < data.len() {
        let _family = take_u16(&data, &mut pos)?;
        let _address = string(&data, &mut pos)?;
        let entry_number = string(&data, &mut pos)?;
        let name = string(&data, &mut pos)?;
        let cookie = string(&data, &mut pos)?;
        if name == b"MIT-MAGIC-COOKIE-1"
            && (entry_number.is_empty() || entry_number == number.as_bytes())
        {
            return Some((name, cookie));
        }
    }
    None
}

fn connect_display(display: &str) -> Result<(RustConnection, usize), String> {
    let number = display.strip_prefix(':').ok_or("invalid display")?;
    let stream = UnixStream::connect(format!("/tmp/.X11-unix/X{number}"))
        .map_err(|e| format!("X11 desktop {display} unavailable: {e}"))?;
    let (stream, _) = DefaultStream::from_unix_stream(stream).map_err(|e| e.to_string())?;
    let (name, data) = crate::existing_session::x11_auth(display)
        .and_then(|path| auth_cookie(&path, display))
        .unwrap_or_default();
    let conn = RustConnection::connect_to_stream_with_auth_info(stream, 0, name, data)
        .map_err(|e| format!("X11 desktop {display} unavailable: {e}"))?;
    Ok((conn, 0))
}

fn err(e: impl std::fmt::Display) -> String {
    format!("X11 desktop: {e}")
}

pub struct Desktop {
    conn: RustConnection,
    root: u32,
    pub display: String,
}

fn normalized(nx: u32, ny: u32, w: u16, h: u16) -> (i16, i16) {
    let x = (u64::from(nx.min(65535)) * u64::from(w) / 65536) as i16;
    let y = (u64::from(ny.min(65535)) * u64::from(h) / 65536) as i16;
    (x, y)
}

impl Desktop {
    pub fn connect(display: &str) -> Result<Self, String> {
        let (conn, screen) = connect_display(display)?;
        let root = conn.setup().roots[screen].root;
        Ok(Self {
            conn,
            root,
            display: display.into(),
        })
    }
    #[cfg(test)]
    pub fn pointer(&self) -> Result<(i16, i16), String> {
        let p = self
            .conn
            .query_pointer(self.root)
            .map_err(err)?
            .reply()
            .map_err(err)?;
        Ok((p.root_x, p.root_y))
    }
    fn size(&self) -> Result<(u16, u16), String> {
        let g = self
            .conn
            .get_geometry(self.root)
            .map_err(err)?
            .reply()
            .map_err(err)?;
        Ok((g.width, g.height))
    }
    pub fn capture_jpeg(&self) -> Result<Vec<u8>, String> {
        let (w, h) = self.size()?;
        let im = self
            .conn
            .get_image(ImageFormat::Z_PIXMAP, self.root, 0, 0, w, h, u32::MAX)
            .map_err(err)?
            .reply()
            .map_err(err)?;
        if im.depth != 24
            || im.data.len() != 4 * usize::from(w) * usize::from(h)
            || self.conn.setup().image_byte_order != ImageOrder::LSB_FIRST
        {
            return Err("X11 desktop capture needs a 24-bit LSB display".into());
        }
        for quality in [75u8, 55, 40] {
            let mut out = Vec::new();
            jpeg_encoder::Encoder::new(&mut out, quality)
                .encode(&im.data, w, h, jpeg_encoder::ColorType::Bgra)
                .map_err(err)?;
            if out.len() <= 1_900_000 {
                return Ok(out);
            }
        }
        Err("X11 capture exceeds the 2 MB frame limit".into())
    }
    fn warp(&self, x: i16, y: i16) -> Result<(), String> {
        self.conn
            .warp_pointer(0u32, self.root, 0, 0, 0, 0, x, y)
            .map_err(err)?
            .check()
            .map_err(err)
    }
    fn button(&self, button: u8, press: bool) -> Result<(), String> {
        let kind = if press {
            BUTTON_PRESS_EVENT
        } else {
            BUTTON_RELEASE_EVENT
        };
        self.conn
            .xtest_fake_input(kind, button, 0, 0, 0, 0, 0)
            .map_err(err)?
            .check()
            .map_err(err)
    }
    fn point(&self, nx: u32, ny: u32) -> Result<(i16, i16), String> {
        let (w, h) = self.size()?;
        Ok(normalized(nx, ny, w, h))
    }
    pub fn move_to(&self, nx: u32, ny: u32) -> Result<(), String> {
        let (x, y) = self.point(nx, ny)?;
        self.warp(x, y)
    }
    pub fn click(&self, nx: u32, ny: u32) -> Result<(), String> {
        let (x, y) = self.point(nx, ny)?;
        self.warp(x, y)?;
        self.button(1, true)?;
        self.button(1, false)
    }
    pub fn left_click(&self) -> Result<(), String> {
        self.button(1, true)?;
        self.button(1, false)
    }
    pub fn right_click(&self) -> Result<(), String> {
        self.button(3, true)?;
        self.button(3, false)
    }
    pub fn right_click_at(&self, nx: u32, ny: u32) -> Result<(), String> {
        let (x, y) = self.point(nx, ny)?;
        self.warp(x, y)?;
        self.button(3, true)?;
        self.button(3, false)
    }
    pub fn drag(&self, x1: u32, y1: u32, x2: u32, y2: u32) -> Result<(), String> {
        let (sx, sy) = self.point(x1, y1)?;
        let (ex, ey) = self.point(x2, y2)?;
        self.warp(sx, sy)?;
        self.button(1, true)?;
        for step in 1..=8 {
            let t = f64::from(step) / 8.0;
            let x = (f64::from(sx) + f64::from(ex - sx) * t).round() as i16;
            let y = (f64::from(sy) + f64::from(ey - sy) * t).round() as i16;
            self.warp(x, y)?;
        }
        self.button(1, false)
    }
    pub fn scroll(&self, amount: i32) -> Result<(), String> {
        if amount == 0 {
            return Ok(());
        }
        let button = if amount > 0 { 5u8 } else { 4u8 };
        let notches = ((amount.unsigned_abs() + 7) / 15).clamp(1, 20);
        for _ in 0..notches {
            self.button(button, true)?;
            self.button(button, false)?;
        }
        Ok(())
    }
    pub fn move_pointer(&self, dx: f64, dy: f64) -> Result<(), String> {
        let dx = dx.round().clamp(-32767.0, 32767.0) as i16;
        let dy = dy.round().clamp(-32767.0, 32767.0) as i16;
        if dx == 0 && dy == 0 {
            return Ok(());
        }
        self.conn
            .xtest_fake_input(MOTION_NOTIFY_EVENT, 1, 0, 0, dx, dy, 0)
            .map_err(err)?
            .check()
            .map_err(err)
    }
    /// Press or release one X11 button (1 left, 2 middle, 3 right, 8 back, 9 forward).
    pub fn hold(&self, button: u8, press: bool) -> Result<(), String> {
        self.button(button, press)
    }
    /// Send one key with an evdev-style modifier mask (1 ctrl, 2 shift, 4 alt, 8 meta).
    pub fn key_combo(&self, mask: u32, key: &str) -> Result<(), String> {
        if !crate::remote_display::valid_key_token(key) {
            return Err("unsupported remote key".into());
        }
        let mut spec = String::new();
        if mask & 1 != 0 {
            spec.push_str("ctrl+");
        }
        if mask & 4 != 0 {
            spec.push_str("alt+");
        }
        if mask & 2 != 0 {
            spec.push_str("shift+");
        }
        if mask & 8 != 0 {
            spec.push_str("super+");
        }
        spec.push_str(key);
        let mut cmd = Command::new("timeout");
        cmd.args(["3", "xdotool"]).env("DISPLAY", &self.display);
        if let Some(path) = crate::existing_session::x11_auth(&self.display) {
            cmd.env("XAUTHORITY", path);
        }
        cmd.args(["key", "--clearmodifiers", &spec]);
        let out = cmd
            .output()
            .map_err(|e| format!("xdotool unavailable: {e}"))?;
        if out.status.success() {
            Ok(())
        } else {
            Err(format!(
                "X11 input unavailable: {}",
                String::from_utf8_lossy(&out.stderr).trim()
            ))
        }
    }
    pub fn input(&self, value: &str) -> Result<(), String> {
        if value.len() > 2048 {
            return Err("input too long".into());
        }
        let mut cmd = Command::new("timeout");
        cmd.args(["3", "xdotool"]).env("DISPLAY", &self.display);
        if let Some(path) = crate::existing_session::x11_auth(&self.display) {
            cmd.env("XAUTHORITY", path);
        }
        if let Some(key) = value.strip_prefix("key:") {
            if ![
                "Return",
                "BackSpace",
                "Tab",
                "Escape",
                "Up",
                "Down",
                "Left",
                "Right",
            ]
            .contains(&key)
            {
                return Err("unsupported remote key".into());
            }
            cmd.args(["key", "--clearmodifiers", key]);
        } else {
            cmd.args(["type", "--clearmodifiers", "--delay", "12", "--"])
                .arg(value);
        }
        let out = cmd
            .output()
            .map_err(|e| format!("xdotool unavailable: {e}"))?;
        if out.status.success() {
            Ok(())
        } else {
            Err(format!(
                "X11 input unavailable: {}",
                String::from_utf8_lossy(&out.stderr).trim()
            ))
        }
    }
}

pub struct Capture {
    latest: Arc<Mutex<Option<Vec<u8>>>>,
    running: Arc<AtomicBool>,
    reader: Option<JoinHandle<()>>,
    last_request: Arc<Mutex<Instant>>,
    pub display: String,
}

impl Capture {
    pub fn start(display: &str) -> Result<Self, String> {
        let desktop = Desktop::connect(display)?;
        let latest = Arc::new(Mutex::new(None));
        let running = Arc::new(AtomicBool::new(true));
        let frames = latest.clone();
        let alive = running.clone();
        let last_request = Arc::new(Mutex::new(Instant::now()));
        let requested = last_request.clone();
        let reader = std::thread::spawn(move || {
            while alive.load(Ordering::Relaxed) {
                if requested
                    .lock()
                    .map(|t| t.elapsed() > Duration::from_secs(5))
                    .unwrap_or(true)
                {
                    break;
                }
                let started = Instant::now();
                match desktop.capture_jpeg() {
                    Ok(frame) => {
                        if let Ok(mut latest) = frames.lock() {
                            *latest = Some(frame);
                        }
                    }
                    Err(_) => break,
                }
                let elapsed = started.elapsed();
                if elapsed < Duration::from_millis(100) {
                    std::thread::sleep(Duration::from_millis(100) - elapsed);
                }
            }
            alive.store(false, Ordering::Relaxed);
        });
        Ok(Self {
            latest,
            running,
            reader: Some(reader),
            last_request,
            display: display.into(),
        })
    }
    pub fn frame(&mut self) -> Result<Vec<u8>, String> {
        if let Ok(mut requested) = self.last_request.lock() {
            *requested = Instant::now();
        }
        let deadline = Instant::now() + Duration::from_secs(4);
        loop {
            if !self.running.load(Ordering::Relaxed) {
                return Err("X11 capture stopped or unavailable".into());
            }
            if let Some(frame) = self
                .latest
                .lock()
                .map_err(|_| "video frame poisoned")?
                .clone()
            {
                return Ok(frame);
            }
            if Instant::now() >= deadline {
                return Err("X11 capture frame timeout".into());
            }
            std::thread::sleep(Duration::from_millis(10));
        }
    }
}

impl Drop for Capture {
    fn drop(&mut self) {
        self.running.store(false, Ordering::Relaxed);
        if let Some(reader) = self.reader.take() {
            let _ = reader.join();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn normalized_coordinates_stay_inside_the_root_window() {
        assert_eq!(normalized(0, 0, 1280, 720), (0, 0));
        assert_eq!(normalized(65535, 65535, 1280, 720), (1279, 719));
        assert_eq!(normalized(32768, 32768, 1280, 720), (640, 360));
    }
}
