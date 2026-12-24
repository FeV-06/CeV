use std::collections::HashSet;
use std::io::{BufRead, BufReader, Read, Write};
use std::net::Shutdown;
use std::os::unix::net::UnixStream;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::sync::atomic::{AtomicU8, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use cev_proto::niri::NiriActionId;
use serde_json::Value;

use crate::compositor::{detect_wayland_display, find_in_path};
use crate::config::MacroDef;
use crate::niri_ipc::{
    FocusedWindowInfo, MacroSummary, NiriSnapshot, WorkspaceInfo, pack_center_norm,
};

const MODE_UNKNOWN: u8 = 0;
const MODE_LEGACY: u8 = 1;
const MODE_LUA: u8 = 2;

fn socket_connectable(path: &Path) -> bool {
    UnixStream::connect(path).is_ok()
}

pub fn find_hypr_dir() -> Option<PathBuf> {
    let rt = std::env::var_os("XDG_RUNTIME_DIR")?;
    let base = PathBuf::from(rt).join("hypr");
    if let Some(sig) = std::env::var_os("HYPRLAND_INSTANCE_SIGNATURE") {
        let dir = base.join(sig);
        if socket_connectable(&dir.join(".socket.sock")) {
            return Some(dir);
        }
    }
    let entries = std::fs::read_dir(&base).ok()?;
    let mut candidates: Vec<(std::time::SystemTime, PathBuf)> = Vec::new();
    for entry in entries.flatten() {
        let dir = entry.path();
        let sock = dir.join(".socket.sock");
        if sock.exists() {
            let mtime = std::fs::metadata(&sock)
                .and_then(|m| m.modified())
                .unwrap_or(std::time::SystemTime::UNIX_EPOCH);
            candidates.push((mtime, dir));
        }
    }
    candidates.sort_by(|a, b| b.0.cmp(&a.0));
    for (_, dir) in candidates {
        if socket_connectable(&dir.join(".socket.sock")) {
            return Some(dir);
        }
    }
    None
}

pub fn find_hypr_socket() -> Option<PathBuf> {
    find_hypr_dir().map(|d| d.join(".socket.sock"))
}

fn lua_quote(s: &str) -> String {
    let mut out = String::with_capacity(s.len() + 2);
    out.push('"');
    for ch in s.chars() {
        match ch {
            '\\' => out.push_str("\\\\"),
            '"' => out.push_str("\\\""),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            c => out.push(c),
        }
    }
    out.push('"');
    out
}

fn parse_resize_delta(arg_str: &str, default_px: i32) -> i32 {
    let s = arg_str.trim();
    if s.is_empty() {
        return default_px;
    }
    if let Some(pct) = s.strip_suffix('%') {
        if let Ok(v) = pct.parse::<f64>() {
            let px = (v * 8.0).round() as i32;
            return if px == 0 { default_px } else { px };
        }
    }
    s.parse::<i32>().unwrap_or(default_px)
}

fn parse_hex_address(addr: &str) -> u64 {
    let trimmed = addr.trim();
    let hex = trimmed
        .strip_prefix("0x")
        .or_else(|| trimmed.strip_prefix("0X"))
        .unwrap_or(trimmed);
    u64::from_str_radix(hex, 16).unwrap_or(0)
}

fn command_exists(bin: &str) -> bool {
    find_in_path(bin).is_some()
}

pub fn spawn_detached_sh(cmd: &str) -> Result<(), String> {
    let mut c = Command::new("sh");
    c.args(["-c", cmd])
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null());
    if std::env::var_os("WAYLAND_DISPLAY").is_none() {
        if let Some(disp) = detect_wayland_display() {
            c.env("WAYLAND_DISPLAY", disp);
        }
    }
    c.spawn()
        .map(|_| ())
        .map_err(|e| format!("spawn sh failed: {e}"))
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum HyprOverviewKind {
    Global(String),
    HyprExpo,
    SpecialWorkspace,
}

pub struct HyprClient {
    lua_mode: AtomicU8,
    last_socket: Mutex<Option<PathBuf>>,
    socket_override: Option<PathBuf>,
}

impl HyprClient {
    pub fn new() -> Self {
        Self {
            lua_mode: AtomicU8::new(MODE_UNKNOWN),
            last_socket: Mutex::new(None),
            socket_override: None,
        }
    }

    pub fn with_socket_path(path: PathBuf) -> Self {
        Self {
            lua_mode: AtomicU8::new(MODE_UNKNOWN),
            last_socket: Mutex::new(None),
            socket_override: Some(path),
        }
    }

    fn resolve_socket(&self) -> Option<PathBuf> {
        let resolved = if let Some(ref p) = self.socket_override {
            Some(p.clone())
        } else {
            find_hypr_socket()
        };
        if let Ok(mut last) = self.last_socket.lock() {
            if *last != resolved {
                *last = resolved.clone();
                self.lua_mode.store(MODE_UNKNOWN, Ordering::Relaxed);
            }
        }
        resolved
    }

    pub fn is_available(&self) -> bool {
        self.resolve_socket().is_some()
    }

    pub fn send_raw(&self, req: &str) -> Result<String, String> {
        let sock_path = self
            .resolve_socket()
            .ok_or_else(|| "Hyprland socket not found".to_string())?;
        let mut stream = UnixStream::connect(&sock_path).map_err(|e| {
            self.lua_mode.store(MODE_UNKNOWN, Ordering::Relaxed);
            format!("hypr connect: {e}")
        })?;
        let _ = stream.set_read_timeout(Some(Duration::from_millis(1200)));
        let _ = stream.set_write_timeout(Some(Duration::from_millis(1200)));
        stream.write_all(req.as_bytes()).map_err(|e| {
            self.lua_mode.store(MODE_UNKNOWN, Ordering::Relaxed);
            format!("hypr write: {e}")
        })?;
        let _ = stream.shutdown(Shutdown::Write);
        let mut resp = String::new();
        stream.read_to_string(&mut resp).map_err(|e| {
            self.lua_mode.store(MODE_UNKNOWN, Ordering::Relaxed);
            format!("hypr read: {e}")
        })?;
        Ok(resp)
    }

    pub fn query_json(&self, endpoint: &str) -> Result<Value, String> {
        let raw = self.send_raw(&format!("j/{endpoint}"))?;
        serde_json::from_str(&raw).map_err(|e| format!("hypr json {endpoint}: {e}"))
    }

    pub fn is_lua_mode(&self) -> bool {
        match self.lua_mode.load(Ordering::Relaxed) {
            MODE_LUA => return true,
            MODE_LEGACY => return false,
            _ => {}
        }
        if let Ok(resp) = self.send_raw("eval return 1") {
            let lower = resp.to_ascii_lowercase();
            let is_legacy = lower.contains("only supported with the lua config manager")
                || lower.contains("unknown request");
            let mode = if is_legacy { MODE_LEGACY } else { MODE_LUA };
            self.lua_mode.store(mode, Ordering::Relaxed);
            return mode == MODE_LUA;
        }
        false
    }

    pub(crate) fn send_checked(&self, cmd: &str) -> Result<(), String> {
        let resp = self.send_raw(cmd)?;
        let trimmed = resp.trim();
        if trimmed.is_empty() || trimmed == "ok" {
            return Ok(());
        }
        let lower = trimmed.to_ascii_lowercase();
        if lower.contains("error")
            || lower.contains("invalid")
            || lower.contains("unknown")
            || lower.contains("failed")
        {
            return Err(format!("hyprland rejected `{cmd}`: {trimmed}"));
        }
        Ok(())
    }

    pub fn detect_overview_kind(&self) -> HyprOverviewKind {
        if let Ok(Value::Array(items)) = self.query_json("globalshortcuts") {
            for target in ["ryoku:overview", "caelestia:showall"] {
                if items.iter().any(|it| {
                    it.get("name")
                        .and_then(|v| v.as_str())
                        .map(|s| s == target)
                        .unwrap_or(false)
                }) {
                    return HyprOverviewKind::Global(target.to_string());
                }
            }
        }
        if let Ok(Value::Array(binds)) = self.query_json("binds") {
            for b in &binds {
                let disp = b.get("dispatcher").and_then(|v| v.as_str()).unwrap_or("");
                let arg = b.get("arg").and_then(|v| v.as_str()).unwrap_or("");
                if disp == "global" && (arg == "ryoku:overview" || arg == "caelestia:showall") {
                    return HyprOverviewKind::Global(arg.to_string());
                }
                if disp.contains("hyprexpo") || arg.contains("hyprexpo") {
                    return HyprOverviewKind::HyprExpo;
                }
            }
        }
        HyprOverviewKind::SpecialWorkspace
    }

    pub fn spawn_sh(&self, cmd: &str) -> Result<(), String> {
        if self.is_available() {
            let req = if self.is_lua_mode() {
                format!("dispatch hl.dsp.exec_cmd({})", lua_quote(cmd))
            } else {
                format!("dispatch exec {cmd}")
            };
            if self.send_checked(&req).is_ok() {
                return Ok(());
            }
        }
        spawn_detached_sh(cmd)
    }

    pub fn dispatch_raw(&self, dispatcher: &str, arg: Option<&str>) -> Result<(), String> {
        let a = arg.unwrap_or("").trim();
        let req = if a.is_empty() {
            format!("dispatch {dispatcher}")
        } else {
            format!("dispatch {dispatcher} {a}")
        };
        self.send_checked(&req)
    }

    pub fn rotate_focused_output(&self, spec: &str) -> Result<(), String> {
        let monitors = self.query_json("monitors")?;
        let arr = monitors
            .as_array()
            .ok_or_else(|| "hypr monitors not array".to_string())?;
        let mon = arr
            .iter()
            .find(|m| m.get("focused").and_then(|v| v.as_bool()) == Some(true))
            .or_else(|| {
                arr.iter()
                    .find(|m| m.get("disabled").and_then(|v| v.as_bool()) != Some(true))
            })
            .ok_or_else(|| "no active monitor".to_string())?;

        let current = mon.get("transform").and_then(|v| v.as_i64()).unwrap_or(0);
        self.configure_output(mon, None, next_hypr_transform(current, spec)?)
    }

    pub(crate) fn configure_output(
        &self,
        mon: &Value,
        target: Option<f64>,
        next: i64,
    ) -> Result<(), String> {
        let name = mon
            .get("name")
            .and_then(|v| v.as_str())
            .ok_or_else(|| "monitor missing name".to_string())?;
        let width = mon.get("width").and_then(|v| v.as_i64()).unwrap_or(1920);
        let height = mon.get("height").and_then(|v| v.as_i64()).unwrap_or(1080);
        let rr = mon
            .get("refreshRate")
            .and_then(|v| v.as_f64())
            .unwrap_or(60.0);
        let x = mon.get("x").and_then(|v| v.as_i64()).unwrap_or(0);
        let y = mon.get("y").and_then(|v| v.as_i64()).unwrap_or(0);
        let scale = target
            .or_else(|| mon.get("scale").and_then(|v| v.as_f64()))
            .unwrap_or(1.0);
        if self.is_lua_mode() {
            let code = format!(
                "eval hl.monitor({{ output = {}, mode = \"{}x{}@{:.2}\", position = \"{}x{}\", scale = {}, transform = {} }})",
                lua_quote(name),
                width,
                height,
                rr,
                x,
                y,
                scale,
                next
            );
            self.send_checked(&code)
        } else {
            let kw = format!(
                "keyword monitor {name},{width}x{height}@{rr:.2},{x}x{y},{scale},transform,{next}"
            );
            self.send_checked(&kw)
        }
    }

    pub fn focused_output_center_norm(&self) -> (i32, i32) {
        let Ok(monitors) = self.query_json("monitors") else {
            return (32767, 32767);
        };
        parse_monitors_center_norm(&monitors)
    }

    pub fn execute_id(&self, id: NiriActionId, arg_i32: i32, arg_str: &str) -> Result<(), String> {
        match id {
            NiriActionId::OutputTransform => return self.rotate_focused_output(arg_str),
            NiriActionId::SpawnSh => return self.spawn_sh(arg_str),
            NiriActionId::LoadConfigFile => return self.send_checked("reload"),
            NiriActionId::SwitchLayoutNext => {
                return self.send_checked("switchxkblayout current next");
            }
            NiriActionId::SwitchLayoutPrev => {
                return self.send_checked("switchxkblayout current prev");
            }
            NiriActionId::Screenshot => return self.run_screenshot("region"),
            NiriActionId::ScreenshotScreen => return self.run_screenshot("monitor"),
            NiriActionId::ScreenshotWindow => return self.run_screenshot("window"),
            NiriActionId::ToggleOverview
            | NiriActionId::OpenOverview
            | NiriActionId::CloseOverview => {
                let kind = self.detect_overview_kind();
                let lua = self.is_lua_mode();
                let cmd = format_overview_command(&kind, lua);
                return self.send_checked(&cmd);
            }
            _ => {}
        }

        let lua = self.is_lua_mode();
        let cmd = if lua {
            format_lua_action(id, arg_i32, arg_str)?
        } else {
            format_legacy_action(id, arg_i32, arg_str)?
        };
        self.send_checked(&cmd)
    }

    pub fn execute_named(&self, name: &str, arg: Option<&str>) -> Result<(), String> {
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
            "toggle-special-workspace" => NiriActionId::ToggleSpecialWorkspace,
            "move-to-special-workspace" => NiriActionId::MoveToSpecialWorkspace,
            "pin-window" => NiriActionId::PinWindow,
            "cycle-next-window" => NiriActionId::CycleNextWindow,
            "cycle-prev-window" => NiriActionId::CyclePrevWindow,
            "toggle-split" => NiriActionId::ToggleSplit,
            other => return Err(format!("unknown wm action: {other}")),
        };
        let arg_i32 = arg_str.parse::<i32>().unwrap_or(0);
        self.execute_id(id, arg_i32, arg_str)
    }

    fn run_screenshot(&self, mode: &str) -> Result<(), String> {
        if command_exists("ryoku-cmd-ryoshot") {
            let cmd = match mode {
                "monitor" => "RYOSHOT_MODE=monitor ryoku-cmd-ryoshot",
                "window" => "RYOSHOT_MODE=window ryoku-cmd-ryoshot",
                _ => "ryoku-cmd-ryoshot",
            };
            return self.spawn_sh(cmd);
        }
        if command_exists("caelestia") {
            let cmd = match mode {
                "monitor" => "caelestia screenshot",
                _ => "caelestia screenshot -r",
            };
            return self.spawn_sh(cmd);
        }
        if command_exists("hyprshot") {
            let m = match mode {
                "monitor" => "output",
                "window" => "window",
                _ => "region",
            };
            return self.spawn_sh(&format!("hyprshot -m {m}"));
        }
        if command_exists("grimblast") {
            let m = match mode {
                "monitor" => "output",
                "window" => "active",
                _ => "area",
            };
            return self.spawn_sh(&format!("grimblast copy {m}"));
        }
        if command_exists("grim") {
            return self.spawn_sh("grim - | wl-copy");
        }
        Err(
            "no screenshot tool found (ryoku-cmd-ryoshot, caelestia, hyprshot, grimblast, or grim)"
                .into(),
        )
    }

    pub fn query_snapshot(
        &self,
        macros: &[MacroDef],
        urgent_addrs: &HashSet<u64>,
        overview_open: bool,
    ) -> Result<NiriSnapshot, String> {
        let monitors = self.query_json("monitors")?;
        let workspaces = self.query_json("workspaces")?;
        let active_ws = self.query_json("activeworkspace").unwrap_or(Value::Null);
        let active_win = self.query_json("activewindow").unwrap_or(Value::Null);
        Ok(build_snapshot_from_values(
            &monitors,
            &workspaces,
            &active_ws,
            &active_win,
            urgent_addrs,
            overview_open,
            macros,
        ))
    }
}

