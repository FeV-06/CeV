use std::os::unix::net::UnixStream;
use std::path::Path;
use wayland_client::{
    Connection, Dispatch, QueueHandle,
    protocol::{wl_pointer, wl_registry},
};
use wayland_protocols_wlr::virtual_pointer::v1::client::{
    zwlr_virtual_pointer_manager_v1, zwlr_virtual_pointer_v1,
};
pub struct Pointer {
    connection: Connection,
    pointer: zwlr_virtual_pointer_v1::ZwlrVirtualPointerV1,
}
struct State {
    manager: Option<zwlr_virtual_pointer_manager_v1::ZwlrVirtualPointerManagerV1>,
}
impl Dispatch<wl_registry::WlRegistry, ()> for State {
    fn event(
        state: &mut Self,
        registry: &wl_registry::WlRegistry,
        event: wl_registry::Event,
        _: &(),
        _: &Connection,
        qh: &QueueHandle<Self>,
    ) {
        if let wl_registry::Event::Global {
            name,
            interface,
            version,
        } = event
        {
            if interface == "zwlr_virtual_pointer_manager_v1" {
                state.manager = Some(registry.bind(name, version.min(2), qh, ()));
            }
        }
    }
}
impl Dispatch<zwlr_virtual_pointer_manager_v1::ZwlrVirtualPointerManagerV1, ()> for State {
    fn event(
        _: &mut Self,
        _: &zwlr_virtual_pointer_manager_v1::ZwlrVirtualPointerManagerV1,
        _: zwlr_virtual_pointer_manager_v1::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
    }
}
impl Dispatch<zwlr_virtual_pointer_v1::ZwlrVirtualPointerV1, ()> for State {
    fn event(
        _: &mut Self,
        _: &zwlr_virtual_pointer_v1::ZwlrVirtualPointerV1,
        _: zwlr_virtual_pointer_v1::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
    }
}
impl Pointer {
    pub fn connect(path: &Path) -> Result<Self, String> {
        let sock = UnixStream::connect(path).map_err(|e| e.to_string())?;
        sock.set_read_timeout(Some(std::time::Duration::from_secs(3)))
            .map_err(|e| e.to_string())?;
        sock.set_write_timeout(Some(std::time::Duration::from_secs(3)))
            .map_err(|e| e.to_string())?;
        let connection = Connection::from_socket(sock).map_err(|e| e.to_string())?;
        let mut queue = connection.new_event_queue();
        let qh = queue.handle();
        connection.display().get_registry(&qh, ());
        let mut state = State { manager: None };
        queue.roundtrip(&mut state).map_err(|e| e.to_string())?;
        let manager = state.manager.ok_or("virtual pointer unsupported")?;
        let pointer = manager.create_virtual_pointer(None, &qh, ());
        connection.flush().map_err(|e| e.to_string())?;
        Ok(Self {
            connection,
            pointer,
        })
    }
    pub fn scroll(&self, amount: i32) -> Result<(), String> {
        self.pointer.axis(
            0,
            wl_pointer::Axis::VerticalScroll,
            amount.clamp(-120, 120) as f64,
        );
        self.pointer.frame();
        self.connection.flush().map_err(|e| e.to_string())
    }
    pub fn drag(&self, x1: u32, y1: u32, x2: u32, y2: u32) -> Result<(), String> {
        self.pointer.motion_absolute(0, x1, y1, 65535, 65535);
        self.pointer.frame();
        self.pointer
            .button(0, 272, wl_pointer::ButtonState::Pressed);
        self.pointer.frame();
        self.pointer.motion_absolute(1, x2, y2, 65535, 65535);
        self.pointer.frame();
        self.pointer
            .button(2, 272, wl_pointer::ButtonState::Released);
        self.pointer.frame();
        self.connection.flush().map_err(|e| e.to_string())
    }
    pub fn right_click(&self) -> Result<(), String> {
        self.pointer
            .button(0, 273, wl_pointer::ButtonState::Pressed);
        self.pointer.frame();
        self.pointer
            .button(0, 273, wl_pointer::ButtonState::Released);
        self.pointer.frame();
        self.connection.flush().map_err(|e| e.to_string())
    }
    pub fn click(&self, x: u32, y: u32) -> Result<(), String> {
        self.pointer
            .motion_absolute(0, x.min(65535), y.min(65535), 65535, 65535);
        self.pointer.frame();
        self.pointer
            .button(0, 272, wl_pointer::ButtonState::Pressed);
        self.pointer.frame();
        self.pointer
            .button(0, 272, wl_pointer::ButtonState::Released);
        self.pointer.frame();
        self.connection.flush().map_err(|e| e.to_string())
    }
    pub fn right_click_at(&self, x: u32, y: u32) -> Result<(), String> {
        self.pointer
            .motion_absolute(0, x.min(65535), y.min(65535), 65535, 65535);
        self.pointer.frame();
        self.pointer
            .button(0, 273, wl_pointer::ButtonState::Pressed);
        self.pointer.frame();
        self.pointer
            .button(0, 273, wl_pointer::ButtonState::Released);
        self.pointer.frame();
        self.connection.flush().map_err(|e| e.to_string())
    }
    pub fn motion(&self, dx: f64, dy: f64) -> Result<(), String> {
        self.pointer.motion(0, dx, dy);
        self.pointer.frame();
        self.connection.flush().map_err(|e| e.to_string())
    }
    /// Move the virtual pointer to absolute normalized coordinates without clicking.
    pub fn motion_absolute(&self, x: u32, y: u32) -> Result<(), String> {
        self.pointer
            .motion_absolute(0, x.min(65535), y.min(65535), 65535, 65535);
        self.pointer.frame();
        self.connection.flush().map_err(|e| e.to_string())
    }
    pub fn left_click(&self) -> Result<(), String> {
        self.pointer
            .button(0, 272, wl_pointer::ButtonState::Pressed);
        self.pointer.frame();
        self.pointer
            .button(0, 272, wl_pointer::ButtonState::Released);
        self.pointer.frame();
        self.connection.flush().map_err(|e| e.to_string())
    }
    /// Press or release one evdev button code (272 left, 273 right, 274 middle,
    /// 275 side/back, 276 extra/forward) without releasing it.
    pub fn hold(&self, button: u32, pressed: bool) -> Result<(), String> {
        self.pointer.button(
            0,
            button,
            if pressed {
                wl_pointer::ButtonState::Pressed
            } else {
                wl_pointer::ButtonState::Released
            },
        );
        self.pointer.frame();
        self.connection.flush().map_err(|e| e.to_string())
    }
}
