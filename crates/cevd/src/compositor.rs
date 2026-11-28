use std::os::unix::fs::PermissionsExt;
use std::os::unix::net::UnixStream;
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use cev_proto::niri::NiriActionId;
use niri_ipc::socket::Socket;
use niri_ipc::state::{EventStreamState, EventStreamStatePart};
use niri_ipc::{Request, Response};

use crate::config::MacroDef;
use crate::hypr_ipc::{HyprClient, find_hypr_socket, run_hypr_event_loop, spawn_detached_sh};
use crate::niri_ipc::{
    MacroSummary, NiriClient, NiriSnapshot, build_snapshot, find_niri_socket, pack_center_norm,
};

pub fn find_in_path(bin: &str) -> Option<PathBuf> {
    let path_var = std::env::var_os("PATH")?;
    for dir in std::env::split_paths(&path_var) {
        let cand = dir.join(bin);
        if let Ok(meta) = std::fs::metadata(&cand) {
            if meta.is_file() && (meta.permissions().mode() & 0o111) != 0 {
                return Some(cand);
            }
        }
    }
    None
}

pub fn detect_wayland_display() -> Option<String> {
    let rt = std::env::var_os("XDG_RUNTIME_DIR")?;
    let rt_path = PathBuf::from(&rt);
    if let Some(disp) = std::env::var_os("WAYLAND_DISPLAY") {
        let p = rt_path.join(&disp);
        if UnixStream::connect(&p).is_ok() {
            return Some(disp.to_string_lossy().into_owned());
        }
    }
    let entries = std::fs::read_dir(&rt_path).ok()?;
    let mut candidates: Vec<(std::time::SystemTime, String, PathBuf)> = Vec::new();
    for entry in entries.flatten() {
        let name = entry.file_name();
        let s = name.to_string_lossy().into_owned();
        if s.starts_with("wayland-") && !s.ends_with(".lock") {
            let p = entry.path();
            let mtime = std::fs::metadata(&p)
                .and_then(|m| m.modified())
                .unwrap_or(std::time::SystemTime::UNIX_EPOCH);
            candidates.push((mtime, s, p));
        }
    }
    candidates.sort_by(|a, b| b.0.cmp(&a.0));
    for (_, name, p) in candidates {
        if UnixStream::connect(&p).is_ok() {
            return Some(name);
        }
    }
    None
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum CompositorKind {
    Niri,
    Hyprland,
    None,
}

impl CompositorKind {
    pub fn as_str(self) -> &'static str {
        match self {
            CompositorKind::Niri => "niri",
            CompositorKind::Hyprland => "hyprland",
            CompositorKind::None => "none",
        }
    }

    pub fn display_name(self) -> &'static str {
        match self {
            CompositorKind::Niri => "Niri",
            CompositorKind::Hyprland => "Hyprland",
            CompositorKind::None => "None",
        }
    }
}

pub fn detect_compositor() -> (CompositorKind, Option<PathBuf>) {
    let prefer_hypr = std::env::var_os("HYPRLAND_INSTANCE_SIGNATURE").is_some();
    let prefer_niri = std::env::var_os("NIRI_SOCKET").is_some();

    if prefer_hypr && !prefer_niri {
        if let Some(p) = find_hypr_socket() {
            return (CompositorKind::Hyprland, Some(p));
        }
    }
    if prefer_niri && !prefer_hypr {
        if let Some(p) = find_niri_socket() {
            return (CompositorKind::Niri, Some(p));
        }
    }
    if let Some(p) = find_hypr_socket() {
        return (CompositorKind::Hyprland, Some(p));
    }
    if let Some(p) = find_niri_socket() {
        return (CompositorKind::Niri, Some(p));
    }
    (CompositorKind::None, None)
}

pub struct CompositorClient {
    niri: NiriClient,
    hypr: HyprClient,
}

impl CompositorClient {
    pub fn new() -> Self {
        Self {
            niri: NiriClient::new(),
            hypr: HyprClient::new(),
        }
    }

    pub fn active_kind(&self) -> CompositorKind {
        detect_compositor().0
    }

    pub fn is_available(&self) -> bool {
        self.active_kind() != CompositorKind::None
    }

    pub fn execute_id(&self, id: NiriActionId, arg_i32: i32, arg_str: &str) -> Result<(), String> {
        match self.active_kind() {
            CompositorKind::Hyprland => self.hypr.execute_id(id, arg_i32, arg_str),
            CompositorKind::Niri => self.niri.execute_id(id, arg_i32, arg_str),
            CompositorKind::None => {
                if id == NiriActionId::SpawnSh {
                    spawn_detached_sh(arg_str)
                } else {
                    Err("no supported compositor IPC active".into())
                }
            }
        }
    }

    pub fn execute_named(&self, name: &str, arg: Option<&str>) -> Result<(), String> {
        match self.active_kind() {
            CompositorKind::Hyprland => self.hypr.execute_named(name, arg),
            CompositorKind::Niri => self.niri.execute_named(name, arg),
            CompositorKind::None => {
                if name == "spawn-sh" {
                    spawn_detached_sh(arg.unwrap_or(""))
                } else {
                    Err("no supported compositor IPC active".into())
                }
            }
        }
    }

