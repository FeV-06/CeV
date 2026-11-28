# CeV First-Run Onboarding, `cevd setup` Doctor, AUR Packaging & Offline QR Pairing Implementation Plan

> **For Hermes:** Use subagent-driven-development (or sequential task execution) to implement this plan task-by-task.

**Goal:** Build a complete, zero-friction first-run onboarding experience for Arch Linux + Niri desktop users (`yay`/`paru`/`pacseek` AUR package + `cevd setup` preflight doctor) and Android users (GitHub Releases APK with 4-step Operate-styled onboarding wizard, offline CameraX + ZXing QR pairing, permission readiness, and live input verification).

**Architecture:**
1. **Desktop (`crates/cevd` + `packaging/arch/`):**
   - Improve `detect_lan_ips()` and `print_pairing_banner()` in `crates/cevd/src/server.rs` to filter virtual container/bridge NICs, prioritize physical LAN IPs before overlay/Tailscale IPs, URL-encode hostnames, and include `&ips=...` when multiple reachable IPs exist.
   - Add `cevd setup` (`--check`, `--no-pair`, `--yes`, `--port`, `--no-auto-adb`) in `crates/cevd/src/main.rs` (and helper module `crates/cevd/src/setup.rs`) to verify `/dev/uinput` rw + `uinput` module/udev rules, `$NIRI_SOCKET`, required runtime tools (`wl-paste`, `wl-copy`, `wpctl`, `playerctl`, `pactl`, optional `adb`/`wtype`), unprivileged `firewall-cmd --state` / `--list-ports` (`49152/tcp`, `49152/udp`, `49153/udp`), and `cevd.service` (respecting packaged `/usr/lib/systemd/user/cevd.service` vs `~/.config/systemd/user/cevd.service`), then open a pairing window and print the QR + 6-digit PIN + `cev://` URI.
   - Add AUR packaging files under `packaging/arch/` (`PKGBUILD`, `cev.install`, `70-cev-uinput.rules`, `cev-uinput.conf`, `cevd.service`).
2. **Android (`com.fev.cev`):**
   - Add offline, Play-Services-free QR scanning via CameraX `1.4.2` (`camera-core`, `camera-camera2`, `camera-lifecycle`, `camera-view`) + `com.google.zxing:core:3.5.4` (`QRCodeReader` on Y-plane with normal + inverted luminance passes so both light-on-dark and dark-on-light terminal QR codes scan reliably).
   - Extend `SavedHost` (`fallbackHosts: List<String> = emptyList()`), `parseCevUri`, and `CeVPreferences` (`isOnboardingCompleted` / `setOnboardingCompleted`, auto-migrating existing paired users so upgrades never interrupt them).
   - Build `QrScannerSheet.kt` (reusable in both Onboarding and `ConnectSheet`) and `OnboardingScreen.kt` (4 steps: Desktop Setup -> Pair & Connect -> Phone & HyperOS Readiness -> Controls & Live Check), wired into `MainActivity.kt` and `ConnectSheet.kt`.

**Tech Stack:** Rust (`cevd`, `cev-proto`, `qrcode 0.15`), Arch Linux (`PKGBUILD`, `udev`, `systemd --user`, `firewalld`), Kotlin + Jetpack Compose (`compileSdk 35`, `minSdk 26`, AGP `8.5.2`, Kotlin `2.0.20`), CameraX `1.4.2`, ZXing Core `3.5.4`.

---

### Task 1: Improve LAN IP Prioritization & Multi-IP `cev://` QR Payload in `cevd`

**Objective:** Ensure `cevd pair` / `cevd setup` always picks the real physical LAN IP first (ignoring Docker/libvirt/bridge NICs), URL-encodes the hostname, and appends `&ips=...` when multiple reachable IPs exist.

**Files:**
- Modify: `crates/cevd/src/server.rs:1293-1340`
- Test: `crates/cevd/src/server.rs` (unit tests in `mod tests`)

**Step 1: Write failing unit tests for IP filtering/sorting and URI formatting**

Add to `crates/cevd/src/server.rs` inside `mod tests`:

