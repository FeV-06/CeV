use std::collections::BTreeSet;
use std::io::{BufRead, BufReader, Write};
use std::os::unix::net::UnixStream;
use std::path::Path;
use std::process::Command;
use std::time::{Duration, Instant};

use cev_proto::crypto::decode_hex_32;

use crate::compositor::{CompositorKind, detect_compositor, find_in_path};
use crate::config::{CeVConfig, control_socket_path, load_or_create_config, load_or_create_psk};
use crate::hypr_ipc::HyprClient;
use crate::server::{
    detect_lan_ips, find_adb_bin, print_pairing_banner, read_hostname, run_server,
};
use crate::{render_systemd_unit, systemd_user_unit_path};

#[derive(Debug, Clone)]
pub struct SetupOptions {
    pub check_only: bool,
    pub no_pair: bool,
    pub yes: bool,
    pub port: Option<u16>,
    pub no_auto_adb: bool,
}

pub fn missing_firewall_ports(list_ports_stdout: &str, port: u16, discovery_port: u16) -> Vec<String> {
    let active: BTreeSet<&str> = list_ports_stdout.split_whitespace().collect();
    let required = [
        format!("{port}/tcp"),
        format!("{port}/udp"),
        format!("{discovery_port}/udp"),
    ];
    required
        .into_iter()
        .filter(|p| !active.contains(p.as_str()))
        .collect()
}

fn command_exists(bin: &str) -> bool {
    find_in_path(bin).is_some()
}

fn user_in_group(group: &str) -> bool {
    Command::new("id")
        .arg("-Gn")
        .output()
        .map(|o| {
            o.status.success()
                && String::from_utf8_lossy(&o.stdout)
                    .split_whitespace()
                    .any(|g| g == group)
        })
        .unwrap_or(false)
}

enum FirewallCheck {
    Inactive,
    Open,
    Missing(Vec<String>),
    ActiveUnverified,
}

fn check_firewalld_ports(port: u16, discovery_port: u16) -> FirewallCheck {
    let systemd_active = Command::new("systemctl")
        .args(["is-active", "--quiet", "firewalld"])
        .status()
        .map(|s| s.success())
        .unwrap_or(false);

    let cmd_running = Command::new("firewall-cmd")
        .arg("--state")
        .output()
        .map(|o| o.status.success() && String::from_utf8_lossy(&o.stdout).trim() == "running")
        .unwrap_or(false);

    if !systemd_active && !cmd_running {
        return FirewallCheck::Inactive;
    }

    let Ok(list) = Command::new("firewall-cmd").arg("--list-ports").output() else {
        return FirewallCheck::ActiveUnverified;
    };
    if !list.status.success() {
        return FirewallCheck::ActiveUnverified;
    }
    let stdout = String::from_utf8_lossy(&list.stdout);
    let missing = missing_firewall_ports(&stdout, port, discovery_port);
    if missing.is_empty() {
        FirewallCheck::Open
    } else {
        FirewallCheck::Missing(missing)
    }
}

fn systemctl_user_ok(args: &[&str]) -> bool {
    Command::new("systemctl")
        .arg("--user")
        .args(args)
        .output()
        .map(|o| o.status.success())
        .unwrap_or(false)
}

fn packaged_unit_exists() -> bool {
    Path::new("/usr/lib/systemd/user/cevd.service").exists()
}

fn unit_exec_binary_exists(unit_path: &Path) -> bool {
    let Ok(raw) = std::fs::read_to_string(unit_path) else {
        return false;
    };
    for line in raw.lines() {
        if let Some(rest) = line.strip_prefix("ExecStart=") {
            if let Some(bin) = rest.split_whitespace().next() {
                return Path::new(bin).exists();
            }
        }
    }
    false
}

