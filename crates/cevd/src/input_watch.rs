use std::collections::HashSet;
use std::io::{Read, Write};
use std::os::fd::AsRawFd;
use std::os::unix::net::UnixStream;
use std::path::PathBuf;
use std::sync::Arc;
use std::time::{Duration, Instant};

use evdev::{Device, EventSummary, KeyCode};

fn is_cev_virtual_device(dev: &Device) -> bool {
    if dev.name().unwrap_or("").starts_with("CeV Virtual") {
        return true;
    }
    let id = dev.input_id();
    id.vendor() == 0x1d6b && matches!(id.product(), 0xce01..=0xce03)
}

fn is_relevant_input_device(dev: &Device) -> bool {
    if is_cev_virtual_device(dev) {
        return false;
    }
    let Some(keys) = dev.supported_keys() else {
        return false;
    };
    keys.contains(KeyCode::BTN_LEFT)
        || keys.contains(KeyCode::BTN_RIGHT)
        || keys.contains(KeyCode::KEY_A)
        || keys.contains(KeyCode::KEY_ENTER)
        || keys.contains(KeyCode::KEY_SPACE)
        || keys.contains(KeyCode::KEY_BACKSPACE)
}

fn is_ignored_modifier(code: KeyCode) -> bool {
    matches!(
        code,
        KeyCode::KEY_LEFTSHIFT
            | KeyCode::KEY_RIGHTSHIFT
            | KeyCode::KEY_LEFTCTRL
            | KeyCode::KEY_RIGHTCTRL
            | KeyCode::KEY_LEFTALT
            | KeyCode::KEY_RIGHTALT
            | KeyCode::KEY_LEFTMETA
            | KeyCode::KEY_RIGHTMETA
            | KeyCode::KEY_CAPSLOCK
    )
}

fn open_physical_devices() -> Vec<(PathBuf, Device)> {
    let mut out = Vec::new();
    for (path, dev) in evdev::enumerate() {
        if is_relevant_input_device(&dev) && dev.set_nonblocking(true).is_ok() {
            out.push((path, dev));
        }
    }
    out
}

pub fn spawn_physical_input_watcher(on_desync: Arc<dyn Fn(&str) + Send + Sync>) {
    std::thread::Builder::new()
        .name("cev-evdev-watch".into())
        .spawn(move || {
            let mut devices = open_physical_devices();
            let mut last_scan = Instant::now();
            let mut last_emit = Instant::now() - Duration::from_secs(10);

            loop {
                if devices.is_empty() {
                    std::thread::sleep(Duration::from_secs(3));
                    devices = open_physical_devices();
                    last_scan = Instant::now();
                    continue;
                }

                let mut pollfds: Vec<libc::pollfd> = devices
                    .iter()
                    .map(|(_, d)| libc::pollfd {
                        fd: d.as_raw_fd(),
                        events: libc::POLLIN,
                        revents: 0,
                    })
                    .collect();

                let rc = unsafe {
                    libc::poll(pollfds.as_mut_ptr(), pollfds.len() as libc::nfds_t, 1000)
                };

                let mut need_rescan = last_scan.elapsed() >= Duration::from_secs(5);
                if rc > 0 {
                    let mut triggered = false;
                    for (idx, pfd) in pollfds.iter().enumerate() {
                        if (pfd.revents & (libc::POLLERR | libc::POLLHUP | libc::POLLNVAL)) != 0 {
                            need_rescan = true;
                            continue;
                        }
                        if (pfd.revents & libc::POLLIN) == 0 {
                            continue;
                        }
                        match devices[idx].1.fetch_events() {
                            Ok(events) => {
                                for ev in events {
                                    if let EventSummary::Key(_, code, 1) = ev.destructure() {
                                        if !is_ignored_modifier(code) {
                                            triggered = true;
                                        }
                                    }
                                }
                            }
                            Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => {}
                            Err(_) => {
                                need_rescan = true;
                            }
                        }
                    }
                    if triggered && last_emit.elapsed() >= Duration::from_millis(150) {
                        last_emit = Instant::now();
                        on_desync("desktop_input");
                    }
                }

                if need_rescan {
                    let fresh = open_physical_devices();
                    let old_paths: HashSet<PathBuf> =
                        devices.iter().map(|(p, _)| p.clone()).collect();
                    let new_paths: HashSet<PathBuf> =
                        fresh.iter().map(|(p, _)| p.clone()).collect();
                    if old_paths != new_paths {
                        devices = fresh;
                    }
                    last_scan = Instant::now();
                }
            }
        })
        .ok();
}

