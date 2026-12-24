//! One authenticated pull = one bounded crop. Keep geometry, never screen pixels, for taps.
use super::*;
use std::{
    collections::{HashMap, VecDeque},
    time::Instant,
};
#[derive(Debug, Clone, Copy, PartialEq)]
struct Region {
    x: i32,
    y: i32,
    w: u16,
    h: u16,
    cx: i32,
    cy: i32,
    screen: (u16, u16),
}
impl Region {
    fn at((sw, sh): (u16, u16), px: i32, py: i32, level: u16) -> Result<Self> {
        if !(1..=4).contains(&level)
            || !(0..sw as i32).contains(&px)
            || !(0..sh as i32).contains(&py)
        {
            return Err("Invalid Lens position or scale".into());
        }
        let w = (640 / level).min(sw);
        let h = (320 / level).min(sh);
        let x = (px - w as i32 / 2).clamp(0, (sw - w) as i32);
        let y = (py - h as i32 / 2).clamp(0, (sh - h) as i32);
        Ok(Self {
            x,
            y,
            w,
            h,
            cx: px - x,
            cy: py - y,
            screen: (sw, sh),
        })
    }
    fn point(self, u: u16, v: u16) -> (i32, i32) {
        let offset = |n: u16, w: u16| ((n as u32 * w as u32) >> 16) as i32;
        (self.x + offset(u, self.w), self.y + offset(v, self.h))
    }
}
fn hypr_screen(h: &HyprClient) -> Result<(u16, u16)> {
    let monitors = h.query_json("monitors")?;
    let [m] = monitors.as_array().ok_or("No monitors")?.as_slice() else {
        return Err("Lens needs a single display".into());
    };
    if m["x"] != 0 || m["y"] != 0 || m["transform"] != 0 {
        return Err("Lens needs an unrotated display at 0,0".into());
    }
    let scale = m["scale"].as_f64().ok_or("Monitor scale unavailable")?;
    let dim = |k: &str| -> Result<u16> {
        Ok((m[k].as_f64().ok_or("Missing dimension")? / scale).round() as u16)
    };
    Ok((dim("width")?, dim("height")?))
}
fn niri_screen(p: &PathBuf) -> Result<(u16, u16)> {
    let Response::Outputs(outputs) = niri(p, Request::Outputs)? else {
        return Err("Cannot read Niri output".into());
    };
    let mut active = outputs.values().filter_map(|v| v.logical);
    let o = active.next().ok_or("No active display")?;
    if active.next().is_some() || o.x != 0 || o.y != 0 {
        return Err("Lens needs a single Niri output at 0,0".into());
    }
    Ok((
        o.width.try_into().map_err(err)?,
        o.height.try_into().map_err(err)?,
    ))
}
fn niri_crop(
    path: &PathBuf,
    display: &str,
    level: u16,
    anchor: (u16, u16),
) -> Result<(Region, Vec<u8>)> {
    let screen = niri_screen(path)?;
    let pos = |v: u16, edge: u16| ((u32::from(v) * u32::from(edge)) >> 16) as i32;
    let mut r = Region::at(
        screen,
        pos(anchor.0, screen.0),
        pos(anchor.1, screen.1),
        level,
    )?;
    // Niri has no global cursor IPC. Include the real pointer, never draw a guessed one.
    r.cx = -1;
    r.cy = -1;
    let out = std::process::Command::new("timeout")
        .env("WAYLAND_DISPLAY", display)
        .args([
            "2",
            "grim",
            "-c",
            "-s",
            "1",
            "-g",
            &format!("{},{} {}x{}", r.x, r.y, r.w, r.h),
            "-t",
            "jpeg",
            "-q",
            "89",
            "-",
        ])
        .output()
        .map_err(err)?;
    if !out.status.success() || !out.stdout.starts_with(&[0xff, 0xd8]) {
        return Err("Niri Lens capture unavailable".into());
    }
    Ok((r, out.stdout))
}
#[cfg(test)]
pub(super) fn test_crop(p: &PathBuf, display: &str) {
    for (level, anchor) in [(1, (0, 0)), (2, (32768, 32768)), (4, (65535, 65535))] {
        let (r, b) = niri_crop(p, display, level, anchor).unwrap();
        assert_eq!(r.cx, -1);
        assert!(b.len() > 100);
        if level == 4 {
            assert_eq!(r.x + i32::from(r.w), i32::from(r.screen.0));
        }
        println!("Niri Lens: {r:?}, JPEG {} bytes", b.len());
    }
}
fn capture(d: &Desktop, level: u16, anchor: (u16, u16)) -> Result<(Region, Vec<u8>)> {
    match &d.backend {
        Backend::Xfce(..) => {
            let x = X::open()?;
            let (px, py) = x.pointer()?;
            let r = Region::at(x.geometry()?, px.into(), py.into(), level)?;
            let bytes = x.capture(
                r.x.try_into().map_err(err)?,
                r.y.try_into().map_err(err)?,
                r.w,
                r.h,
            )?;
            Ok((r, bytes))
        }
        Backend::Hypr(p) => {
            let h = HyprClient::with_socket_path(p.clone());
            let pos = h.query_json("cursorpos")?;
            let r = Region::at(
                hypr_screen(&h)?,
                pos["x"].as_i64().ok_or("Missing cursor x")? as i32,
                pos["y"].as_i64().ok_or("Missing cursor y")? as i32,
                level,
            )?;
            let display = crate::existing_session::display(&runtime()?)?;
            let output = std::process::Command::new("timeout")
                .env("WAYLAND_DISPLAY", display)
                .args([
                    "2",
                    "grim",
                    "-s",
                    "1",
                    "-g",
                    &format!("{},{} {}x{}", r.x, r.y, r.w, r.h),
                    "-t",
                    "jpeg",
                    "-q",
                    "89",
                    "-",
                ])
                .output()
                .map_err(err)?;
            if !output.status.success() {
                return Err("Lens capture unavailable".into());
            }
            Ok((r, output.stdout))
        }
        Backend::Niri(path) => niri_crop(
            path,
            &crate::existing_session::display(&runtime()?)?,
            level,
            anchor,
        ),
    }
}
struct Frame {
    token: u64,
    time: Instant,
    desktop: Desktop,
    region: Region,
}
#[derive(Default)]
pub struct Lens(Mutex<HashMap<u32, VecDeque<Frame>>>);
impl Lens {
    pub fn clear(&self, sid: u32) {
        if let Ok(mut g) = self.0.lock() {
            g.remove(&sid);
        }
    }
    pub fn request(&self, sid: u32, request: &str, send: impl Fn(Value)) -> Result<()> {
        let d = Desktop::current()?;
        let mut args = request.split(':');
        let token = args.next().ok_or("No frame")?.parse::<u64>().map_err(err)?;
        let op = args.next().ok_or("Missing Lens action")?;
        if op == "tap" {
            let mut coord = || {
                args.next()
                    .ok_or("Missing coordinate")?
                    .parse::<u16>()
                    .map_err(err)
            };
            let (u, v) = (coord()?, coord()?);
            let mut g = self.0.lock().map_err(|_| "Lens unavailable")?;
            let frame = g
                .get(&sid)
                .and_then(|q| {
                    q.iter().find(|f| {
                        f.token == token
                            && f.desktop == d
                            && f.time.elapsed() < Duration::from_secs(2)
                    })
                })
                .ok_or("Frame expired; refresh Lens")?;
            let r = frame.region;
            let (x, y) = r.point(u, v);
            g.remove(&sid);
            drop(g);
            match d.backend {
                Backend::Xfce(..) => {
                    let c = X::open()?;
                    if c.geometry()? != r.screen {
                        return Err("Display changed".into());
                    }
                    c.click(x.try_into().map_err(err)?, y.try_into().map_err(err)?)
                }
                Backend::Hypr(_) | Backend::Niri(_) => {
                    let screen = match &d.backend {
                        Backend::Hypr(p) => hypr_screen(&HyprClient::with_socket_path(p.clone()))?,
                        Backend::Niri(p) => niri_screen(p)?,
                        _ => unreachable!(),
                    };
                    if screen != r.screen {
                        return Err("Display changed".into());
                    }
                    let rt = runtime()?;
                    let socket = rt.join(crate::existing_session::display(&rt)?);
                    let norm = |n: i32, len: u16| ((n as u32 * 2 + 1) * 32767) / u32::from(len);
                    crate::remote_pointer::Pointer::connect(&socket)?
                        .click(norm(x, r.screen.0), norm(y, r.screen.1))
                }
            }?;
            return Ok(());
        }
        let anchor = match (args.next(), args.next()) {
            (None, None) => (32768, 32768),
            (Some(x), Some(y)) => (x.parse().map_err(err)?, y.parse().map_err(err)?),
            _ => return Err("Invalid Lens anchor".into()),
        };
        let (r, bytes) = capture(&d, op.parse().map_err(err)?, anchor)?;
        if bytes.len() > 500_000 || !bytes.starts_with(&[0xff, 0xd8]) || Desktop::current()? != d {
            return Err("Capture failed or desktop changed".into());
        }
        {
            let mut g = self.0.lock().map_err(|_| "Lens unavailable")?;
            let q = g.entry(sid).or_default();
            if q.len() >= 4 {
                q.pop_front();
            }
            q.push_back(Frame {
                token,
                desktop: d,
                time: Instant::now(),
                region: r,
            });
        }
        let chunks = bytes.chunks(16000);
        let count = chunks.len();
        for (i, b) in chunks.enumerate() {
            send(
                json!({"kind":"lens","token":token,"index":i,"count":count,"hex":cev_proto::crypto::encode_hex(b),"x":r.cx,"y":r.cy,"screenW":r.screen.0,"screenH":r.screen.1,"left":r.x,"top":r.y,"width":r.w,"height":r.h}),
            )
        }
        Ok(())
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn edges() {
        let r = Region::at((1463, 823), 1462, 822, 2).unwrap();
        assert_eq!(r.point(65535, 65535), (1462, 822));
        assert_eq!(r.point(0, 0), (1143, 663));
        assert_eq!((r.cx, r.cy), (319, 159));
        assert!(Region::at((100, 100), 0, 0, 0).is_err());
        assert!(Region::at((100, 100), 100, 0, 2).is_err());
    }
    #[test]
    #[ignore = "Only run inside the isolated XFWM test server"]
    fn isolated_x() {
        assert_eq!(std::env::var("DISPLAY").unwrap(), ":189");
        assert!(
            std::env::var("XDG_RUNTIME_DIR")
                .unwrap()
                .contains("cev-xephyr.")
        );
        let x = X::open().unwrap();
        let wm = x.wm().unwrap();
        let d = Desktop {
            session: "test".into(),
            backend: Backend::Xfce(":189".into(), wm),
        };
        let c = Cursor::get().unwrap();
        let big = c.large();
        big.change(&c).unwrap();
        assert_eq!(Cursor::get().unwrap(), big);
        c.change(&big).unwrap();
        assert_eq!(Cursor::get().unwrap(), c);
        let mut window = std::process::Command::new("display")
            .args([
                "-geometry",
                "800x500+400+300",
                "-size",
                "800x500",
                "pattern:checkerboard",
            ])
            .spawn()
            .unwrap();
        std::thread::sleep(Duration::from_secs(1));
        run("xdotool", &["mousemove", "800", "600"]).unwrap();
        let sample = || {
            std::thread::sleep(Duration::from_millis(250));
            x.capture(650, 500, 500, 250).unwrap()
        };
        let before = sample();
        x.zoom(8).unwrap();
        let enlarged = sample();
        x.zoom(2).unwrap();
        x.zoom(-10).unwrap();
        let restored = sample();
        let _ = window.kill();
        let _ = window.wait();
        assert!(before != enlarged, "magnification didn't change pixels");
        assert!(
            before == restored,
            "magnification didn't restore original pixels"
        );
        x.click(70, 50).unwrap();
        let (r, b) = capture(&d, 2, (32768, 32768)).unwrap();
        assert_eq!((r.cx, r.cy), (70, 50));
        assert!(b.starts_with(&[0xff, 0xd8]));
        println!(
            "XFWM cursor restored; zoom +8 +2 -10, tap and JPEG: {r:?}, {} bytes",
            b.len()
        );
    }
}