```rust
#[test]
fn lan_ip_filtering_and_pairing_uri_formatting() {
    let raw = "\
2: eno1    inet 192.168.1.120/24 brd 192.168.1.255 scope global dynamic eno1
3: docker0 inet 172.17.0.1/16 brd 172.17.255.255 scope global docker0
4: virbr0  inet 192.168.122.1/24 brd 192.168.122.255 scope global virbr0
5: tailscale0 inet 100.123.255.36/32 scope global tailscale0
6: br-abc123 inet 10.88.0.1/16 scope global br-abc123";

    let ips = parse_lan_ips_from_ip_output(raw);
    assert_eq!(ips, vec!["192.168.1.120", "100.123.255.36"]);

    let psk = [0xABu8; 32];
    let uri = build_pairing_uri("arch fev", 49152, &psk, &ips);
    assert!(uri.starts_with("cev://192.168.1.120:49152?k="));
    assert!(uri.contains("&n=arch%20fev"));
    assert!(uri.contains("&ips=192.168.1.120,100.123.255.36"));
}
```

**Step 2: Run test to verify failure**

Run: `cargo test -p cevd lan_ip_filtering_and_pairing_uri_formatting`
Expected: FAIL — `parse_lan_ips_from_ip_output` and `build_pairing_uri` not defined.

**Step 3: Implement `is_virtual_iface`, `parse_lan_ips_from_ip_output`, `percent_encode_query`, and `build_pairing_uri`**

Update `crates/cevd/src/server.rs:1293-1340`:

```rust
fn is_virtual_iface(iface: &str) -> bool {
    let lower = iface.to_ascii_lowercase();
    lower == "lo"
        || lower.starts_with("docker")
        || lower.starts_with("br-")
        || lower.starts_with("veth")
        || lower.starts_with("virbr")
        || lower.starts_with("podman")
        || lower.starts_with("waydroid")
        || lower.starts_with("lxc")
        || lower.starts_with("cni")
        || lower.starts_with("flannel")
        || lower.starts_with("kube")
}

fn is_overlay_iface(iface: &str, ip: &str) -> bool {
    let lower = iface.to_ascii_lowercase();
    lower.starts_with("tailscale")
        || lower.starts_with("wg")
        || lower.starts_with("tun")
        || lower.starts_with("tap")
        || ip.starts_with("100.")
}

pub fn parse_lan_ips_from_ip_output(text: &str) -> Vec<String> {
    let mut lan = Vec::new();
    let mut overlay = Vec::new();
    for line in text.lines() {
        let parts: Vec<&str> = line.split_whitespace().collect();
        let Some(iface) = parts.get(1).copied() else {
            continue;
        };
        if is_virtual_iface(iface) {
            continue;
        }
        if let Some(idx) = parts.iter().position(|&p| p == "inet") {
            if let Some(cidr) = parts.get(idx + 1) {
                if let Some(ip) = cidr.split('/').next() {
                    if is_overlay_iface(iface, ip) {
                        if !overlay.iter().any(|x| x == ip) {
                            overlay.push(ip.to_string());
                        }
                    } else if !lan.iter().any(|x| x == ip) {
                        lan.push(ip.to_string());
                    }
                }
            }
        }
    }
    lan.extend(overlay);
    lan
}

pub fn detect_lan_ips() -> Vec<String> {
    if let Ok(out) = std::process::Command::new("ip")
        .args(["-4", "-o", "addr", "show", "scope", "global"])
        .output()
    {
        let text = String::from_utf8_lossy(&out.stdout);
        return parse_lan_ips_from_ip_output(&text);
    }
    Vec::new()
}

fn percent_encode_query(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for b in s.bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(b as char);
            }
            _ => {
                out.push('%');
                out.push_str(&format!("{b:02X}"));
            }
        }
    }
    out
}

pub fn build_pairing_uri(hostname: &str, port: u16, psk: &[u8; 32], ips: &[String]) -> String {
    let primary_ip = ips.first().map(|s| s.as_str()).unwrap_or("127.0.0.1");
    let hex = encode_hex(psk);
    let enc_name = percent_encode_query(hostname);
    if ips.len() > 1 {
        let joined = ips.join(",");
        format!("cev://{primary_ip}:{port}?k={hex}&n={enc_name}&ips={joined}")
    } else {
        format!("cev://{primary_ip}:{port}?k={hex}&n={enc_name}")
    }
}

pub fn print_pairing_banner(hostname: &str, port: u16, psk: &[u8; 32], pin: Option<&str>) {
    let ips = detect_lan_ips();
    let uri = build_pairing_uri(hostname, port, psk, &ips);

    println!("=== CeV Pairing ===");
    println!("Host: {hostname}  Port: {port}");
    if !ips.is_empty() {
        println!("IPs:  {}", ips.join(", "));
    }
    if let Some(p) = pin {
        println!("PIN:  {p}  (valid 3-5 min, 5 attempts)");
    }
    println!("URI:  {uri}");
    if let Ok(code) = qrcode::QrCode::new(uri.as_bytes()) {
        let rendered = code
            .render::<qrcode::render::unicode::Dense1x2>()
            .dark_color(qrcode::render::unicode::Dense1x2::Light)
            .light_color(qrcode::render::unicode::Dense1x2::Dark)
            .quiet_zone(true)
            .build();
        println!("{rendered}");
    }
}
```

