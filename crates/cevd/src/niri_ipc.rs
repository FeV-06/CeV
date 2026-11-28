use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use cev_proto::niri::NiriActionId;
use niri_ipc::socket::Socket;
use niri_ipc::state::{EventStreamState, EventStreamStatePart};
use niri_ipc::{
    Action, LayoutSwitchTarget, OutputAction, Request, Response, SizeChange, Transform,
    WorkspaceReferenceArg,
};
use serde::Serialize;

use crate::config::MacroDef;

#[derive(Debug, Clone, Serialize)]
pub struct WorkspaceInfo {
    pub id: u64,
    pub idx: u8,
    pub name: Option<String>,
    pub output: Option<String>,
    pub is_active: bool,
    pub is_focused: bool,
    pub is_urgent: bool,
}

#[derive(Debug, Clone, Serialize)]
pub struct FocusedWindowInfo {
    pub id: u64,
    pub title: Option<String>,
    pub app_id: Option<String>,
    pub is_floating: bool,
}

#[derive(Debug, Clone, Serialize)]
pub struct MacroSummary {
    pub name: String,
    pub label: String,
}

#[derive(Debug, Clone, Serialize)]
pub struct NiriSnapshot {
    pub niri_available: bool,
    pub overview_open: bool,
    pub workspaces: Vec<WorkspaceInfo>,
    pub focused_window: Option<FocusedWindowInfo>,
    pub macros: Vec<MacroSummary>,
}

pub fn find_niri_socket() -> Option<PathBuf> {
    if let Some(p) = std::env::var_os("NIRI_SOCKET") {
        let pb = PathBuf::from(p);
        if pb.exists() {
            return Some(pb);
        }
    }
    let rt = std::env::var_os("XDG_RUNTIME_DIR")?;
    let entries = std::fs::read_dir(rt).ok()?;
    for entry in entries.flatten() {
        let name = entry.file_name();
        let s = name.to_string_lossy();
        if s.starts_with("niri.") && s.ends_with(".sock") {
            return Some(entry.path());
        }
    }
    None
}

pub struct NiriClient {
    sock: Mutex<Option<Socket>>,
}

impl NiriClient {
    pub fn new() -> Self {
        let sock = find_niri_socket().and_then(|p| Socket::connect_to(p).ok());
        Self {
            sock: Mutex::new(sock),
        }
    }

    pub fn is_available(&self) -> bool {
        find_niri_socket().is_some()
    }

    pub fn send_request(&self, req: Request) -> Result<Response, String> {
        let mut guard = self.sock.lock().map_err(|_| "niri mutex poisoned")?;
        if guard.is_none() {
            let path = find_niri_socket().ok_or_else(|| "NIRI_SOCKET not found".to_string())?;
            *guard = Some(Socket::connect_to(path).map_err(|e| format!("niri connect: {e}"))?);
        }
        let res = guard.as_mut().unwrap().send(req.clone());
        match res {
            Ok(Ok(resp)) => Ok(resp),
            Ok(Err(msg)) => Err(format!("niri error: {msg}")),
            Err(_) => {
                let path = find_niri_socket().ok_or_else(|| "NIRI_SOCKET not found".to_string())?;
                let mut fresh =
                    Socket::connect_to(path).map_err(|e| format!("niri reconnect: {e}"))?;
                let reply = fresh.send(req).map_err(|e| format!("niri send: {e}"))?;
                *guard = Some(fresh);
                reply.map_err(|m| format!("niri error: {m}"))
            }
        }
    }

    pub fn send_action(&self, action: Action) -> Result<(), String> {
        self.send_request(Request::Action(action)).map(|_| ())
    }

    pub fn rotate_focused_output(&self, spec: &str) -> Result<(), String> {
        let resp = self.send_request(Request::FocusedOutput)?;
        let Response::FocusedOutput(Some(out)) = resp else {
            return Err("no focused output".into());
        };
        let current = out
            .logical
            .map(|l| l.transform)
            .unwrap_or(Transform::Normal);
        let next = match spec.trim().to_ascii_lowercase().as_str() {
            "" | "cycle" | "cw" => match current {
                Transform::Normal => Transform::_90,
                Transform::_90 => Transform::_180,
                Transform::_180 => Transform::_270,
                Transform::_270 => Transform::Normal,
                Transform::Flipped => Transform::Flipped90,
                Transform::Flipped90 => Transform::Flipped180,
                Transform::Flipped180 => Transform::Flipped270,
                Transform::Flipped270 => Transform::Flipped,
            },
            "ccw" => match current {
                Transform::Normal => Transform::_270,
                Transform::_270 => Transform::_180,
                Transform::_180 => Transform::_90,
                Transform::_90 => Transform::Normal,
                _ => Transform::Normal,
            },
            "normal" | "0" => Transform::Normal,
            "90" => Transform::_90,
            "180" => Transform::_180,
            "270" => Transform::_270,
            other => return Err(format!("unknown transform: {other}")),
        };
        self.send_request(Request::Output {
            output: out.name,
            action: OutputAction::Transform { transform: next },
        })
        .map(|_| ())
    }