    pub fn spawn_sh(&self, cmd: &str) -> Result<(), String> {
        match self.active_kind() {
            CompositorKind::Hyprland => self.hypr.spawn_sh(cmd),
            CompositorKind::Niri => self.niri.execute_id(NiriActionId::SpawnSh, 0, cmd),
            CompositorKind::None => spawn_detached_sh(cmd),
        }
    }

    pub fn dispatch_hypr(&self, dispatcher: &str, arg: Option<&str>) -> Result<(), String> {
        if self.active_kind() == CompositorKind::Hyprland {
            self.hypr.dispatch_raw(dispatcher, arg)
        } else {
            Err("Hyprland IPC not active".into())
        }
    }
}

fn offline_snapshot(macros: &[MacroDef]) -> NiriSnapshot {
    NiriSnapshot {
        niri_available: false,
        compositor: "none".into(),
        overview_open: false,
        workspaces: vec![],
        focused_window: None,
        macros: macros
            .iter()
            .map(|m| MacroSummary {
                name: m.name.clone(),
                label: m.label.clone(),
            })
            .collect(),
        capabilities: vec![],
    }
}

fn run_niri_event_loop(
    path: &PathBuf,
    macros: &[MacroDef],
    latest_json: &Arc<Mutex<String>>,
    cached_center: &Arc<AtomicU64>,
    on_update: &Arc<dyn Fn(&str) + Send + Sync>,
) -> bool {
    let helper = NiriClient::new();
    let (nx, ny) = helper.focused_output_center_norm();
    cached_center.store(pack_center_norm(nx, ny), Ordering::Relaxed);

    let Ok(mut sock) = Socket::connect_to(path) else {
        return false;
    };
    if !matches!(sock.send(Request::EventStream), Ok(Ok(Response::Handled))) {
        return false;
    }

    let mut state = EventStreamState::default();
    let mut read_event = sock.read_events();
    while let Ok(ev) = read_event() {
        let refresh_center = matches!(
            ev,
            niri_ipc::Event::WorkspacesChanged { .. }
                | niri_ipc::Event::WorkspaceActivated { .. }
                | niri_ipc::Event::WindowFocusChanged { .. }
                | niri_ipc::Event::ConfigLoaded { .. }
        );
        let relevant = matches!(
            ev,
            niri_ipc::Event::WorkspacesChanged { .. }
                | niri_ipc::Event::WorkspaceActivated { .. }
                | niri_ipc::Event::WorkspaceUrgencyChanged { .. }
                | niri_ipc::Event::WorkspaceActiveWindowChanged { .. }
                | niri_ipc::Event::WindowsChanged { .. }
                | niri_ipc::Event::WindowOpenedOrChanged { .. }
                | niri_ipc::Event::WindowClosed { .. }
                | niri_ipc::Event::WindowFocusChanged { .. }
                | niri_ipc::Event::OverviewOpenedOrClosed { .. }
        );
        state.apply(ev);
        if refresh_center {
            let (nx, ny) = helper.focused_output_center_norm();
            cached_center.store(pack_center_norm(nx, ny), Ordering::Relaxed);
        }
        if relevant {
            let snap = build_snapshot(&state, true, macros);
            if let Ok(json) = serde_json::to_string(&snap) {
                let changed = {
                    let mut g = latest_json.lock().unwrap();
                    if *g != json {
                        *g = json.clone();
                        true
                    } else {
                        false
                    }
                };
                if changed {
                    on_update(&json);
                }
            }
        }
    }
    true
}

pub fn spawn_compositor_watcher(
    macros: Vec<MacroDef>,
    latest_json: Arc<Mutex<String>>,
    cached_center: Arc<AtomicU64>,
    on_update: Arc<dyn Fn(&str) + Send + Sync>,
) {
    std::thread::Builder::new()
        .name("cev-wm-watch".into())
        .spawn(move || {
            loop {
                match detect_compositor() {
                    (CompositorKind::Hyprland, Some(_)) => {
                        if !run_hypr_event_loop(&macros, &latest_json, &cached_center, &on_update) {
                            std::thread::sleep(Duration::from_secs(1));
                        } else {
                            std::thread::sleep(Duration::from_millis(500));
                        }
                    }
                    (CompositorKind::Niri, Some(path)) => {
                        if !run_niri_event_loop(
                            &path,
                            &macros,
                            &latest_json,
                            &cached_center,
                            &on_update,
                        ) {
                            std::thread::sleep(Duration::from_secs(1));
                        } else {
                            std::thread::sleep(Duration::from_millis(500));
                        }
                    }
                    _ => {
                        cached_center.store(pack_center_norm(32767, 32767), Ordering::Relaxed);
                        let snap = offline_snapshot(&macros);
                        if let Ok(json) = serde_json::to_string(&snap) {
                            let changed = {
                                let mut g = latest_json.lock().unwrap();
                                if *g != json {
                                    *g = json.clone();
                                    true
                                } else {
                                    false
                                }
                            };
                            if changed {
                                on_update(&json);
                            }
                        }
                        std::thread::sleep(Duration::from_secs(2));
                    }
                }
            }
        })
        .expect("spawn compositor watcher");
}