pub fn next_hypr_transform(current: i64, spec: &str) -> Result<i64, String> {
    let next = match spec.trim().to_ascii_lowercase().as_str() {
        "" | "cycle" | "cw" => match current {
            0 => 1,
            1 => 2,
            2 => 3,
            3 => 0,
            4 => 5,
            5 => 6,
            6 => 7,
            7 => 4,
            _ => 0,
        },
        "ccw" => match current {
            0 => 3,
            3 => 2,
            2 => 1,
            1 => 0,
            4 => 7,
            7 => 6,
            6 => 5,
            5 => 4,
            _ => 0,
        },
        "normal" | "0" => 0,
        "90" | "1" => 1,
        "180" | "2" => 2,
        "270" | "3" => 3,
        other => return Err(format!("unknown transform: {other}")),
    };
    Ok(next)
}

pub fn format_overview_command(kind: &HyprOverviewKind, lua: bool) -> String {
    match (kind, lua) {
        (HyprOverviewKind::Global(name), true) => {
            format!("dispatch hl.dsp.global({})", lua_quote(name))
        }
        (HyprOverviewKind::Global(name), false) => format!("dispatch global {name}"),
        (HyprOverviewKind::HyprExpo, true) => "dispatch hyprexpo:expo toggle".into(),
        (HyprOverviewKind::HyprExpo, false) => "dispatch hyprexpo:expo toggle".into(),
        (HyprOverviewKind::SpecialWorkspace, true) => {
            "dispatch hl.dsp.workspace.toggle_special(\"scratch\")".into()
        }
        (HyprOverviewKind::SpecialWorkspace, false) => {
            "dispatch togglespecialworkspace scratch".into()
        }
    }
}