    pub fn focused_output_center_norm(&self) -> (i32, i32) {
        let Ok(Response::Outputs(outputs)) = self.send_request(Request::Outputs) else {
            return (32767, 32767);
        };
        let focused_name = match self.send_request(Request::FocusedOutput) {
            Ok(Response::FocusedOutput(Some(o))) => Some(o.name),
            _ => None,
        };
        let mut min_x = i32::MAX;
        let mut min_y = i32::MAX;
        let mut max_x = i32::MIN;
        let mut max_y = i32::MIN;
        let mut target_center: Option<(i32, i32)> = None;

        for (name, out) in &outputs {
            if let Some(l) = out.logical {
                min_x = min_x.min(l.x);
                min_y = min_y.min(l.y);
                max_x = max_x.max(l.x + l.width as i32);
                max_y = max_y.max(l.y + l.height as i32);
                if focused_name.as_deref() == Some(name.as_str()) || target_center.is_none() {
                    target_center = Some((l.x + (l.width as i32) / 2, l.y + (l.height as i32) / 2));
                }
            }
        }
        let Some((cx, cy)) = target_center else {
            return (32767, 32767);
        };
        let total_w = (max_x - min_x).max(1);
        let total_h = (max_y - min_y).max(1);
        let nx = (((cx - min_x) as i64 * 65535) / total_w as i64).clamp(1, 65534) as i32;
        let ny = (((cy - min_y) as i64 * 65535) / total_h as i64).clamp(1, 65534) as i32;
        (nx, ny)
    }

    pub fn execute_id(&self, id: NiriActionId, arg_i32: i32, arg_str: &str) -> Result<(), String> {
        if id == NiriActionId::OutputTransform {
            return self.rotate_focused_output(arg_str);
        }
        let action = map_action(id, arg_i32, arg_str)?;
        self.send_action(action)
    }

    pub fn execute_named(&self, name: &str, arg: Option<&str>) -> Result<(), String> {
        let action = map_named_action(name, arg)?;
        self.send_action(action)
    }
}

fn parse_size_change(s: &str) -> Result<SizeChange, String> {
    let s = s.trim();
    if let Some(pct) = s.strip_suffix('%') {
        let val: f64 = pct.parse().map_err(|_| format!("bad size %: {s}"))?;
        if s.starts_with('+') || s.starts_with('-') {
            Ok(SizeChange::AdjustProportion(val))
        } else {
            Ok(SizeChange::SetProportion(val))
        }
    } else {
        let val: i32 = s.parse().map_err(|_| format!("bad size px: {s}"))?;
        if s.starts_with('+') || s.starts_with('-') {
            Ok(SizeChange::AdjustFixed(val))
        } else {
            Ok(SizeChange::SetFixed(val))
        }
    }
}

