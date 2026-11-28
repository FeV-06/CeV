use std::collections::{HashMap, HashSet};
use std::io::{BufRead, BufReader, Read, Write};
use std::net::{SocketAddr, TcpListener, TcpStream, UdpSocket};
use std::os::fd::AsRawFd;
use std::os::unix::net::{UnixListener, UnixStream};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex, mpsc};
use std::time::{Duration, Instant};

use cev_proto::crypto::{
    CryptoError, Direction, FLAG_DATA, ReplayWindow, SessionCipher, X25519PublicKey, ct_eq,
    derive_pairing_key, encode_hex, new_ephemeral_keypair, pairing_mac, random_bytes,
    seal_psk_grant,
};
use cev_proto::wire::{DISCOVERY_MAGIC, Frame};
use cev_proto::{MAX_PACKET_SIZE, PROTO_VERSION};
use serde::Serialize;

use crate::compositor::{CompositorClient, detect_wayland_display, find_in_path, spawn_compositor_watcher};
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

#[derive(Debug, Clone)]
pub struct PairingWindow {
    pub pin: String,
    pub expires_at: Instant,
    pub attempts_left: u8,
}

pub struct TcpClientEntry {
    pub id: u64,
    pub sid: u32,
    pub active: bool,
    pub tx: mpsc::Sender<Vec<u8>>,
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
    pub next_client_id: AtomicU64,
    pub pairing: Mutex<Option<PairingWindow>>,
    pub hostname: String,
}