**Step 4: Run test to verify pass**

Run: `cargo test -p cevd lan_ip_filtering_and_pairing_uri_formatting`
Expected: PASS.

---

### Task 2: Add `cevd setup` Preflight Doctor & Guided Setup Command

**Objective:** Add `cevd setup` (`--check`, `--no-pair`, `--yes`, `--port`, `--no-auto-adb`) to diagnose Arch + Niri prerequisites (`/dev/uinput`, `$NIRI_SOCKET`, `wl-clipboard`, `wpctl`, `playerctl`, `pactl`, `adb`, `wtype`, unprivileged `firewall-cmd`), enable `cevd.service` cleanly (respecting packaged `/usr/lib/systemd/user/cevd.service`), and display the pairing QR + PIN.

**Files:**
- Create: `crates/cevd/src/setup.rs`
- Modify: `crates/cevd/src/main.rs:1-344`

**Step 1: Write failing unit tests for firewall port parsing and systemd unit resolution**

Create `crates/cevd/src/setup.rs` starting with tests (or add tests at bottom of `setup.rs` and wire `mod setup;` in `main.rs`):

```rust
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
```

**Step 2: Run test to verify failure**

Run: `cargo test -p cevd firewall_port_check_detects_missing_ports`
Expected: FAIL — `setup` module / `missing_firewall_ports` not defined.

**Step 3: Implement `crates/cevd/src/setup.rs` and wire `Cmd::Setup` in `crates/cevd/src/main.rs`**

In `crates/cevd/src/setup.rs`:
- `SetupOptions { pub check_only: bool, pub no_pair: bool, pub yes: bool, pub port: Option<u16>, pub no_auto_adb: bool }`
- `missing_firewall_ports(list_ports_stdout: &str, port: u16, discovery_port: u16) -> Vec<String>`
- `check_uinput() -> CheckResult`: checks `/dev/uinput` existence + rw open; if missing prints `sudo modprobe uinput`; if denied prints `sudo udevadm control --reload-rules && sudo udevadm trigger /dev/uinput` and `sudo usermod -aG input "$USER"`.
- `check_niri() -> CheckResult`: checks `NiriClient::new().is_available()` and `find_niri_socket()`.
- `check_runtime_tools() -> (Vec<String>, Vec<String>)`: checks `wl-paste`, `wl-copy` (`wl-clipboard`), `wpctl` (`wireplumber`), `playerctl` (`playerctl`), `pactl` (`libpulse`), plus optional `adb` (`android-tools`) and `wtype` (`wtype`). Maps missing required tools to Arch package names for a single copy-paste `sudo pacman -S --needed ...` command.
- `check_firewalld(port: u16, discovery_port: u16) -> FirewallStatus`: runs `firewall-cmd --state` and `firewall-cmd --list-ports` unprivileged; if `running` and ports missing, prints exact `sudo firewall-cmd --add-port=... --permanent && sudo firewall-cmd --reload` command. In interactive mode (`!check_only && !yes`), prompts `[Enter] Re-check after running command  [s] Skip (USB-only)`.
- `ensure_systemd_service(port: u16, auto_adb: bool, yes: bool, check_only: bool) -> Result<bool, String>`:
  - Checks `/usr/lib/systemd/user/cevd.service` vs `~/.config/systemd/user/cevd.service`.
  - If packaged unit exists and user didn't override `--port` or `--no-auto-adb` and no stale user unit exists, runs `systemctl --user daemon-reload && systemctl --user enable --now cevd.service`.
  - Otherwise writes/updates `~/.config/systemd/user/cevd.service` via `render_systemd_unit` and enables + starts it.
  - Waits up to 3s (polling every 150ms) for `control_socket_path()` to accept `PAIR`.