pub fn map_action(id: NiriActionId, arg_i32: i32, arg_str: &str) -> Result<Action, String> {
    Ok(match id {
        NiriActionId::ToggleOverview => Action::ToggleOverview {},
        NiriActionId::OpenOverview => Action::OpenOverview {},
        NiriActionId::CloseOverview => Action::CloseOverview {},

        NiriActionId::FocusColumnLeft => Action::FocusColumnLeft {},
        NiriActionId::FocusColumnRight => Action::FocusColumnRight {},
        NiriActionId::FocusColumnFirst => Action::FocusColumnFirst {},
        NiriActionId::FocusColumnLast => Action::FocusColumnLast {},
        NiriActionId::FocusColumnLeftOrLast => Action::FocusColumnLeftOrLast {},
        NiriActionId::FocusColumnRightOrFirst => Action::FocusColumnRightOrFirst {},
        NiriActionId::FocusColumnOrMonitorLeft => Action::FocusColumnOrMonitorLeft {},
        NiriActionId::FocusColumnOrMonitorRight => Action::FocusColumnOrMonitorRight {},
        NiriActionId::FocusWindowDown => Action::FocusWindowDown {},
        NiriActionId::FocusWindowUp => Action::FocusWindowUp {},
        NiriActionId::FocusWindowPrevious => Action::FocusWindowPrevious {},
        NiriActionId::FocusWindowOrMonitorUp => Action::FocusWindowOrMonitorUp {},
        NiriActionId::FocusWindowOrMonitorDown => Action::FocusWindowOrMonitorDown {},
        NiriActionId::FocusWindowById => Action::FocusWindow {
            id: arg_i32.max(0) as u64,
        },

        NiriActionId::MoveColumnLeft => Action::MoveColumnLeft {},
        NiriActionId::MoveColumnRight => Action::MoveColumnRight {},
        NiriActionId::MoveColumnToFirst => Action::MoveColumnToFirst {},
        NiriActionId::MoveColumnToLast => Action::MoveColumnToLast {},
        NiriActionId::MoveWindowDown => Action::MoveWindowDown {},
        NiriActionId::MoveWindowUp => Action::MoveWindowUp {},
        NiriActionId::ConsumeOrExpelWindowLeft => Action::ConsumeOrExpelWindowLeft { id: None },
        NiriActionId::ConsumeOrExpelWindowRight => Action::ConsumeOrExpelWindowRight { id: None },
        NiriActionId::ConsumeWindowIntoColumn => Action::ConsumeWindowIntoColumn {},
        NiriActionId::ExpelWindowFromColumn => Action::ExpelWindowFromColumn {},
        NiriActionId::SwapWindowLeft => Action::SwapWindowLeft {},
        NiriActionId::SwapWindowRight => Action::SwapWindowRight {},
        NiriActionId::ToggleColumnTabbedDisplay => Action::ToggleColumnTabbedDisplay {},
        NiriActionId::CenterColumn => Action::CenterColumn {},
        NiriActionId::CenterWindow => Action::CenterWindow { id: None },
        NiriActionId::CenterVisibleColumns => Action::CenterVisibleColumns {},

        NiriActionId::SwitchPresetColumnWidth => Action::SwitchPresetColumnWidth {},
        NiriActionId::SwitchPresetColumnWidthBack => Action::SwitchPresetColumnWidthBack {},
        NiriActionId::SwitchPresetWindowHeight => Action::SwitchPresetWindowHeight { id: None },
        NiriActionId::SwitchPresetWindowHeightBack => {
            Action::SwitchPresetWindowHeightBack { id: None }
        }
        NiriActionId::MaximizeColumn => Action::MaximizeColumn {},
        NiriActionId::MaximizeWindowToEdges => Action::MaximizeWindowToEdges { id: None },
        NiriActionId::FullscreenWindow => Action::FullscreenWindow { id: None },
        NiriActionId::ToggleWindowedFullscreen => Action::ToggleWindowedFullscreen { id: None },
        NiriActionId::ToggleWindowFloating => Action::ToggleWindowFloating { id: None },
        NiriActionId::SwitchFocusBetweenFloatingAndTiling => {
            Action::SwitchFocusBetweenFloatingAndTiling {}
        }
        NiriActionId::CloseWindow => Action::CloseWindow { id: None },
        NiriActionId::SetColumnWidth => Action::SetColumnWidth {
            change: parse_size_change(if arg_str.is_empty() { "+10%" } else { arg_str })?,
        },
        NiriActionId::SetWindowHeight => Action::SetWindowHeight {
            id: None,
            change: parse_size_change(if arg_str.is_empty() { "+10%" } else { arg_str })?,
        },
        NiriActionId::ResetWindowHeight => Action::ResetWindowHeight { id: None },
        NiriActionId::ExpandColumnToAvailableWidth => Action::ExpandColumnToAvailableWidth {},

        NiriActionId::FocusWorkspaceUp => Action::FocusWorkspaceUp {},
        NiriActionId::FocusWorkspaceDown => Action::FocusWorkspaceDown {},
        NiriActionId::FocusWorkspacePrevious => Action::FocusWorkspacePrevious {},
        NiriActionId::FocusWorkspaceIndex => Action::FocusWorkspace {
            reference: WorkspaceReferenceArg::Index(arg_i32.clamp(1, 255) as u8),
        },
        NiriActionId::FocusWorkspaceName => Action::FocusWorkspace {
            reference: WorkspaceReferenceArg::Name(arg_str.to_string()),
        },
        NiriActionId::MoveWindowToWorkspaceUp => Action::MoveWindowToWorkspaceUp { focus: true },
        NiriActionId::MoveWindowToWorkspaceDown => {
            Action::MoveWindowToWorkspaceDown { focus: true }
        }
        NiriActionId::MoveWindowToWorkspaceIndex => Action::MoveWindowToWorkspace {
            window_id: None,
            reference: WorkspaceReferenceArg::Index(arg_i32.clamp(1, 255) as u8),
            focus: true,
        },
        NiriActionId::MoveColumnToWorkspaceUp => Action::MoveColumnToWorkspaceUp { focus: true },
        NiriActionId::MoveColumnToWorkspaceDown => {
            Action::MoveColumnToWorkspaceDown { focus: true }
        }
        NiriActionId::MoveColumnToWorkspaceIndex => Action::MoveColumnToWorkspace {
            reference: WorkspaceReferenceArg::Index(arg_i32.clamp(1, 255) as u8),
            focus: true,
        },

        NiriActionId::FocusMonitorLeft => Action::FocusMonitorLeft {},
        NiriActionId::FocusMonitorRight => Action::FocusMonitorRight {},
        NiriActionId::FocusMonitorNext => Action::FocusMonitorNext {},
        NiriActionId::FocusMonitorPrevious => Action::FocusMonitorPrevious {},
        NiriActionId::MoveColumnToMonitorLeft => Action::MoveColumnToMonitorLeft {},
        NiriActionId::MoveColumnToMonitorRight => Action::MoveColumnToMonitorRight {},
        NiriActionId::MoveColumnToMonitorNext => Action::MoveColumnToMonitorNext {},
        NiriActionId::MoveColumnToMonitorPrevious => Action::MoveColumnToMonitorPrevious {},

        NiriActionId::Screenshot => Action::Screenshot {
            show_pointer: true,
            path: None,
        },
        NiriActionId::ScreenshotScreen => Action::ScreenshotScreen {
            write_to_disk: true,
            show_pointer: true,
            path: None,
        },
        NiriActionId::ScreenshotWindow => Action::ScreenshotWindow {
            id: None,
            write_to_disk: true,
            show_pointer: true,
            path: None,
        },
        NiriActionId::PowerOffMonitors => Action::PowerOffMonitors {},
        NiriActionId::PowerOnMonitors => Action::PowerOnMonitors {},
        NiriActionId::SwitchLayoutNext => Action::SwitchLayout {
            layout: LayoutSwitchTarget::Next,
        },
        NiriActionId::SwitchLayoutPrev => Action::SwitchLayout {
            layout: LayoutSwitchTarget::Prev,
        },
        NiriActionId::ShowHotkeyOverlay => Action::ShowHotkeyOverlay {},
        NiriActionId::LoadConfigFile => Action::LoadConfigFile { path: None },
        NiriActionId::SpawnSh => Action::SpawnSh {
            command: arg_str.to_string(),
        },
        NiriActionId::OutputTransform => {
            return Err("OutputTransform handled via Request::Output".into());
        }
    })
}

