//! Resolve only real logind graphical sessions owned by this account.
use std::os::unix::fs::MetadataExt;
use std::path::{Path, PathBuf};
use std::process::Command;

#[derive(Clone, Debug, PartialEq)]
pub enum Physical {
    Wayland(String),
    X11(String),
}

struct Session {
    id: String,
    wayland: bool,
}

fn sessions() -> Result<Vec<Session>, String> {
    let out = Command::new("timeout")
        .args([
            "3",
            "loginctl",
            "list-sessions",
            "--no-legend",
            "--no-pager",
        ])
        .output()
        .map_err(|e| e.to_string())?;
    if !out.status.success() {
        return Err("cannot enumerate logind sessions".into());
    }
    let uid = unsafe { libc::getuid() }.to_string();
    let mut found = Vec::new();
    for line in String::from_utf8_lossy(&out.stdout).lines() {
        let fields: Vec<_> = line.split_whitespace().collect();
        if fields.get(1) != Some(&uid.as_str()) {
            continue;
        }
        let Some(id) = fields.first() else { continue };
        let info = Command::new("timeout")
            .args([
                "3",
                "loginctl",
                "show-session",
                id,
                "-p",
                "Type",
                "-p",
                "Class",
                "-p",
                "State",
                "-p",
                "Remote",
                "-p",
                "LockedHint",
            ])
            .output()
            .map_err(|e| e.to_string())?;
        if !info.status.success() {
            continue;
        }
        let text = String::from_utf8_lossy(&info.stdout);
        let has = |s: &str| text.lines().any(|l| l == s);
        if !has("Class=user") || !has("Remote=no") || has("State=closing") {
            continue;
        }
        if has("Type=wayland") {
            found.push(Session {
                id: id.to_string(),
                wayland: true,
            });
        } else if has("Type=x11") && has("State=active") && !has("LockedHint=yes") {
            found.push(Session {
                id: id.to_string(),
                wayland: false,
            });
        }
    }
    Ok(found)
}

fn environ(id: &str) -> Result<Vec<Vec<Vec<u8>>>, String> {
    let uid = unsafe { libc::getuid() };
    let expected = format!("XDG_SESSION_ID={id}");
    let mut out = Vec::new();
    for entry in std::fs::read_dir("/proc")
        .map_err(|e| e.to_string())?
        .filter_map(Result::ok)
    {
        if entry.metadata().map(|m| m.uid()).ok() != Some(uid) {
            continue;
        }
        let Ok(env) = std::fs::read(entry.path().join("environ")) else {
            continue;
        };
        let values: Vec<Vec<u8>> = env.split(|b| *b == 0).map(<[u8]>::to_vec).collect();
        if values.iter().any(|v| v.as_slice() == expected.as_bytes()) {
            out.push(values);
        }
    }
    Ok(out)
}

fn x11_display(value: &str) -> Option<String> {
    let rest = value.strip_prefix(':')?;
    let number = rest.split('.').next()?;
    if number.is_empty() || !number.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    Some(format!(":{number}"))
}

fn x11_socket(display: &str) -> Result<(), String> {
    let number = display.strip_prefix(':').ok_or("invalid display")?;
    std::os::unix::net::UnixStream::connect(format!("/tmp/.X11-unix/X{number}"))
        .map(|_| ())
        .map_err(|e| e.to_string())
}

pub fn resolve(runtime: &Path) -> Result<Physical, String> {
    let mut wayland = Vec::new();
    let mut x11 = Vec::new();
    for session in sessions()? {
        for values in environ(&session.id)? {
            if session.wayland {
                let Some(name) = values.iter().find_map(|v| {
                    v.strip_prefix(b"WAYLAND_DISPLAY=")
                        .and_then(|s| std::str::from_utf8(s).ok())
                }) else {
                    continue;
                };
                if !name.starts_with("wayland-") || name.contains('/') || name.ends_with(".lock") {
                    continue;
                }
                let path: PathBuf = runtime.join(name);
                if std::os::unix::net::UnixStream::connect(path).is_ok() {
                    wayland.push(name.to_owned());
                }
            } else {
                let Some(display) = values.iter().find_map(|v| {
                    v.strip_prefix(b"DISPLAY=")
                        .and_then(|s| std::str::from_utf8(s).ok())
                        .and_then(x11_display)
                }) else {
                    continue;
                };
                if x11_socket(&display).is_ok() {
                    x11.push(display);
                }
            }
        }
    }
    wayland.sort();
    wayland.dedup();
    x11.sort();
    x11.dedup();
    match (wayland.len(), x11.len()) {
        (1, 0) => Ok(Physical::Wayland(wayland.remove(0))),
        (0, 1) => Ok(Physical::X11(x11.remove(0))),
        (0, 0) => Err(
            "no logged-in Wayland or X11 desktop found; select Remote to create a separate desktop"
                .into(),
        ),
        _ => Err("multiple graphical desktops found; explicit desktop selection is required".into()),
    }
}

/// XAUTHORITY file of the active X11 session that owns `display` (e.g. ":0").
pub fn x11_auth(display: &str) -> Option<PathBuf> {
    let sessions = sessions().ok()?;
    for session in sessions {
        if session.wayland {
            continue;
        }
        let Ok(envs) = environ(&session.id) else {
            continue;
        };
        for values in envs {
            let owns = values.iter().any(|v| {
                v.strip_prefix(b"DISPLAY=")
                    .and_then(|s| std::str::from_utf8(s).ok())
                    .and_then(x11_display)
                    .as_deref()
                    == Some(display)
            });
            if !owns {
                continue;
            }
            if let Some(path) = values.iter().find_map(|v| {
                v.strip_prefix(b"XAUTHORITY=")
                    .and_then(|s| std::str::from_utf8(s).ok())
                    .map(PathBuf::from)
            }) && path.exists()
            {
                return Some(path);
            }
        }
    }
    None
}

pub fn display(runtime: &Path) -> Result<String, String> {
    match resolve(runtime)? {
        Physical::Wayland(name) => Ok(name),
        Physical::X11(_) => Err(
            "no logged-in Wayland desktop found; select Remote to create a separate desktop".into(),
        ),
    }
}