- `open_and_print_pairing(cfg: &CeVConfig)`: connects to `control_socket_path()`, sends `PAIR`, calls `print_pairing_banner(...)`; if daemon isn't running and `!check_only`, falls back to `run_server(cfg, psk, true, !no_auto_adb)` or prints clear instructions in `--check` mode.
- Returns exit code `0` if core checks pass (`/dev/uinput` rw, Niri IPC OK, required tools present, firewall OK or skipped), non-zero in `--check` mode if any core check failed.

In `crates/cevd/src/main.rs`:
- Make `systemd_user_unit_path` and `render_systemd_unit` `pub(crate)` so `setup.rs` reuses them (DRY).
- Add `Cmd::Setup`:
  ```rust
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
  ```

**Step 4: Run tests to verify pass**

Run: `cargo test -p cevd`
Expected: All `cevd` tests PASS (including `firewall_port_check_detects_missing_ports` and existing 4 tests).

---

### Task 3: Add Arch Linux AUR Packaging Files (`packaging/arch/`)

**Objective:** Provide ready-to-publish AUR packaging (`PKGBUILD`, `cev.install`, udev rule, `modules-load.d` config, and systemd user unit) for `yay`/`paru`/`pacseek` users.

**Files:**
- Create: `packaging/arch/70-cev-uinput.rules`
- Create: `packaging/arch/cev-uinput.conf`
- Create: `packaging/arch/cevd.service`
- Create: `packaging/arch/cev.install`
- Create: `packaging/arch/PKGBUILD`

**Step 1: Create system integration files**

`packaging/arch/70-cev-uinput.rules`:
```udev
KERNEL=="uinput", SUBSYSTEM=="misc", TAG+="uaccess", GROUP="input", MODE="0660", OPTIONS+="static_node=uinput"
```

`packaging/arch/cev-uinput.conf`:
```conf
uinput
```

`packaging/arch/cevd.service`:
```ini
[Unit]
Description=CeV Remote Input & Niri Daemon
After=graphical-session.target
PartOf=graphical-session.target

[Service]
Type=simple
ExecStart=/usr/bin/cevd serve --port 49152 --auto-adb
Restart=on-failure
RestartSec=2

[Install]
WantedBy=graphical-session.target
```

`packaging/arch/cev.install`:
```bash
post_install() {
    udevadm control --reload-rules >/dev/null 2>&1 || true
    udevadm trigger /dev/uinput >/dev/null 2>&1 || true
    echo "==> CeV installed. Inside your Niri session, run:"
    echo "    cevd setup"
    echo "    (verifies /dev/uinput & firewalld, enables cevd.service, and shows pairing QR/PIN)"
}

post_upgrade() {
    udevadm control --reload-rules >/dev/null 2>&1 || true
    echo "==> If cevd.service is running, restart it:"
    echo "    systemctl --user restart cevd.service"
}
```

`packaging/arch/PKGBUILD`:
```bash
# Maintainer: FeV
pkgname=cev
pkgver=0.1.0
pkgrel=1
pkgdesc="Ultra-low-latency remote trackpad, keyboard, gyro air-mouse, and Niri deck daemon"
arch=('x86_64' 'aarch64')
url="https://github.com/fev/CeV"
license=('MIT')
depends=('niri' 'wl-clipboard' 'wireplumber' 'playerctl' 'libpulse')
makedepends=('cargo' 'rust')
optdepends=(
    'android-tools: USB adb reverse tunnel support'
    'wtype: non-ASCII Unicode typing fallback'
    'firewalld: LAN port management'
)
install=cev.install
source=("$pkgname-$pkgver.tar.gz::$url/archive/refs/tags/v$pkgver.tar.gz")
sha256sums=('SKIP')

prepare() {
    cd "CeV-$pkgver"
    export RUSTUP_TOOLCHAIN=stable
    cargo fetch --locked --target "$(rustc -vV | sed -n 's/host: //p')"
}

build() {
    cd "CeV-$pkgver"
    export RUSTUP_TOOLCHAIN=stable
    export CARGO_TARGET_DIR=target
    cargo build --frozen --release -p cevd
}

check() {
    cd "CeV-$pkgver"
    export RUSTUP_TOOLCHAIN=stable
    export CARGO_TARGET_DIR=target
    cargo test --frozen -p cev-proto
}

package() {
    cd "CeV-$pkgver"
    install -Dm755 "target/release/cevd" "$pkgdir/usr/bin/cevd"
    install -Dm644 "packaging/arch/cevd.service" "$pkgdir/usr/lib/systemd/user/cevd.service"
    install -Dm644 "packaging/arch/70-cev-uinput.rules" "$pkgdir/usr/lib/udev/rules.d/70-cev-uinput.rules"
    install -Dm644 "packaging/arch/cev-uinput.conf" "$pkgdir/usr/lib/modules-load.d/cev-uinput.conf"
    install -Dm644 "README.md" "$pkgdir/usr/share/doc/$pkgname/README.md"
}
```