pub fn map_named_action(name: &str, arg: Option<&str>) -> Result<Action, String> {
    let arg_str = arg.unwrap_or("");
    let id = match name {
        "toggle-overview" => NiriActionId::ToggleOverview,
        "open-overview" => NiriActionId::OpenOverview,
        "close-overview" => NiriActionId::CloseOverview,
        "focus-column-left" => NiriActionId::FocusColumnLeft,
        "focus-column-right" => NiriActionId::FocusColumnRight,
        "focus-column-first" => NiriActionId::FocusColumnFirst,
        "focus-column-last" => NiriActionId::FocusColumnLast,
        "focus-window-down" => NiriActionId::FocusWindowDown,
        "focus-window-up" => NiriActionId::FocusWindowUp,
        "focus-window-previous" => NiriActionId::FocusWindowPrevious,
        "move-column-left" => NiriActionId::MoveColumnLeft,
        "move-column-right" => NiriActionId::MoveColumnRight,
        "move-window-down" => NiriActionId::MoveWindowDown,
        "move-window-up" => NiriActionId::MoveWindowUp,
        "consume-or-expel-window-left" => NiriActionId::ConsumeOrExpelWindowLeft,
        "consume-or-expel-window-right" => NiriActionId::ConsumeOrExpelWindowRight,
        "toggle-column-tabbed-display" => NiriActionId::ToggleColumnTabbedDisplay,
        "center-column" => NiriActionId::CenterColumn,
        "center-window" => NiriActionId::CenterWindow,
        "switch-preset-column-width" => NiriActionId::SwitchPresetColumnWidth,
        "maximize-column" => NiriActionId::MaximizeColumn,
        "fullscreen-window" => NiriActionId::FullscreenWindow,
        "toggle-window-floating" => NiriActionId::ToggleWindowFloating,
        "close-window" => NiriActionId::CloseWindow,
        "set-column-width" => NiriActionId::SetColumnWidth,
        "set-window-height" => NiriActionId::SetWindowHeight,
        "focus-workspace-up" => NiriActionId::FocusWorkspaceUp,
        "focus-workspace-down" => NiriActionId::FocusWorkspaceDown,
        "focus-workspace-previous" => NiriActionId::FocusWorkspacePrevious,
        "screenshot" => NiriActionId::Screenshot,
        "screenshot-screen" => NiriActionId::ScreenshotScreen,
        "screenshot-window" => NiriActionId::ScreenshotWindow,
        "power-off-monitors" => NiriActionId::PowerOffMonitors,
        "power-on-monitors" => NiriActionId::PowerOnMonitors,
        "spawn-sh" => NiriActionId::SpawnSh,
        other => return Err(format!("unknown niri action: {other}")),
    };
    let arg_i32 = arg_str.parse::<i32>().unwrap_or(0);
    map_action(id, arg_i32, arg_str)
}