fn wl_pack_str(s: &str) -> Vec<u8> {
    let bytes = s.as_bytes();
    let slen = bytes.len() + 1;
    let padded = (slen + 3) & !3;
    let mut out = Vec::with_capacity(4 + padded);
    out.extend_from_slice(&(slen as u32).to_le_bytes());
    out.extend_from_slice(bytes);
    out.resize(4 + padded, 0);
    out
}

fn wl_msg(obj: u32, op: u16, payload: &[u8]) -> Vec<u8> {
    let size = (8 + payload.len()) as u32;
    let mut out = Vec::with_capacity(size as usize);
    out.extend_from_slice(&obj.to_le_bytes());
    out.extend_from_slice(&((size << 16) | (op as u32)).to_le_bytes());
    out.extend_from_slice(payload);
    out
}

fn wl_read_str(buf: &[u8], off: usize) -> Option<(String, usize)> {
    if off + 4 > buf.len() {
        return None;
    }
    let slen = u32::from_le_bytes(buf[off..off + 4].try_into().ok()?) as usize;
    let padded = (slen + 3) & !3;
    if off + 4 + padded > buf.len() {
        return None;
    }
    let raw = &buf[off + 4..off + 4 + slen.saturating_sub(1)];
    let s = String::from_utf8_lossy(raw).into_owned();
    Some((s, off + 4 + padded))
}

fn find_wayland_socket() -> Option<PathBuf> {
    let rt = std::env::var_os("XDG_RUNTIME_DIR")?;
    let rt_path = PathBuf::from(&rt);
    if let Some(disp) = std::env::var_os("WAYLAND_DISPLAY") {
        let p = rt_path.join(disp);
        if UnixStream::connect(&p).is_ok() {
            return Some(p);
        }
    }
    let entries = std::fs::read_dir(&rt_path).ok()?;
    let mut candidates: Vec<(std::time::SystemTime, PathBuf)> = Vec::new();
    for entry in entries.flatten() {
        let name = entry.file_name();
        let s = name.to_string_lossy();
        if s.starts_with("wayland-") && !s.ends_with(".lock") {
            let p = entry.path();
            let mtime = std::fs::metadata(&p)
                .and_then(|m| m.modified())
                .unwrap_or(std::time::SystemTime::UNIX_EPOCH);
            candidates.push((mtime, p));
        }
    }
    candidates.sort_by(|a, b| b.0.cmp(&a.0));
    for (_, p) in candidates {
        if UnixStream::connect(&p).is_ok() {
            return Some(p);
        }
    }
    None
}

#[derive(Default)]
struct TextBatch {
    focus: Option<bool>,
    empty: Option<bool>,
    active: bool,
    last_empty: Option<bool>,
    sensitive: bool,
    pending_sensitive: Option<bool>,
}

impl TextBatch {
    fn event(&mut self, op: u16, payload: &[u8]) -> Option<(Option<bool>, Option<bool>)> {
        match op {
            0 => { self.focus = Some(true); self.empty = None; self.pending_sensitive = Some(false); }
            1 => { self.focus = Some(false); self.empty = None; self.pending_sensitive = Some(false); }
            2 => {
                // Inspect the string length only. Never copy, log or transmit text.
                self.empty = if payload.len() >= 4 {
                    let n = u32::from_le_bytes(payload[..4].try_into().ok()?) as usize;
                    let padded = n.checked_add(3).map(|v| v & !3);
                    if n == 0 || padded.is_none_or(|p| p > payload.len() - 4) || payload.get(4 + n - 1) != Some(&0) {
                        None
                    } else { Some(n == 1) }
                } else { None };
            }
            4 if payload.len() >= 8 => {
                let hint = u32::from_le_bytes(payload[..4].try_into().unwrap());
                let purpose = u32::from_le_bytes(payload[4..8].try_into().unwrap());
                self.pending_sensitive = Some(hint & 0xc0 != 0 || purpose == 8 || purpose == 9);
            }
            5 => {
                let focus = self.focus.take();
                if let Some(value) = focus {
                    self.active = value;
                    self.last_empty = None;
                }
                if let Some(sensitive) = self.pending_sensitive.take() {
                    self.sensitive = sensitive;
                    if sensitive { self.last_empty = None; }
                }
                let empty = self.empty.take().filter(|_| self.active && !self.sensitive);
                let changed = empty.filter(|v| Some(*v) != self.last_empty);
                if let Some(value) = empty { self.last_empty = Some(value); }
                if focus.is_some() || changed.is_some() { return Some((focus, changed)); }
            }
            _ => {}
        }
        None
    }
}

