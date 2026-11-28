use std::fs;
use std::os::unix::fs::PermissionsExt;
use std::path::PathBuf;

use cev_proto::crypto::{decode_hex_32, encode_hex, random_bytes};
use cev_proto::{DEFAULT_PORT, DISCOVERY_PORT};
use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
pub enum MacroAction {
    Niri {
        action: String,
        #[serde(default)]
        arg: Option<String>,
    },
    Combo {
        keys: String,
    },
    SpawnSh {
        cmd: String,
    },
    Hypr {
        dispatcher: String,
        #[serde(default)]
        arg: Option<String>,
    },
    Text {
        text: String,
    },
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct MacroDef {
    pub name: String,
    pub label: String,
    #[serde(flatten)]
    pub action: MacroAction,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(default)]
pub struct CeVConfig {
    pub port: u16,
    pub discovery_port: u16,
    pub discoverable: bool,
    pub mouse_sensitivity: f32,
    pub scroll_sensitivity: f32,
    pub natural_scroll: bool,
    pub macros: Vec<MacroDef>,
}

impl Default for CeVConfig {
    fn default() -> Self {
        Self {
            port: DEFAULT_PORT,
            discovery_port: DISCOVERY_PORT,
            discoverable: true,
            mouse_sensitivity: 1.0,
            scroll_sensitivity: 1.0,
            natural_scroll: false,
            macros: default_macros(),
        }
    }
}

fn default_macros() -> Vec<MacroDef> {
    vec![
        MacroDef {
            name: "overview".into(),
            label: "Overview".into(),
            action: MacroAction::Niri {
                action: "toggle-overview".into(),
                arg: None,
            },
        },
        MacroDef {
            name: "term".into(),
            label: "Terminal".into(),
            action: MacroAction::SpawnSh {
                cmd: "ryoku-app terminal".into(),
            },
        },
        MacroDef {
            name: "launcher".into(),
            label: "Launcher".into(),
            action: MacroAction::SpawnSh {
                cmd: "ryoku-shell launcher".into(),
            },
        },
        MacroDef {
            name: "clipboard".into(),
            label: "Clipboard".into(),
            action: MacroAction::SpawnSh {
                cmd: "ryoku-shell clipboard".into(),
            },
        },
        MacroDef {
            name: "screenshot".into(),
            label: "Screenshot".into(),
            action: MacroAction::Niri {
                action: "screenshot".into(),
                arg: None,
            },
        },
        MacroDef {
            name: "close".into(),
            label: "Close Win".into(),
            action: MacroAction::Niri {
                action: "close-window".into(),
                arg: None,
            },
        },
        MacroDef {
            name: "maximize".into(),
            label: "Max Col".into(),
            action: MacroAction::Niri {
                action: "maximize-column".into(),
                arg: None,
            },
        },
        MacroDef {
            name: "fullscreen".into(),
            label: "Fullscreen".into(),
            action: MacroAction::Niri {
                action: "fullscreen-window".into(),
                arg: None,
            },
        },
        MacroDef {
            name: "center".into(),
            label: "Center Col".into(),
            action: MacroAction::Niri {
                action: "center-column".into(),
                arg: None,
            },
        },
        MacroDef {
            name: "float".into(),
            label: "Float".into(),
            action: MacroAction::Niri {
                action: "toggle-window-floating".into(),
                arg: None,
            },
        },
        MacroDef {
            name: "copy".into(),
            label: "Copy".into(),
            action: MacroAction::Combo {
                keys: "Ctrl+C".into(),
            },
        },
        MacroDef {
            name: "paste".into(),
            label: "Paste".into(),
            action: MacroAction::Combo {
                keys: "Ctrl+V".into(),
            },
        },
        MacroDef {
            name: "undo".into(),
            label: "Undo".into(),
            action: MacroAction::Combo {
                keys: "Ctrl+Z".into(),
            },
        },
        MacroDef {
            name: "play_pause".into(),
            label: "Play/Pause".into(),
            action: MacroAction::Combo {
                keys: "PlayPause".into(),
            },
        },
        MacroDef {
            name: "vol_down".into(),
            label: "Vol -".into(),
            action: MacroAction::Combo {
                keys: "VolDown".into(),
            },
        },
        MacroDef {
            name: "vol_up".into(),
            label: "Vol +".into(),
            action: MacroAction::Combo {
                keys: "VolUp".into(),
            },
        },
        MacroDef {
            name: "mute".into(),
            label: "Mute".into(),
            action: MacroAction::Combo {
                keys: "Mute".into(),
            },
        },
        MacroDef {
            name: "lock".into(),
            label: "Lock".into(),
            action: MacroAction::SpawnSh {
                cmd: "ryoku-shell lock".into(),
            },
        },
    ]
}

pub fn config_dir() -> PathBuf {
    if let Some(xdg) = std::env::var_os("XDG_CONFIG_HOME") {
        PathBuf::from(xdg).join("cev")
    } else if let Some(home) = std::env::var_os("HOME") {
        PathBuf::from(home).join(".config").join("cev")
    } else {
        PathBuf::from("/tmp/cev")
    }
}

pub fn control_socket_path() -> PathBuf {
    if let Some(rt) = std::env::var_os("XDG_RUNTIME_DIR") {
        PathBuf::from(rt).join("cevd-ctl.sock")
    } else {
        config_dir().join("cevd-ctl.sock")
    }
}

pub fn load_or_create_config() -> Result<CeVConfig, String> {
    let dir = config_dir();
    fs::create_dir_all(&dir).map_err(|e| format!("create config dir: {e}"))?;
    let path = dir.join("config.toml");
    if path.exists() {
        let raw = fs::read_to_string(&path).map_err(|e| format!("read config.toml: {e}"))?;
        toml::from_str(&raw).map_err(|e| format!("parse config.toml: {e}"))
    } else {
        let cfg = CeVConfig::default();
        let raw = toml::to_string_pretty(&cfg).map_err(|e| format!("serialize config: {e}"))?;
        fs::write(&path, raw).map_err(|e| format!("write config.toml: {e}"))?;
        Ok(cfg)
    }
}

pub fn load_or_create_psk() -> Result<[u8; 32], String> {
    let dir = config_dir();
    fs::create_dir_all(&dir).map_err(|e| format!("create config dir: {e}"))?;
    let path = dir.join("key");
    if path.exists() {
        let raw = fs::read_to_string(&path).map_err(|e| format!("read key: {e}"))?;
        if let Some(k) = decode_hex_32(&raw) {
            return Ok(k);
        }
        return Err(format!("invalid 64-char hex key in {}", path.display()));
    }
    let key = random_bytes::<32>().map_err(|e| format!("rng failed: {e:?}"))?;
    let hex = encode_hex(&key);
    fs::write(&path, format!("{hex}\n")).map_err(|e| format!("write key: {e}"))?;
    let _ = fs::set_permissions(&path, fs::Permissions::from_mode(0o600));
    Ok(key)
}

pub fn rotate_psk() -> Result<[u8; 32], String> {
    let dir = config_dir();
    fs::create_dir_all(&dir).map_err(|e| format!("create config dir: {e}"))?;
    let path = dir.join("key");
    let key = random_bytes::<32>().map_err(|e| format!("rng failed: {e:?}"))?;
    let hex = encode_hex(&key);
    fs::write(&path, format!("{hex}\n")).map_err(|e| format!("write key: {e}"))?;
    let _ = fs::set_permissions(&path, fs::Permissions::from_mode(0o600));
    Ok(key)
}