**Step 2: Validate PKGBUILD syntax**

Run: `bash -n packaging/arch/PKGBUILD packaging/arch/cev.install`
Expected: Exit code `0` (no syntax errors).

---

### Task 4: Add CameraX + ZXing Dependencies, `CAMERA` Permission, and Multi-IP `SavedHost` / Onboarding Prefs

**Objective:** Wire offline CameraX `1.4.2` + ZXing `3.5.4` into the Android build, declare optional camera permission, and extend `CeVModels.kt` with `fallbackHosts`, multi-IP `parseCevUri`, local IPv4 subnet matching, and `onboardingCompleted` persistence (auto-migrating existing paired users).

**Files:**
- Modify: `android/app/build.gradle.kts:59-76`
- Modify: `android/app/src/main/AndroidManifest.xml:1-20`
- Modify: `android/app/src/main/java/com/fev/cev/data/CeVModels.kt:19-304`

**Step 1: Update `android/app/build.gradle.kts`**

Add inside `dependencies { ... }`:
```kotlin
    val cameraxVersion = "1.4.2"
    implementation("androidx.camera:camera-core:$cameraxVersion")
    implementation("androidx.camera:camera-camera2:$cameraxVersion")
    implementation("androidx.camera:camera-lifecycle:$cameraxVersion")
    implementation("androidx.camera:camera-view:$cameraxVersion")
    implementation("com.google.zxing:core:3.5.4")
```

**Step 2: Update `android/app/src/main/AndroidManifest.xml`**

Add before `<application`:
```xml
    <uses-permission android:name="android.permission.CAMERA" />
    <uses-feature android:name="android.hardware.camera" android:required="false" />
```

**Step 3: Update `android/app/src/main/java/com/fev/cev/data/CeVModels.kt`**

1. Add `fallbackHosts: List<String> = emptyList()` to `SavedHost`:
```kotlin
@Immutable
@Serializable
data class SavedHost(
    val id: String,
    val name: String,
    val host: String,
    val port: Int = 49152,
    val pskHex: String,
    val tcpOnly: Boolean = false,
    val fallbackHosts: List<String> = emptyList(),
)
```
2. Add onboarding persistence to `CeVPreferences`:
```kotlin
    fun isOnboardingCompleted(): Boolean {
        if (prefs.contains("onboarding_completed")) {
            return prefs.getBoolean("onboarding_completed", false)
        }
        // Existing paired users upgrading from earlier builds skip first-run onboarding automatically
        if (loadHosts().isNotEmpty()) {
            setOnboardingCompleted(true)
            return true
        }
        return false
    }

    fun setOnboardingCompleted(completed: Boolean) {
        prefs.edit().putBoolean("onboarding_completed", completed).apply()
    }
```
3. Update `parseCevUri(raw: String, context: Context? = null): SavedHost?`:
   - Parse optional `ips` query parameter (`uri.getQueryParameter("ips")`), split by `,`, deduplicate with `host`.
   - If `context != null` and multiple IPs exist, inspect `ConnectivityManager` `LinkProperties` IPv4 addresses + prefix lengths to pick the IP sharing a subnet with the phone's active network first (e.g. `192.168.1.x` over `100.x`), keeping the remaining IPs in `fallbackHosts`.
   - Validate `key.length == 64 && key.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }`.

