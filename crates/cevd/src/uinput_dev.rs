use std::io;
use std::os::fd::AsRawFd;
use std::process::Command;

use cev_proto::keycode::{KEY_LEFTCTRL, KEY_LEFTSHIFT, MOD_KEYCODES, ascii_to_evdev};
use cev_proto::wire::MouseButton;
use evdev::uinput::VirtualDevice;
use evdev::{
    AbsInfo, AbsoluteAxisCode, AttributeSet, BusType, EventType, InputEvent, InputId, KeyCode,
    RelativeAxisCode, SynchronizationCode, UinputAbsSetup,
};

#[inline]
fn emit_batch_one_syscall(dev: &VirtualDevice, events: &[InputEvent]) -> io::Result<()> {
    debug_assert!(events.len() < 16);
    let mut buf = [InputEvent::new(0, 0, 0); 16];
    let n = events.len();
    buf[..n].copy_from_slice(events);
    buf[n] = InputEvent::new(
        EventType::SYNCHRONIZATION.0,
        SynchronizationCode::SYN_REPORT.0,
        0,
    );
    let total_bytes = (n + 1) * std::mem::size_of::<InputEvent>();
    let ptr = buf.as_ptr() as *const libc::c_void;
    let fd = dev.as_raw_fd();
    let mut written = 0usize;
    while written < total_bytes {
        let rc = unsafe {
            libc::write(
                fd,
                (ptr as *const u8).add(written) as *const libc::c_void,
                total_bytes - written,
            )
        };
        if rc < 0 {
            let err = io::Error::last_os_error();
            if err.kind() == io::ErrorKind::Interrupted {
                continue;
            }
            return Err(err);
        }
        written += rc as usize;
    }
    Ok(())
}

pub struct VirtualInput {
    mouse: VirtualDevice,
    abs_pointer: VirtualDevice,
    keyboard: VirtualDevice,
    rem_x_q4: i32,
    rem_y_q4: i32,
    rem_v_hi: i32,
    rem_h_hi: i32,
    rem_zoom_hi: i32,
    mouse_sens: f32,
    scroll_sens: f32,
    natural_scroll: bool,
    pressed_keys: [bool; 512],
    pressed_btns: [bool; 5],
    zoom_ctrl_held: bool,
    has_wtype: bool,
}

impl VirtualInput {
    pub fn new(mouse_sens: f32, scroll_sens: f32, natural_scroll: bool) -> io::Result<Self> {
        let mut mouse_keys = AttributeSet::<KeyCode>::new();
        mouse_keys.insert(KeyCode::BTN_LEFT);
        mouse_keys.insert(KeyCode::BTN_RIGHT);
        mouse_keys.insert(KeyCode::BTN_MIDDLE);
        mouse_keys.insert(KeyCode::BTN_SIDE);
        mouse_keys.insert(KeyCode::BTN_EXTRA);

        let mut rel_axes = AttributeSet::<RelativeAxisCode>::new();
        rel_axes.insert(RelativeAxisCode::REL_X);
        rel_axes.insert(RelativeAxisCode::REL_Y);
        rel_axes.insert(RelativeAxisCode::REL_WHEEL);
        rel_axes.insert(RelativeAxisCode::REL_HWHEEL);
        rel_axes.insert(RelativeAxisCode::REL_WHEEL_HI_RES);
        rel_axes.insert(RelativeAxisCode::REL_HWHEEL_HI_RES);

        let mouse = VirtualDevice::builder()?
            .name("CeV Virtual Mouse")
            .input_id(InputId::new(BusType::BUS_USB, 0x1d6b, 0xce01, 1))
            .with_keys(&mouse_keys)?
            .with_relative_axes(&rel_axes)?
            .build()?;

        let mut abs_keys = AttributeSet::<KeyCode>::new();
        abs_keys.insert(KeyCode::BTN_LEFT);
        let abs_pointer = VirtualDevice::builder()?
            .name("CeV Virtual AbsPointer")
            .input_id(InputId::new(BusType::BUS_USB, 0x1d6b, 0xce03, 1))
            .with_keys(&abs_keys)?
            .with_absolute_axis(&UinputAbsSetup::new(
                AbsoluteAxisCode::ABS_X,
                AbsInfo::new(32767, 0, 65535, 0, 0, 0),
            ))?
            .with_absolute_axis(&UinputAbsSetup::new(
                AbsoluteAxisCode::ABS_Y,
                AbsInfo::new(32767, 0, 65535, 0, 0, 0),
            ))?
            .build()?;

        let mut kbd_keys = AttributeSet::<KeyCode>::new();
        for code in 1u16..=248u16 {
            kbd_keys.insert(KeyCode::new(code));
        }

        let keyboard = VirtualDevice::builder()?
            .name("CeV Virtual Keyboard")
            .input_id(InputId::new(BusType::BUS_USB, 0x1d6b, 0xce02, 1))
            .with_keys(&kbd_keys)?
            .build()?;

        let has_wtype = Command::new("which")
            .arg("wtype")
            .output()
            .map(|o| o.status.success())
            .unwrap_or(false);

        Ok(Self {
            mouse,
            abs_pointer,
            keyboard,
            rem_x_q4: 0,
            rem_y_q4: 0,
            rem_v_hi: 0,
            rem_h_hi: 0,
            rem_zoom_hi: 0,
            mouse_sens,
            scroll_sens,
            natural_scroll,
            pressed_keys: [false; 512],
            pressed_btns: [false; 5],
            zoom_ctrl_held: false,
            has_wtype,
        })
    }