pub fn build_snapshot(
    state: &EventStreamState,
    niri_available: bool,
    macros: &[MacroDef],
) -> NiriSnapshot {
    let mut workspaces: Vec<WorkspaceInfo> = state
        .workspaces
        .workspaces
        .values()
        .map(|w| WorkspaceInfo {
            id: w.id,
            idx: w.idx,
            name: w.name.clone(),
            output: w.output.clone(),
            is_active: w.is_active,
            is_focused: w.is_focused,
            is_urgent: w.is_urgent,
        })
        .collect();
    workspaces.sort_by_key(|w| (w.output.clone().unwrap_or_default(), w.idx));

    let focused_window = state
        .windows
        .windows
        .values()
        .find(|w| w.is_focused)
        .map(|w| FocusedWindowInfo {
            id: w.id,
            title: w.title.clone(),
            app_id: w.app_id.clone(),
            is_floating: w.is_floating,
        });

    NiriSnapshot {
        niri_available,
        overview_open: state.overview.is_open,
        workspaces,
        focused_window,
        macros: macros
            .iter()
            .map(|m| MacroSummary {
                name: m.name.clone(),
                label: m.label.clone(),
            })
            .collect(),
    }
}

#[inline]
pub fn pack_center_norm(nx: i32, ny: i32) -> u64 {
    ((nx as u32 as u64) << 32) | (ny as u32 as u64)
}

#[inline]
pub fn unpack_center_norm(packed: u64) -> (i32, i32) {
    (
        (packed >> 32) as u32 as i32,
        (packed & 0xFFFF_FFFF) as u32 as i32,
    )
}

pub fn spawn_niri_watcher(
    macros: Vec<MacroDef>,
    latest_json: Arc<Mutex<String>>,
    cached_center: Arc<AtomicU64>,
    on_update: Arc<dyn Fn(&str) + Send + Sync>,
) {
    std::thread::Builder::new()
        .name("cev-niri-watch".into())
        .spawn(move || {
            let helper = NiriClient::new();
            loop {
                let Some(path) = find_niri_socket() else {
                    cached_center.store(pack_center_norm(32767, 32767), Ordering::Relaxed);
                    let snap = NiriSnapshot {
                        niri_available: false,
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
                    };
                    if let Ok(json) = serde_json::to_string(&snap) {
                        if let Ok(mut g) = latest_json.lock() {
                            *g = json.clone();
                        }
                        on_update(&json);
                    }
                    std::thread::sleep(Duration::from_secs(2));
                    continue;
                };

                let (nx, ny) = helper.focused_output_center_norm();
                cached_center.store(pack_center_norm(nx, ny), Ordering::Relaxed);

                let Ok(mut sock) = Socket::connect_to(&path) else {
                    std::thread::sleep(Duration::from_secs(1));
                    continue;
                };
                if !matches!(sock.send(Request::EventStream), Ok(Ok(Response::Handled))) {
                    std::thread::sleep(Duration::from_secs(1));
                    continue;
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
                        let snap = build_snapshot(&state, true, &macros);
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
                std::thread::sleep(Duration::from_millis(500));
            }
        })
        .expect("spawn niri watcher");
}
