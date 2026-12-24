pub mod crypto;
pub mod device_policy;
pub mod keycode;
pub mod niri;
pub mod wire;

pub const DEFAULT_PORT: u16 = 49152;
pub const DISCOVERY_PORT: u16 = 49153;
pub const PROTO_VERSION: u8 = 1;
pub const MAX_PACKET_SIZE: usize = 1400;