    pub fn warp_abs(&mut self, x_norm: i32, y_norm: i32) -> io::Result<()> {
        let x = x_norm.clamp(1, 65534);
        let y = y_norm.clamp(1, 65534);
        self.rem_x_q4 = 0;
        self.rem_y_q4 = 0;
        emit_batch_one_syscall(
            &self.abs_pointer,
            &[
                InputEvent::new(EventType::ABSOLUTE.0, AbsoluteAxisCode::ABS_X.0, x - 1),
                InputEvent::new(EventType::ABSOLUTE.0, AbsoluteAxisCode::ABS_Y.0, y - 1),
            ],
        )?;
        emit_batch_one_syscall(
            &self.abs_pointer,
            &[
                InputEvent::new(EventType::ABSOLUTE.0, AbsoluteAxisCode::ABS_X.0, x),
                InputEvent::new(EventType::ABSOLUTE.0, AbsoluteAxisCode::ABS_Y.0, y),
            ],
        )
    }

    pub fn move_mouse_q4(&mut self, dx_q4: i16, dy_q4: i16) -> io::Result<()> {
        let sx = (dx_q4 as f32 * self.mouse_sens).round() as i32;
        let sy = (dy_q4 as f32 * self.mouse_sens).round() as i32;
        self.rem_x_q4 += sx;
        self.rem_y_q4 += sy;

        let ix = self.rem_x_q4 / 16;
        let iy = self.rem_y_q4 / 16;
        self.rem_x_q4 %= 16;
        self.rem_y_q4 %= 16;

        if ix == 0 && iy == 0 {
            return Ok(());
        }

        let mut evs = [InputEvent::new(0, 0, 0); 2];
        let mut n = 0;
        if ix != 0 {
            evs[n] = InputEvent::new(EventType::RELATIVE.0, RelativeAxisCode::REL_X.0, ix);
            n += 1;
        }
        if iy != 0 {
            evs[n] = InputEvent::new(EventType::RELATIVE.0, RelativeAxisCode::REL_Y.0, iy);
            n += 1;
        }
        emit_batch_one_syscall(&self.mouse, &evs[..n])
    }

    pub fn mouse_button(&mut self, button: MouseButton, pressed: bool) -> io::Result<()> {
        let idx = button as usize;
        if idx < self.pressed_btns.len() {
            self.pressed_btns[idx] = pressed;
        }
        let code = match button {
            MouseButton::Left => KeyCode::BTN_LEFT.0,
            MouseButton::Right => KeyCode::BTN_RIGHT.0,
            MouseButton::Middle => KeyCode::BTN_MIDDLE.0,
            MouseButton::Side => KeyCode::BTN_SIDE.0,
            MouseButton::Extra => KeyCode::BTN_EXTRA.0,
        };
        let ev = InputEvent::new(EventType::KEY.0, code, i32::from(pressed));
        emit_batch_one_syscall(&self.mouse, &[ev])
    }

