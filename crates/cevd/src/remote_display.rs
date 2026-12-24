//! Explicit, user-owned remote compositor. No login/lock bypass and no global environment import.
use std::os::unix::process::CommandExt;
use std::path::PathBuf;
use std::process::{Child, Command, Stdio};
use std::time::{Duration, Instant};

/// Validate a keysym token passed to wtype/xdotool without invoking a shell.
pub fn valid_key_token(key: &str) -> bool {
    if key.is_empty() || key.len() > 32 {
        return false;
    }
    if key.len() == 1 {
        let c = key.chars().next().unwrap();
        return c.is_ascii_alphanumeric()
            || matches!(c, ' ' | '-' | '_' | '=' | '[' | ']' | ';' | '\'' | ',' | '.' | '/' | '\\' | '`');
    }
    matches!(
        key,
        "Return"
            | "BackSpace"
            | "Tab"
            | "Escape"
            | "Up"
            | "Down"
            | "Left"
            | "Right"
            | "space"
            | "minus"
            | "equal"
            | "bracketleft"
            | "bracketright"
            | "semicolon"
            | "apostrophe"
            | "grave"
            | "comma"
            | "period"
            | "slash"
            | "backslash"
            | "Delete"
            | "Home"
            | "End"
            | "Prior"
            | "Next"
            | "Insert"
            | "F1"
            | "F2"
            | "F3"
            | "F4"
            | "F5"
            | "F6"
            | "F7"
            | "F8"
            | "F9"
            | "F10"
            | "F11"
            | "F12"
    )
}

