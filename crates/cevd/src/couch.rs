//! Host-owned desk preset and connection-owned temporary magnifier.
use std::fs;
use std::io::Write;
use std::os::unix::fs::OpenOptionsExt;

#[derive(Serialize, Deserialize)]
struct Preset {
    desktop: Desktop,
    desk: Panel,
    applied: Panel,
    cursor: Option<Cursor>,
}
impl Preset {
    fn path() -> Result<PathBuf> {
        #[cfg(test)]
        {
            return Ok(runtime()?.join(format!("cev-couch-test-{}.json", std::process::id())));
        }
        #[cfg(not(test))]
        Ok(runtime()?.join("cev-couch-v1.json"))
    }
    fn save(&self) -> Result<()> {
        let path = Self::path()?;
        let tmp = path.with_extension(format!("{}.new", std::process::id()));
        let mut f = fs::OpenOptions::new()
            .create_new(true)
            .write(true)
            .mode(0o600)
            .open(&tmp)
            .map_err(err)?;
        let result = (|| {
            f.write_all(&serde_json::to_vec(self).map_err(err)?)
                .map_err(err)?;
            f.sync_all().map_err(err)?;
            fs::rename(&tmp, path).map_err(err)
        })();
        if result.is_err() {
            let _ = fs::remove_file(tmp);
        }
        result
    }
    fn load(d: &Desktop) -> Result<Option<Self>> {
        match fs::read(Self::path()?) {
            Ok(bytes) => {
                let s: Self = serde_json::from_slice(&bytes).map_err(err)?;
                Ok((s.desktop == *d).then_some(s))
            }
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(None),
            Err(e) => Err(err(e)),
        }
    }
    fn restore(&self, rollback: bool) -> Result<()> {
        let b = &self.desktop.backend;
        let current = b.panel(Some(&self.desk.name));
        if let Err(e) = &current
            && !rollback
        {
            return Err(format!(
                "Cannot verify saved output; reconnect it and retry Desk: {e}"
            ));
        }
        let restore = match current {
            Ok(ref v) if self.desk.matches(v) => false,
            Ok(ref v) if self.applied.matches(v) => true,
            _ if rollback => true,
            _ => false,
        };
        if restore {
            b.apply(&self.desk)?;
        }
        if let Some(c) = &self.cursor {
            c.change(&c.large())?;
        }
        fs::remove_file(Self::path()?).map_err(err)?;
        if !rollback && !restore && !current.is_ok_and(|v| v.matches(&self.desk)) {
            return Err("Display changed outside CeV; kept your new settings".into());
        }
        Ok(())
    }
    fn enable(d: &Desktop, pct: u16) -> Result<()> {
        if Self::load(d)?.is_some() {
            return Err("Return to Desk before choosing another scale".into());
        }
        let desk = d.backend.panel(None)?;
        let applied = desk.scaled(pct)?;
        if let Some(x) = &applied.x {
            x.set(true)?;
        }
        let cursor = if desk.x.is_some() {
            Some(Cursor::get()?)
        } else {
            None
        };
        let p = Self {
            desktop: d.clone(),
            desk,
            applied,
            cursor,
        };
        p.save()?;
        let result = d.backend.apply(&p.applied).and_then(|_| {
            if let Some(c) = &p.cursor {
                c.large().change(c)
            } else {
                Ok(())
            }
        });
        if let Err(e) = result {
            if let Err(r) = p.restore(true) {
                return Err(format!("{e}; rollback failed: {r}"));
            }
            return Err(e);
        }
        Ok(())
    }
}
struct Zoom {
    sid: u32,
    d: Desktop,
    base: f64,
    steps: i32,
}
#[derive(Default)]
pub struct Controller {
    zoom: Mutex<Option<Zoom>>,
}
impl Controller {
    fn reset(z: &mut Option<Zoom>, sid: Option<u32>) -> Result<()> {
        if let Some(old) = z.as_ref() {
            if sid.is_some_and(|s| s != old.sid) {
                return Ok(());
            }
            if Desktop::current()? == old.d {
                old.d.backend.zoom(old.steps, 0, old.base)?;
            }
            *z = None;
        }
        Ok(())
    }
    pub fn release(&self, sid: u32) {
        if let Ok(mut z) = self.zoom.lock()
            && let Err(e) = Self::reset(&mut z, Some(sid))
        {
            eprintln!("[cevd] zoom cleanup: {e}");
        }
    }
    fn execute(&self, sid: u32, op: &str) -> Result<Value> {
        let mut z = self.zoom.lock().map_err(|_| "Couch state unavailable")?;
        if op == "zoom:0" {
            Self::reset(&mut z, Some(sid))?;
            return Ok(json!({"zoom":0}));
        }
        let d = Desktop::current()?;
        if z.as_ref().is_some_and(|v| v.d != d) {
            *z = None;
        }
        if let Some(steps) = op.strip_prefix("zoom:") {
            let next = steps
                .parse::<i32>()
                .ok()
                .filter(|v| (1..=12).contains(v))
                .ok_or("Invalid zoom")?;
            if z.is_none() {
                *z = Some(Zoom {
                    sid,
                    d: d.clone(),
                    base: d.backend.zoom_base()?,
                    steps: 0,
                });
            }
            let a = z.as_mut().unwrap();
            if a.sid != sid {
                return Err("Another phone is zooming".into());
            }
            if let Err(e) = d.backend.zoom(a.steps, next, a.base) {
                if a.steps == 0 && matches!(a.d.backend, Backend::Xfce(..)) {
                    *z = None;
                }
                return Err(e);
            }
            a.steps = next;
            return Ok(json!({"zoom":next}));
        }
        if op == "desk" {
            Self::reset(&mut z, None)?;
            if let Some(p) = Preset::load(&d)? {
                p.restore(false)?;
            }
        } else if let Some(pct) = op.strip_prefix("on:") {
            if z.is_some() {
                return Err("Release zoom first".into());
            }
            Preset::enable(&d, pct.parse().map_err(|_| "Invalid scale")?)?;
        } else if op != "status" {
            return Err("Unknown Couch command".into());
        }
        let p = Preset::load(&d)?;
        let live = d.backend.panel(p.as_ref().map(|p| p.desk.name.as_str()));
        let desk = p
            .as_ref()
            .map(|s| s.desk.scale)
            .or_else(|| live.as_ref().ok().map(|v| v.scale));
        let backend = match d.backend {
            Backend::Xfce(..) => "XFCE",
            Backend::Hypr(_) => "Hyprland",
            Backend::Niri(_) => "Niri",
        };
        Ok(
            json!({"backend":backend,"active":p.is_some(),"desk":desk.map(|v|(100.*v).round() as u16),"scale":live.as_ref().ok().map(|v|(100.*v.scale).round() as u16),"scaleError":live.err(),"magnifier":d.backend.zoom_base().is_ok(),"lens":true,"panLens":matches!(d.backend,Backend::Niri(_)),"zoom":z.as_ref().filter(|a|a.sid==sid).map(|v|v.steps).unwrap_or(0)}),
        )
    }
    pub fn reply(&self, sid: u32, op: &str) -> Value {
        let mut v = self.execute(sid, op).unwrap_or_else(|e| json!({"error":e}));
        v["kind"] = json!("couch");
        v["op"] = json!(op);
        v
    }
}