fn ensure_service_running(cfg: &CeVConfig, opts: &SetupOptions) -> Result<bool, String> {
    let user_unit = systemd_user_unit_path();
    let exe = std::env::current_exe()
        .ok()
        .and_then(|e| e.canonicalize().ok())
        .unwrap_or_else(|| std::path::PathBuf::from("cevd"));
    let exe_str = exe.display().to_string();

    let use_packaged = packaged_unit_exists()
        && exe_str == "/usr/bin/cevd"
        && opts.port.is_none()
        && !opts.no_auto_adb
        && !user_unit.exists();

    let mut unit_changed = false;
    if !use_packaged {
        let desired = render_systemd_unit(&exe_str, cfg.port, !opts.no_auto_adb);
        let existing = std::fs::read_to_string(&user_unit).ok();
        let needs_write = match existing {
            Some(ref cur) => cur != &desired || !unit_exec_binary_exists(&user_unit),
            None => true,
        };
        if needs_write {
            if let Some(parent) = user_unit.parent() {
                std::fs::create_dir_all(parent)
                    .map_err(|e| format!("create systemd user dir failed: {e}"))?;
            }
            std::fs::write(&user_unit, desired)
                .map_err(|e| format!("write {} failed: {e}", user_unit.display()))?;
            println!("  [OK]   Wrote {}", user_unit.display());
            unit_changed = true;
        }
    }

    let _ = Command::new("systemctl")
        .args([
            "--user",
            "import-environment",
            "WAYLAND_DISPLAY",
            "XDG_CURRENT_DESKTOP",
            "HYPRLAND_INSTANCE_SIGNATURE",
            "NIRI_SOCKET",
        ])
        .status();

    let _ = Command::new("systemctl")
        .args(["--user", "daemon-reload"])
        .status();

    let was_active = systemctl_user_ok(&["is-active", "--quiet", "cevd.service"]);
    let enable_ok = systemctl_user_ok(&["enable", "--now", "cevd.service"]);
    if !enable_ok {
        return Err(
            "systemctl --user enable --now cevd.service failed (run manually inside graphical session)"
                .into(),
        );
    }
    if was_active && unit_changed {
        let _ = systemctl_user_ok(&["restart", "cevd.service"]);
    }

    let ctl = control_socket_path();
    let deadline = Instant::now() + Duration::from_secs(3);
    while Instant::now() < deadline {
        if let Ok(mut sock) = UnixStream::connect(&ctl) {
            if writeln!(sock, "STATUS").is_ok() {
                let mut line = String::new();
                if BufReader::new(sock).read_line(&mut line).is_ok() && !line.is_empty() {
                    return Ok(true);
                }
            }
        }
        std::thread::sleep(Duration::from_millis(150));
    }
    Ok(systemctl_user_ok(&["is-active", "--quiet", "cevd.service"]))
}

fn request_pair_from_running_daemon(cfg: &CeVConfig) -> bool {
    let ctl = control_socket_path();
    let Ok(mut sock) = UnixStream::connect(&ctl) else {
        return false;
    };
    if writeln!(sock, "PAIR").is_err() {
        return false;
    }
    let mut line = String::new();
    if BufReader::new(sock).read_line(&mut line).is_err() {
        return false;
    }
    let Ok(v) = serde_json::from_str::<serde_json::Value>(&line) else {
        return false;
    };
    if v.get("ok").and_then(|x| x.as_bool()) != Some(true) {
        return false;
    }
    let pin = v["pin"].as_str().unwrap_or("");
    let port = v["port"].as_u64().unwrap_or(cfg.port as u64) as u16;
    let host = v["hostname"].as_str().unwrap_or("arch-niri");
    let psk_hex = v["psk_hex"].as_str().unwrap_or("");
    if let Some(psk) = decode_hex_32(psk_hex) {
        println!();
        print_pairing_banner(host, port, &psk, Some(pin));
        return true;
    }
    false
}

