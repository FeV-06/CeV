//! Virtual multitouch touchscreen for an existing Wayland desktop (libinput).
//!
//! Wayland has no virtual-touch protocol, so the only way to give niri/Hyprland
//! a real touchscreen is a uinput device with `INPUT_PROP_DIRECT` speaking
//! multitouch protocol B. Coordinates are normalized to 0..65535 and mapped by
//! the compositor to the output that owns the device.

use std::io;

use evdev::uinput::VirtualDevice;
use evdev::{
    AbsInfo, AbsoluteAxisCode, AttributeSet, BusType, EventType, InputEvent, InputId, KeyCode,
    PropType, SynchronizationCode, UinputAbsSetup,
};

pub const MAX_SLOTS: usize = 10;
const AXIS_MAX: i32 = 65535;

pub struct Touchscreen {
    dev: VirtualDevice,
    active: [bool; MAX_SLOTS],
    next_id: i32,
    touching: bool,
}

fn syn() -> InputEvent {
    InputEvent::new(
        EventType::SYNCHRONIZATION.0,
        SynchronizationCode::SYN_REPORT.0,
        0,
    )
}

fn abs(code: AbsoluteAxisCode, value: i32) -> InputEvent {
    InputEvent::new(EventType::ABSOLUTE.0, code.0, value)
}

fn axis(code: AbsoluteAxisCode, max: i32) -> UinputAbsSetup {
    UinputAbsSetup::new(code, AbsInfo::new(0, 0, max, 0, 0, 0))
}

impl Touchscreen {
    pub fn new() -> io::Result<Self> {
        let mut keys = AttributeSet::<KeyCode>::new();
        keys.insert(KeyCode::BTN_TOUCH);

        let mut props = AttributeSet::<PropType>::new();
        props.insert(PropType::DIRECT);

        let dev = VirtualDevice::builder()?
            .name("CeV Virtual Touchscreen")
            .input_id(InputId::new(BusType::BUS_USB, 0x1d6b, 0xce04, 1))
            .with_keys(&keys)?
            .with_properties(&props)?
            .with_absolute_axis(&axis(AbsoluteAxisCode::ABS_X, AXIS_MAX))?
            .with_absolute_axis(&axis(AbsoluteAxisCode::ABS_Y, AXIS_MAX))?
            .with_absolute_axis(&axis(
                AbsoluteAxisCode::ABS_MT_SLOT,
                (MAX_SLOTS - 1) as i32,
            ))?
            .with_absolute_axis(&axis(AbsoluteAxisCode::ABS_MT_TRACKING_ID, AXIS_MAX))?
            .with_absolute_axis(&axis(AbsoluteAxisCode::ABS_MT_POSITION_X, AXIS_MAX))?
            .with_absolute_axis(&axis(AbsoluteAxisCode::ABS_MT_POSITION_Y, AXIS_MAX))?
            .build()?;

        Ok(Self {
            dev,
            active: [false; MAX_SLOTS],
            next_id: 1,
            touching: false,
        })
    }

    fn emit(&mut self, events: &mut Vec<InputEvent>) -> io::Result<()> {
        events.push(syn());
        self.dev.emit(events)
    }

    fn first_active(&self) -> Option<usize> {
        self.active.iter().position(|a| *a)
    }

    fn valid_slot(slot: usize) -> io::Result<()> {
        if slot >= MAX_SLOTS {
            return Err(io::Error::new(io::ErrorKind::InvalidInput, "touch slot"));
        }
        Ok(())
    }

    pub fn down(&mut self, slot: usize, x: i32, y: i32) -> io::Result<()> {
        Self::valid_slot(slot)?;
        let x = x.clamp(0, AXIS_MAX);
        let y = y.clamp(0, AXIS_MAX);
        let first = self.first_active().is_none();
        let id = self.next_id;
        self.next_id = if self.next_id >= AXIS_MAX { 1 } else { self.next_id + 1 };
        self.active[slot] = true;

        let mut ev = Vec::with_capacity(8);
        if first {
            ev.push(InputEvent::new(EventType::KEY.0, KeyCode::BTN_TOUCH.0, 1));
            self.touching = true;
        }
        ev.push(abs(AbsoluteAxisCode::ABS_MT_SLOT, slot as i32));
        ev.push(abs(AbsoluteAxisCode::ABS_MT_TRACKING_ID, id));
        ev.push(abs(AbsoluteAxisCode::ABS_MT_POSITION_X, x));
        ev.push(abs(AbsoluteAxisCode::ABS_MT_POSITION_Y, y));
        if first {
            ev.push(abs(AbsoluteAxisCode::ABS_X, x));
            ev.push(abs(AbsoluteAxisCode::ABS_Y, y));
        }
        self.emit(&mut ev)
    }

