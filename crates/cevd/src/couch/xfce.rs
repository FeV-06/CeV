//! One active, unrotated XRandR output. Keep the mode XID (including its refresh timing).
use super::{Result, run};
use serde::{Deserialize, Serialize};
use std::path::Path;
use x11rb::{
    connection::Connection,
    protocol::{
        randr::{self, ConnectionExt as _},
        xproto::*,
        xtest::ConnectionExt as _,
    },
    rust_connection::RustConnection,
};

pub(super) struct X {
    pub conn: RustConnection,
    pub root: u32,
}
fn err(e: impl std::fmt::Display) -> String {
    format!("X11: {e}")
}
impl X {
    pub fn open() -> Result<Self> {
        let (conn, screen) = x11rb::connect(None).map_err(err)?;
        let root = conn.setup().roots[screen].root;
        Ok(Self { conn, root })
    }
    fn atom(&self, name: &str) -> Result<u32> {
        Ok(self
            .conn
            .intern_atom(true, name.as_bytes())
            .map_err(err)?
            .reply()
            .map_err(err)?
            .atom)
    }
    pub fn wm(&self) -> Result<u32> {
        let w = self
            .conn
            .get_property(
                false,
                self.root,
                self.atom("_NET_SUPPORTING_WM_CHECK")?,
                AtomEnum::WINDOW,
                0,
                1,
            )
            .map_err(err)?
            .reply()
            .map_err(err)?
            .value32()
            .and_then(|mut i| i.next())
            .ok_or("No X11 window manager")?;
        let name = self
            .conn
            .get_property(false, w, self.atom("_NET_WM_NAME")?, AtomEnum::ANY, 0, 64)
            .map_err(err)?
            .reply()
            .map_err(err)?
            .value;
        if !name.eq_ignore_ascii_case(b"xfwm4") {
            return Err("Expected XFWM4".into());
        }
        Ok(w)
    }
    pub fn geometry(&self) -> Result<(u16, u16)> {
        let g = self
            .conn
            .get_geometry(self.root)
            .map_err(err)?
            .reply()
            .map_err(err)?;
        Ok((g.width, g.height))
    }
    pub fn pointer(&self) -> Result<(i16, i16)> {
        let p = self
            .conn
            .query_pointer(self.root)
            .map_err(err)?
            .reply()
            .map_err(err)?;
        if !p.same_screen {
            return Err("Pointer on a different screen".into());
        }
        Ok((p.root_x, p.root_y))
    }
    pub fn capture(&self, x: i16, y: i16, w: u16, h: u16) -> Result<Vec<u8>> {
        let im = self
            .conn
            .get_image(ImageFormat::Z_PIXMAP, self.root, x, y, w, h, u32::MAX)
            .map_err(err)?
            .reply()
            .map_err(err)?;
        if im.depth != 24
            || im.data.len() != 4 * usize::from(w) * usize::from(h)
            || self.conn.setup().image_byte_order != ImageOrder::LSB_FIRST
        {
            return Err("Lens needs a 24-bit X11 desktop".into());
        }
        let mut out = Vec::new();
        jpeg_encoder::Encoder::new(&mut out, 89)
            .encode(&im.data, w, h, jpeg_encoder::ColorType::Bgra)
            .map_err(err)?;
        Ok(out)
    }
    pub fn click(&self, x: i16, y: i16) -> Result<()> {
        self.conn
            .warp_pointer(0u32, self.root, 0, 0, 0, 0, x, y)
            .map_err(err)?
            .check()
            .map_err(err)?;
        if self.pointer()? != (x, y) {
            return Err("Pointer moved; tap again".into());
        }
        for kind in [BUTTON_PRESS_EVENT, BUTTON_RELEASE_EVENT] {
            self.conn
                .xtest_fake_input(kind, 1, 0, 0, 0, 0, 0)
                .map_err(err)?
                .check()
                .map_err(err)?;
        }
        Ok(())
    }
    pub fn zoom_key(&self) -> Result<u8> {
        let owner = self
            .conn
            .get_selection_owner(self.atom("_NET_WM_CM_S0")?)
            .map_err(err)?
            .reply()
            .map_err(err)?
            .owner;
        if owner == 0
            || xf("xfwm4", "/general/use_compositing")? != "true"
            || xf("xfwm4", "/general/zoom_desktop")? != "true"
        {
            return Err("Turn on XFWM compositing and desktop zoom".into());
        }
        let sym = match xf("xfwm4", "/general/easy_click")?.as_str() {
            "Alt" => 0xffe9,
            "Super" => 0xffeb,
            "Control" => 0xffe3,
            _ => return Err("Unsupported XFWM zoom modifier".into()),
        };
        let s = self.conn.setup();
        let keys = self
            .conn
            .get_keyboard_mapping(s.min_keycode, s.max_keycode - s.min_keycode + 1)
            .map_err(err)?
            .reply()
            .map_err(err)?;
        let key = keys
            .keysyms
            .chunks(keys.keysyms_per_keycode as usize)
            .position(|v| v.first() == Some(&sym))
            .ok_or("No XFWM modifier key")?;
        Ok(s.min_keycode + key as u8)
    }
    pub fn zoom(&self, change: i32) -> Result<()> {
        if change == 0 {
            return Ok(());
        }
        let key = self.zoom_key()?;
        let p = self
            .conn
            .query_pointer(self.root)
            .map_err(err)?
            .reply()
            .map_err(err)?;
        if p.child == 0 {
            return Err("Point at an application window to zoom".into());
        }
        if u16::from(p.mask) & !0x12 != 0 {
            return Err("Release other keys and mouse buttons first".into());
        }
        // XFWM 4.20 subtracts 4096 from a 16.16 inverse scale per wheel tick.
        let event = |kind, detail, delay| {
            self.conn
                .xtest_fake_input(kind, detail, delay, 0, 0, 0, 0)
                .map_err(err)?
                .check()
                .map_err(err)
        };
        event(KEY_PRESS_EVENT, key, 0)?;
        let result = (|| {
            for _ in 0..change.unsigned_abs() {
                let wheel = if change > 0 { 4 } else { 5 };
                event(BUTTON_PRESS_EVENT, wheel, 6)?;
                event(BUTTON_RELEASE_EVENT, wheel, 0)?;
            }
            Ok(())
        })();
        let up = event(KEY_RELEASE_EVENT, key, 0);
        result.and(up)
    }
    pub fn snapshot(&self) -> Result<Output> {
        self.conn
            .randr_query_version(1, 5)
            .map_err(err)?
            .reply()
            .map_err(err)?;
        let r = self
            .conn
            .randr_get_screen_resources_current(self.root)
            .map_err(err)?
            .reply()
            .map_err(err)?;
        let mut active = None;
        for crtc in r.crtcs {
            let info = self
                .conn
                .randr_get_crtc_info(crtc, r.config_timestamp)
                .map_err(err)?
                .reply()
                .map_err(err)?;
            if info.mode == 0 {
                continue;
            }
            if active.is_some()
                || info.outputs.len() != 1
                || info.x != 0
                || info.y != 0
                || info.rotation != randr::Rotation::ROTATE0
            {
                return Err("Couch needs one unrotated X11 display".into());
            }
            let o = self
                .conn
                .randr_get_output_info(info.outputs[0], r.config_timestamp)
                .map_err(err)?
                .reply()
                .map_err(err)?;
            let t = self
                .conn
                .randr_get_crtc_transform(crtc)
                .map_err(err)?
                .reply()
                .map_err(err)?;
            let m = t.current_transform;
            if !t.has_transforms
                || m.matrix11 <= 0
                || m.matrix11 != m.matrix22
                || m.matrix33 != 65536
                || [
                    m.matrix12, m.matrix13, m.matrix21, m.matrix23, m.matrix31, m.matrix32,
                ] != [0; 6]
                || !t.current_params.is_empty()
            {
                return Err("XRandR uniform scaling unavailable".into());
            }
            let filter = String::from_utf8(t.current_filter_name).map_err(err)?;
            if !matches!(filter.as_str(), "" | "bilinear" | "nearest") {
                return Err("Custom XRandR filter".into());
            }
            let mode = r
                .modes
                .iter()
                .find(|v| v.id == info.mode)
                .ok_or("Missing active mode")?;
            let fb = self.geometry()?;
            if fb != framebuffer(mode.width, mode.height, m.matrix11) {
                return Err("Custom X11 framebuffer or panning".into());
            }
            active = Some(Output {
                name: String::from_utf8(o.name).map_err(err)?,
                mode: info.mode,
                w: mode.width,
                h: mode.height,
                fixed: m.matrix11,
                filter,
                fb,
            });
        }
        active.ok_or("No active output".into())
    }
}
fn framebuffer(w: u16, h: u16, fixed: i32) -> (u16, u16) {
    let edge = |n| (i64::from(n) * i64::from(fixed) + 65535) >> 16;
    (edge(w) as u16, edge(h) as u16)
}
#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
pub(super) struct Output {
    pub name: String,
    mode: u32,
    w: u16,
    h: u16,
    fixed: i32,
    filter: String,
    fb: (u16, u16),
}
impl Output {
    pub fn scale(&self) -> f64 {
        65536. / self.fixed as f64
    }
    pub fn scaled(&self, pct: u16) -> Result<Self> {
        let fixed = 6553600 / i32::from(pct);
        let fb = framebuffer(self.w, self.h, fixed);
        if fb.0 < 800 || fb.1 < 540 {
            return Err("Desktop would be too small; choose a lower scale".into());
        }
        Ok(Self {
            fixed,
            filter: "bilinear".into(),
            fb,
            ..self.clone()
        })
    }
    pub fn set(&self, dry: bool) -> Result<()> {
        let ratio = self.fixed as f64 / 65536.;
        let mut args = vec![
            "--output".into(),
            self.name.clone(),
            "--mode".into(),
            format!("{:#x}", self.mode),
            "--pos".into(),
            "0x0".into(),
            "--fb".into(),
            format!("{}x{}", self.fb.0, self.fb.1),
        ];
        if self.fixed == 65536 && self.filter.is_empty() {
            args.extend(["--transform".into(), "none".into()]);
        } else {
            args.extend(["--scale".into(), format!("{ratio}x{ratio}")]);
            if !self.filter.is_empty() {
                args.extend(["--filter".into(), self.filter.clone()]);
            }
        }
        if dry {
            args.push("--dryrun".into())
        }
        run(
            "xrandr",
            &args.iter().map(String::as_str).collect::<Vec<_>>(),
        )
        .map(|_| ())
    }
}
fn xf(channel: &str, key: &str) -> Result<String> {
    run("xfconf-query", &["-c", channel, "-p", key])
}
#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
pub(super) struct Cursor {
    size: u32,
    theme: String,
}
impl Cursor {
    pub fn get() -> Result<Self> {
        Ok(Self {
            size: xf("xsettings", "/Gtk/CursorThemeSize")?
                .parse()
                .map_err(err)?,
            theme: xf("xsettings", "/Gtk/CursorThemeName")?,
        })
    }
    pub fn large(&self) -> Self {
        let theme = if Path::new("/usr/share/icons/Bibata-Modern-Ice/cursors/left_ptr").exists() {
            "Bibata-Modern-Ice".into()
        } else {
            self.theme.clone()
        };
        Self {
            size: self.size.max(48),
            theme,
        }
    }
    pub fn change(&self, from: &Self) -> Result<()> {
        for (key, old, new) in [
            (
                "/Gtk/CursorThemeSize",
                from.size.to_string(),
                self.size.to_string(),
            ),
            (
                "/Gtk/CursorThemeName",
                from.theme.clone(),
                self.theme.clone(),
            ),
        ] {
            if new != old && xf("xsettings", key)? == old {
                run("xfconf-query", &["-c", "xsettings", "-p", key, "-s", &new])?;
                if xf("xsettings", key)? != new {
                    return Err("Cursor change not applied".into());
                }
            }
        }
        Ok(())
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn fractional_roundtrip() {
        let out = Output {
            name: "HDMI-0".into(),
            mode: 446,
            w: 2560,
            h: 1440,
            fixed: 37449,
            filter: "bilinear".into(),
            fb: (1463, 823),
        };
        assert_eq!(out.scaled(175).unwrap(), out);
        assert_eq!(out.scaled(200).unwrap().fb, (1280, 720));
        assert_eq!(out.scaled(150).unwrap().fb, (1707, 960));
    }
    #[test]
    #[ignore = "read-only live XFCE probe and xrandr dry-run"]
    fn probe() {
        let x = X::open().unwrap();
        x.wm().unwrap();
        x.zoom_key().unwrap();
        let s = x.snapshot().unwrap();
        println!("{s:?} {:?}", Cursor::get().unwrap());
        s.scaled(200).unwrap().set(true).unwrap();
        s.set(true).unwrap();
        assert_eq!(s, x.snapshot().unwrap());
    }
}
