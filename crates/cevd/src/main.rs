mod compositor;
mod config;
mod couch;
#[allow(dead_code)]
mod device_store;
mod existing_session;
mod x11_desktop;
mod hypr_ipc;
mod input_watch;
mod media;
mod niri_ipc;
mod remote_display;
mod remote_pointer;
mod resume;
mod server;
#[allow(dead_code)]
mod session_manager;
mod setup;
mod touch;
mod uinput_dev;
mod video_capture;
mod video_stream;

use std::io::{BufRead, BufReader, Write};
use std::os::unix::net::UnixStream;
use std::path::PathBuf;
use std::process::Command;

use cev_proto::crypto::decode_hex_32;
use clap::{Parser, Subcommand};

use crate::compositor::{CompositorKind, detect_compositor};
use crate::config::{
    config_dir, control_socket_path, load_or_create_config, load_or_create_psk, rotate_psk,
};
use crate::server::{
    detect_lan_ips, find_adb_bin, print_pairing_banner, read_hostname, run_server,
};
use crate::uinput_dev::VirtualInput;

#[derive(Parser)]
#[command(
    name = "cevd",
    version,
    about = "CeV ultra-low-latency remote input daemon for Arch + Niri / Hyprland"
)]
struct Cli {
    #[command(subcommand)]
    cmd: Option<Cmd>,
}

#[derive(Subcommand)]
enum Cmd {
    /// Run the CeV input daemon (UDP + TCP + Niri IPC)
    Serve {
        #[arg(long)]
        port: Option<u16>,
        /// Open a 6-digit PIN pairing window on startup and print QR/URI
        #[arg(long)]
        pair: bool,
        /// Run `adb reverse tcp:<port> tcp:<port>` on startup for USB mode
        #[arg(long)]
        adb: bool,
        /// Continuously watch for USB ADB devices and auto-forward `tcp:<port>`
        #[arg(long)]
        auto_adb: bool,
        /// Disable LAN UDP discovery responder
        #[arg(long)]
        no_discovery: bool,
    },
    /// Open a pairing window (prints 6-digit PIN, URI, and QR code)
    Pair {
        /// Rotate the persistent 256-bit PSK before pairing (requires daemon restart if running)
        #[arg(long)]
        rotate: bool,
    },
    /// Forward USB ADB port (`adb reverse tcp:<port> tcp:<port>`)
    Adb {
        #[arg(long)]
        port: Option<u16>,
    },
    /// Install and enable the systemd user service (~/.config/systemd/user/cevd.service)
    InstallService {
        #[arg(long)]
        port: Option<u16>,
        /// Disable automatic `adb reverse` watcher in the service
        #[arg(long)]
        no_auto_adb: bool,
        /// Write and enable the unit without starting it immediately
        #[arg(long)]
        no_start: bool,
    },
    /// Stop, disable, and remove the systemd user service
    UninstallService,
    /// Check /dev/uinput, Niri IPC, daemon status, and network interfaces
    Status,
    /// Inspect Couch Mode, or restore the saved desktop without the phone
    Couch {
        #[arg(value_parser = ["status", "desk"], default_value = "status")]
        action: String,
    },
    /// Guided Arch + Niri preflight check, service setup, and pairing QR/PIN
    Setup {
        /// Check prerequisites only without modifying service or opening pairing
        #[arg(long)]
        check: bool,
        /// Skip opening the pairing QR/PIN window at the end
        #[arg(long)]
        no_pair: bool,
        /// Non-interactive mode (auto-enable service, do not pause on prompts)
        #[arg(long, short = 'y')]
        yes: bool,
        #[arg(long)]
        port: Option<u16>,
        /// Disable automatic `adb reverse` watcher in the service
        #[arg(long)]
        no_auto_adb: bool,
    },
    /// List, restrict or revoke paired devices. No grant required after pairing.
    Devices {
        #[arg(value_parser = ["list", "grant", "deny", "revoke"])]
        action: String,
        id: Option<String>,
    },
    /// Verify /dev/uinput virtual mouse/keyboard creation and Niri IPC
    TestInput,
}