#[derive(Clone, Debug, PartialEq)]
enum View {
    None,
    Remote,
    Existing(crate::existing_session::Physical),
}
pub struct RemoteDisplay {
    parent: Option<Child>,
    runtime: PathBuf,
    display: Option<String>,
    pointer: Option<crate::remote_pointer::Pointer>,
    pointer_display: Option<String>,
    nested_pid: Option<u32>,
    config_path: Option<PathBuf>,
    owner: Option<[u8; 32]>,
    existing_claim: bool,
    view: View,
    x11: Option<crate::x11_desktop::Desktop>,
    x11_video: Option<crate::x11_desktop::Capture>,
    video: Option<crate::video_capture::VideoCapture>,
}
impl RemoteDisplay {
    fn run_bounded(cmd: &mut Command, limit: Duration) -> Result<std::process::Output, String> {
        use std::io::Read;
        cmd.stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped());
        let mut child = cmd.spawn().map_err(|e| e.to_string())?;
        let stdout = child.stdout.take().ok_or("missing stdout")?;
        let stderr = child.stderr.take().ok_or("missing stderr")?;
        let out = std::thread::spawn(move || {
            let mut b = Vec::new();
            stdout.take(2_000_001).read_to_end(&mut b).map(|_| b)
        });
        let err = std::thread::spawn(move || {
            let mut b = Vec::new();
            stderr.take(8192).read_to_end(&mut b).map(|_| b)
        });
        let deadline = Instant::now() + limit;
        let status = loop {
            if let Some(s) = child.try_wait().map_err(|e| e.to_string())? {
                break s;
            }
            if Instant::now() > deadline {
                let _ = child.kill();
                let _ = child.wait();
                return Err("display operation timed out".into());
            }
            std::thread::sleep(Duration::from_millis(10));
        };
        Ok(std::process::Output {
            status,
            stdout: out
                .join()
                .map_err(|_| "stdout reader failed")?
                .map_err(|e| e.to_string())?,
            stderr: err
                .join()
                .map_err(|_| "stderr reader failed")?
                .map_err(|e| e.to_string())?,
        })
    }
    pub fn new() -> Self {
        Self {
            parent: None,
            runtime: std::env::var_os("XDG_RUNTIME_DIR")
                .map(PathBuf::from)
                .unwrap_or_else(|| {
                    PathBuf::from(format!("/run/user/{}", unsafe { libc::getuid() }))
                }),
            display: None,
            pointer: None,
            pointer_display: None,
            nested_pid: None,
            config_path: None,
            owner: None,
            existing_claim: false,
            view: View::None,
            x11: None,
            x11_video: None,
            video: None,
        }
    }
    pub fn owner(&self) -> Option<[u8; 32]> {
        self.owner
    }
    pub fn authorize_owner(&mut self, id: [u8; 32], claim: bool) -> Result<(), String> {
        match self.owner {
            Some(owner) if owner != id => Err("remote desktop belongs to another device".into()),
            None if claim => {
                self.owner = Some(id);
                self.existing_claim = false;
                Ok(())
            }
            Some(_) if claim => {
                self.existing_claim = false;
                Ok(())
            }
            None => Err("remote desktop not started".into()),
            _ => Ok(()),
        }
    }
    pub fn claim_existing(&mut self, id: [u8; 32]) -> Result<(), String> {
        match self.owner {
            Some(owner) if owner != id => Err("remote desktop belongs to another device".into()),
            Some(_) => Ok(()),
            None => {
                self.owner = Some(id);
                self.existing_claim = true;
                Ok(())
            }
        }
    }
    pub fn release_existing(&mut self) {
        if self.existing_claim {
            self.owner = None;
            self.existing_claim = false;
        }
    }
    #[cfg(test)]
    pub fn x11_display(&self) -> Option<String> {
        match &self.view {
            View::Existing(crate::existing_session::Physical::X11(display)) => Some(display.clone()),
            _ => None,
        }
    }
    pub fn end(&mut self) -> Result<(), String> {
        self.video = None;
        if let Some(mut child) = self.parent.take() {
            let group = -(child.id() as i32);
            unsafe {
                libc::kill(group, libc::SIGTERM);
            }
            let deadline = Instant::now() + Duration::from_secs(2);
            while child.try_wait().map_err(|e| e.to_string())?.is_none() {
                if Instant::now() > deadline {
                    unsafe {
                        libc::kill(group, libc::SIGKILL);
                    }
                    break;
                }
                std::thread::sleep(Duration::from_millis(20));
            }
            let _ = child.wait();
        }
        if let Some(config) = self.config_path.take() {
            let own_uid = unsafe { libc::getuid() };
            if let Ok(entries) = std::fs::read_dir("/proc") {
                for entry in entries.filter_map(Result::ok) {
                    let Ok(pid) = entry.file_name().to_string_lossy().parse::<i32>() else {
                        continue;
                    };
                    use std::os::unix::fs::MetadataExt;
                    if entry.metadata().map(|m| m.uid()).ok() != Some(own_uid) {
                        continue;
                    }
                    if let Ok(cmd) = std::fs::read(entry.path().join("cmdline")) {
                        let args: Vec<_> = cmd.split(|b| *b == 0).collect();
                        if args
                            .iter()
                            .any(|arg| *arg == config.as_os_str().as_encoded_bytes())
                            && args
                                .first()
                                .map(|arg| arg.ends_with(b"niri"))
                                .unwrap_or(false)
                        {
                            unsafe {
                                libc::kill(pid, libc::SIGTERM);
                            }
                        }
                    }
                }
            }
            let _ = std::fs::remove_file(config);
        }
        self.nested_pid = None;
        self.pointer = None;
        self.pointer_display = None;
        self.display = None;
        self.owner = None;
        self.existing_claim = false;
        self.view = View::None;
        self.x11 = None;
        self.x11_video = None;
        Ok(())
    }
    pub fn start(&mut self) -> Result<String, String> {
        let alive = match self.parent.as_mut() {
            Some(child) => child.try_wait().map_err(|e| e.to_string())?.is_none(),
            None => false,
        };
        if alive {
            self.view = View::Remote;
            return self.display.clone().ok_or("remote output not ready".into());
        }
        self.end()?;
        let tag = cev_proto::crypto::encode_hex(
            &cev_proto::crypto::random_bytes::<8>().map_err(|e| format!("rng {e:?}"))?,
        );
        let socket = format!("cev-parent-{tag}");
        let config = self.runtime.join(format!("cev-niri-{tag}.kdl"));
        self.config_path = Some(config.clone());
        let ready = self.runtime.join(format!("cev-ready-{tag}"));
        let ready_cmd = format!(
            "umask 077; printf '%s %s' \"$WAYLAND_DISPLAY\" \"$NIRI_SOCKET\" > {}",
            ready.display()
        );
        let config_text = format!(
            "input {{\n}}\nspawn-at-startup \"foot\"\nspawn-at-startup \"sh\" \"-c\" {}\n",
            serde_json::to_string(&ready_cmd).map_err(|e| e.to_string())?
        );
        std::fs::write(&config, config_text).map_err(|e| e.to_string())?;
        let mut cmd = Command::new("weston");
        cmd.args([
            "--backend=headless",
            "--renderer=pixman",
            "--width=1280",
            "--height=800",
            "--idle-time=0",
            "--no-config",
        ])
        .arg(format!("--socket={socket}"))
        .args(["--", "niri", "--config"])
        .arg(&config)
        .env_remove("DISPLAY")
        .env_remove("WAYLAND_DISPLAY")
        .env_remove("NIRI_SOCKET")
        .env_remove("HYPRLAND_INSTANCE_SIGNATURE")
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .process_group(0);
        self.parent = Some(cmd.spawn().map_err(|e| format!("start compositor: {e}"))?);
        let deadline = Instant::now() + Duration::from_secs(12);
        while Instant::now() < deadline {
            if self
                .parent
                .as_mut()
                .unwrap()
                .try_wait()
                .map_err(|e| e.to_string())?
                .is_some()
            {
                self.end()?;
                let _ = std::fs::remove_file(&config);
                return Err(
                    "remote compositor exited; check installed niri/weston and graphics support"
                        .into(),
                );
            }
            if let Ok(name) = std::fs::read_to_string(&ready) {
                let mut fields = name.split_whitespace();
                let name = fields.next().unwrap_or("");
                let pid = fields
                    .next()
                    .and_then(|path| std::path::Path::new(path).file_name())
                    .and_then(|name| name.to_str())
                    .and_then(|name| name.strip_suffix(".sock"))
                    .and_then(|name| name.rsplit(['.', '-']).next())
                    .and_then(|value| value.parse::<u32>().ok());
                if name.starts_with("wayland-") && !name.contains('/') {
                    use std::os::unix::fs::FileTypeExt;
                    if self
                        .runtime
                        .join(name)
                        .symlink_metadata()
                        .map(|m| m.file_type().is_socket())
                        .unwrap_or(false)
                    {
                        self.nested_pid = pid;
                        self.display = Some(name.into());
                        self.view = View::Remote;
                        self.x11 = None;
                        self.x11_video = None;
                        let _ = std::fs::remove_file(&ready);
                        let _ = std::fs::remove_file(&config);
                        return Ok(name.into());
                    }
                }
            }
            std::thread::sleep(Duration::from_millis(100));
        }
        self.end()?;
        let _ = std::fs::remove_file(&config);
        Err("remote compositor readiness timed out".into())
    }
    fn pointer_for(&mut self, display: &str) -> Result<&crate::remote_pointer::Pointer, String> {
        if self.pointer.is_none() || self.pointer_display.as_deref() != Some(display) {
            self.pointer = Some(crate::remote_pointer::Pointer::connect(
                &self.runtime.join(display),
            )?);
            self.pointer_display = Some(display.to_owned());
        }
        self.pointer
            .as_ref()
            .ok_or("remote pointer unavailable".into())
    }
    fn pointer(&mut self) -> Result<&crate::remote_pointer::Pointer, String> {
        let display = self.display.clone().ok_or("remote desktop not started")?;
        self.pointer_for(&display)
    }
    fn x11(&mut self, display: &str) -> Result<&crate::x11_desktop::Desktop, String> {
        if self.x11.as_ref().map(|d| d.display.as_str()) != Some(display) {
            self.x11 = Some(crate::x11_desktop::Desktop::connect(display)?);
        }
        self.x11
            .as_ref()
            .ok_or_else(|| "X11 desktop unavailable".into())
    }
    pub fn click(&mut self, value: &str) -> Result<(), String> {
        let (x, y) = value.split_once(',').ok_or("invalid pointer coordinates")?;
        let x: u32 = x.parse().map_err(|_| "invalid x")?;
        let y: u32 = y.parse().map_err(|_| "invalid y")?;
        if x > 65535 || y > 65535 {
            return Err("pointer coordinates out of range".into());
        }
        match self.view.clone() {
            View::Remote => self.pointer()?.click(x, y),
            View::Existing(crate::existing_session::Physical::X11(display)) => {
                self.x11(&display)?.click(x, y)
            }
            View::Existing(crate::existing_session::Physical::Wayland(display)) => {
                self.pointer_for(&display)?.click(x, y)
            }
            View::None => Err("remote desktop not started".into()),
        }
    }
    pub fn drag(&mut self, value: &str) -> Result<(), String> {
        let coords: Vec<u32> = value
            .split(',')
            .map(|s| s.parse::<u32>())
            .collect::<Result<_, _>>()
            .map_err(|_| "invalid drag")?;
        if coords.len() != 4 || coords.iter().any(|c| *c > 65535) {
            return Err("drag coordinates out of range".into());
        }
        match self.view.clone() {
            View::Remote => self
                .pointer()?
                .drag(coords[0], coords[1], coords[2], coords[3]),
            View::Existing(crate::existing_session::Physical::X11(display)) => self
                .x11(&display)?
                .drag(coords[0], coords[1], coords[2], coords[3]),
            View::Existing(crate::existing_session::Physical::Wayland(display)) => self
                .pointer_for(&display)?
                .drag(coords[0], coords[1], coords[2], coords[3]),
            View::None => Err("remote desktop not started".into()),
        }
    }
    pub fn right_click(&mut self) -> Result<(), String> {
        match self.view.clone() {
            View::Remote => self.pointer()?.right_click(),
            View::Existing(crate::existing_session::Physical::X11(display)) => {
                self.x11(&display)?.right_click()
            }
            View::Existing(crate::existing_session::Physical::Wayland(display)) => {
                self.pointer_for(&display)?.right_click()
            }
            View::None => Err("remote desktop not started".into()),
        }
    }
    pub fn scroll(&mut self, value: &str) -> Result<(), String> {
        let value: i32 = value.parse().map_err(|_| "invalid scroll")?;
        match self.view.clone() {
            View::Remote => self.pointer()?.scroll(value),
            View::Existing(crate::existing_session::Physical::X11(display)) => {
                self.x11(&display)?.scroll(value)
            }
            View::Existing(crate::existing_session::Physical::Wayland(display)) => {
                self.pointer_for(&display)?.scroll(value)
            }
            View::None => Err("remote desktop not started".into()),
        }
    }
    pub fn move_pointer(&mut self, value: &str) -> Result<(), String> {
        let (dx, dy) = value.split_once(',').ok_or("invalid pointer motion")?;
        let dx: f64 = dx.parse().map_err(|_| "invalid dx")?;
        let dy: f64 = dy.parse().map_err(|_| "invalid dy")?;
        if !dx.is_finite() || !dy.is_finite() || dx.abs() > 2000.0 || dy.abs() > 2000.0 {
            return Err("pointer motion out of range".into());
        }
        match self.view.clone() {
            View::Remote => self.pointer()?.motion(dx, dy),
            View::Existing(crate::existing_session::Physical::X11(display)) => {
                self.x11(&display)?.move_pointer(dx, dy)
            }
            View::Existing(crate::existing_session::Physical::Wayland(display)) => {
                self.pointer_for(&display)?.motion(dx, dy)
            }
            View::None => Err("remote desktop not started".into()),
        }
    }
    pub fn left_click(&mut self) -> Result<(), String> {
        match self.view.clone() {
            View::Remote => self.pointer()?.left_click(),
            View::Existing(crate::existing_session::Physical::X11(display)) => {
                self.x11(&display)?.left_click()
            }
            View::Existing(crate::existing_session::Physical::Wayland(display)) => {
                self.pointer_for(&display)?.left_click()
            }
            View::None => Err("remote desktop not started".into()),
        }
    }
    fn button_code(name: &str) -> Option<u32> {
        match name {
            "left" => Some(272),
            "right" => Some(273),
            "middle" => Some(274),
            "back" => Some(275),
            "forward" => Some(276),
            _ => None,
        }
    }
    fn x11_button(name: &str) -> Option<u8> {
        match name {
            "left" => Some(1),
            "middle" => Some(2),
            "right" => Some(3),
            "back" => Some(8),
            "forward" => Some(9),
            _ => None,
        }
    }
    /// Press or release a pointer button without the matching release.
    pub fn hold(&mut self, value: &str) -> Result<(), String> {
        let (name, state) = value.split_once(':').ok_or("invalid hold")?;
        let pressed = match state {
            "1" => true,
            "0" => false,
            _ => return Err("invalid hold state".into()),
        };
        match self.view.clone() {
            View::Remote => {
                let code = Self::button_code(name).ok_or("unknown pointer button")?;
                self.pointer()?.hold(code, pressed)
            }
            View::Existing(crate::existing_session::Physical::X11(display)) => {
                let button = Self::x11_button(name).ok_or("unknown pointer button")?;
                self.x11(&display)?.hold(button, pressed)
            }
            View::Existing(crate::existing_session::Physical::Wayland(display)) => {
                let code = Self::button_code(name).ok_or("unknown pointer button")?;
                self.pointer_for(&display)?.hold(code, pressed)
            }
            View::None => Err("remote desktop not started".into()),
        }
    }
    fn wayland_key(&self, display: &str, mask: u32, key: &str) -> Result<(), String> {
        let mut cmd = Command::new("wtype");
        cmd.env("WAYLAND_DISPLAY", display)
            .env("XDG_RUNTIME_DIR", &self.runtime);
        if mask & 1 != 0 {
            cmd.args(["-M", "ctrl"]);
        }
        if mask & 4 != 0 {
            cmd.args(["-M", "alt"]);
        }
        if mask & 2 != 0 {
            cmd.args(["-M", "shift"]);
        }
        if mask & 8 != 0 {
            cmd.args(["-M", "logo"]);
        }
        cmd.args(["-k", key]);
        let status = Self::run_bounded(&mut cmd, Duration::from_secs(3))?.status;
        if status.success() {
            Ok(())
        } else {
            Err("remote input unavailable".into())
        }
    }
    /// Send one key with an evdev-style modifier mask (1 ctrl, 2 shift, 4 alt, 8 meta).
    pub fn key_combo(&mut self, value: &str) -> Result<(), String> {
        let (mask, key) = value.split_once(':').ok_or("invalid key combo")?;
        let mask: u32 = mask.parse().map_err(|_| "invalid modifier mask")?;
        if mask & !0b1111 != 0 {
            return Err("invalid modifier mask".into());
        }
        if !valid_key_token(key) {
            return Err("unsupported remote key".into());
        }
        match self.view.clone() {
            View::Remote => {
                let display = self.display.clone().ok_or("remote desktop not started")?;
                self.wayland_key(&display, mask, key)
            }
            View::Existing(crate::existing_session::Physical::Wayland(display)) => {
                self.wayland_key(&display, mask, key)
            }
            View::Existing(crate::existing_session::Physical::X11(display)) => {
                self.x11(&display)?.key_combo(mask, key)
            }
            View::None => Err("remote desktop not started".into()),
        }
    }
    /// Dispatch a named compositor action to the nested remote compositor.
    pub fn action(&mut self, name: &str) -> Result<(), String> {
        match self.view.clone() {
            View::Remote => {
                let display = self.display.clone().ok_or("remote desktop not started")?;
                let pid = self.nested_pid.ok_or("remote compositor not ready")?;
                let path = self.runtime.join(format!("niri.{display}.{pid}.sock"));
                let action = crate::niri_ipc::map_named_action(name, None)?;
                let mut sock = niri_ipc::socket::Socket::connect_to(path)
                    .map_err(|e| format!("niri connect: {e}"))?;
                sock.send(niri_ipc::Request::Action(action))
                    .map_err(|e| format!("niri send: {e}"))?
                    .map_err(|m| format!("niri error: {m}"))?;
                Ok(())
            }
            _ => Err("compositor actions are only available in remote desktop".into()),
        }
    }
    fn wayland_input(&self, display: &str, value: &str) -> Result<(), String> {
        let mut cmd = Command::new("wtype");
        cmd.env("WAYLAND_DISPLAY", display)
            .env("XDG_RUNTIME_DIR", &self.runtime);
        if let Some(key) = value.strip_prefix("key:") {
            if !valid_key_token(key) {
                return Err("unsupported remote key".into());
            }
            cmd.args(["-k", key]);
        } else {
            cmd.arg("--").arg(value);
        }
        let status = Self::run_bounded(&mut cmd, Duration::from_secs(3))?.status;
        if status.success() {
            Ok(())
        } else {
            Err("remote input unavailable".into())
        }
    }
    pub fn input(&mut self, value: &str) -> Result<(), String> {
        if value.len() > 2048 {
            return Err("input too long".into());
        }
        match self.view.clone() {
            View::Remote => {
                let display = self.display.clone().ok_or("remote desktop not started")?;
                self.wayland_input(&display, value)
            }
            View::Existing(crate::existing_session::Physical::Wayland(display)) => {
                self.wayland_input(&display, value)
            }
            View::Existing(crate::existing_session::Physical::X11(display)) => {
                self.x11(&display)?.input(value)
            }
            View::None => Err("remote desktop not started".into()),
        }
    }
    pub fn stop_video(&mut self) {
        self.video = None;
        self.x11_video = None;
        self.view = View::None;
    }
    fn wayland_video(&mut self, display: &str) -> Result<Vec<u8>, String> {
        if self.video.as_ref().map(|v| v.display.as_str()) != Some(display) {
            self.video = None;
            self.video = Some(crate::video_capture::VideoCapture::start(
                display,
                &self.runtime,
            )?);
        }
        let result = self.video.as_mut().ok_or("video unavailable")?.frame();
        if result.is_err() {
            self.video = None;
        }
        result
    }
    fn x11_video_frame(&mut self, display: &str) -> Result<Vec<u8>, String> {
        if self.x11_video.as_ref().map(|v| v.display.as_str()) != Some(display) {
            self.x11_video = None;
            self.x11_video = Some(crate::x11_desktop::Capture::start(display)?);
        }
        let result = self.x11_video.as_mut().ok_or("video unavailable")?.frame();
        if result.is_err() {
            self.x11_video = None;
        }
        result
    }
    pub fn video_frame(&mut self, existing: bool) -> Result<Vec<u8>, String> {
        if existing {
            if std::fs::read_dir(&self.runtime)
                .map_err(|e| e.to_string())?
                .filter_map(Result::ok)
                .any(|e| {
                    let n = e.file_name();
                    let n = n.to_string_lossy();
                    n.starts_with("qylock.") && n.ends_with(".locked")
                })
            {
                self.stop_video();
                return Err("desktop locked; refusing unvalidated lock capture".into());
            }
            if let View::Existing(physical) = self.view.clone() {
                let frame = match &physical {
                    crate::existing_session::Physical::Wayland(display) => {
                        self.wayland_video(display)
                    }
                    crate::existing_session::Physical::X11(display) => {
                        self.x11_video_frame(display)
                    }
                };
                if frame.is_ok() {
                    return frame;
                }
            }
            self.view = View::None;
            let physical = crate::existing_session::resolve(&self.runtime)?;
            self.view = View::Existing(physical.clone());
            return match physical {
                crate::existing_session::Physical::Wayland(display) => {
                    self.x11_video = None;
                    self.wayland_video(&display)
                }
                crate::existing_session::Physical::X11(display) => {
                    self.video = None;
                    self.x11_video_frame(&display)
                }
            };
        }
        let display = self.display.clone().ok_or("remote desktop not started")?;
        self.view = View::Remote;
        self.x11_video = None;
        self.wayland_video(&display)
    }
    fn capture_png(&self, display: &str) -> Result<Vec<u8>, String> {
        let mut command = Command::new("grim");
        command
            .args(["-s", "0.5", "-t", "png", "-"])
            .env("WAYLAND_DISPLAY", display)
            .env("XDG_RUNTIME_DIR", &self.runtime);
        let out = Self::run_bounded(&mut command, Duration::from_secs(3))?;
        if !out.status.success() {
            return Err(format!(
                "capture denied or unavailable: {}",
                String::from_utf8_lossy(&out.stderr).trim()
            ));
        }
        if out.stdout.len() > 2_000_000 || !out.stdout.starts_with(b"\x89PNG\r\n\x1a\n") {
            return Err("invalid or oversized capture".into());
        }
        Ok(out.stdout)
    }
    pub fn capture(&mut self, existing: bool) -> Result<Vec<u8>, String> {
        if existing {
            let locked = std::fs::read_dir(&self.runtime)
                .map_err(|e| e.to_string())?
                .filter_map(Result::ok)
                .any(|e| {
                    let name = e.file_name();
                    let name = name.to_string_lossy();
                    name.starts_with("qylock.") && name.ends_with(".locked")
                });
            if locked {
                return Err(
                    "desktop is locked; qylock capture is not yet validated, refusing capture"
                        .into(),
                );
            }
            self.view = View::None;
            let physical = crate::existing_session::resolve(&self.runtime)?;
            self.view = View::Existing(physical.clone());
            return match physical {
                crate::existing_session::Physical::Wayland(display) => {
                    if self.display.as_deref() == Some(display.as_str())
                        || display.starts_with("cev-")
                    {
                        return Err("requested output is not the physical desktop".into());
                    }
                    self.x11_video = None;
                    self.capture_png(&display)
                }
                crate::existing_session::Physical::X11(display) => {
                    self.video = None;
                    self.x11_video = None;
                    crate::x11_desktop::Desktop::connect(&display)?.capture_jpeg()
                }
            };
        }
        let display = self.display.clone().ok_or("remote desktop not started")?;
        self.view = View::Remote;
        self.x11_video = None;
        self.capture_png(&display)
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn button_maps_and_key_token_validation() {
        assert_eq!(RemoteDisplay::button_code("left"), Some(272));
        assert_eq!(RemoteDisplay::button_code("right"), Some(273));
        assert_eq!(RemoteDisplay::button_code("middle"), Some(274));
        assert_eq!(RemoteDisplay::button_code("back"), Some(275));
        assert_eq!(RemoteDisplay::button_code("forward"), Some(276));
        assert_eq!(RemoteDisplay::button_code("sideways"), None);
        assert_eq!(RemoteDisplay::x11_button("middle"), Some(2));
        assert_eq!(RemoteDisplay::x11_button("back"), Some(8));
        assert_eq!(RemoteDisplay::x11_button("forward"), Some(9));
        assert_eq!(RemoteDisplay::x11_button("nope"), None);
        for ok in ["a", "0", "Return", "BackSpace", "space", "Prior", "bracketleft"] {
            assert!(valid_key_token(ok), "{ok} should be valid");
        }
        for bad in ["", "ctrl+a", "a;b", "Return\n", "KeyX"] {
            assert!(!valid_key_token(bad), "{bad} should be rejected");
        }
    }
    #[test]
    fn ownership_is_explicit_and_revocable_with_end() {
        let mut display = RemoteDisplay::new();
        assert!(display.authorize_owner([1; 32], false).is_err());
        display.authorize_owner([1; 32], true).unwrap();
        assert!(display.authorize_owner([2; 32], true).is_err());
        display.end().unwrap();
        display.authorize_owner([2; 32], true).unwrap();
    }
    #[test]
    #[ignore = "requires live Wayland tools and creates an isolated virtual output"]
    fn nested_display_capture_and_input() {
        let mut display = RemoteDisplay::new();
        let socket = display.start().expect("nested compositor start");
        let path = display.runtime.join(format!(
            "niri.{socket}.{}.sock",
            display.nested_pid.expect("nested Niri pid")
        ));
        crate::couch::test_nested_scale(path,&socket);
        assert!(display.runtime.join(socket).exists());
        std::thread::sleep(Duration::from_secs(2));
        let jpg = display.video_frame(false).expect("continuous video frame");
        assert!(jpg.starts_with(&[0xff, 0xd8]));
        for _ in 0..20 {
            let bytes = display.video_frame(false).expect("continuous frame");
            assert!(bytes.starts_with(&[0xff, 0xd8]));
            std::thread::sleep(Duration::from_millis(100));
        }
        display.stop_video();
        let png = display.capture(false).expect("real capture");
        assert!(png.len() > 1000);
        display
            .input("echo cev-remote-test")
            .expect("remote keyboard");
        display.input("key:Return").expect("remote enter");
        display.click("20000,20000").expect("remote pointer");
        display.right_click().expect("remote right click");
        display.scroll("30").expect("remote scroll");
        display
            .drag("20000,20000,25000,25000")
            .expect("remote drag");
        assert!(display.drag("70000,0,0,0").is_err());
        let same = display.start().expect("reattach");
        assert_eq!(display.display.as_ref(), Some(&same));
        display.end().unwrap();
        assert!(display.display.is_none());
    }
    #[test]
    #[ignore = "read-only probe of the active physical X11 desktop"]
    fn existing_x11_capture() {
        let mut display = RemoteDisplay::new();
        display.authorize_owner([7; 32], false).unwrap_err();
        display.claim_existing([7; 32]).unwrap();
        assert!(display.claim_existing([8; 32]).is_err());
        let frame = display.video_frame(true).expect("X11 existing frame");
        assert!(frame.starts_with(&[0xff, 0xd8]));
        assert!(frame.len() > 1000);
        let again = display.video_frame(true).expect("repeated X11 frame");
        assert!(again.starts_with(&[0xff, 0xd8]));
        display.move_pointer("0,0").expect("relative motion no-op");
        let desktop = crate::x11_desktop::Desktop::connect(&display.x11_display().unwrap()).unwrap();
        let (x0, y0) = desktop.pointer().unwrap();
        display.move_pointer("1,1").expect("relative XTEST motion");
        let (x1, y1) = desktop.pointer().unwrap();
        display.move_pointer("-1,-1").expect("restore pointer");
        assert!((x1 - x0, y1 - y0) == (1, 1), "pointer moved {} {}", x1 - x0, y1 - y0);
        let still = display.capture(true).expect("single X11 frame");
        assert!(still.starts_with(&[0xff, 0xd8]));
        display.stop_video();
        display.release_existing();
        assert!(display.owner().is_none());
    }
}
impl Drop for RemoteDisplay {
    fn drop(&mut self) {
        let _ = self.end();
    }
}