    pub fn scroll_hi(&mut self, dx_hi: i16, dy_hi: i16) -> io::Result<()> {
        let sign = if self.natural_scroll { -1 } else { 1 };
        let vx = (dx_hi as f32 * self.scroll_sens).round() as i32 * sign;
        let vy = (dy_hi as f32 * self.scroll_sens).round() as i32 * sign;
        if vx == 0 && vy == 0 {
            return Ok(());
        }

        let mut evs = [InputEvent::new(0, 0, 0); 4];
        let mut n = 0;

        if vy != 0 {
            evs[n] = InputEvent::new(
                EventType::RELATIVE.0,
                RelativeAxisCode::REL_WHEEL_HI_RES.0,
                vy,
            );
            n += 1;
            self.rem_v_hi += vy;
            let detents = self.rem_v_hi / 120;
            if detents != 0 {
                self.rem_v_hi %= 120;
                evs[n] = InputEvent::new(
                    EventType::RELATIVE.0,
                    RelativeAxisCode::REL_WHEEL.0,
                    detents,
                );
                n += 1;
            }
        }

        if vx != 0 {
            evs[n] = InputEvent::new(
                EventType::RELATIVE.0,
                RelativeAxisCode::REL_HWHEEL_HI_RES.0,
                vx,
            );
            n += 1;
            self.rem_h_hi += vx;
            let detents = self.rem_h_hi / 120;
            if detents != 0 {
                self.rem_h_hi %= 120;
                evs[n] = InputEvent::new(
                    EventType::RELATIVE.0,
                    RelativeAxisCode::REL_HWHEEL.0,
                    detents,
                );
                n += 1;
            }
        }

        emit_batch_one_syscall(&self.mouse, &evs[..n])
    }

    pub fn pinch_zoom(&mut self, delta_hi: i16, phase: u8) -> io::Result<()> {
        const PINCH_START: u8 = 1;
        const PINCH_END: u8 = 2;

        if (phase == PINCH_START || delta_hi != 0) && !self.zoom_ctrl_held {
            self.zoom_ctrl_held = true;
            self.rem_zoom_hi = 0;
            if !self.pressed_keys[KEY_LEFTCTRL as usize] {
                emit_batch_one_syscall(
                    &self.keyboard,
                    &[InputEvent::new(EventType::KEY.0, KEY_LEFTCTRL, 1)],
                )?;
                std::thread::sleep(std::time::Duration::from_millis(2));
            }
        }

        if delta_hi != 0 {
            let vy = delta_hi as i32;
            let mut evs = [InputEvent::new(0, 0, 0); 2];
            evs[0] = InputEvent::new(
                EventType::RELATIVE.0,
                RelativeAxisCode::REL_WHEEL_HI_RES.0,
                vy,
            );
            let mut n = 1usize;
            self.rem_zoom_hi += vy;
            let detents = self.rem_zoom_hi / 120;
            if detents != 0 {
                self.rem_zoom_hi %= 120;
                evs[1] = InputEvent::new(
                    EventType::RELATIVE.0,
                    RelativeAxisCode::REL_WHEEL.0,
                    detents,
                );
                n = 2;
            }
            emit_batch_one_syscall(&self.mouse, &evs[..n])?;
        }

        if phase == PINCH_END && self.zoom_ctrl_held {
            self.zoom_ctrl_held = false;
            self.rem_zoom_hi = 0;
            if !self.pressed_keys[KEY_LEFTCTRL as usize] {
                std::thread::sleep(std::time::Duration::from_millis(2));
                emit_batch_one_syscall(
                    &self.keyboard,
                    &[InputEvent::new(EventType::KEY.0, KEY_LEFTCTRL, 0)],
                )?;
            }
        }

        Ok(())
    }

    pub fn key_event(&mut self, code: u16, state: u8) -> io::Result<()> {
        if (code as usize) < self.pressed_keys.len() {
            self.pressed_keys[code as usize] = state != 0;
        }
        let ev = InputEvent::new(EventType::KEY.0, code, state as i32);
        emit_batch_one_syscall(&self.keyboard, &[ev])
    }

    pub fn key_step(&mut self, code: u16) -> io::Result<()> {
        emit_batch_one_syscall(
            &self.keyboard,
            &[
                InputEvent::new(EventType::KEY.0, code, 1),
                InputEvent::new(EventType::KEY.0, code, 0),
            ],
        )
    }