mod xfce;
#[cfg(test)]
pub(crate) fn test_nested_scale(path: PathBuf, display: &str) {
    lens::test_crop(&path, display);
    let backend = Backend::Niri(path);
    let desktop = Desktop {
        session: "nested-test".into(),
        backend,
    };
    let before = desktop.backend.panel(None).unwrap();
    let enlarged = before.scaled(150).unwrap();
    Preset::enable(&desktop, 150).unwrap();
    let actual = desktop.backend.panel(None).unwrap();
    assert!(actual.matches(&enlarged));
    assert!(Preset::enable(&desktop, 200).is_err());
    let saved = Preset::load(&desktop).unwrap().unwrap();
    assert!(saved.desk.matches(&before));
    saved.restore(false).unwrap();
    assert!(Preset::load(&desktop).unwrap().is_none());
    assert!(desktop.backend.panel(None).unwrap().matches(&before));
    println!(
        "nested Niri scale: {} -> {} -> {}",
        before.scale, actual.scale, before.scale
    );
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn larger_only() {
        let p = Panel {
            name: "output".into(),
            mode: "native".into(),
            scale: 1.75,
            x: None,
        };
        assert!(p.scaled(175).is_err());
        assert!(p.scaled(150).is_err());
        assert_eq!(p.scaled(200).unwrap().scale, 2.);
        assert!(p.scaled(300).is_err());
    }
    #[test]
    fn release_is_scoped() {
        let c = Controller::default();
        let desktop = Desktop {
            session: "test".into(),
            backend: Backend::Niri("unused".into()),
        };
        *c.zoom.lock().unwrap() = Some(Zoom {
            sid: 52,
            d: desktop,
            steps: 8,
            base: 1.,
        });
        c.release(53);
        assert_eq!(c.zoom.lock().unwrap().as_ref().unwrap().steps, 8);
    }
}
pub mod lens;
use crate::hypr_ipc::HyprClient;
use niri_ipc::{OutputAction, Request, Response, ScaleToSet, socket::Socket};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::{path::PathBuf, sync::Mutex, time::Duration};
use xfce::{Cursor, X};
type Result<T> = std::result::Result<T, String>;
fn err(e: impl std::fmt::Display) -> String {
    e.to_string()
}
fn run(bin: &str, args: &[&str]) -> Result<String> {
    let out = std::process::Command::new("timeout")
        .args(["3", bin])
        .args(args)
        .env("LC_ALL", "C")
        .output()
        .map_err(err)?;
    if !out.status.success() {
        return Err(format!(
            "{bin}: {}",
            String::from_utf8_lossy(&out.stderr)
                .trim()
                .chars()
                .take(140)
                .collect::<String>()
        ));
    }
    Ok(String::from_utf8_lossy(&out.stdout).trim().to_owned())
}
fn runtime() -> Result<PathBuf> {
    std::env::var_os("XDG_RUNTIME_DIR")
        .map(PathBuf::from)
        .ok_or("No desktop runtime".into())
}
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
enum Backend {
    Xfce(String, u32),
    Hypr(PathBuf),
    Niri(PathBuf),
}
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
struct Desktop {
    session: String,
    backend: Backend,
}
impl Desktop {
    fn current() -> Result<Self> {
        let session = run(
            "loginctl",
            &["show-seat", "seat0", "-p", "ActiveSession", "--value"],
        )?;
        if session.is_empty() {
            return Err("No active desktop".into());
        }
        let info = run(
            "loginctl",
            &[
                "show-session",
                &session,
                "-p",
                "Type",
                "-p",
                "Class",
                "-p",
                "User",
                "-p",
                "Remote",
                "-p",
                "State",
                "-p",
                "LockedHint",
            ],
        )?;
        let has = |s: &str| info.lines().any(|l| l == s);
        if !has("Class=user")
            || !has("Remote=no")
            || !has("State=active")
            || !has("LockedHint=no")
            || !has(&format!("User={}", unsafe { libc::getuid() }))
        {
            return Err("Unlock the local desktop first".into());
        }
        let backend = if has("Type=x11") {
            let display = std::env::var("DISPLAY")
                .map_err(|_| "No DISPLAY in cevd; restart it from the desktop session")?;
            if !display.starts_with(':')
                || std::env::var("XDG_SESSION_ID").as_deref() != Ok(&session)
            {
                return Err("Restart cevd in the active XFCE session".into());
            }
            Backend::Xfce(display, X::open()?.wm()?)
        } else if has("Type=wayland") {
            let rt = runtime()?;
            if std::fs::read_dir(&rt).map_err(err)?.flatten().any(|e| {
                let n = e.file_name();
                let n = n.to_string_lossy();
                n.starts_with("qylock.") && n.ends_with(".locked")
            }) {
                return Err("Desktop locked".into());
            }
            if let Some(p) = crate::hypr_ipc::find_hypr_socket() {
                Backend::Hypr(p)
            } else {
                let name = crate::existing_session::display(&rt)?;
                let p = crate::niri_ipc::find_niri_socket().ok_or("No supported compositor")?;
                if !p
                    .file_name()
                    .unwrap_or_default()
                    .to_string_lossy()
                    .starts_with(&format!("niri.{name}."))
                {
                    return Err("Cannot identify physical Niri output".into());
                }
                Backend::Niri(p)
            }
        } else {
            return Err("Unsupported desktop".into());
        };
        Ok(Self { session, backend })
    }
}
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
struct Panel {
    name: String,
    scale: f64,
    mode: String,
    x: Option<xfce::Output>,
}
impl Panel {
    fn scaled(&self, pct: u16) -> Result<Self> {
        if !matches!(pct, 150 | 175 | 200 | 225 | 250) || f64::from(pct) <= self.scale * 100. + 0.1
        {
            return Err("Choose a larger scale than Desk".into());
        }
        let x = self.x.as_ref().map(|o| o.scaled(pct)).transpose()?;
        Ok(Self {
            scale: x
                .as_ref()
                .map(|o| o.scale())
                .unwrap_or(f64::from(pct) / 100.),
            x,
            ..self.clone()
        })
    }
    fn matches(&self, other: &Self) -> bool {
        self.name == other.name
            && self.mode == other.mode
            && (self.scale - other.scale).abs() < 0.001
            && self.x == other.x
    }
}
fn niri(path: &PathBuf, req: Request) -> Result<Response> {
    Socket::connect_to(path)
        .map_err(err)?
        .send(req)
        .map_err(err)?
}
fn hypr_monitor(h: &HyprClient, name: Option<&str>) -> Result<Value> {
    let list = h.query_json("monitors")?;
    list.as_array()
        .and_then(|a| {
            a.iter().find(|v| match name {
                None => v["focused"] == true,
                Some(n) => v["name"] == n,
            })
        })
        .cloned()
        .ok_or("Monitor unavailable".into())
}
impl Backend {
    fn panel(&self, name: Option<&str>) -> Result<Panel> {
        match self {
            Self::Xfce(..) => {
                let x = X::open()?.snapshot()?;
                Ok(Panel {
                    name: x.name.clone(),
                    scale: x.scale(),
                    mode: String::new(),
                    x: Some(x),
                })
            }
            Self::Niri(p) => {
                let out = match name {
                    None => match niri(p, Request::FocusedOutput)? {
                        Response::FocusedOutput(o) => o,
                        _ => None,
                    },
                    Some(n) => match niri(p, Request::Outputs)? {
                        Response::Outputs(mut all) => all.remove(n),
                        _ => None,
                    },
                }
                .ok_or("Missing Niri output")?;
                let logical = out.logical.ok_or("Output disabled")?;
                Ok(Panel {
                    name: out.name,
                    scale: logical.scale,
                    mode: format!(
                        "{:?}:{:?}",
                        out.current_mode.and_then(|i| out.modes.get(i)),
                        logical.transform
                    ),
                    x: None,
                })
            }
            Self::Hypr(p) => {
                let m = hypr_monitor(&HyprClient::with_socket_path(p.clone()), name)?;
                Ok(Panel {
                    name: m["name"].as_str().ok_or("Missing monitor name")?.into(),
                    scale: m["scale"].as_f64().ok_or("Missing scale")?,
                    mode: format!(
                        "{}x{}@{}:{}",
                        m["width"], m["height"], m["refreshRate"], m["transform"]
                    ),
                    x: None,
                })
            }
        }
    }
    fn apply(&self, panel: &Panel) -> Result<()> {
        match self {
            Self::Xfce(..) => panel.x.as_ref().ok_or("Missing XRandR data")?.set(false)?,
            Self::Niri(p) => {
                niri(
                    p,
                    Request::Output {
                        output: panel.name.clone(),
                        action: OutputAction::Scale {
                            scale: ScaleToSet::Specific(panel.scale),
                        },
                    },
                )?;
            }
            Self::Hypr(p) => {
                let h = HyprClient::with_socket_path(p.clone());
                let m = hypr_monitor(&h, Some(&panel.name))?;
                h.configure_output(
                    &m,
                    Some(panel.scale),
                    m["transform"].as_i64().ok_or("No transform")?,
                )?;
            }
        };
        for _ in 0..8 {
            if self
                .panel(Some(&panel.name))
                .is_ok_and(|v| v.matches(panel))
            {
                return Ok(());
            }
            std::thread::sleep(Duration::from_millis(40))
        }
        Err("Output did not confirm the requested scale".into())
    }
    fn zoom_base(&self) -> Result<f64> {
        match self {
            Self::Xfce(..) => {
                X::open()?.zoom_key()?;
                Ok(1.)
            }
            Self::Niri(_) => Err("Niri does not expose desktop magnification".into()),
            Self::Hypr(p) => {
                let h = HyprClient::with_socket_path(p.clone());
                let v = h.query_json("getoption cursor:zoom_factor")?;
                v["float"]
                    .as_f64()
                    .or(v["value"].as_f64())
                    .filter(|v| *v >= 1.)
                    .ok_or("Cannot read Hyprland zoom".into())
            }
        }
    }
    fn zoom(&self, old: i32, next: i32, base: f64) -> Result<()> {
        match self {
            Self::Xfce(..) => X::open()?.zoom(next - old),
            Self::Hypr(p) => {
                let h = HyprClient::with_socket_path(p.clone());
                let factor = (base * 16. / f64::from(16 - next)).min(10.);
                let cmd = if h.is_lua_mode() {
                    format!("eval hl.config({{ cursor = {{ zoom_factor = {factor} }} }})")
                } else {
                    format!("keyword cursor:zoom_factor {factor}")
                };
                h.send_checked(&cmd)?;
                if (self.zoom_base()? - factor).abs() > 0.01 {
                    return Err("Hyprland did not confirm zoom".into());
                }
                Ok(())
            }
            Self::Niri(_) => Err("No desktop zoom on Niri".into()),
        }
    }
}