pub fn run_setup(opts: SetupOptions) -> i32 {
    let mut cfg = load_or_create_config().unwrap_or_else(|e| {
        eprintln!("[cevd] config error: {e}");
        CeVConfig::default()
    });
    if let Some(p) = opts.port {
        cfg.port = p;
    }

    println!("=== CeV Arch + Niri / Hyprland Setup ===");
    println!("Host: {}  Port: {} (UDP+TCP), discovery UDP {}", read_hostname(), cfg.port, cfg.discovery_port);
    println!();

    let mut core_ok = true;

    // 1. /dev/uinput
    let uinput_exists = Path::new("/dev/uinput").exists();
    let uinput_rw = std::fs::OpenOptions::new()
        .read(true)
        .write(true)
        .open("/dev/uinput")
        .is_ok();
    if uinput_rw {
        println!("[OK]   /dev/uinput: rw access ready");
    } else {
        core_ok = false;
        if !uinput_exists {
            println!("[FAIL] /dev/uinput: device node missing (kernel module not loaded)");
            println!("       Run: sudo modprobe uinput");
        } else {
            println!("[FAIL] /dev/uinput: permission denied");
            println!("       Run: sudo udevadm control --reload-rules && sudo udevadm trigger /dev/uinput");
            if !user_in_group("input") {
                println!("       Or:  sudo usermod -aG input \"$USER\"  (then log out and back in)");
            }
        }
    }

    // 2. Compositor IPC (Niri or Hyprland)
    let (wm_kind, wm_sock) = detect_compositor();
    match wm_kind {
        CompositorKind::Niri => {
            println!(
                "[OK]   Compositor IPC: Niri ({})",
                wm_sock
                    .map(|p| p.display().to_string())
                    .unwrap_or_else(|| "connected".into())
            );
        }
        CompositorKind::Hyprland => {
            let mode = if HyprClient::new().is_lua_mode() {
                "Lua"
            } else {
                "conf"
            };
            println!(
                "[OK]   Compositor IPC: Hyprland [{mode}] ({})",
                wm_sock
                    .map(|p| p.display().to_string())
                    .unwrap_or_else(|| "connected".into())
            );
        }
        CompositorKind::None => {
            println!(
                "[WARN] Compositor IPC: neither Niri ($NIRI_SOCKET) nor Hyprland ($HYPRLAND_INSTANCE_SIGNATURE) found"
            );
            println!(
                "       Trackpad/keyboard uinput still works; run inside Niri or Hyprland for workspace deck & gyro centering"
            );
        }
    }

    // 3. Desktop runtime tools
    let required_tools = [
        ("wl-paste", "wl-clipboard"),
        ("wl-copy", "wl-clipboard"),
        ("wpctl", "wireplumber"),
        ("playerctl", "playerctl"),
        ("pactl", "libpulse"),
    ];
    let mut missing_pkgs: BTreeSet<&str> = BTreeSet::new();
    for (bin, pkg) in required_tools {
        if !command_exists(bin) {
            missing_pkgs.insert(pkg);
        }
    }
    if missing_pkgs.is_empty() {
        println!("[OK]   Desktop tools: wl-clipboard, wireplumber, playerctl, pactl");
    } else {
        core_ok = false;
        let pkgs: Vec<&str> = missing_pkgs.into_iter().collect();
        println!("[FAIL] Missing required tools: {}", pkgs.join(", "));
        println!("       Run: sudo pacman -S --needed {}", pkgs.join(" "));
    }

    let adb_bin = find_adb_bin();
    let has_wtype = command_exists("wtype");
    println!(
        "[INFO] Optional tools: adb={}, wtype={}",
        if adb_bin.is_some() { "OK" } else { "missing (install android-tools for USB mode)" },
        if has_wtype { "OK" } else { "missing (install wtype for non-ASCII fallback)" }
    );
    if find_in_path("cevd").is_none() {
        if let Ok(exe) = std::env::current_exe() {
            println!(
                "[WARN] `cevd` is not in $PATH (running from {}).",
                exe.display()
            );
            println!(
                "       Install globally so `cevd` works in any shell: sudo install -Dm755 {} /usr/local/bin/cevd",
                exe.display()
            );
        }
    }

    // 4. Firewalld check (unprivileged)
    let mut firewall_ok = true;
    loop {
        match check_firewalld_ports(cfg.port, cfg.discovery_port) {
            FirewallCheck::Inactive => {
                println!("[OK]   Firewall: firewalld not active");
                firewall_ok = true;
                break;
            }
            FirewallCheck::Open => {
                println!(
                    "[OK]   Firewall: firewalld ports open ({}/tcp, {}/udp, {}/udp)",
                    cfg.port, cfg.port, cfg.discovery_port
                );
                firewall_ok = true;
                break;
            }
            FirewallCheck::Missing(missing) => {
                println!("[WARN] Firewall: firewalld is blocking {}", missing.join(", "));
                println!(
                    "       Run: sudo firewall-cmd --add-port={}/tcp --add-port={}/udp --add-port={}/udp --permanent && sudo firewall-cmd --reload",
                    cfg.port, cfg.port, cfg.discovery_port
                );
                if opts.check_only || opts.yes {
                    firewall_ok = false;
                    break;
                }
                print!("       Press [Enter] to re-check after running command, or [s] to skip (USB-only): ");
                let _ = std::io::stdout().flush();
                let mut input = String::new();
                if std::io::stdin().read_line(&mut input).is_err() {
                    firewall_ok = false;
                    break;
                }
                if input.trim().eq_ignore_ascii_case("s") {
                    println!("[INFO] Skipped firewalld check (USB adb mode still works)");
                    break;
                }
            }
            FirewallCheck::ActiveUnverified => {
                println!("[WARN] Firewall: firewalld is active (could not query ports unprivileged)");
                println!(
                    "       Ensure ports are open: sudo firewall-cmd --add-port={}/tcp --add-port={}/udp --add-port={}/udp --permanent && sudo firewall-cmd --reload",
                    cfg.port, cfg.port, cfg.discovery_port
                );
                if opts.check_only || opts.yes {
                    break;
                }
                print!("       Press [Enter] to re-check, or [s] to continue: ");
                let _ = std::io::stdout().flush();
                let mut input = String::new();
                if std::io::stdin().read_line(&mut input).is_err()
                    || input.trim().eq_ignore_ascii_case("s")
                {
                    break;
                }
            }
        }
    }

    // 5. Network & USB summary
    let ips = detect_lan_ips();
    println!(
        "[INFO] LAN IPs: {}",
        if ips.is_empty() { "none detected".into() } else { ips.join(", ") }
    );

    // 6. Systemd user service
    let service_enabled = systemctl_user_ok(&["is-enabled", "--quiet", "cevd.service"]);
    let service_active = systemctl_user_ok(&["is-active", "--quiet", "cevd.service"]);
    if opts.check_only {
        println!(
            "{} Service: cevd.service (enabled={}, active={})",
            if service_active { "[OK]  " } else { "[WARN]" },
            service_enabled,
            service_active
        );
        return if core_ok && firewall_ok { 0 } else { 1 };
    }

    if !core_ok {
        println!();
        println!("Fix the [FAIL] items above, then re-run `cevd setup`.");
        return 1;
    }

    let mut daemon_running = service_active;
    if !service_enabled || !service_active || opts.port.is_some() || opts.no_auto_adb {
        let proceed = if opts.yes {
            true
        } else {
            print!("\nEnable and start `cevd.service` (systemd --user)? [Y/n]: ");
            let _ = std::io::stdout().flush();
            let mut ans = String::new();
            let _ = std::io::stdin().read_line(&mut ans);
            let t = ans.trim();
            t.is_empty() || t.eq_ignore_ascii_case("y") || t.eq_ignore_ascii_case("yes")
        };
        if proceed {
            match ensure_service_running(&cfg, &opts) {
                Ok(active) => {
                    daemon_running = active;
                    println!(
                        "[{}] Service: cevd.service enabled and {}",
                        if active { "OK" } else { "WARN" },
                        if active { "running" } else { "starting" }
                    );
                }
                Err(e) => {
                    eprintln!("[WARN] {e}");
                }
            }
        }
    } else {
        println!("[OK]   Service: cevd.service enabled and running");
    }

    if opts.no_pair {
        return 0;
    }

    if daemon_running && request_pair_from_running_daemon(&cfg) {
        println!("Scan the QR code above in the CeV Android app (or enter the 6-digit PIN).");
        return 0;
    }

    // Fallback if user declined systemd service: run temporary pairing server
    let psk = match load_or_create_psk() {
        Ok(k) => k,
        Err(e) => {
            eprintln!("[cevd] key error: {e}");
            return 1;
        }
    };
    println!("\n[cevd] starting temporary pairing server (Ctrl+C to stop)...");
    if let Err(e) = run_server(cfg, psk, true, !opts.no_auto_adb) {
        eprintln!("fatal: {e}");
        return 1;
    }
    0
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn firewall_port_check_detects_missing_ports() {
        let missing = missing_firewall_ports("1701/tcp 49152/tcp 49152/udp", 49152, 49153);
        assert_eq!(missing, vec!["49153/udp"]);

        let none = missing_firewall_ports("49152/tcp 49152/udp 49153/udp", 49152, 49153);
        assert!(none.is_empty());
    }
}