pub fn format_lua_action(id: NiriActionId, arg_i32: i32, arg_str: &str) -> Result<String, String> {
    let cmd = match id {
        NiriActionId::FocusColumnLeft | NiriActionId::FocusColumnOrMonitorLeft => {
            "dispatch hl.dsp.focus({ direction = \"left\" })".into()
        }
        NiriActionId::FocusColumnRight | NiriActionId::FocusColumnOrMonitorRight => {
            "dispatch hl.dsp.focus({ direction = \"right\" })".into()
        }
        NiriActionId::FocusWindowUp | NiriActionId::FocusWindowOrMonitorUp => {
            "dispatch hl.dsp.focus({ direction = \"up\" })".into()
        }
        NiriActionId::FocusWindowDown | NiriActionId::FocusWindowOrMonitorDown => {
            "dispatch hl.dsp.focus({ direction = \"down\" })".into()
        }
        NiriActionId::FocusColumnFirst | NiriActionId::CyclePrevWindow => {
            "dispatch hl.dsp.window.cycle_next({ next = false })".into()
        }
        NiriActionId::FocusColumnLast | NiriActionId::CycleNextWindow => {
            "dispatch hl.dsp.window.cycle_next({ next = true })".into()
        }
        NiriActionId::FocusWindowPrevious => "dispatch hl.dsp.focus({ last = true })".into(),
        NiriActionId::FocusWindowById => {
            format!("dispatch hl.dsp.focus({{ window = \"address:0x{arg_i32:x}\" }})")
        }

        NiriActionId::MoveColumnLeft | NiriActionId::MoveColumnToFirst => {
            "dispatch hl.dsp.window.move({ direction = \"left\" })".into()
        }
        NiriActionId::MoveColumnRight | NiriActionId::MoveColumnToLast => {
            "dispatch hl.dsp.window.move({ direction = \"right\" })".into()
        }
        NiriActionId::MoveWindowUp => "dispatch hl.dsp.window.move({ direction = \"up\" })".into(),
        NiriActionId::MoveWindowDown => {
            "dispatch hl.dsp.window.move({ direction = \"down\" })".into()
        }
        NiriActionId::ConsumeOrExpelWindowLeft | NiriActionId::ConsumeWindowIntoColumn => {
            "dispatch hl.dsp.window.move({ direction = \"left\", group_aware = true })".into()
        }
        NiriActionId::ConsumeOrExpelWindowRight | NiriActionId::ExpelWindowFromColumn => {
            "dispatch hl.dsp.window.move({ direction = \"right\", group_aware = true })".into()
        }
        NiriActionId::SwapWindowLeft => {
            "dispatch hl.dsp.window.swap({ direction = \"left\" })".into()
        }
        NiriActionId::SwapWindowRight => {
            "dispatch hl.dsp.window.swap({ direction = \"right\" })".into()
        }
        NiriActionId::ToggleColumnTabbedDisplay => "dispatch hl.dsp.group.toggle()".into(),
        NiriActionId::CenterColumn
        | NiriActionId::CenterWindow
        | NiriActionId::CenterVisibleColumns => "dispatch hl.dsp.window.center()".into(),

        NiriActionId::SwitchPresetColumnWidth
        | NiriActionId::SwitchPresetColumnWidthBack
        | NiriActionId::SwitchPresetWindowHeight
        | NiriActionId::SwitchPresetWindowHeightBack
        | NiriActionId::ToggleSplit => "dispatch hl.dsp.layout(\"togglesplit\")".into(),
        NiriActionId::MaximizeColumn | NiriActionId::MaximizeWindowToEdges => {
            "dispatch hl.dsp.window.fullscreen({ mode = \"maximized\" })".into()
        }
        NiriActionId::FullscreenWindow | NiriActionId::ToggleWindowedFullscreen => {
            "dispatch hl.dsp.window.fullscreen()".into()
        }
        NiriActionId::ToggleWindowFloating | NiriActionId::SwitchFocusBetweenFloatingAndTiling => {
            "dispatch hl.dsp.window.float({ action = \"toggle\" })".into()
        }
        NiriActionId::CloseWindow => "dispatch hl.dsp.window.close()".into(),
        NiriActionId::SetColumnWidth | NiriActionId::ExpandColumnToAvailableWidth => {
            let dx = if id == NiriActionId::ExpandColumnToAvailableWidth {
                120
            } else {
                parse_resize_delta(arg_str, 80)
            };
            format!("dispatch hl.dsp.window.resize({{ x = {dx}, y = 0, relative = true }})")
        }
        NiriActionId::SetWindowHeight | NiriActionId::ResetWindowHeight => {
            let dy = if id == NiriActionId::ResetWindowHeight {
                0
            } else {
                parse_resize_delta(arg_str, 80)
            };
            format!("dispatch hl.dsp.window.resize({{ x = 0, y = {dy}, relative = true }})")
        }

        NiriActionId::FocusWorkspaceUp => "dispatch hl.dsp.focus({ workspace = \"r-1\" })".into(),
        NiriActionId::FocusWorkspaceDown => "dispatch hl.dsp.focus({ workspace = \"r+1\" })".into(),
        NiriActionId::FocusWorkspacePrevious => {
            "dispatch hl.dsp.focus({ workspace = \"previous\" })".into()
        }
        NiriActionId::FocusWorkspaceIndex => {
            let idx = arg_i32.clamp(1, 255);
            format!("dispatch hl.dsp.focus({{ workspace = {idx} }})")
        }
        NiriActionId::FocusWorkspaceName => {
            let target = format!("name:{}", arg_str.trim());
            format!(
                "dispatch hl.dsp.focus({{ workspace = {} }})",
                lua_quote(&target)
            )
        }
        NiriActionId::MoveWindowToWorkspaceUp | NiriActionId::MoveColumnToWorkspaceUp => {
            "dispatch hl.dsp.window.move({ workspace = \"r-1\" })".into()
        }
        NiriActionId::MoveWindowToWorkspaceDown | NiriActionId::MoveColumnToWorkspaceDown => {
            "dispatch hl.dsp.window.move({ workspace = \"r+1\" })".into()
        }
        NiriActionId::MoveWindowToWorkspaceIndex | NiriActionId::MoveColumnToWorkspaceIndex => {
            let idx = arg_i32.clamp(1, 255);
            format!("dispatch hl.dsp.window.move({{ workspace = {idx} }})")
        }

        NiriActionId::FocusMonitorLeft => "dispatch hl.dsp.focus({ monitor = \"l\" })".into(),
        NiriActionId::FocusMonitorRight => "dispatch hl.dsp.focus({ monitor = \"r\" })".into(),
        NiriActionId::FocusMonitorNext => "dispatch hl.dsp.focus({ monitor = \"+1\" })".into(),
        NiriActionId::FocusMonitorPrevious => "dispatch hl.dsp.focus({ monitor = \"-1\" })".into(),
        NiriActionId::MoveColumnToMonitorLeft => {
            "dispatch hl.dsp.window.move({ monitor = \"l\" })".into()
        }
        NiriActionId::MoveColumnToMonitorRight => {
            "dispatch hl.dsp.window.move({ monitor = \"r\" })".into()
        }
        NiriActionId::MoveColumnToMonitorNext => {
            "dispatch hl.dsp.window.move({ monitor = \"+1\" })".into()
        }
        NiriActionId::MoveColumnToMonitorPrevious => {
            "dispatch hl.dsp.window.move({ monitor = \"-1\" })".into()
        }

        NiriActionId::PowerOffMonitors => "dispatch hl.dsp.dpms({ action = \"off\" })".into(),
        NiriActionId::PowerOnMonitors => "dispatch hl.dsp.dpms({ action = \"on\" })".into(),
        NiriActionId::ShowHotkeyOverlay => "dispatch hl.dsp.global(\"ryoku:ask\")".into(),

        NiriActionId::ToggleSpecialWorkspace => {
            let name = if arg_str.trim().is_empty() {
                "scratch"
            } else {
                arg_str.trim()
            };
            format!(
                "dispatch hl.dsp.workspace.toggle_special({})",
                lua_quote(name)
            )
        }
        NiriActionId::MoveToSpecialWorkspace => {
            let name = if arg_str.trim().is_empty() {
                "scratch"
            } else {
                arg_str.trim()
            };
            let target = format!("special:{name}");
            format!(
                "dispatch hl.dsp.window.move({{ workspace = {} }})",
                lua_quote(&target)
            )
        }
        NiriActionId::PinWindow => "dispatch hl.dsp.window.pin()".into(),

        other => return Err(format!("unhandled hypr lua action: {other:?}")),
    };
    Ok(cmd)
}