enum ImWatchExit {
    Disconnected,
    Unavailable,
    TargetChanged,
}

fn run_wayland_im_session(
    sock_path: &PathBuf,
    keep: &dyn Fn() -> bool,
    on_desync: &Arc<dyn Fn(&str) + Send + Sync>,
    on_focus: &Arc<dyn Fn(bool) + Send + Sync>,
    on_empty: &Arc<dyn Fn(bool) + Send + Sync>,
) -> ImWatchExit {
    let Ok(mut stream) = UnixStream::connect(sock_path) else {
        return ImWatchExit::Disconnected;
    };
    let _ = stream.set_read_timeout(Some(Duration::from_millis(500)));

    // 1=wl_display, 2=wl_registry, 3=sync1
    let mut init = Vec::new();
    init.extend_from_slice(&wl_msg(1, 1, &2u32.to_le_bytes()));
    init.extend_from_slice(&wl_msg(1, 0, &3u32.to_le_bytes()));
    if stream.write_all(&init).is_err() {
        return ImWatchExit::Disconnected;
    }

    let mut buf = Vec::with_capacity(8192);
    let mut tmp = [0u8; 4096];
    let mut seat_global: Option<(u32, u32)> = None;
    let mut im_mgr_global: Option<(u32, u32)> = None;
    let mut im_id: Option<u32> = None;
    let mut initialized = false;
    let mut text_batch = TextBatch::default();
    let mut was_active = false;
    let mut saw_deactivate = false;
    let mut pending_box_switch = false;
    let mut last_emit = Instant::now() - Duration::from_secs(10);

    loop {
        if !keep() {
            return ImWatchExit::TargetChanged;
        }
        match stream.read(&mut tmp) {
            Ok(0) => return ImWatchExit::Disconnected,
            Ok(n) => buf.extend_from_slice(&tmp[..n]),
            Err(e)
                if e.kind() == std::io::ErrorKind::WouldBlock
                    || e.kind() == std::io::ErrorKind::TimedOut =>
            {
                continue;
            }
            Err(_) => return ImWatchExit::Disconnected,
        }

        let mut pos = 0usize;
        while pos + 8 <= buf.len() {
            let obj = u32::from_le_bytes(buf[pos..pos + 4].try_into().unwrap());
            let size_op = u32::from_le_bytes(buf[pos + 4..pos + 8].try_into().unwrap());
            let size = (size_op >> 16) as usize;
            let op = (size_op & 0xFFFF) as u16;
            if size < 8 || pos + size > buf.len() {
                break;
            }
            let payload = &buf[pos + 8..pos + size];

            if obj == 2 && op == 0 && payload.len() >= 8 {
                let name = u32::from_le_bytes(payload[0..4].try_into().unwrap());
                if let Some((iface, off)) = wl_read_str(payload, 4) {
                    if off + 4 <= payload.len() {
                        let ver = u32::from_le_bytes(payload[off..off + 4].try_into().unwrap());
                        if iface == "wl_seat" {
                            seat_global = Some((name, ver));
                        } else if iface == "zwp_input_method_manager_v2" {
                            im_mgr_global = Some((name, ver));
                        }
                    }
                }
            } else if obj == 3 && op == 0 {
                let (Some((sname, sver)), Some((mname, _))) = (seat_global, im_mgr_global) else {
                    return ImWatchExit::Unavailable;
                };
                let seat_id = 4u32;
                let mgr_id = 5u32;
                let new_im_id = 6u32;
                im_id = Some(new_im_id);

                let mut bind_seat = Vec::new();
                bind_seat.extend_from_slice(&sname.to_le_bytes());
                bind_seat.extend_from_slice(&wl_pack_str("wl_seat"));
                bind_seat.extend_from_slice(&sver.min(7).to_le_bytes());
                bind_seat.extend_from_slice(&seat_id.to_le_bytes());

                let mut bind_mgr = Vec::new();
                bind_mgr.extend_from_slice(&mname.to_le_bytes());
                bind_mgr.extend_from_slice(&wl_pack_str("zwp_input_method_manager_v2"));
                bind_mgr.extend_from_slice(&1u32.to_le_bytes());
                bind_mgr.extend_from_slice(&mgr_id.to_le_bytes());

                let mut get_im = Vec::new();
                get_im.extend_from_slice(&seat_id.to_le_bytes());
                get_im.extend_from_slice(&new_im_id.to_le_bytes());

                let mut out = Vec::new();
                out.extend_from_slice(&wl_msg(2, 0, &bind_seat));
                out.extend_from_slice(&wl_msg(2, 0, &bind_mgr));
                out.extend_from_slice(&wl_msg(mgr_id, 0, &get_im));
                if stream.write_all(&out).is_err() {
                    return ImWatchExit::Disconnected;
                }
            } else if Some(obj) == im_id {
                if let Some((focus, empty)) = text_batch.event(op, payload) {
                    if let Some(active) = focus { on_focus(active); }
                    if let Some(empty) = empty { on_empty(empty); }
                }
                match op {
                    0 => {
                        // activate: a text input gained focus. A repeated activate
                        // without a deactivate means focus jumped straight to another
                        // text field; notify again so the phone re-anchors its zoom.
                        if initialized && (!was_active || saw_deactivate) {
                            pending_box_switch = true;
                        }
                        was_active = true;
                    }
                    1 => {
                        // deactivate: text input lost focus
                        was_active = false;
                        saw_deactivate = true;
                    }
                    5 => {
                        // done
                        initialized = true;
                        if pending_box_switch {
                            pending_box_switch = false;
                            saw_deactivate = false;
                            if last_emit.elapsed() >= Duration::from_millis(150) {
                                last_emit = Instant::now();
                                on_desync("box_switch");
                            }
                        }
                    }
                    6 => {
                        // unavailable (another IME owns the seat)
                        eprintln!(
                            "[cevd] zwp_input_method_v2 unavailable; box-switch watcher paused"
                        );
                        return ImWatchExit::Unavailable;
                    }
                    _ => {}
                }
            }

            pos += size;
        }
        if pos > 0 {
            buf.drain(..pos);
        }
    }
}

