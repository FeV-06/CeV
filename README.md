# CeV

Ultra-low-latency remote trackpad, keyboard, gyro air-mouse, media controller, and compositor deck for **Arch Linux (Niri & Hyprland)** and **Android**.

CeV pairs a zero-allocation Rust binary protocol (`0xC2` ChaCha20-Poly1305 AEAD over unbuffered UDP + `TCP_NODELAY`) with direct Linux `/dev/uinput` kernel injection and native compositor IPC (`$NIRI_SOCKET` or Hyprland `.socket.sock` / `.socket2.sock`) on the desktop, and an unbuffered 240Hz+ multi-touch + gyro Jetpack Compose client on Android.

---

## Download

Latest release: [v1.0.0](https://github.com/FeV-06/CeV/releases/tag/v1.0.0)

### One-command desktop install (Arch Linux)

On a fresh minimal Arch install (with a compositor session), run:

```bash
curl -fsSL https://raw.githubusercontent.com/FeV-06/CeV/main/scripts/install-cevd.sh | bash
```

The interactive TUI installer lets you pick your compositor (`niri`, `hyprland`, or both), install dependencies with `pacman`, set up `/dev/uinput` udev rules and the `input` group, download the latest `cevd` release binary (or build from source), open `firewalld`/`ufw` ports when active, enable `cevd.service`, and print the pairing QR/PIN. For security, privileged steps default to **manual mode** (exact copy-paste `sudo` commands verified after you run them), with an option to grant `sudo` mid-way. Options: `--compositor niri|hyprland|both|none`, `--sudo-mode ask|manual|auto`, `--version <tag>`, `--build`, `--user-install`, `--no-pair`, `--skip-deps`, `--skip-ffmpeg`, `--yes`.

- **Android:** `CeV-1.0.0.apk` (arm64-v8a, Android 8.0+) from the release assets
- **Linux desktop:** `cevd` binary from the release assets, or build with `./scripts/build-all.sh`

```bash
install -Dm755 cevd ~/.local/bin/cevd
cevd
```

Pair the Android app with the QR code `cevd` prints, or use LAN discovery with the 6-digit PIN.

---

## Features

### Couch Mode (local builds)

Update both the APK and `cevd`. On **Trackpad**, tap the percentage to cycle presets above your original scale, then **COUCH** to apply. **DESK** restores the saved output and cursor; it does not assume a 100% baseline. Couch reduces pointer and gyro gain without editing your tuning. The profile survives idle disconnect and can be restored from the desktop with `cevd couch desk` while the matching daemon is running. `cevd couch status` reports capabilities. Return to Desk before logging out, especially on XFCE where cursor preferences persist.

- **HOLD ZOOM** magnifies around the pointer. Release to exit, double-tap to lock, tap again to unlock. Pinch on the trackpad while zoomed; normal pinch still uses application zoom. Temporary zoom ends on tab exit, background or disconnect. XFWM uses its configured wheel modifier over an application window; release other modifiers first. Panning follows the compositor, not a custom edge algorithm.
- **LENS** is off by default. Tap the multiplier for 1–4×, freeze to read, resume to tap a live target. On Niri, **HOLD LENS** temporarily opens the phone preview; drag the image to pan. On XFCE and Hyprland it follows the pointer. Lens and desktop zoom are mutually exclusive. No frame requests during freeze, idle disconnect or background.
- **Pairing grants desktop access** over LAN, USB, or Tailscale. Only pair trusted devices. Existing v1 credential-backed pairings become enabled, including formerly false flags (v1 did not distinguish default false from explicit denial). Old shared-key QR/URI imports remain input-only; pair once with a new PIN or QR. Use a separate pairing window for each phone and keep the QR private. `cevd devices deny ID` restricts a phone to input; `cevd devices revoke ID` removes it. Use the updated CLI for registry v2. The grant command is optional and can undo a deny.
- **XFCE/X11**: requires the logged-in desktop environment in the user service, `xorg-xrandr`, `xfconf`, XFWM compositing and desktop zoom. Output scaling requires one unrotated display and a uniform XRandR transform. Uses a 48px minimum cursor and Bibata Modern Ice if installed. **Niri**: monitor scaling and manually pannable phone Lens via `grim` on one output at 0,0; no native desktop magnifier or cursor query on 26.04. **Hyprland**: native output and zoom commands, `grim` for Lens on a single unrotated output. Features depend on compositor support.

### Other controls

- **240Hz+ Unbuffered Trackpad:** Sub-pixel Q12.4 pointer motion, 1-finger tap (`LMB`), double-tap-and-hold drag, 2-finger tap (`RMB`), 2-finger smooth scroll (`REL_WHEEL_HI_RES`), 2-finger pinch-to-zoom, 3-finger left/right focus swipes, and an inline sensitivity drawer.
- **Gyro Air-Mouse:** Centers the cursor on the focused monitor whenever `GYRO` activates, tracks device orientation at 125Hz, and turns 1-finger trackpad drags into vertical scroll while active.
- **Full Keyboard + Live IME Bridge:** Tactile QWERTY + F1–F12 / Media row, sticky `SUPER` / `CTRL` / `ALT` / `SHIFT` modifiers (tap to latch, double-tap to lock `*`), and an Android IME bar (`LIVE` / `LINE`) with a tappable cursor and `PULL` / `SYNC` for GUI text fields.
- **Niri & Hyprland Compositor Deck + Media Strip:** Live workspace strip, focused window readout, Focus/Move D-pads, layout/window sizing, display rotation (`0°` / `90°` / `180°` / `270°` / `Cycle`), screenshots, monitor power (`DPMS`), Hyprland scratchpad (`SCRATCH` / `→ SCRATCH`) & split/pin controls, PipeWire volume (`0–150%`) + mute + mic mute, MPRIS playback controls, and custom macros from `~/.config/cev/config.toml`.
- **Offline QR & PIN Pairing:** Scan the terminal QR code locally with CameraX + ZXing (no Google Play Services required), pair over LAN auto-discovery with a 6-digit X25519 PIN, or connect over USB (`adb reverse`).
- **Demand-Driven Battery Optimization:** 30-second foreground and background-grace idle disconnect, automatic wake-and-replay of your tap/gesture on reconnect, adaptive 120Hz boost only during active touch/gyro, and Obsidian Studio (`#0C0A09`) + AMOLED Stealth (`#000000`) themes.

---

## Requirements

### Desktop (Arch Linux + Niri / Hyprland)

- **OS & Compositor:** Arch Linux running `niri` (`$NIRI_SOCKET`) or `hyprland` (`$HYPRLAND_INSTANCE_SIGNATURE`, supports both Hyprland 0.56+ Lua `hl.dsp.*` and legacy `.conf` dispatchers, including Caelestia and Ryoku; other Wayland compositors still work in `/dev/uinput` mouse/keyboard mode)
- **Required runtime packages:** `wl-clipboard`, `wireplumber`, `playerctl`, `libpulse`
- **Compositor (pick one):** `niri` or `hyprland`
- **Build dependencies (if building from source):** `rustup` (recommended; provides `cargo` + `rustc` and supports Android cross-compilation) or `rust` (desktop-only; conflicts with `rustup`)
- **Optional packages:**
  - `android-tools` — USB `adb reverse` tunnel mode (`--auto-adb`)
  - `wtype` — non-ASCII Unicode typing fallback
  - `caelestia` / `ryoku-cmd-ryoshot` / `hyprshot` / `grimblast` / `grim` — screenshot capture on Hyprland
  - `firewalld` or `ufw` — if you manage LAN firewall rules

### Phone (Android)

- Android 8.0+ (`minSdk 26`, `arm64-v8a`)
- Camera permission (optional, only needed for QR pairing; PIN, LAN discovery, USB ADB, and `cev://` URI paste work without it)

---

## Clean Arch Linux Install Guide

Follow these steps on a fresh Arch Linux + Hyprland (vanilla, Caelestia, or Ryoku) or Niri installation.

### 1. Install Desktop Dependencies

Install the runtime tools first:

```bash
sudo pacman -S --needed wl-clipboard wireplumber playerctl libpulse
# Plus your compositor if not already installed: hyprland or niri
```

Install the Rust toolchain (`rustup` is recommended because it supports both `cevd` and Android `aarch64-linux-android` builds; on Arch, `rustup` and `rust` conflict with each other):

```bash
# Recommended (if you don't already have `rust` installed):
sudo pacman -S --needed rustup
rustup default stable
```

*(If you already have Arch's `rust` package installed and only want to build `cevd`, skip `rustup` — `rust` already provides `cargo`.)*

Optional tools (recommended for USB mode, Unicode fallback, and Hyprland screenshots):

```bash
sudo pacman -S --needed android-tools wtype grim
```

### 2. Clone, Build, and Install `cevd`

```bash
git clone https://github.com/FeV-06/CeV.git
cd CeV
cargo build --release -p cevd
sudo install -Dm755 target/release/cevd /usr/local/bin/cevd
```

Installing to `/usr/local/bin/cevd` puts `cevd` in `$PATH` immediately across all shells and `systemd --user` on a clean Arch install.

<details>
<summary>Rootless alternative (~/.local/bin/cevd)</summary>

On a fresh Arch install, `~/.local/bin` is not in `$PATH` by default. If you prefer installing without `sudo`:

```bash
install -Dm755 target/release/cevd ~/.local/bin/cevd
export PATH="$HOME/.local/bin:$PATH"   # add this line to ~/.bashrc or ~/.zshrc
```

</details>

> **AUR / `makepkg` packaging:** Arch packaging files (`PKGBUILD`, `cev.install`, udev rule, `modules-load.d` drop-in, and `cevd.service`) live under `packaging/arch/`. Once the repository is public or mirrored, `yay -S cev` / `paru -S cev` installs `/usr/bin/cevd`, `/usr/lib/systemd/user/cevd.service`, and the `/dev/uinput` rules automatically.

### 3. Enable Unprivileged `/dev/uinput` Access

On a clean Arch install, `/dev/uinput` is either not loaded yet or restricted to `root`. Install the included `modules-load.d` and `udev` rules so your user can create virtual input devices without running `cevd` as root:

```bash
sudo install -Dm644 packaging/arch/cev-uinput.conf /etc/modules-load.d/cev-uinput.conf
sudo install -Dm644 packaging/arch/70-cev-uinput.rules /etc/udev/rules.d/70-cev-uinput.rules
sudo modprobe uinput
sudo udevadm control --reload-rules && sudo udevadm trigger /dev/uinput
```

To also enable physical keyboard/mouse desync detection (`/dev/input/event*`) and non-seat `/dev/uinput` access, add your user to the `input` group and log out/in:

```bash
sudo usermod -aG input "$USER"
```

### 4. Open Firewall Ports (Wi-Fi LAN Mode)

If `firewalld` is active on your machine, open CeV's transport (`49152/tcp`, `49152/udp`) and LAN discovery (`49153/udp`) ports:

```bash
sudo firewall-cmd --add-port=49152/tcp --add-port=49152/udp --add-port=49153/udp --permanent
sudo firewall-cmd --reload
```

If you use `ufw` instead:

```bash
sudo ufw allow 49152/tcp && sudo ufw allow 49152/udp && sudo ufw allow 49153/udp
```

*(If you only plan to use USB `adb reverse`, you can skip this step — USB mode tunnels over `127.0.0.1`.)*

### 5. Run Guided Setup Inside Niri or Hyprland

Inside your running Hyprland or Niri session, run:

```bash
cevd setup
```

`cevd setup` verifies:
1. `/dev/uinput` read/write access
2. Compositor IPC (`$NIRI_SOCKET` or Hyprland `.socket.sock` in Lua/conf mode)
3. Required desktop tools (`wl-paste`, `wl-copy`, `wpctl`, `playerctl`, `pactl`) and optional tools (`adb`, `wtype`)
4. `firewalld` port status
5. Imports session env vars (`WAYLAND_DISPLAY`, `HYPRLAND_INSTANCE_SIGNATURE`, `NIRI_SOCKET`) into `systemd --user`, enables and starts `cevd.service` (`--auto-adb` enabled)
6. Prints your pairing **QR code**, **`cev://` URI**, and **6-digit PIN**

To run a non-mutating diagnostic check anytime:

```bash
cevd setup --check
```

---

## Android App Setup

### 1. Install the APK

Download the latest `CeV-*.apk` from **GitHub Releases** and install it on your Android phone (or install via ADB from a local build):

```bash
adb install -r dist/CeV-1.0.0.apk
```

### 2. Complete the 4-Step Onboarding Wizard

1. **01 DESKTOP:** Confirms desktop setup (`cevd setup`).
2. **02 LINK:** Pair using any of four methods:
   - **Scan Pairing QR:** Tap `SCAN PAIRING QR` and point your camera at the QR printed by `cevd setup` or `cevd pair`. CeV automatically picks the IP matching your phone's Wi-Fi subnet and stores fallback IPs.
   - **LAN Auto-Discovery + PIN:** Tap your discovered desktop host and enter the 6-digit PIN shown in the terminal.
   - **USB Cable (`adb reverse`):** Plug in via USB with USB Debugging enabled (`cevd.service` auto-forwards `tcp:49152`), then tap **USB ADB Tunnel** (`127.0.0.1:49152`).
   - **Paste `cev://` URI:** Paste the URI printed by `cevd setup` / `cevd pair`.
3. **03 DEVICE:**
   - Allow **Keep-Alive Notification** (Android 13+) so brief app switches stay connected during the 30s grace window.
   - Set **Battery Optimization** to **Unrestricted** (especially on HyperOS/MIUI) so the OS does not throttle Wi-Fi latency while active.
   - Choose **Obsidian Studio** (`#0C0A09`) or **AMOLED Stealth** (`#000000`) and toggle haptics.
4. **04 CONTROL:** Test live cursor movement, `CENTER CURSOR`, and `TEST OVERVIEW` directly from the onboarding pad.

> **HyperOS / MIUI note:** HyperOS intercepts simultaneous 3-finger vertical swipes at the OS level for screenshots. Toggle the **`NIRI`** pill on the trackpad for 1-finger Niri workspace/column swipes, or disable *"Slide 3 fingers down to take a screenshot"* in HyperOS settings.

---

## Controls & Gestures

### Trackpad Tab

| Gesture / Control | Action |
|---|---|
| 1-finger drag | Move cursor |
| 1-finger tap | Left click (`LMB`) |
| Double-tap & hold | Drag lock (text selection / window drag) |
| 2-finger tap | Right click (`RMB`) |
| 2-finger drag | Smooth vertical & horizontal scroll |
| 2-finger pinch out / in | Zoom in / out (`Ctrl` + hi-res wheel) |
| 3-finger tap | Middle click (`MMB`) |
| 3-finger swipe left / right | Focus column/window right / left |
| `NIRI` / `HYPR` pill | Toggle 1-finger compositor swipe mode (L/R focus, U/D workspaces, tap Overview) + quick-nav strip |
| `GYRO` pill | Toggle gyro air-mouse (centers cursor on focused monitor + 1-finger vertical scroll) |
| `1F SCR` button | Lock 1-finger vertical scroll |
| Sensitivity pill (`1.35x`) | Open inline Pointer / Scroll / Gyro sliders + `ACCEL`, `NAT SCROLL`, `HAPTICS` |

### Keyboard & Live IME Bridge

- **Sticky Modifiers (`SUPER`, `CTRL`, `ALT`, `SHIFT`):** Tap once to latch for the next key (works with both the in-app keyboard and Android's system IME/Gboard); double-tap to lock (`*`).
- **`LIVE` / `LINE` Bar:** `LIVE` streams keystrokes immediately with a tappable inline cursor; `LINE` lets you compose/swipe a full phrase before sending.
- **`PULL` / `SYNC`:** Pulls text from the focused desktop GUI text box via `wl-clipboard` (safely blocked on terminal emulators so `Ctrl+C` is never sent to a shell).

### Compositor & Media Deck (`NIRI & MEDIA` / `HYPR & MEDIA`)

- **Top HUD:** Connection status pill (tap to open Link & Tuning sheet), Media strip toggle, AMOLED toggle, Phone orientation lock (`Auto` / `L` / `P`), `OVW` (Niri Overview, or `ryoku:overview` / `caelestia:showall` / `hyprexpo` / `special:scratch` on Hyprland), `REL` (panic release all held keys/buttons), and live workspace strip.
- **Deck Tab:** Focus/Move D-pads, layout/window sizing (`SPLIT`, `GROUP`, `PIN`, `SCRATCH` on Hyprland; `PRESET W`, `TABBED`, `EXPAND` on Niri), display rotation (`0°` / `90°` / `180°` / `270°` / `Cycle`), screenshots, monitor power (`DPMS`), PipeWire volume (`0–150%`) + mute + mic mute, MPRIS playback controls, and custom macros.
- **Quick Settings Tile:** Add **CeV Remote** to Android Quick Settings for one-tap launch and connection status.

---

## Configuration & CLI

### Desktop Config (`~/.config/cev/config.toml`)

Created automatically on first run. You can customize ports, sensitivity, `natural_scroll`, and custom macros (`niri`, `hypr`, `combo`, `spawn_sh`, `text`):

```toml
port = 49152
discovery_port = 49153
discoverable = true
mouse_sensitivity = 1.0
scroll_sensitivity = 1.0
natural_scroll = false

[[macros]]
name = "term"
label = "Terminal"
kind = "spawn_sh"
cmd = "alacritty"

[[macros]]
name = "scratch"
label = "Scratchpad"
kind = "hypr"
dispatcher = "hl.dsp.workspace.toggle_special(\"scratch\")"
```

The persistent 256-bit pre-shared key is stored at `~/.config/cev/key` (`0600`).

### `cevd` Commands

```bash
cevd setup [--check] [--no-pair] [--yes] [--port PORT] [--no-auto-adb]
cevd serve [--port PORT] [--pair] [--adb] [--auto-adb] [--no-discovery]
cevd pair [--rotate]
cevd adb [--port PORT]
cevd install-service [--port PORT] [--no-auto-adb] [--no-start]
cevd uninstall-service
cevd status
cevd test-input
cevd --version
```

---

## Building from Source

### Desktop Daemon Only

```bash
cargo test --workspace
cargo build --release -p cevd
```

### Full Build (Desktop Daemon + Android JNI `.so` + Release APK)

Requires:
- `rustup` with the `aarch64-linux-android` target (`rustup target add aarch64-linux-android`)
- Android SDK (`compileSdk 35`, `ANDROID_HOME` set) and NDK (`27.1.12297006` or newer under `$ANDROID_HOME/ndk/`, auto-detected by `scripts/build-rust-android.sh`)
- JDK 21

```bash
./scripts/build-all.sh
```

Outputs:
- `dist/cevd` — stripped Linux daemon binary
- `dist/CeV-1.0.0.apk` — R8-minified `arm64-v8a` Android APK

---

## Troubleshooting

- **`cevd: command not found`:** Install to `/usr/local/bin/cevd` (`sudo install -Dm755 target/release/cevd /usr/local/bin/cevd`), or if using `~/.local/bin/cevd`, add `export PATH="$HOME/.local/bin:$PATH"` to your shell rc and run `~/.local/bin/cevd setup`.
- **`rust` and `rustup` are in conflict:** On Arch Linux, `rustup` provides `rust` and `cargo`. Use `sudo pacman -S --needed rustup && rustup default stable` (required for Android `aarch64-linux-android` builds), or keep your existing `rust` package if only building `cevd`.
- **`/dev/uinput: permission denied` or missing:** Ensure `uinput` is loaded (`sudo modprobe uinput`) and `70-cev-uinput.rules` is installed and triggered (`sudo udevadm control --reload-rules && sudo udevadm trigger /dev/uinput`).
- **`Compositor IPC` not found (`$NIRI_SOCKET` / `$HYPRLAND_INSTANCE_SIGNATURE`):** Run `cevd setup` and `cevd.service` inside your graphical Niri or Hyprland session (`systemctl --user import-environment` / `graphical-session.target`). `cevd` also scans `$XDG_RUNTIME_DIR/niri.*.sock` and `$XDG_RUNTIME_DIR/hypr/*/.socket.sock` automatically.
- **Phone cannot discover desktop on Wi-Fi:** Open `49152/tcp`, `49152/udp`, and `49153/udp` in `firewalld` or `ufw`, or scan the QR code / connect over USB (`adb reverse`).
- **UDP blocked on a strict network:** CeV automatically detects unanswered UDP probes after 3 seconds, falls back to `TCP_NODELAY`, and auto-recovers if UDP opens up.
- **Updating a running `cevd` binary:** Stage atomically (`sudo install -Dm755 dist/cevd /usr/local/bin/cevd` or `cp dist/cevd ~/.local/bin/cevd.new && mv ~/.local/bin/cevd.new ~/.local/bin/cevd`) and run `systemctl --user restart cevd.service`.

---

## License

[MIT](LICENSE)