    #[cfg(test)]
    pub fn move_cursor_chars(&mut self, delta: i32) -> io::Result<()> {
        let clamped = delta.clamp(-2000, 2000);
        if clamped == 0 {
            return Ok(());
        }
        let code = if clamped < 0 {
            cev_proto::keycode::KEY_LEFT
        } else {
            cev_proto::keycode::KEY_RIGHT
        };
        let steps = clamped.unsigned_abs();
        for i in 0..steps {
            self.key_step(code)?;
            if i + 1 < steps {
                std::thread::sleep(std::time::Duration::from_micros(400));
            }
        }
        Ok(())
    }

    pub fn key_combo(&mut self, mods: u8, count: u8, codes: &[u16; 4]) -> io::Result<()> {
        let mut down_evs = [InputEvent::new(0, 0, 0); 12];
        let mut dn = 0usize;
        let mut up_evs = [InputEvent::new(0, 0, 0); 12];
        let mut un = 0usize;

        for &(bit, mod_code) in &MOD_KEYCODES {
            if (mods & bit) != 0 {
                down_evs[dn] = InputEvent::new(EventType::KEY.0, mod_code, 1);
                dn += 1;
            }
        }
        let n = (count as usize).min(4);
        for &c in &codes[..n] {
            if c != 0 {
                down_evs[dn] = InputEvent::new(EventType::KEY.0, c, 1);
                dn += 1;
            }
        }
        if dn > 0 {
            emit_batch_one_syscall(&self.keyboard, &down_evs[..dn])?;
        }

        for &c in codes[..n].iter().rev() {
            if c != 0 {
                up_evs[un] = InputEvent::new(EventType::KEY.0, c, 0);
                un += 1;
            }
        }
        for &(bit, mod_code) in MOD_KEYCODES.iter().rev() {
            if (mods & bit) != 0 {
                up_evs[un] = InputEvent::new(EventType::KEY.0, mod_code, 0);
                un += 1;
            }
        }
        if un > 0 {
            emit_batch_one_syscall(&self.keyboard, &up_evs[..un])?;
        }
        Ok(())
    }

    pub fn has_wtype(&self) -> bool {
        self.has_wtype
    }

    pub fn type_ascii_fast(&mut self, s: &str) -> io::Result<()> {
        let mut shift_held = false;
        for ch in s.chars() {
            if let Some((code, need_shift)) = ascii_to_evdev(ch) {
                if need_shift != shift_held {
                    emit_batch_one_syscall(
                        &self.keyboard,
                        &[InputEvent::new(
                            EventType::KEY.0,
                            KEY_LEFTSHIFT,
                            i32::from(need_shift),
                        )],
                    )?;
                    shift_held = need_shift;
                }
                emit_batch_one_syscall(
                    &self.keyboard,
                    &[
                        InputEvent::new(EventType::KEY.0, code, 1),
                        InputEvent::new(EventType::KEY.0, code, 0),
                    ],
                )?;
            }
        }
        if shift_held {
            emit_batch_one_syscall(
                &self.keyboard,
                &[InputEvent::new(EventType::KEY.0, KEY_LEFTSHIFT, 0)],
            )?;
        }
        Ok(())
    }

    pub fn type_unicode_fallback(&mut self, ch: char) -> io::Result<()> {
        let hex = format!("{:x}", ch as u32);
        self.key_combo(
            cev_proto::keycode::MOD_LCTRL | cev_proto::keycode::MOD_LSHIFT,
            1,
            &[cev_proto::keycode::KEY_U, 0, 0, 0],
        )?;
        self.type_ascii_fast(&hex)?;
        self.type_ascii_fast("\n")
    }

