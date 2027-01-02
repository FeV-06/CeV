use crate::niri::NiriActionId;

pub const DISCOVERY_MAGIC: &[u8; 11] = b"CEV_DISC_V1";

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum WireError {
    BufferTooSmall,
    Truncated,
    UnknownType(u8),
    InvalidUtf8,
    InvalidAction(u16),
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum MouseButton {
    Left = 0,
    Right = 1,
    Middle = 2,
    Side = 3,
    Extra = 4,
}

impl MouseButton {
    pub const fn from_u8(v: u8) -> Option<Self> {
        match v {
            0 => Some(Self::Left),
            1 => Some(Self::Right),
            2 => Some(Self::Middle),
            3 => Some(Self::Side),
            4 => Some(Self::Extra),
            _ => None,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum MediaCmd {
    PlayPause = 1,
    Next = 2,
    Prev = 3,
    MuteToggle = 4,
    MicMuteToggle = 5,
    SetVolume = 6,
    VolUp = 7,
    VolDown = 8,
}

impl MediaCmd {
    pub const fn from_u8(v: u8) -> Option<Self> {
        match v {
            1 => Some(Self::PlayPause),
            2 => Some(Self::Next),
            3 => Some(Self::Prev),
            4 => Some(Self::MuteToggle),
            5 => Some(Self::MicMuteToggle),
            6 => Some(Self::SetVolume),
            7 => Some(Self::VolUp),
            8 => Some(Self::VolDown),
            _ => None,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Frame<'a> {
    /// Sub-pixel mouse delta in 1/16th pixel units (Q12.4 fixed point).
    MouseMove { dx_q4: i16, dy_q4: i16 },
    /// Mouse button press/release.
    MouseButton { button: MouseButton, pressed: bool },
    /// High-resolution scroll delta (120 = 1 wheel notch).
    MouseScroll { dx_hi: i16, dy_hi: i16 },
    /// Raw Linux evdev key event (`state`: 0=up, 1=down, 2=repeat).
    KeyEvent { code: u16, state: u8 },
    /// Atomic key chord (`mods` bitmask + up to 4 evdev keycodes).
    KeyCombo {
        mods: u8,
        count: u8,
        codes: [u16; 4],
    },
    /// Arbitrary UTF-8 text input.
    TextInput { text: &'a str },
    /// Direct Niri compositor IPC action.
    NiriAction {
        action: NiriActionId,
        arg_i32: i32,
        arg_str: &'a str,
    },
    /// Trigger a named macro configured on the desktop daemon.
    MacroTrigger { name: &'a str },
    /// Latency probe.
    Ping { client_ts_us: u64 },
    /// Latency probe reply.
    Pong { client_ts_us: u64, caps: u32 },
    /// Client session hello.
    Hello { proto_ver: u8, client_name: &'a str },
    /// Server session welcome.
    Welcome {
        server_name: &'a str,
        niri_available: bool,
        caps: u32,
    },
    /// Server -> Client live Niri + macro state JSON snapshot.
    StateSync { json: &'a str },
    /// Release all currently held keys, modifiers, and mouse buttons.
    ReleaseAll,
    /// Client -> Server media & PipeWire audio control.
    MediaControl { cmd: MediaCmd, value: u8 },
    /// Server -> Client live media & PipeWire audio state JSON snapshot.
    MediaSync { json: &'a str },
    /// Client -> Server warp cursor to center of focused monitor.
    CenterCursor,
    /// Client -> Server request to pull focused GUI text box contents.
    PullText,
    /// Server -> Client text cursor/focus desync or pulled text JSON payload.
    TextSync { json: &'a str },
    /// Client -> Server move text cursor by `delta` characters (<0 left, >0 right).
    MoveCursor { delta: i32 },
    /// Client -> Server foreground/active state hint (suppresses background telemetry pushes).
    ClientState { active: bool },
    /// Client -> Server 2-finger pinch zoom (`delta_hi` > 0 zoom in, < 0 zoom out; `phase`: 0=step, 1=start, 2=end).
    PinchZoom { delta_hi: i16, phase: u8 },
    /// Client -> Server raw multitouch event for the virtual touchscreen.
    /// `phase`: 0=down, 1=move, 2=up, 3=cancel-all. `x`/`y` are normalized 0..65535.
    Touch {
        phase: u8,
        slot: u8,
        x: u16,
        y: u16,
    },
    /// Server -> Client chunk of one encoded video access unit (Annex-B).
    /// `flags` bit0 = keyframe; `codec` 0 = H.264 Annex-B, 1 = HEVC Annex-B.
    VideoChunk {
        seq: u32,
        flags: u8,
        codec: u8,
        chunk_index: u16,
        chunk_count: u16,
        payload: &'a [u8],
    },
}

/// Maximum video payload carried in a single TCP `VideoChunk` frame (wire frame limit is u16).
pub const VIDEO_CHUNK_MAX: usize = 60_000;
/// Maximum video payload carried in a single UDP `VideoChunk` datagram.
/// Sized to stay strictly under Tailscale's 1280-byte MTU after inner IP/UDP, CeV 0xC2 AEAD
/// (14B header + 16B tag), and VideoChunk header (13B) with headroom (1152 + 71 = 1223 < 1280).
pub const VIDEO_UDP_CHUNK_MAX: usize = 1152;
pub const VIDEO_FLAG_KEYFRAME: u8 = 0x01;
pub const VIDEO_CODEC_H264: u8 = 0;
pub const VIDEO_CODEC_HEVC: u8 = 1;

impl<'a> Frame<'a> {
    pub fn encode(&self, out: &mut [u8]) -> Result<usize, WireError> {
        match self {
            Frame::MouseMove { dx_q4, dy_q4 } => {
                if out.len() < 5 {
                    return Err(WireError::BufferTooSmall);
                }
                out[0] = 0x01;
                out[1..3].copy_from_slice(&dx_q4.to_le_bytes());
                out[3..5].copy_from_slice(&dy_q4.to_le_bytes());
                Ok(5)
            }
            Frame::MouseButton { button, pressed } => {
                if out.len() < 3 {
                    return Err(WireError::BufferTooSmall);
                }
                out[0] = 0x02;
                out[1] = *button as u8;
                out[2] = u8::from(*pressed);
                Ok(3)
            }
            Frame::MouseScroll { dx_hi, dy_hi } => {
                if out.len() < 5 {
                    return Err(WireError::BufferTooSmall);
                }
                out[0] = 0x03;
                out[1..3].copy_from_slice(&dx_hi.to_le_bytes());
                out[3..5].copy_from_slice(&dy_hi.to_le_bytes());
                Ok(5)
            }
            Frame::KeyEvent { code, state } => {
                if out.len() < 4 {
                    return Err(WireError::BufferTooSmall);
                }
                out[0] = 0x04;
                out[1..3].copy_from_slice(&code.to_le_bytes());
                out[3] = *state;
                Ok(4)
            }
            Frame::KeyCombo { mods, count, codes } => {
                if out.len() < 11 {
                    return Err(WireError::BufferTooSmall);
                }
                out[0] = 0x05;
                out[1] = *mods;
                out[2] = (*count).min(4);
                for i in 0..4 {
                    let off = 3 + i * 2;
                    out[off..off + 2].copy_from_slice(&codes[i].to_le_bytes());
                }
                Ok(11)
            }
            Frame::TextInput { text } => {
                let b = text.as_bytes();
                let total = 3 + b.len();
                if out.len() < total || b.len() > u16::MAX as usize {
                    return Err(WireError::BufferTooSmall);
                }
                out[0] = 0x06;
                out[1..3].copy_from_slice(&(b.len() as u16).to_le_bytes());
                out[3..total].copy_from_slice(b);
                Ok(total)
            }
            Frame::NiriAction {
                action,
                arg_i32,
                arg_str,
            } => {
                let b = arg_str.as_bytes();
                let total = 9 + b.len();
                if out.len() < total || b.len() > u16::MAX as usize {
                    return Err(WireError::BufferTooSmall);
                }
                out[0] = 0x07;
                out[1..3].copy_from_slice(&(*action as u16).to_le_bytes());
                out[3..7].copy_from_slice(&arg_i32.to_le_bytes());
                out[7..9].copy_from_slice(&(b.len() as u16).to_le_bytes());
                out[9..total].copy_from_slice(b);
                Ok(total)
            }
            Frame::MacroTrigger { name } => {
                let b = name.as_bytes();
                let total = 2 + b.len();
                if out.len() < total || b.len() > u8::MAX as usize {
                    return Err(WireError::BufferTooSmall);
                }
                out[0] = 0x08;
                out[1] = b.len() as u8;
                out[2..total].copy_from_slice(b);
                Ok(total)
            }
            Frame::Ping { client_ts_us } => {
                if out.len() < 9 {
                    return Err(WireError::BufferTooSmall);
                }
                out[0] = 0x09;
                out[1..9].copy_from_slice(&client_ts_us.to_le_bytes());
                Ok(9)
            }
            Frame::Pong { client_ts_us, caps } => {
                if out.len() < 13 {
                    return Err(WireError::BufferTooSmall);
                }
                out[0] = 0x0A;
                out[1..9].copy_from_slice(&client_ts_us.to_le_bytes());
                out[9..13].copy_from_slice(&caps.to_le_bytes());
                Ok(13)
            }
            Frame::Hello {
                proto_ver,
                client_name,
            } => {
                let b = client_name.as_bytes();
                let total = 3 + b.len();
                if out.len() < total || b.len() > u8::MAX as usize {
                    return Err(WireError::BufferTooSmall);
                }
                out[0] = 0x0B;
                out[1] = *proto_ver;
                out[2] = b.len() as u8;
                out[3..total].copy_from_slice(b);
                Ok(total)
            }
            Frame::Welcome {
                server_name,
                niri_available,
                caps,
            } => {
                let b = server_name.as_bytes();
                let total = 7 + b.len();
                if out.len() < total || b.len() > u8::MAX as usize {
                    return Err(WireError::BufferTooSmall);
                }
                out[0] = 0x0C;
                out[1] = u8::from(*niri_available);
                out[2..6].copy_from_slice(&caps.to_le_bytes());
                out[6] = b.len() as u8;
                out[7..total].copy_from_slice(b);
                Ok(total)
            }
            Frame::StateSync { json } => {
                let b = json.as_bytes();
                let total = 3 + b.len();
                if out.len() < total || b.len() > u16::MAX as usize {
                    return Err(WireError::BufferTooSmall);
                }
                out[0] = 0x10;
                out[1..3].copy_from_slice(&(b.len() as u16).to_le_bytes());
                out[3..total].copy_from_slice(b);
                Ok(total)
            }
            Frame::ReleaseAll => {
                if out.is_empty() {
                    return Err(WireError::BufferTooSmall);
                }
                out[0] = 0x11;
                Ok(1)
            }
            Frame::MediaControl { cmd, value } => {
                if out.len() < 3 {
                    return Err(WireError::BufferTooSmall);
                }
                out[0] = 0x0D;
                out[1] = *cmd as u8;
                out[2] = *value;
                Ok(3)
            }
            Frame::MediaSync { json } => {
                let b = json.as_bytes();
                let total = 3 + b.len();
                if out.len() < total || b.len() > u16::MAX as usize {
                    return Err(WireError::BufferTooSmall);
                }
                out[0] = 0x12;
                out[1..3].copy_from_slice(&(b.len() as u16).to_le_bytes());
                out[3..total].copy_from_slice(b);
                Ok(total)
            }
            Frame::CenterCursor => {
                if out.is_empty() {
                    return Err(WireError::BufferTooSmall);
                }
                out[0] = 0x13;
                Ok(1)
            }
            Frame::PullText => {
                if out.is_empty() {
                    return Err(WireError::BufferTooSmall);
                }
                out[0] = 0x14;
                Ok(1)
            }
            Frame::TextSync { json } => {
                let b = json.as_bytes();
                let total = 3 + b.len();
                if out.len() < total || b.len() > u16::MAX as usize {
                    return Err(WireError::BufferTooSmall);
                }
                out[0] = 0x15;
                out[1..3].copy_from_slice(&(b.len() as u16).to_le_bytes());
                out[3..total].copy_from_slice(b);
                Ok(total)
            }
            Frame::MoveCursor { delta } => {
                if out.len() < 5 {
                    return Err(WireError::BufferTooSmall);
                }
                out[0] = 0x16;
                out[1..5].copy_from_slice(&delta.to_le_bytes());
                Ok(5)
            }
            Frame::ClientState { active } => {
                if out.len() < 2 {
                    return Err(WireError::BufferTooSmall);
                }
                out[0] = 0x17;
                out[1] = u8::from(*active);
                Ok(2)
            }
            Frame::PinchZoom { delta_hi, phase } => {
                if out.len() < 4 {
                    return Err(WireError::BufferTooSmall);
                }
                out[0] = 0x18;
                out[1..3].copy_from_slice(&delta_hi.to_le_bytes());
                out[3] = *phase;
                Ok(4)
            }
            Frame::VideoChunk {
                seq,
                flags,
                codec,
                chunk_index,
                chunk_count,
                payload,
            } => {
                let len = payload.len();
                let total = 13 + len;
                if len > VIDEO_CHUNK_MAX || out.len() < total {
                    return Err(WireError::BufferTooSmall);
                }
                out[0] = 0x19;
                out[1..5].copy_from_slice(&seq.to_le_bytes());
                out[5] = *flags;
                out[6] = *codec;
                out[7..9].copy_from_slice(&chunk_index.to_le_bytes());
                out[9..11].copy_from_slice(&chunk_count.to_le_bytes());
                out[11..13].copy_from_slice(&(len as u16).to_le_bytes());
                out[13..total].copy_from_slice(payload);
                Ok(total)
            }
            Frame::Touch {
                phase,
                slot,
                x,
                y,
            } => {
                if out.len() < 7 {
                    return Err(WireError::BufferTooSmall);
                }
                out[0] = 0x1A;
                out[1] = *phase;
                out[2] = *slot;
                out[3..5].copy_from_slice(&x.to_le_bytes());
                out[5..7].copy_from_slice(&y.to_le_bytes());
                Ok(7)
            }
        }
    }

    pub fn decode(buf: &'a [u8]) -> Result<Self, WireError> {
        if buf.is_empty() {
            return Err(WireError::Truncated);
        }
        match buf[0] {
            0x01 => {
                if buf.len() < 5 {
                    return Err(WireError::Truncated);
                }
                Ok(Frame::MouseMove {
                    dx_q4: i16::from_le_bytes([buf[1], buf[2]]),
                    dy_q4: i16::from_le_bytes([buf[3], buf[4]]),
                })
            }
            0x02 => {
                if buf.len() < 3 {
                    return Err(WireError::Truncated);
                }
                let button = MouseButton::from_u8(buf[1]).ok_or(WireError::Truncated)?;
                Ok(Frame::MouseButton {
                    button,
                    pressed: buf[2] != 0,
                })
            }
            0x03 => {
                if buf.len() < 5 {
                    return Err(WireError::Truncated);
                }
                Ok(Frame::MouseScroll {
                    dx_hi: i16::from_le_bytes([buf[1], buf[2]]),
                    dy_hi: i16::from_le_bytes([buf[3], buf[4]]),
                })
            }
            0x04 => {
                if buf.len() < 4 {
                    return Err(WireError::Truncated);
                }
                Ok(Frame::KeyEvent {
                    code: u16::from_le_bytes([buf[1], buf[2]]),
                    state: buf[3],
                })
            }
            0x05 => {
                if buf.len() < 11 {
                    return Err(WireError::Truncated);
                }
                let mut codes = [0u16; 4];
                for i in 0..4 {
                    let off = 3 + i * 2;
                    codes[i] = u16::from_le_bytes([buf[off], buf[off + 1]]);
                }
                Ok(Frame::KeyCombo {
                    mods: buf[1],
                    count: buf[2].min(4),
                    codes,
                })
            }
            0x06 => {
                if buf.len() < 3 {
                    return Err(WireError::Truncated);
                }
                let len = u16::from_le_bytes([buf[1], buf[2]]) as usize;
                if buf.len() < 3 + len {
                    return Err(WireError::Truncated);
                }
                let text =
                    core::str::from_utf8(&buf[3..3 + len]).map_err(|_| WireError::InvalidUtf8)?;
                Ok(Frame::TextInput { text })
            }
            0x07 => {
                if buf.len() < 9 {
                    return Err(WireError::Truncated);
                }
                let raw_action = u16::from_le_bytes([buf[1], buf[2]]);
                let action = NiriActionId::from_u16(raw_action)
                    .ok_or(WireError::InvalidAction(raw_action))?;
                let arg_i32 = i32::from_le_bytes([buf[3], buf[4], buf[5], buf[6]]);
                let len = u16::from_le_bytes([buf[7], buf[8]]) as usize;
                if buf.len() < 9 + len {
                    return Err(WireError::Truncated);
                }
                let arg_str =
                    core::str::from_utf8(&buf[9..9 + len]).map_err(|_| WireError::InvalidUtf8)?;
                Ok(Frame::NiriAction {
                    action,
                    arg_i32,
                    arg_str,
                })
            }
            0x08 => {
                if buf.len() < 2 {
                    return Err(WireError::Truncated);
                }
                let len = buf[1] as usize;
                if buf.len() < 2 + len {
                    return Err(WireError::Truncated);
                }
                let name =
                    core::str::from_utf8(&buf[2..2 + len]).map_err(|_| WireError::InvalidUtf8)?;
                Ok(Frame::MacroTrigger { name })
            }
            0x09 => {
                if buf.len() < 9 {
                    return Err(WireError::Truncated);
                }
                let mut ts = [0u8; 8];
                ts.copy_from_slice(&buf[1..9]);
                Ok(Frame::Ping {
                    client_ts_us: u64::from_le_bytes(ts),
                })
            }
            0x0A => {
                if buf.len() < 13 {
                    return Err(WireError::Truncated);
                }
                let mut ts = [0u8; 8];
                ts.copy_from_slice(&buf[1..9]);
                let caps = u32::from_le_bytes([buf[9], buf[10], buf[11], buf[12]]);
                Ok(Frame::Pong {
                    client_ts_us: u64::from_le_bytes(ts),
                    caps,
                })
            }
            0x0B => {
                if buf.len() < 3 {
                    return Err(WireError::Truncated);
                }
                let len = buf[2] as usize;
                if buf.len() < 3 + len {
                    return Err(WireError::Truncated);
                }
                let client_name =
                    core::str::from_utf8(&buf[3..3 + len]).map_err(|_| WireError::InvalidUtf8)?;
                Ok(Frame::Hello {
                    proto_ver: buf[1],
                    client_name,
                })
            }
            0x0C => {
                if buf.len() < 7 {
                    return Err(WireError::Truncated);
                }
                let len = buf[6] as usize;
                if buf.len() < 7 + len {
                    return Err(WireError::Truncated);
                }
                let server_name =
                    core::str::from_utf8(&buf[7..7 + len]).map_err(|_| WireError::InvalidUtf8)?;
                Ok(Frame::Welcome {
                    server_name,
                    niri_available: buf[1] != 0,
                    caps: u32::from_le_bytes([buf[2], buf[3], buf[4], buf[5]]),
                })
            }
            0x10 => {
                if buf.len() < 3 {
                    return Err(WireError::Truncated);
                }
                let len = u16::from_le_bytes([buf[1], buf[2]]) as usize;
                if buf.len() < 3 + len {
                    return Err(WireError::Truncated);
                }
                let json =
                    core::str::from_utf8(&buf[3..3 + len]).map_err(|_| WireError::InvalidUtf8)?;
                Ok(Frame::StateSync { json })
            }
            0x11 => Ok(Frame::ReleaseAll),
            0x0D => {
                if buf.len() < 3 {
                    return Err(WireError::Truncated);
                }
                let cmd = MediaCmd::from_u8(buf[1]).ok_or(WireError::Truncated)?;
                Ok(Frame::MediaControl { cmd, value: buf[2] })
            }
            0x12 => {
                if buf.len() < 3 {
                    return Err(WireError::Truncated);
                }
                let len = u16::from_le_bytes([buf[1], buf[2]]) as usize;
                if buf.len() < 3 + len {
                    return Err(WireError::Truncated);
                }
                let json =
                    core::str::from_utf8(&buf[3..3 + len]).map_err(|_| WireError::InvalidUtf8)?;
                Ok(Frame::MediaSync { json })
            }
            0x13 => Ok(Frame::CenterCursor),
            0x14 => Ok(Frame::PullText),
            0x15 => {
                if buf.len() < 3 {
                    return Err(WireError::Truncated);
                }
                let len = u16::from_le_bytes([buf[1], buf[2]]) as usize;
                if buf.len() < 3 + len {
                    return Err(WireError::Truncated);
                }
                let json =
                    core::str::from_utf8(&buf[3..3 + len]).map_err(|_| WireError::InvalidUtf8)?;
                Ok(Frame::TextSync { json })
            }
            0x16 => {
                if buf.len() < 5 {
                    return Err(WireError::Truncated);
                }
                Ok(Frame::MoveCursor {
                    delta: i32::from_le_bytes([buf[1], buf[2], buf[3], buf[4]]),
                })
            }
            0x17 => {
                if buf.len() < 2 {
                    return Err(WireError::Truncated);
                }
                Ok(Frame::ClientState {
                    active: buf[1] != 0,
                })
            }
            0x18 => {
                if buf.len() < 4 {
                    return Err(WireError::Truncated);
                }
                Ok(Frame::PinchZoom {
                    delta_hi: i16::from_le_bytes([buf[1], buf[2]]),
                    phase: buf[3],
                })
            }
            0x19 => {
                if buf.len() < 13 {
                    return Err(WireError::Truncated);
                }
                let len = u16::from_le_bytes([buf[11], buf[12]]) as usize;
                if len > VIDEO_CHUNK_MAX || buf.len() < 13 + len {
                    return Err(WireError::Truncated);
                }
                Ok(Frame::VideoChunk {
                    seq: u32::from_le_bytes([buf[1], buf[2], buf[3], buf[4]]),
                    flags: buf[5],
                    codec: buf[6],
                    chunk_index: u16::from_le_bytes([buf[7], buf[8]]),
                    chunk_count: u16::from_le_bytes([buf[9], buf[10]]),
                    payload: &buf[13..13 + len],
                })
            }
            0x1A => {
                if buf.len() < 7 {
                    return Err(WireError::Truncated);
                }
                Ok(Frame::Touch {
                    phase: buf[1],
                    slot: buf[2],
                    x: u16::from_le_bytes([buf[3], buf[4]]),
                    y: u16::from_le_bytes([buf[5], buf[6]]),
                })
            }
            other => Err(WireError::UnknownType(other)),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn roundtrip_frames() {
        let mut buf = [0u8; 256];
        let frames = [
            Frame::MouseMove {
                dx_q4: -123,
                dy_q4: 456,
            },
            Frame::MouseButton {
                button: MouseButton::Right,
                pressed: true,
            },
            Frame::MouseScroll {
                dx_hi: -60,
                dy_hi: 120,
            },
            Frame::KeyEvent { code: 30, state: 1 },
            Frame::KeyCombo {
                mods: 0x09,
                count: 2,
                codes: [16, 28, 0, 0],
            },
            Frame::TextInput {
                text: "hello niri 🚀",
            },
            Frame::NiriAction {
                action: NiriActionId::FocusWorkspaceIndex,
                arg_i32: 3,
                arg_str: "",
            },
            Frame::MacroTrigger { name: "term" },
            Frame::Ping {
                client_ts_us: 999_123,
            },
            Frame::ReleaseAll,
            Frame::MediaControl {
                cmd: MediaCmd::SetVolume,
                value: 75,
            },
            Frame::MediaSync {
                json: "{\"volume_pct\":75,\"muted\":false}",
            },
            Frame::NiriAction {
                action: NiriActionId::OutputTransform,
                arg_i32: 0,
                arg_str: "cycle",
            },
            Frame::NiriAction {
                action: NiriActionId::ToggleSpecialWorkspace,
                arg_i32: 0,
                arg_str: "scratch",
            },
            Frame::NiriAction {
                action: NiriActionId::PinWindow,
                arg_i32: 0,
                arg_str: "",
            },
            Frame::NiriAction {
                action: NiriActionId::ToggleSplit,
                arg_i32: 0,
                arg_str: "",
            },
            Frame::CenterCursor,
            Frame::PullText,
            Frame::TextSync {
                json: "{\"kind\":\"desync\",\"reason\":\"desktop_input\"}",
            },
            Frame::MoveCursor { delta: -14 },
            Frame::ClientState { active: false },
            Frame::ClientState { active: true },
            Frame::PinchZoom {
                delta_hi: 120,
                phase: 1,
            },
            Frame::PinchZoom {
                delta_hi: -60,
                phase: 0,
            },
            Frame::PinchZoom {
                delta_hi: 0,
                phase: 2,
            },
            Frame::VideoChunk {
                seq: 7,
                flags: VIDEO_FLAG_KEYFRAME,
                codec: VIDEO_CODEC_H264,
                chunk_index: 0,
                chunk_count: 1,
                payload: &[0, 0, 0, 1, 0x09, 0xf0],
            },
            Frame::VideoChunk {
                seq: u32::MAX,
                flags: 0,
                codec: VIDEO_CODEC_H264,
                chunk_index: 3,
                chunk_count: 4,
                payload: &[],
            },
            Frame::Touch {
                phase: 1,
                slot: 9,
                x: 0,
                y: 65535,
            },
            Frame::Touch {
                phase: 3,
                slot: 0,
                x: 32768,
                y: 1,
            },
        ];
        for f in frames {
            let n = f.encode(&mut buf).unwrap();
            let decoded = Frame::decode(&buf[..n]).unwrap();
            assert_eq!(decoded, f);
        }
    }
}