#[cfg(test)]
mod text_batch_tests {
    use super::*;
    #[test]
    fn committed_focus_and_empty_transitions() {
        let mut b = TextBatch::default();
        assert_eq!(b.event(0, &[]), None);
        b.event(2, &wl_pack_str("hello"));
        assert_eq!(b.event(5, &[]), Some((Some(true), Some(false))));
        b.event(2, &wl_pack_str("world"));
        assert_eq!(b.event(5, &[]), None);
        b.event(2, &wl_pack_str(""));
        assert_eq!(b.event(5, &[]), Some((None, Some(true))));
        b.event(1, &[]);
        assert_eq!(b.event(5, &[]), Some((Some(false), None)));
        b.event(0, &[]);
        assert_eq!(b.event(5, &[]), Some((Some(true), None)));
        b.event(2, &[0xff, 0xff, 0xff, 0xff]);
        assert_eq!(b.event(5, &[]), None);
        let mut sensitive = Vec::new();
        sensitive.extend_from_slice(&0x80u32.to_le_bytes());
        sensitive.extend_from_slice(&8u32.to_le_bytes());
        b.event(4, &sensitive);
        b.event(2, &wl_pack_str("secret"));
        assert_eq!(b.event(5, &[]), None);
        b.event(2, &wl_pack_str(""));
        assert_eq!(b.event(5, &[]), None);
    }
}

pub fn spawn_wayland_im_watcher(
    target: Arc<dyn Fn() -> Option<(PathBuf, String)> + Send + Sync>,
    on_desync: Arc<dyn Fn(&str) + Send + Sync>,
    on_focus: Arc<dyn Fn(bool) + Send + Sync>,
    on_empty: Arc<dyn Fn(bool) + Send + Sync>,
) {
    std::thread::Builder::new()
        .name("cev-wl-im-watch".into())
        .spawn(move || {
            loop {
                let resolved = target().or_else(|| {
                    find_wayland_socket().map(|p| {
                        let token = format!("physical:{}", p.display());
                        (p, token)
                    })
                });
                let Some((sock_path, token)) = resolved else {
                    std::thread::sleep(Duration::from_secs(2));
                    continue;
                };
                let target_ref = target.clone();
                let want = token.clone();
                let keep = move || {
                    let next = target_ref().or_else(|| {
                        find_wayland_socket().map(|p| {
                            let token = format!("physical:{}", p.display());
                            (p, token)
                        })
                    });
                    next.map(|(_, t)| t == want).unwrap_or(false)
                };
                match run_wayland_im_session(&sock_path, &keep, &on_desync, &on_focus, &on_empty) {
                    ImWatchExit::Disconnected => {
                        on_focus(false);
                        std::thread::sleep(Duration::from_secs(1));
                    }
                    ImWatchExit::Unavailable => {
                        on_focus(false);
                        std::thread::sleep(Duration::from_secs(10));
                    }
                    ImWatchExit::TargetChanged => {
                        on_focus(false);
                    }
                }
            }
        })
        .ok();
}