impl SharedState {
    pub fn open_pairing_window(&self, ttl_secs: u64) -> Result<String, String> {
        let rnd = random_bytes::<4>().map_err(|e| format!("rng: {e:?}"))?;
        let num = u32::from_le_bytes(rnd) % 1_000_000;
        let pin = format!("{num:06}");
        let mut g = self.pairing.lock().unwrap();
        *g = Some(PairingWindow {
            pin: pin.clone(),
            expires_at: Instant::now() + Duration::from_secs(ttl_secs),
            attempts_left: 5,
        });
        Ok(pin)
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
        if let Ok(slen) = self.cipher.seal_into_session(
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
            self.send_frame_to(session_id, tx, &Frame::StateSync { json: &snap }, 3 + snap.len());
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
        let mut plain = vec![0u8; cap];
        let Ok(plen) = frame.encode(&mut plain) else {
            return;
        };

        let mut clients = self.tcp_clients.lock().unwrap();
        clients.retain(|c| {
            if c.sid == 0 || !c.active {
                return true;
            }
            let mut sealed = vec![0u8; plen + 32];
            let Ok(slen) = self.cipher.seal_into_session(
                Direction::ServerToClient,
                c.sid,
                FLAG_DATA,
                &plain[..plen],
                &mut sealed,
            ) else {
                return true;
            };
            sealed.truncate(slen);
            c.tx.send(sealed).is_ok()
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
                            if let Err(e) = self.compositor.dispatch_hypr(dispatcher, arg.as_deref())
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
                    if let Ok(slen) = self.cipher.seal_into_session(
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
                        if let Ok(slen) = self.cipher.seal_into_session(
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
            | Frame::TextSync { .. } => {}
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
        let clear_ok = clear_cmd
            .status()
            .map(|s| s.success())
            .unwrap_or(false);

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
        next_client_id: AtomicU64::new(1),
        pairing: Mutex::new(None),
        hostname: read_hostname(),
    });

    if open_pair {
        let pin = state.open_pairing_window(300)?;
        print_pairing_banner(&state.hostname, cfg.port, &psk, Some(&pin));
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
        let st = state.clone();
        spawn_wayland_im_watcher(Arc::new(move |reason| {
            if st.has_active_clients.load(Ordering::Relaxed) {
                st.emit_desync(reason);
            }
        }));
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
        let tos: libc::c_int = 0x10; // IPTOS_LOWDELAY
        libc::setsockopt(
            fd,
            libc::IPPROTO_IP,
            libc::IP_TOS,
            &tos as *const _ as *const libc::c_void,
            std::mem::size_of::<libc::c_int>() as libc::socklen_t,
        );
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
                let decoded = {
                    let mut sessions = state.udp_sessions.lock().unwrap();
                    let Some(replay) = sessions.get_mut(&sid) else {
                        continue;
                    };
                    match state.cipher.open_in_place_any_session(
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
        match state.open_pairing_window(180) {
            Ok(pin) => {
                let resp = serde_json::json!({
                    "ok": true,
                    "pin": pin,
                    "port": state.cfg.port,
                    "hostname": state.hostname,
                    "psk_hex": encode_hex(&state.psk),
                });
                let _ = writeln!(stream, "{resp}");
            }
            Err(e) => {
                let _ = writeln!(stream, "{{\"ok\":false,\"error\":{:?}}}", e);
            }
        }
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
    }
}

fn handle_tcp_client(state: Arc<SharedState>, mut stream: TcpStream) {
    let _ = stream.set_nodelay(true);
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

    // Authenticated session
    let client_id = state.next_client_id.fetch_add(1, Ordering::Relaxed);
    let (tx, rx) = mpsc::channel::<Vec<u8>>();
    {
        let mut clients = state.tcp_clients.lock().unwrap();
        clients.push(TcpClientEntry {
            id: client_id,
            sid: 0,
            active: true,
            tx: tx.clone(),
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
                if write_tcp_frame(&mut writer_stream, &pkt).is_err() {
                    break;
                }
            }
        })
        .ok();

    let mut replay = ReplayWindow::new();
    let mut buf = first;
    let mut registered_sid: Option<u32> = None;
    loop {
        match state.cipher.open_in_place_any_session(
            Direction::ClientToServer,
            &mut buf,
            &mut replay,
            true,
        ) {
            Ok((_flags, sid, pt)) => {
                if registered_sid.is_none() {
                    registered_sid = Some(sid);
                    {
                        let mut sessions = state.udp_sessions.lock().unwrap();
                        sessions.insert(sid, ReplayWindow::new());
                    }
                    {
                        let mut clients = state.tcp_clients.lock().unwrap();
                        for c in clients.iter_mut() {
                            if c.id == client_id {
                                c.sid = sid;
                            }
                        }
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

    if let Some(sid) = registered_sid {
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

    let Ok(grant) = seal_psk_grant(&auth_key, &state.psk) else {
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
        || ip.starts_with("100.")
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

    println!("=== CeV Pairing ===");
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
            next_client_id: AtomicU64::new(1),
            pairing: Mutex::new(None),
            hostname: "test-host".into(),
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
                        let decoded = {
                            let mut sessions = st_udp.udp_sessions.lock().unwrap();
                            sessions.get_mut(&sid).and_then(|replay| {
                                st_udp
                                    .cipher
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
        assert_eq!(recovered_psk, psk);

        // 2. Session 1: Authenticated TCP Hello -> Welcome + UDP Ping -> Pong
        let cli_cipher = SessionCipher::new(&recovered_psk, 0x1000_0002);
        let mut cli_replay = ReplayWindow::new();
        let mut sess_sock = TcpStream::connect(tcp_addr).unwrap();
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
        let cli_cipher2 = SessionCipher::new(&recovered_psk, 0x2000_0004);
        let mut cli_replay2 = ReplayWindow::new();
        let mut sess_sock2 = TcpStream::connect(tcp_addr).unwrap();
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
            next_client_id: AtomicU64::new(1),
            pairing: Mutex::new(None),
            hostname: "test-host".into(),
        });

        let sid = 0x1000_0002u32;
        let (tx, rx) = mpsc::channel::<Vec<u8>>();
        state.tcp_clients.lock().unwrap().push(TcpClientEntry {
            id: 1,
            sid,
            active: true,
            tx: tx.clone(),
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