    pub fn move_to(&mut self, slot: usize, x: i32, y: i32) -> io::Result<()> {
        Self::valid_slot(slot)?;
        if !self.active[slot] {
            return Ok(());
        }
        let x = x.clamp(0, AXIS_MAX);
        let y = y.clamp(0, AXIS_MAX);
        let mut ev = Vec::with_capacity(6);
        ev.push(abs(AbsoluteAxisCode::ABS_MT_SLOT, slot as i32));
        ev.push(abs(AbsoluteAxisCode::ABS_MT_POSITION_X, x));
        ev.push(abs(AbsoluteAxisCode::ABS_MT_POSITION_Y, y));
        if self.first_active() == Some(slot) {
            ev.push(abs(AbsoluteAxisCode::ABS_X, x));
            ev.push(abs(AbsoluteAxisCode::ABS_Y, y));
        }
        self.emit(&mut ev)
    }

    pub fn up(&mut self, slot: usize) -> io::Result<()> {
        Self::valid_slot(slot)?;
        if !self.active[slot] {
            return Ok(());
        }
        self.active[slot] = false;
        let mut ev = Vec::with_capacity(4);
        ev.push(abs(AbsoluteAxisCode::ABS_MT_SLOT, slot as i32));
        ev.push(abs(AbsoluteAxisCode::ABS_MT_TRACKING_ID, -1));
        if self.first_active().is_none() && self.touching {
            ev.push(InputEvent::new(EventType::KEY.0, KeyCode::BTN_TOUCH.0, 0));
            self.touching = false;
        }
        self.emit(&mut ev)
    }

    pub fn cancel_all(&mut self) -> io::Result<()> {
        let mut ev = Vec::new();
        for slot in 0..MAX_SLOTS {
            if self.active[slot] {
                self.active[slot] = false;
                ev.push(abs(AbsoluteAxisCode::ABS_MT_SLOT, slot as i32));
                ev.push(abs(AbsoluteAxisCode::ABS_MT_TRACKING_ID, -1));
            }
        }
        if self.touching {
            ev.push(InputEvent::new(EventType::KEY.0, KeyCode::BTN_TOUCH.0, 0));
            self.touching = false;
        }
        if ev.is_empty() {
            return Ok(());
        }
        self.emit(&mut ev)
    }
}

impl Drop for Touchscreen {
    fn drop(&mut self) {
        let _ = self.cancel_all();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn creates_direct_multitouch_device() {
        let mut t = match Touchscreen::new() {
            Ok(t) => t,
            Err(_) => return,
        };
        let path = t.dev.get_syspath().expect("syspath");
        let props = std::fs::read_to_string(path.join("properties")).unwrap_or_default();
        let abs = std::fs::read_to_string(path.join("capabilities/abs")).unwrap_or_default();
        eprintln!("touch syspath={} props={} abs={}", path.display(), props.trim(), abs.trim());
        // INPUT_PROP_DIRECT = bit 1 -> 0x2
        assert_eq!(u64::from_str_radix(props.trim(), 16).unwrap_or(0) & 0x2, 0x2);
        // ABS_MT_SLOT (0x2f) and ABS_MT_POSITION_X (0x35) must be advertised.
        let abs_bits = u128::from_str_radix(abs.trim(), 16).unwrap_or(0);
        assert_ne!(abs_bits & (1u128 << 0x2f), 0);
        assert_ne!(abs_bits & (1u128 << 0x35), 0);
        assert_ne!(abs_bits & (1u128 << 0x36), 0);
        assert_ne!(abs_bits & (1u128 << 0x39), 0);
    }

    #[test]
    fn rejects_out_of_range_slots() {
        let mut t = match Touchscreen::new() {
            Ok(t) => t,
            Err(e) => {
                eprintln!("uinput unavailable: {e}");
                return;
            }
        };
        assert!(t.down(MAX_SLOTS, 0, 0).is_err());
        assert!(t.move_to(MAX_SLOTS, 0, 0).is_err());
        assert!(t.up(MAX_SLOTS).is_err());
    }
}