fn run_adb_reverse(port: u16) -> Result<(), String> {
    let adb = find_adb_bin().ok_or_else(|| "adb binary not found".to_string())?;
    let spec = format!("tcp:{port}");
    let out = Command::new(adb)
        .args(["reverse", &spec, &spec])
        .output()
        .map_err(|e| format!("failed to run adb: {e}"))?;
    if !out.status.success() {
        let err = String::from_utf8_lossy(&out.stderr);
        return Err(format!("adb reverse failed: {}", err.trim()));
    }
    println!("[cevd] adb reverse {spec} -> {spec} active");
    Ok(())
}

pub(crate) fn systemd_user_unit_path() -> PathBuf {
    if let Some(xdg) = std::env::var_os("XDG_CONFIG_HOME") {
        PathBuf::from(xdg).join("systemd/user/cevd.service")
    } else if let Some(home) = std::env::var_os("HOME") {
        PathBuf::from(home).join(".config/systemd/user/cevd.service")
    } else {
        PathBuf::from("/tmp/cevd.service")
    }
}

pub(crate) fn render_systemd_unit(bin_path: &str, port: u16, auto_adb: bool) -> String {
    let adb_flag = if auto_adb { " --auto-adb" } else { "" };
    format!(
        "[Unit]\n\
         Description=CeV Remote Input & Niri Daemon\n\
         After=network.target\n\
         \n\
         [Service]\n\
         Type=simple\n\
         ExecStart={bin_path} serve --port {port}{adb_flag}\n\
         Restart=on-failure\n\
         RestartSec=2\n\
         \n\
         [Install]\n\
         WantedBy=default.target\n"
    )
}