    pub fn release_all(&mut self) -> io::Result<()> {
        let mut kbd_ups = Vec::new();
        for (code, held) in self.pressed_keys.iter_mut().enumerate() {
            if *held {
                *held = false;
                kbd_ups.push(InputEvent::new(EventType::KEY.0, code as u16, 0));
            }
        }
        if self.zoom_ctrl_held {
            self.zoom_ctrl_held = false;
            if !kbd_ups.iter().any(|e| e.code() == KEY_LEFTCTRL) {
                kbd_ups.push(InputEvent::new(EventType::KEY.0, KEY_LEFTCTRL, 0));
            }
        }
        if !kbd_ups.is_empty() {
            self.keyboard.emit(&kbd_ups)?;
        }

        let btn_codes = [
            KeyCode::BTN_LEFT.0,
            KeyCode::BTN_RIGHT.0,
            KeyCode::BTN_MIDDLE.0,
            KeyCode::BTN_SIDE.0,
            KeyCode::BTN_EXTRA.0,
        ];
        let mut mouse_ups = Vec::new();
        for (idx, held) in self.pressed_btns.iter_mut().enumerate() {
            if *held {
                *held = false;
                mouse_ups.push(InputEvent::new(EventType::KEY.0, btn_codes[idx], 0));
            }
        }
        if !mouse_ups.is_empty() {
            self.mouse.emit(&mouse_ups)?;
        }
        self.rem_x_q4 = 0;
        self.rem_y_q4 = 0;
        self.rem_v_hi = 0;
        self.rem_h_hi = 0;
        self.rem_zoom_hi = 0;
        Ok(())
    }
}

pub fn parse_combo_string(spec: &str) -> Option<(u8, u8, [u16; 4])> {
    use cev_proto::keycode::*;
    let mut mods = 0u8;
    let mut codes = [0u16; 4];
    let mut count = 0usize;

    for part in spec.split('+').map(|s| s.trim()).filter(|s| !s.is_empty()) {
        let lower = part.to_ascii_lowercase();
        match lower.as_str() {
            "ctrl" | "lctrl" | "control" => mods |= MOD_LCTRL,
            "rctrl" => mods |= MOD_RCTRL,
            "shift" | "lshift" => mods |= MOD_LSHIFT,
            "rshift" => mods |= MOD_RSHIFT,
            "alt" | "lalt" => mods |= MOD_LALT,
            "ralt" | "altgr" => mods |= MOD_RALT,
            "super" | "meta" | "win" | "mod" | "lmeta" => mods |= MOD_LMETA,
            "rmeta" => mods |= MOD_RMETA,
            _ => {
                let code = match lower.as_str() {
                    "esc" | "escape" => KEY_ESC,
                    "enter" | "return" => KEY_ENTER,
                    "tab" => KEY_TAB,
                    "space" => KEY_SPACE,
                    "backspace" | "bs" => KEY_BACKSPACE,
                    "del" | "delete" => KEY_DELETE,
                    "ins" | "insert" => KEY_INSERT,
                    "home" => KEY_HOME,
                    "end" => KEY_END,
                    "pgup" | "pageup" => KEY_PAGEUP,
                    "pgdn" | "pagedown" => KEY_PAGEDOWN,
                    "up" => KEY_UP,
                    "down" => KEY_DOWN,
                    "left" => KEY_LEFT,
                    "right" => KEY_RIGHT,
                    "print" | "prtsc" => KEY_PRINT,
                    "playpause" | "play" => KEY_PLAYPAUSE,
                    "next" | "nextsong" => KEY_NEXTSONG,
                    "prev" | "prevsong" => KEY_PREVIOUSSONG,
                    "volup" | "volumeup" => KEY_VOLUMEUP,
                    "voldown" | "volumedown" => KEY_VOLUMEDOWN,
                    "mute" => KEY_MUTE,
                    "micmute" => KEY_MICMUTE,
                    "f1" => KEY_F1,
                    "f2" => KEY_F2,
                    "f3" => KEY_F3,
                    "f4" => KEY_F4,
                    "f5" => KEY_F5,
                    "f6" => KEY_F6,
                    "f7" => KEY_F7,
                    "f8" => KEY_F8,
                    "f9" => KEY_F9,
                    "f10" => KEY_F10,
                    "f11" => KEY_F11,
                    "f12" => KEY_F12,
                    _ => {
                        let mut chars = lower.chars();
                        let ch = chars.next()?;
                        if chars.next().is_some() {
                            return None;
                        }
                        ascii_to_evdev(ch)?.0
                    }
                };
                if count < 4 {
                    codes[count] = code;
                    count += 1;
                }
            }
        }
    }
    Some((mods, count as u8, codes))
}