**Step 4: Verify Gradle dependency resolution & Kotlin compilation**

Run: `cd /home/fev/GitRepos/CeV/android && ./gradlew compileReleaseKotlin --no-daemon`
Expected: `BUILD SUCCESSFUL`.

---

### Task 5: Build Offline CameraX + ZXing QR Scanner (`QrScannerSheet.kt`)

**Objective:** Implement a self-contained, Play-Services-free QR scanner composable using CameraX `PreviewView` + `ImageAnalysis` + ZXing `QRCodeReader` with torch toggle, normal + inverted luminance decoding, and `parseCevUri` validation.

**Files:**
- Create: `android/app/src/main/java/com/fev/cev/ui/components/QrScannerSheet.kt`
- Modify: `android/app/src/main/java/com/fev/cev/ui/theme/CeVIcons.kt` (add `QrCodeScanner`, `FlashOn`, `FlashOff`, `CheckCircle`, `ContentCopy` vector icons)

**Step 1: Add vector icons to `CeVIcons.kt`**

Add Material vector paths for `QrCodeScanner`, `FlashOn`, `FlashOff`, `CheckCircle`, and `ContentCopy` in `CeVIcons.kt` (matching existing zero-dependency `ImageVector.Builder` pattern — no `material-icons-extended` bloat).

**Step 2: Create `android/app/src/main/java/com/fev/cev/ui/components/QrScannerSheet.kt`**

Key implementation details:
- `QrScannerSheet(onScanned: (SavedHost) -> Unit, onPasteUri: () -> Unit, onClose: () -> Unit)`:
  - Checks `ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA)`.
  - If not granted: shows an Operate-styled permission card explaining *"Camera is used locally only to scan the `cev://` pairing QR from `cevd setup` or `cevd pair`"* with `ALLOW CAMERA` button (`ActivityResultContracts.RequestPermission()`) and `OPEN APP SETTINGS` fallback if permanently denied (`shouldShowRequestPermissionRationale == false` after denial), plus `PASTE URI INSTEAD` and `CANCEL`.
  - When granted:
    - Binds `ProcessCameraProvider` (`Preview` + `ImageAnalysis` with `STRATEGY_KEEP_ONLY_LATEST`, `ResolutionSelector` targeting `1280x720`) to `LocalLifecycleOwner.current` on a single-thread `Executors.newSingleThreadExecutor()` (shut down cleanly in `DisposableEffect.onDispose`).
    - `QrCodeAnalyzer`: extracts Y-plane (`image.planes[0]`) respecting `rowStride` and `pixelStride`, crops central 75% square region for speed, builds `PlanarYUVLuminanceSource`, runs `QRCodeReader` with `DecodeHintType.TRY_HARDER` + `BarcodeFormat.QR_CODE`, and alternates `source` vs `source.invert()` across frames so both dark-background and light-background terminal QR codes decode immediately.
    - On decode: checks `parseCevUri(raw, context)`. If valid, triggers `HapticFeedbackConstants.LONG_PRESS`, stops further scans via `AtomicBoolean`, and invokes `onScanned(host)`. If non-CeV QR, updates `scanHint = "Not a CeV pairing QR — scan the QR from cevd setup"` without closing.
    - Overlay UI: Amber corner reticle drawn via Compose `Canvas`, top bar (`SCAN PAIRING QR`, `FLASH` torch toggle via `camera.cameraControl.enableTorch`, `CLOSE`), bottom bar (`Point at terminal QR from cevd setup` + `PASTE URI` button).

**Step 3: Verify Kotlin compilation**

Run: `cd /home/fev/GitRepos/CeV/android && ./gradlew compileReleaseKotlin --no-daemon`
Expected: `BUILD SUCCESSFUL`.

---

### Task 6: Build 4-Step Operate-Styled Onboarding Wizard (`OnboardingScreen.kt`)

**Objective:** Create a crisp, thumb-zone-friendly 4-step onboarding flow tailored for Arch + Niri users installing from AUR + GitHub Releases.

**Files:**
- Create: `android/app/src/main/java/com/fev/cev/ui/screens/OnboardingScreen.kt`

**Step 1: Implement `OnboardingScreen` with 4 steps**