pub fn format_legacy_action(
    id: NiriActionId,
    arg_i32: i32,
    arg_str: &str,
) -> Result<String, String> {
    let cmd = match id {
        NiriActionId::FocusColumnLeft | NiriActionId::FocusColumnOrMonitorLeft => {
            "dispatch movefocus l".into()
        }
        NiriActionId::FocusColumnRight | NiriActionId::FocusColumnOrMonitorRight => {
            "dispatch movefocus r".into()
        }
        NiriActionId::FocusWindowUp | NiriActionId::FocusWindowOrMonitorUp => {
            "dispatch movefocus u".into()
        }
        NiriActionId::FocusWindowDown | NiriActionId::FocusWindowOrMonitorDown => {
            "dispatch movefocus d".into()
        }
        NiriActionId::FocusColumnFirst | NiriActionId::CyclePrevWindow => {
            "dispatch cyclenext prev".into()
        }
        NiriActionId::FocusColumnLast | NiriActionId::CycleNextWindow => {
            "dispatch cyclenext".into()
        }
        NiriActionId::FocusWindowPrevious => "dispatch focuscurrentorlast".into(),
        NiriActionId::FocusWindowById => {
            format!("dispatch focuswindow address:0x{arg_i32:x}")
        }

        NiriActionId::MoveColumnLeft | NiriActionId::MoveColumnToFirst => {
            "dispatch movewindow l".into()
        }
        NiriActionId::MoveColumnRight | NiriActionId::MoveColumnToLast => {
            "dispatch movewindow r".into()
        }
        NiriActionId::MoveWindowUp => "dispatch movewindow u".into(),
        NiriActionId::MoveWindowDown => "dispatch movewindow d".into(),
        NiriActionId::ConsumeOrExpelWindowLeft | NiriActionId::ConsumeWindowIntoColumn => {
            "dispatch movewindoworgroup l".into()
        }
        NiriActionId::ConsumeOrExpelWindowRight | NiriActionId::ExpelWindowFromColumn => {
            "dispatch movewindoworgroup r".into()
        }
        NiriActionId::SwapWindowLeft => "dispatch swapwindow l".into(),
        NiriActionId::SwapWindowRight => "dispatch swapwindow r".into(),
        NiriActionId::ToggleColumnTabbedDisplay => "dispatch togglegroup".into(),
        NiriActionId::CenterColumn
        | NiriActionId::CenterWindow
        | NiriActionId::CenterVisibleColumns => "dispatch centerwindow".into(),

        NiriActionId::SwitchPresetColumnWidth
        | NiriActionId::SwitchPresetColumnWidthBack
        | NiriActionId::SwitchPresetWindowHeight
        | NiriActionId::SwitchPresetWindowHeightBack
        | NiriActionId::ToggleSplit => "dispatch togglesplit".into(),
        NiriActionId::MaximizeColumn | NiriActionId::MaximizeWindowToEdges => {
            "dispatch fullscreen 1".into()
        }
        NiriActionId::FullscreenWindow | NiriActionId::ToggleWindowedFullscreen => {
            "dispatch fullscreen 0".into()
        }
        NiriActionId::ToggleWindowFloating | NiriActionId::SwitchFocusBetweenFloatingAndTiling => {
            "dispatch togglefloating".into()
        }
        NiriActionId::CloseWindow => "dispatch killactive".into(),
        NiriActionId::SetColumnWidth | NiriActionId::ExpandColumnToAvailableWidth => {
            let dx = if id == NiriActionId::ExpandColumnToAvailableWidth {
                120
            } else {
                parse_resize_delta(arg_str, 80)
            };
            format!("dispatch resizeactive {dx} 0")
        }
        NiriActionId::SetWindowHeight | NiriActionId::ResetWindowHeight => {
            let dy = if id == NiriActionId::ResetWindowHeight {
                0
            } else {
                parse_resize_delta(arg_str, 80)
            };
            format!("dispatch resizeactive 0 {dy}")
        }

        NiriActionId::FocusWorkspaceUp => "dispatch workspace r-1".into(),
        NiriActionId::FocusWorkspaceDown => "dispatch workspace r+1".into(),
        NiriActionId::FocusWorkspacePrevious => "dispatch workspace previous".into(),
        NiriActionId::FocusWorkspaceIndex => {
            let idx = arg_i32.clamp(1, 255);
            format!("dispatch workspace {idx}")
        }
        NiriActionId::FocusWorkspaceName => {
            format!("dispatch workspace name:{}", arg_str.trim())
        }
        NiriActionId::MoveWindowToWorkspaceUp | NiriActionId::MoveColumnToWorkspaceUp => {
            "dispatch movetoworkspace r-1".into()
        }
        NiriActionId::MoveWindowToWorkspaceDown | NiriActionId::MoveColumnToWorkspaceDown => {
            "dispatch movetoworkspace r+1".into()
        }
        NiriActionId::MoveWindowToWorkspaceIndex | NiriActionId::MoveColumnToWorkspaceIndex => {
            let idx = arg_i32.clamp(1, 255);
            format!("dispatch movetoworkspace {idx}")
        }

        NiriActionId::FocusMonitorLeft => "dispatch focusmonitor l".into(),
        NiriActionId::FocusMonitorRight => "dispatch focusmonitor r".into(),
        NiriActionId::FocusMonitorNext => "dispatch focusmonitor +1".into(),
        NiriActionId::FocusMonitorPrevious => "dispatch focusmonitor -1".into(),
        NiriActionId::MoveColumnToMonitorLeft => "dispatch movewindow mon:l".into(),
        NiriActionId::MoveColumnToMonitorRight => "dispatch movewindow mon:r".into(),
        NiriActionId::MoveColumnToMonitorNext => "dispatch movewindow mon:+1".into(),
        NiriActionId::MoveColumnToMonitorPrevious => "dispatch movewindow mon:-1".into(),

        NiriActionId::PowerOffMonitors => "dispatch dpms off".into(),
        NiriActionId::PowerOnMonitors => "dispatch dpms on".into(),
        NiriActionId::ShowHotkeyOverlay => "dispatch global ryoku:ask".into(),

        NiriActionId::ToggleSpecialWorkspace => {
            let name = if arg_str.trim().is_empty() {
                "scratch"
            } else {
                arg_str.trim()
            };
            format!("dispatch togglespecialworkspace {name}")
        }
        NiriActionId::MoveToSpecialWorkspace => {
            let name = if arg_str.trim().is_empty() {
                "scratch"
            } else {
                arg_str.trim()
            };
            format!("dispatch movetoworkspace special:{name}")
        }
        NiriActionId::PinWindow => "dispatch pin".into(),

        other => return Err(format!("unhandled hypr legacy action: {other:?}")),
    };
    Ok(cmd)
}