fn main() {
    let cli = Cli::parse();
    let cmd = cli.cmd.unwrap_or(Cmd::Serve {
        port: None,
        pair: false,
        adb: false,
        auto_adb: false,
        no_discovery: false,
    });

    match cmd {
        Cmd::Serve {
            port,
            pair,
            adb,
            auto_adb,
            no_discovery,
        } => {
            let mut cfg = load_or_create_config().unwrap_or_else(|e| {
                eprintln!("config error: {e}");
                std::process::exit(1);
            });
            if let Some(p) = port {
                cfg.port = p;
            }
            if no_discovery {
                cfg.discoverable = false;
            }
            let psk = load_or_create_psk().unwrap_or_else(|e| {
                eprintln!("key error: {e}");
                std::process::exit(1);
            });
            if adb && !auto_adb {
                if let Err(e) = run_adb_reverse(cfg.port) {
                    eprintln!("[cevd] warning: {e}");
                }
            }
            if let Err(e) = run_server(cfg, psk, pair, auto_adb || adb) {
                eprintln!("fatal: {e}");
                std::process::exit(1);
            }
        }
        Cmd::Pair { rotate } => {
            let cfg = load_or_create_config().unwrap_or_else(|e| {
                eprintln!("config error: {e}");
                std::process::exit(1);
            });
            if rotate {
                if let Err(e) = rotate_psk() {
                    eprintln!("rotate key error: {e}");
                    std::process::exit(1);
                }
                println!(
                    "[cevd] rotated PSK in {}",
                    config_dir().join("key").display()
                );
            }
            let ctl = control_socket_path();
            if let Ok(mut sock) = UnixStream::connect(&ctl) {
                if writeln!(sock, "PAIR").is_ok() {
                    let mut line = String::new();
                    if BufReader::new(sock).read_line(&mut line).is_ok() {
                        if let Ok(v) = serde_json::from_str::<serde_json::Value>(&line) {
                            if v.get("ok").and_then(|x| x.as_bool()) == Some(true) {
                                let pin = v["pin"].as_str().unwrap_or("");
                                let port = v["port"].as_u64().unwrap_or(cfg.port as u64) as u16;
                                let host = v["hostname"].as_str().unwrap_or("arch-niri");
                                let psk_hex = v["psk_hex"].as_str().unwrap_or("");
                                if let Some(psk) = decode_hex_32(psk_hex) {
                                    print_pairing_banner(host, port, &psk, Some(pin));
                                    return;
                                }
                            }
                        }
                    }
                }
            }
            // Daemon not running: start server with pairing window open
            let psk = load_or_create_psk().unwrap_or_else(|e| {
                eprintln!("key error: {e}");
                std::process::exit(1);
            });
            println!("[cevd] daemon not running; starting temporary server with pairing open...");
            if let Err(e) = run_server(cfg, psk, true, false) {
                eprintln!("fatal: {e}");
                std::process::exit(1);
            }
        }
        Cmd::Adb { port } => {
            let cfg = load_or_create_config().unwrap_or_default();
            let p = port.unwrap_or(cfg.port);
            if let Err(e) = run_adb_reverse(p) {
                eprintln!("{e}");
                std::process::exit(1);
            }
        }
        Cmd::InstallService {
            port,
            no_auto_adb,
            no_start,
        } => {
            let cfg = load_or_create_config().unwrap_or_default();
            let p = port.unwrap_or(cfg.port);
            let exe = std::env::current_exe()
                .ok()
                .and_then(|e| e.canonicalize().ok())
                .unwrap_or_else(|| PathBuf::from("cevd"));
            let unit_path = systemd_user_unit_path();
            if let Some(parent) = unit_path.parent() {
                if let Err(e) = std::fs::create_dir_all(parent) {
                    eprintln!("create systemd user dir failed: {e}");
                    std::process::exit(1);
                }
            }
            let unit = render_systemd_unit(&exe.display().to_string(), p, !no_auto_adb);
            if let Err(e) = std::fs::write(&unit_path, unit) {
                eprintln!("write {} failed: {e}", unit_path.display());
                std::process::exit(1);
            }
            println!("[cevd] wrote {}", unit_path.display());
            let _ = Command::new("systemctl")
                .args(["--user", "daemon-reload"])
                .status();
            let enable_args = if no_start {
                vec!["--user", "enable", "cevd.service"]
            } else {
                vec!["--user", "enable", "--now", "cevd.service"]
            };
            let st = Command::new("systemctl").args(&enable_args).status();
            match st {
                Ok(s) if s.success() => {
                    println!(
                        "[cevd] systemd user service enabled{}",
                        if no_start { "" } else { " and started" }
                    );
                }
                _ => {
                    eprintln!("[cevd] warning: systemctl --user enable failed; run manually:");
                    eprintln!(
                        "  systemctl --user daemon-reload && systemctl --user enable --now cevd.service"
                    );
                }
            }
        }
        Cmd::UninstallService => {
            let _ = Command::new("systemctl")
                .args(["--user", "disable", "--now", "cevd.service"])
                .status();
            let unit_path = systemd_user_unit_path();
            if unit_path.exists() {
                let _ = std::fs::remove_file(&unit_path);
                println!("[cevd] removed {}", unit_path.display());
            }
            let _ = Command::new("systemctl")
                .args(["--user", "daemon-reload"])
                .status();
        }
        Cmd::Couch { action } => {
            let result = (|| -> Result<(), String> {
                let mut socket =
                    UnixStream::connect(control_socket_path()).map_err(|e| e.to_string())?;
                socket
                    .set_read_timeout(Some(std::time::Duration::from_secs(12)))
                    .map_err(|e| e.to_string())?;
                writeln!(socket, "COUCH {action}").map_err(|e| e.to_string())?;
                let mut line = String::new();
                BufReader::new(socket)
                    .read_line(&mut line)
                    .map_err(|e| e.to_string())?;
                let reply: serde_json::Value =
                    serde_json::from_str(&line).map_err(|_| "Running cevd lacks Couch Mode")?;
                if let Some(e) = reply["error"].as_str() {
                    return Err(e.into());
                }
                println!("{reply}");
                Ok(())
            })();
            if let Err(e) = result {
                eprintln!("Couch: {e}");
                std::process::exit(1);
            }
        }
        Cmd::Status => {
            let cfg = load_or_create_config().unwrap_or_default();
            let uinput_ok = std::fs::OpenOptions::new()
                .read(true)
                .write(true)
                .open("/dev/uinput")
                .is_ok();
            let (wm_kind, wm_sock) = detect_compositor();
            let ips = detect_lan_ips();
            println!("CeV Status");
            println!("  Host:        {}", read_hostname());
            println!("  Config dir:  {}", config_dir().display());
            println!(
                "  Port:        {} (UDP+TCP), discovery UDP {}",
                cfg.port, cfg.discovery_port
            );
            println!(
                "  /dev/uinput: {}",
                if uinput_ok { "OK (rw)" } else { "DENIED" }
            );
            println!(
                "  Compositor:  {} ({})",
                if wm_kind != CompositorKind::None {
                    wm_kind.display_name()
                } else {
                    "NONE"
                },
                wm_sock
                    .map(|p| p.display().to_string())
                    .unwrap_or_else(|| "-".into())
            );
            println!(
                "  LAN IPs:     {}",
                if ips.is_empty() {
                    "-".into()
                } else {
                    ips.join(", ")
                }
            );

            let ctl = control_socket_path();
            if let Ok(mut sock) = UnixStream::connect(&ctl) {
                let _ = writeln!(sock, "STATUS");
                let mut line = String::new();
                if BufReader::new(sock).read_line(&mut line).is_ok() {
                    println!("  Daemon:      RUNNING ({})", line.trim());
                }
            } else {
                println!("  Daemon:      STOPPED");
            }
        }
        Cmd::Setup {
            check,
            no_pair,
            yes,
            port,
            no_auto_adb,
        } => {
            let code = setup::run_setup(setup::SetupOptions {
                check_only: check,
                no_pair,
                yes,
                port,
                no_auto_adb,
            });
            if code != 0 {
                std::process::exit(code);
            }
        }
        Cmd::Devices { action, id } => {
            let result = (|| -> Result<(), String> {
                let path = config_dir().join("devices.json");
                let _lock = device_store::lock(&path)?;
                let mut registry = device_store::Registry::load(&path)?;
                if action == "list" {
                    for device in &registry.devices {
                        println!("{} remote_desktop={}", device.id, device.remote_desktop);
                    }
                    return Ok(());
                }
                let id = id
                    .as_deref()
                    .and_then(decode_hex_32)
                    .ok_or("expected a 64-character device ID")?;
                match action.as_str() {
                    "grant" => registry.set(id, true)?,
                    "deny" => registry.set(id, false)?,
                    "revoke" => registry.revoke(&id),
                    _ => return Err("unknown device action".into()),
                }
                registry.save(&path)?;
                println!(
                    "Device permissions updated. Active display requests re-check this grant."
                );
                Ok(())
            })();
            if let Err(error) = result {
                eprintln!("device registry: {error}");
                std::process::exit(1);
            }
        }
        Cmd::TestInput => {
            let ui = VirtualInput::new(1.0, 1.0, false).unwrap_or_else(|e| {
                eprintln!("uinput init failed: {e}");
                std::process::exit(1);
            });
            drop(ui);
            println!("uinput virtual mouse + keyboard: OK");
            let (wm_kind, wm_sock) = detect_compositor();
            println!(
                "compositor IPC: {} ({})",
                wm_kind.display_name(),
                wm_sock
                    .map(|p| p.display().to_string())
                    .unwrap_or_else(|| "-".into())
            );
        }
    }
}