Signature:
```kotlin
@Composable
fun OnboardingScreen(
    savedHosts: List<SavedHost>,
    settings: CeVSettings,
    isConnected: Boolean,
    isConnecting: Boolean,
    activeHostLabel: String?,
    transportLabel: String,
    rttMs: Double?,
    connectError: String?,
    niriSnapshot: NiriSnapshot,
    onConnectHost: (SavedHost) -> Unit,
    onSaveHost: (SavedHost) -> Unit,
    onUpdateSettings: (CeVSettings) -> Unit,
    onFinish: () -> Unit,
)
```

Steps:
1. **Step 0 — Desktop Setup (`ARCH + NIRI`):**
   - Header: `CEV · ARCH + NIRI REMOTE` + step pills (`1/4`).
   - Copyable command cards (tap `COPY` -> `ClipboardManager` + `"Copied"` feedback):
     - `1. Install daemon (AUR)`: `yay -S cev` (with note: `or paru -S cev / pacseek`)
     - `2. Run guided setup`: `cevd setup` (explains it checks `/dev/uinput`, Niri IPC, `wl-clipboard`, `firewalld`, enables `cevd.service`, and prints the pairing QR + 6-digit PIN).
   - Transport summary chips: **Wi-Fi LAN** (QR / Auto-Discovery) and **USB Cable** (`adb reverse` auto-forwarded).
   - Bottom thumb-zone CTA: `PAIR DESKTOP →` (plus `Skip setup` text action).
2. **Step 1 — Pair & Connect (`QR · LAN · USB`):**
   - Hero button (`52dp` height, Amber): `SCAN PAIRING QR` -> opens `QrScannerSheet`.
   - Live **LAN Discovery** (`nativeDiscover(900, bcasts)` auto-runs on entering Step 1 + `RESCAN` button): lists discovered hosts with `Niri IPC ready` / `PAIRING OPEN` badges; tapping opens the 6-digit PIN dialog (or connects directly if already saved).
   - **USB ADB Tunnel (`127.0.0.1:49152`)** card: tap to pair with PIN or connect if PSK saved.
   - Compact **Paste `cev://` URI** row (`OutlinedTextField` + `PASTE` / `ADD`).
   - Live connection status banner: shows `CONNECTED · <host> · <transport> · <rtt>ms` in green when linked, or `connectError` if failed.
   - Bottom thumb-zone CTAs: `BACK` + `CONTINUE →` (highlighted when connected; `Skip for now` allowed if offline).