pub fn parse_monitors_center_norm(monitors: &Value) -> (i32, i32) {
    let Some(arr) = monitors.as_array() else {
        return (32767, 32767);
    };
    let mut min_x = i32::MAX;
    let mut min_y = i32::MAX;
    let mut max_x = i32::MIN;
    let mut max_y = i32::MIN;
    let mut target_center: Option<(i32, i32)> = None;

    for m in arr {
        if m.get("disabled").and_then(|v| v.as_bool()) == Some(true) {
            continue;
        }
        let x = m.get("x").and_then(|v| v.as_i64()).unwrap_or(0) as i32;
        let y = m.get("y").and_then(|v| v.as_i64()).unwrap_or(0) as i32;
        let raw_w = m.get("width").and_then(|v| v.as_i64()).unwrap_or(0) as f64;
        let raw_h = m.get("height").and_then(|v| v.as_i64()).unwrap_or(0) as f64;
        let scale = m
            .get("scale")
            .and_then(|v| v.as_f64())
            .filter(|&s| s > 0.05)
            .unwrap_or(1.0);
        let transform = m.get("transform").and_then(|v| v.as_i64()).unwrap_or(0);
        let (pw, ph) = if transform % 2 == 1 {
            (raw_h, raw_w)
        } else {
            (raw_w, raw_h)
        };
        let lw = (pw / scale).round() as i32;
        let lh = (ph / scale).round() as i32;
        if lw <= 0 || lh <= 0 {
            continue;
        }
        min_x = min_x.min(x);
        min_y = min_y.min(y);
        max_x = max_x.max(x + lw);
        max_y = max_y.max(y + lh);
        let focused = m.get("focused").and_then(|v| v.as_bool()) == Some(true);
        if focused || target_center.is_none() {
            target_center = Some((x + lw / 2, y + lh / 2));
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

pub fn build_snapshot_from_values(
    monitors: &Value,
    workspaces: &Value,
    active_ws: &Value,
    active_win: &Value,
    urgent_addrs: &HashSet<u64>,
    overview_open: bool,
    macros: &[MacroDef],
) -> NiriSnapshot {
    let focused_ws_id = active_ws.get("id").and_then(|v| v.as_i64()).unwrap_or(0);
    let mut active_ws_ids: HashSet<i64> = HashSet::new();
    if let Some(arr) = monitors.as_array() {
        for m in arr {
            if let Some(id) = m
                .get("activeWorkspace")
                .and_then(|aw| aw.get("id"))
                .and_then(|v| v.as_i64())
            {
                active_ws_ids.insert(id);
            }
        }
    }

    let urgent_ws_id = active_win
        .get("address")
        .and_then(|v| v.as_str())
        .map(parse_hex_address)
        .filter(|id| *id != 0 && urgent_addrs.contains(id))
        .and_then(|_| {
            active_win
                .get("workspace")
                .and_then(|w| w.get("id"))
                .and_then(|v| v.as_i64())
        });

    let mut ws_list: Vec<(i64, WorkspaceInfo)> = Vec::new();
    if let Some(arr) = workspaces.as_array() {
        for w in arr {
            let raw_id = w.get("id").and_then(|v| v.as_i64()).unwrap_or(0);
            let raw_name = w.get("name").and_then(|v| v.as_str()).unwrap_or("");
            if raw_id == 0 || raw_name.starts_with("special:") {
                continue;
            }
            let name = if raw_name.is_empty() || raw_name == raw_id.to_string() {
                None
            } else {
                Some(raw_name.to_string())
            };
            let output = w
                .get("monitor")
                .and_then(|v| v.as_str())
                .map(|s| s.to_string());
            let idx = if raw_id > 0 {
                raw_id.clamp(1, 255) as u8
            } else {
                0
            };
            ws_list.push((
                raw_id,
                WorkspaceInfo {
                    id: raw_id as u64,
                    idx,
                    name,
                    output,
                    is_active: active_ws_ids.contains(&raw_id) || raw_id == focused_ws_id,
                    is_focused: raw_id == focused_ws_id,
                    is_urgent: urgent_ws_id == Some(raw_id),
                },
            ));
        }
    }
    ws_list.sort_by(|(id_a, wa), (id_b, wb)| {
        let a_named = *id_a < 0;
        let b_named = *id_b < 0;
        a_named.cmp(&b_named).then_with(|| {
            if a_named {
                wa.name.cmp(&wb.name)
            } else {
                id_a.cmp(id_b)
            }
        })
    });
    let workspaces_out: Vec<WorkspaceInfo> = ws_list.into_iter().map(|(_, w)| w).collect();

    let focused_window = active_win
        .get("address")
        .and_then(|v| v.as_str())
        .map(parse_hex_address)
        .filter(|&id| id != 0)
        .map(|id| FocusedWindowInfo {
            id,
            title: active_win
                .get("title")
                .and_then(|v| v.as_str())
                .map(|s| s.to_string()),
            app_id: active_win
                .get("class")
                .and_then(|v| v.as_str())
                .map(|s| s.to_string()),
            is_floating: active_win
                .get("floating")
                .and_then(|v| v.as_bool())
                .unwrap_or(false),
        });

    NiriSnapshot {
        niri_available: true,
        compositor: "hyprland".into(),
        overview_open,
        workspaces: workspaces_out,
        focused_window,
        macros: macros
            .iter()
            .map(|m| MacroSummary {
                name: m.name.clone(),
                label: m.label.clone(),
            })
            .collect(),
        capabilities: vec![
            "overview".into(),
            "special_workspace".into(),
            "pin".into(),
            "group".into(),
            "output_transform".into(),
            "dpms".into(),
            "screenshot".into(),
        ],
    }
}

pub fn run_hypr_event_loop(
    macros: &[MacroDef],
    latest_json: &Arc<Mutex<String>>,
    cached_center: &Arc<AtomicU64>,
    on_update: &Arc<dyn Fn(&str) + Send + Sync>,
) -> bool {
    let Some(dir) = find_hypr_dir() else {
        return false;
    };
    let sock2_path = dir.join(".socket2.sock");
    let Ok(stream) = UnixStream::connect(&sock2_path) else {
        return false;
    };

    let client = HyprClient::new();
    let mut urgent_addrs: HashSet<u64> = HashSet::new();
    let mut special_open = false;

    let push_snapshot = |urgent: &HashSet<u64>, ovw_open: bool, refresh_center: bool| {
        if refresh_center {
            let (nx, ny) = client.focused_output_center_norm();
            cached_center.store(pack_center_norm(nx, ny), Ordering::Relaxed);
        }
        if let Ok(snap) = client.query_snapshot(macros, urgent, ovw_open) {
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
    };

    push_snapshot(&urgent_addrs, special_open, true);

    let mut reader = BufReader::new(stream);
    let mut line = String::new();
    let mut last_refresh = Instant::now();
    loop {
        line.clear();
        match reader.read_line(&mut line) {
            Ok(0) | Err(_) => break,
            Ok(_) => {
                let trimmed = line.trim_end_matches(['\r', '\n']);
                let Some((ev, data)) = trimmed.split_once(">>") else {
                    continue;
                };
                if ev == "urgent" {
                    let addr = parse_hex_address(data);
                    if addr != 0 {
                        urgent_addrs.insert(addr);
                    }
                } else if ev == "activewindowv2" {
                    let addr = parse_hex_address(data);
                    urgent_addrs.remove(&addr);
                } else if ev == "activespecial" || ev == "activespecialv2" {
                    let ws_name = data.split(',').next().unwrap_or("").trim();
                    special_open = !ws_name.is_empty();
                }

                let refresh_center = matches!(
                    ev,
                    "focusedmon"
                        | "focusedmonv2"
                        | "monitoradded"
                        | "monitoraddedv2"
                        | "monitorremoved"
                        | "monitorremovedv2"
                        | "workspace"
                        | "workspacev2"
                );
                let relevant = refresh_center
                    || matches!(
                        ev,
                        "activewindow"
                            | "activewindowv2"
                            | "windowtitle"
                            | "windowtitlev2"
                            | "openwindow"
                            | "closewindow"
                            | "movewindow"
                            | "movewindowv2"
                            | "createworkspace"
                            | "createworkspacev2"
                            | "destroyworkspace"
                            | "destroyworkspacev2"
                            | "moveworkspace"
                            | "moveworkspacev2"
                            | "fullscreen"
                            | "urgent"
                            | "activespecial"
                            | "activespecialv2"
                    );
                if relevant {
                    // Coalesce rapid multi-event bursts slightly only if needed, while keeping focus snappy
                    if ev == "windowtitle" && last_refresh.elapsed() < Duration::from_millis(25) {
                        continue;
                    }
                    last_refresh = Instant::now();
                    push_snapshot(&urgent_addrs, special_open, refresh_center);
                }
            }
        }
    }
    true
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn monitor_center_accounts_for_scale_and_rotation() {
        let monitors = serde_json::json!([
            {
                "id": 0,
                "name": "DP-1",
                "width": 2560,
                "height": 1440,
                "x": 0,
                "y": 0,
                "scale": 1.0,
                "transform": 0,
                "focused": false,
                "disabled": false
            },
            {
                "id": 1,
                "name": "HDMI-A-1",
                "width": 2160,
                "height": 3840,
                "x": 2560,
                "y": 0,
                "scale": 2.0,
                "transform": 1,
                "focused": true,
                "disabled": false
            }
        ]);
        // HDMI-A-1 rotated 90deg (transform=1) & scale=2.0 -> logical 1920x1080 at x=2560..4480
        // Total width = 4480, focused center x = 2560 + 960 = 3520 -> 3520/4480 * 65535 = 51491
        // Total height = 1440, focused center y = 540 -> 540/1440 * 65535 = 24575
        let (nx, ny) = parse_monitors_center_norm(&monitors);
        assert!((nx - 51491).abs() <= 2, "nx={nx}");
        assert!((ny - 24575).abs() <= 2, "ny={ny}");
    }

    #[test]
    fn snapshot_maps_hyprland_workspaces_and_terminal_class() {
        let monitors = serde_json::json!([
            { "name": "HDMI-A-1", "focused": true, "activeWorkspace": { "id": 2, "name": "2" } }
        ]);
        let workspaces = serde_json::json!([
            { "id": -98, "name": "special:scratch", "monitor": "HDMI-A-1" },
            { "id": -1337, "name": "web", "monitor": "HDMI-A-1" },
            { "id": 2, "name": "2", "monitor": "HDMI-A-1" },
            { "id": 1, "name": "1", "monitor": "HDMI-A-1" }
        ]);
        let active_ws = serde_json::json!({ "id": 2, "name": "2" });
        let active_win = serde_json::json!({
            "address": "0x55a1b2c3d4e0",
            "class": "kitty",
            "title": "nvim",
            "floating": false,
            "workspace": { "id": 2, "name": "2" }
        });
        let snap = build_snapshot_from_values(
            &monitors,
            &workspaces,
            &active_ws,
            &active_win,
            &HashSet::new(),
            false,
            &[],
        );
        assert!(snap.niri_available);
        assert_eq!(snap.compositor, "hyprland");
        assert_eq!(snap.workspaces.len(), 3);
        assert_eq!(snap.workspaces[0].idx, 1);
        assert!(!snap.workspaces[0].is_focused);
        assert_eq!(snap.workspaces[1].idx, 2);
        assert!(snap.workspaces[1].is_focused);
        assert_eq!(snap.workspaces[2].name.as_deref(), Some("web"));
        assert_eq!(snap.workspaces[2].idx, 0);
        let fw = snap.focused_window.unwrap();
        assert_eq!(fw.id, 0x55a1b2c3d4e0);
        assert_eq!(fw.app_id.as_deref(), Some("kitty"));
        assert_eq!(fw.title.as_deref(), Some("nvim"));
    }

    #[test]
    fn lua_and_legacy_action_formatting() {
        assert_eq!(
            format_lua_action(NiriActionId::FocusWorkspaceUp, 0, "").unwrap(),
            "dispatch hl.dsp.focus({ workspace = \"r-1\" })"
        );
        assert_eq!(
            format_legacy_action(NiriActionId::FocusWorkspaceUp, 0, "").unwrap(),
            "dispatch workspace r-1"
        );
        assert_eq!(
            format_lua_action(NiriActionId::ToggleSpecialWorkspace, 0, "music").unwrap(),
            "dispatch hl.dsp.workspace.toggle_special(\"music\")"
        );
        assert_eq!(
            format_lua_action(NiriActionId::PowerOffMonitors, 0, "").unwrap(),
            "dispatch hl.dsp.dpms({ action = \"off\" })"
        );
        assert_eq!(
            format_lua_action(NiriActionId::SetColumnWidth, 0, "+10%").unwrap(),
            "dispatch hl.dsp.window.resize({ x = 80, y = 0, relative = true })"
        );
        assert_eq!(next_hypr_transform(0, "cycle").unwrap(), 1);
        assert_eq!(next_hypr_transform(3, "cycle").unwrap(), 0);
        assert_eq!(next_hypr_transform(0, "ccw").unwrap(), 3);
    }

    #[test]
    fn mock_hypr_socket_lua_and_legacy_roundtrip() {
        use std::os::unix::net::UnixListener;

        let dir = std::env::temp_dir().join(format!("cev-hypr-test-{}", std::process::id()));
        let _ = std::fs::create_dir_all(&dir);
        let sock_path = dir.join(".socket.sock");
        let _ = std::fs::remove_file(&sock_path);

        let listener = UnixListener::bind(&sock_path).unwrap();
        let recorded = Arc::new(Mutex::new(Vec::<String>::new()));
        let rec_srv = recorded.clone();

        let handle = std::thread::spawn(move || {
            for stream in listener.incoming().take(6).flatten() {
                let mut s = stream;
                let mut req = String::new();
                let _ = s.read_to_string(&mut req);
                rec_srv.lock().unwrap().push(req.clone());
                let reply = if req == "eval return 1" {
                    "ok".to_string()
                } else if req == "j/monitors" {
                    serde_json::json!([{
                        "name": "HDMI-A-1",
                        "width": 2560,
                        "height": 1440,
                        "refreshRate": 144.0,
                        "x": 0,
                        "y": 0,
                        "scale": 1.0,
                        "transform": 0,
                        "focused": true,
                        "disabled": false,
                        "activeWorkspace": { "id": 1, "name": "1" }
                    }])
                    .to_string()
                } else if req == "j/globalshortcuts" {
                    serde_json::json!([{ "name": "ryoku:overview" }]).to_string()
                } else {
                    "ok".to_string()
                };
                let _ = s.write_all(reply.as_bytes());
            }
        });

        let client = HyprClient::with_socket_path(sock_path.clone());
        assert!(client.is_lua_mode());
        client
            .execute_id(NiriActionId::ToggleOverview, 0, "")
            .unwrap();
        client
            .execute_id(NiriActionId::OutputTransform, 0, "cycle")
            .unwrap();
        client
            .execute_id(NiriActionId::SpawnSh, 0, "kitty")
            .unwrap();

        let _ = handle.join();
        let _ = std::fs::remove_dir_all(&dir);

        let cmds = recorded.lock().unwrap();
        assert!(
            cmds.iter()
                .any(|c| c == "dispatch hl.dsp.global(\"ryoku:overview\")")
        );
        assert!(
            cmds.iter()
                .any(|c| c.contains("eval hl.monitor(") && c.contains("transform = 1"))
        );
        assert!(
            cmds.iter()
                .any(|c| c == "dispatch hl.dsp.exec_cmd(\"kitty\")")
        );
    }

    #[test]
    fn mock_hypr_socket_legacy_conf_mode() {
        use std::os::unix::net::UnixListener;

        let dir = std::env::temp_dir().join(format!("cev-hypr-legacy-{}", std::process::id()));
        let _ = std::fs::create_dir_all(&dir);
        let sock_path = dir.join(".socket.sock");
        let _ = std::fs::remove_file(&sock_path);

        let listener = UnixListener::bind(&sock_path).unwrap();
        let recorded = Arc::new(Mutex::new(Vec::<String>::new()));
        let rec_srv = recorded.clone();

        let handle = std::thread::spawn(move || {
            for stream in listener.incoming().take(4).flatten() {
                let mut s = stream;
                let mut req = String::new();
                let _ = s.read_to_string(&mut req);
                rec_srv.lock().unwrap().push(req.clone());
                let reply = if req == "eval return 1" {
                    "eval is only supported with the lua config manager".to_string()
                } else if req == "j/monitors" {
                    serde_json::json!([{
                        "name": "DP-1",
                        "width": 1920,
                        "height": 1080,
                        "refreshRate": 60.0,
                        "x": 0,
                        "y": 0,
                        "scale": 1.0,
                        "transform": 0,
                        "focused": true,
                        "disabled": false
                    }])
                    .to_string()
                } else {
                    "ok".to_string()
                };
                let _ = s.write_all(reply.as_bytes());
            }
        });

        let client = HyprClient::with_socket_path(sock_path.clone());
        assert!(!client.is_lua_mode());
        client
            .execute_id(NiriActionId::FocusWorkspaceDown, 0, "")
            .unwrap();
        client
            .execute_id(NiriActionId::OutputTransform, 0, "90")
            .unwrap();

        let _ = handle.join();
        let _ = std::fs::remove_dir_all(&dir);

        let cmds = recorded.lock().unwrap();
        assert!(cmds.iter().any(|c| c == "dispatch workspace r+1"));
        assert!(
            cmds.iter()
                .any(|c| c == "keyword monitor DP-1,1920x1080@60.00,0x0,1,transform,1")
        );
    }
}