3. **Step 2 — Phone & HyperOS Readiness:**
   - Live-checked permission cards (re-checked on `ON_RESUME` via `LifecycleEventObserver`):
     - **Keep-Alive Notification (`POST_NOTIFICATIONS`, Android 13+):** `GRANTED` / `ALLOW` button.
     - **Unrestricted Battery (`ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`):** `UNRESTRICTED` / `ALLOW` button (explains OEM background kill protection vs CeV's 30s idle disconnect).
   - **HyperOS / OEM 3-Finger Gesture Callout:** explains 3-finger vertical screenshot interception and CeV's `NIRI` 1-finger swipe mode.
   - **Theme & Feel Quick Pick:** `AMOLED Black (#000000)` switch + `Haptic Feedback` switch (updates `CeVTheme` live).
   - Bottom thumb-zone CTAs: `BACK` + `CONTINUE →`.
4. **Step 3 — Controls & Live Check:**
   - 3 compact reference cards:
     - **Trackpad:** `1F Move/Tap`, `2F Tap → RMB`, `2F Scroll`, `2F Pinch → Zoom`, `NIRI` (1F L/R/U/D + tap Overview), `GYRO` (centers cursor + 1F scroll).
     - **Live Keyboard:** `LIVE` / `LINE` bar, tappable cursor, `PULL` / `SYNC`, sticky `SUPER`/`CTRL`/`ALT`/`SHIFT` (tap = latch, 2× = lock `*`).
     - **Power & Quick Tile:** `30s` idle disconnect wakes & replays your tap; add **CeV Remote** Quick Settings tile.
   - **Live Verification Card** (active when `isConnected`, muted hint when offline):
     - Mini touch test strip (`pointerInput` sending `NativeCore.sendMouseDelta`) + `TEST OVERVIEW` (`NiriActions.TOGGLE_OVERVIEW`) + `CENTER CURSOR` (`NativeCore.centerCursor()`) + live Niri focused window readout (`niriSnapshot.focusedWindow?.appId`).
   - Bottom thumb-zone CTAs: `BACK` + `START USING CEV` (`onFinish()`).

**Step 2: Verify Kotlin compilation**

Run: `cd /home/fev/GitRepos/CeV/android && ./gradlew compileReleaseKotlin --no-daemon`
Expected: `BUILD SUCCESSFUL`.

---

### Task 7: Wire Onboarding & QR Scanner into `MainActivity.kt` and `ConnectSheet.kt`

**Objective:** Launch `OnboardingScreen` on true first run (`!prefs.isOnboardingCompleted()`), support multi-IP fallback on connect, add `SCAN QR` + `RUN ONBOARDING GUIDE` to `ConnectSheet.kt`, and update `README.md`.

**Files:**
- Modify: `android/app/src/main/java/com/fev/cev/MainActivity.kt:190-666`
- Modify: `android/app/src/main/java/com/fev/cev/ui/screens/ConnectSheet.kt:45-420`
- Modify: `README.md:1-47`

**Step 1: Update `MainActivity.kt`**

- Add `var showOnboarding by remember { mutableStateOf(!prefs.isOnboardingCompleted()) }`.
- Update `LaunchedEffect(Unit)` at line 456: only auto-open `showConnectSheet = true` when `!showOnboarding && target == null`.
- In `connectToSuspend(host: SavedHost)`: if `host.fallbackHosts.isNotEmpty()` and primary `host.host` fails to connect, try each fallback IP in `host.fallbackHosts` (updating `activeHost` / `prefs.saveLastHost` to the working primary IP if a fallback succeeds!).
- Inside `CeVTheme(amoled = settings.amoledMode)`:
  - If `showOnboarding`: render `OnboardingScreen(...)` with `onFinish = { prefs.setOnboardingCompleted(true); showOnboarding = false }`.
  - Pass `onOpenOnboarding = { showConnectSheet = false; showOnboarding = true }` to `ConnectSheet`.

**Step 2: Update `ConnectSheet.kt`**

- Add `onOpenOnboarding: () -> Unit` parameter.
- Add `var showQrScanner by remember { mutableStateOf(false) }`.
- Add a `SCAN QR` button next to `IMPORT CEV:// URI` (and render `QrScannerSheet` when `showQrScanner` is true, saving + connecting the scanned `SavedHost`).
- Add a `RUN ONBOARDING GUIDE` card/button at the bottom of `ConnectSheet` so any user can re-open the 4-step guide anytime.

**Step 3: Update `README.md`**

Document the AUR install (`yay -S cev` / `paru -S cev`), `cevd setup`, GitHub Releases APK install, and QR/PIN/USB onboarding flow.

**Step 4: Verify full build & tests**

Run:
1. `cargo test --workspace`
   Expected: All workspace tests PASS.
2. `./scripts/build-all.sh`
   Expected: Clean release build producing `dist/cevd` and `dist/CeV-0.1.0.apk` (verify APK size stays lean ~3.5–4.5 MB and `unzip -l dist/CeV-0.1.0.apk` contains `lib/arm64-v8a/libcev_core.so` with zero Play Services / ML Kit `.so` bloat).
3. `cevd setup --check` (against live host)
   Expected: Prints Arch + Niri preflight report cleanly and exits `0`.

---

### Risks, Tradeoffs & Open Questions
- **APK size & R8 rules:** CameraX `1.4.2` + ZXing `core:3.5.4` adds ~1.2–1.8 MB to the R8-minified APK; verify `assembleRelease` passes R8 without missing-class warnings and test QR scanning on a real terminal (`foot`/`kitty`) in both dark and light themes.
- **AUR `PKGBUILD` URL/tag:** `packaging/arch/PKGBUILD` uses `url="https://github.com/fev/CeV"` and `v$pkgver.tar.gz` — confirm the exact GitHub repo slug and tag naming before publishing to AUR (`makepkg --printsrcinfo > .SRCINFO`).
- **Live hardware verification:** After building, user will run `adb install -r dist/CeV-0.1.0.apk` (or clear app data / tap `RUN ONBOARDING GUIDE`) and test `cevd setup` + camera QR scan + 4-step onboarding on the connected phone.
