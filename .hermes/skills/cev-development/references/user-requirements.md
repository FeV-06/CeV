# User Requirements & Preferences

## Explicit User Requirements

- **Project location & name:** `~/GitRepos/CeV` (`/home/fev/GitRepos/CeV`).
- **Stack:** Rust core + desktop CLI/daemon (`cevd`), Kotlin/Compose Android UI with Rust `cdylib` JNI core (`cev-core`).
- **Performance:** "fast as fuck" — unbuffered high-refresh-rate mouse streaming, minimal latency.
- **Connectivity:** Support both Wi-Fi LAN (UDP+TCP + discovery) and USB (`adb reverse` / tethering).
- **Input & Niri scope:** Raw trackpad + full keyboard (system IME + custom tactile matrix + sticky modifiers) + Niri IPC actions/macros (`$NIRI_SOCKET`).
- **Requested v0.2 features:**
  - Sensitivity slider accessible directly inside the Android app (not buried only in settings).
  - Orientation rotation shortcuts (phone orientation toggle + Niri display rotation).
  - Systemd user service (`cevd install-service`) + automatic `adb reverse` whenever USB connects (`--auto-adb`).
  - Gyro air-mouse mode that **centers the cursor on the focused monitor on every `GYRO` activation**.
  - AMOLED black mode + Android Quick Settings tile.
  - Live media & audio strip (`wpctl` + `playerctl`).
- **Explicit UX & behavior corrections from user testing:**
  - Live keyboard must show the typed text on the phone screen in a single clean input bar and **never truncate long sentences with `...`**.
  - Sticky modifiers pressed in the app (e.g., double-tap `SHIFT` → `SHIFT*`) must combine with keys typed on **both** the Android system keyboard and the in-app keyboard (e.g., `SUPER` + `SHIFT*` + `t`/`T` → `Super+Shift+T`).
  - Top-left connection indicator must not truncate to `archfev · ...`.
  - Tapping `NIRI` toggles 1-finger Niri swipe mode (not hold-to-use); keep 3-finger left/right working, and **do not display `"3F"` text in the UI**.
  - Auto-hide the mouse button row on the Trackpad tab while the Android soft keyboard is open.
  - Double-tap-and-hold text selection must keep the selected text highlighted when releasing the hold.
  - **Gyro mode 1F scroll:** When `GYRO` (or `AIR`) is active, 1-finger up/down on the trackpad scrolls vertically.
  - **Niri upward swipe:** Upward swipe in Niri mode must switch workspace (`FOCUS_WORKSPACE_UP`), not open Overview (1F tap in Niri mode already toggles Overview).
  - **2F tap right-click:** 2-finger tap on the trackpad must reliably trigger right-click (`RMB`).
  - **Live keyboard cursor & focus sync:** Enter / Shift+Enter (`↵`) and Backspace must stay 1-to-1 in sync; tapping inside the live sentence on Android must move the desktop cursor; desktop cursor moves / text-box switches must be detected/synced rather than silently appending to the end of a stale sentence.
  - **30s idle disconnect + action replay on wake:** Disconnect after 30s idle (both foreground and background grace), auto-reconnect on app launch or whenever the user starts interacting again, and save/replay the user's wake-up action(s) automatically once reconnected.
  - **2-finger pinch-in / pinch-out zoom:** Pinching out zooms in and pinching in zooms out on the trackpad.
  - **Hyprland + multi-compositor dynamic UI:** Keep Niri actions intact while adding full Hyprland compatibility (including Caelestia and Ryoku); dynamically detect the active compositor on desktop (even across logout/login) and adapt the Android UI reactively to whichever host/compositor is connected (confirmed working on hardware by user 2026-11-29).
  - **Clean Arch Linux install compatibility:** Resolve `rust` vs `rustup` conflict (`rustup` needed for `aarch64-linux-android`), ensure `cevd` lands in default `$PATH` (`/usr/local/bin/cevd`), and avoid missing-tool failures (`which`, `WAYLAND_DISPLAY` in `systemd --user`).
  - **Android Shell, HUD & Touchpad UI/UX (2026-11-29):**
    - Refine existing Obsidian/AMOLED hardware-instrument aesthetic (keep identity, fix ergonomics, `48dp` touch targets, true `#000000` AMOLED system bars, `BackHandler` on `ConnectSheet`, zero status truncation).
    - **Dynamic right-edge scroll rail:** Touches starting on the right-edge rail scroll vertically (`EDGE SCROLL`), while cursor sweeps starting outside the rail and crossing over it continue moving the cursor; keep the `1F SCR` toggle button.
    - **Portrait mouse row:** `BACK · LMB · MMB · RMB · FWD` with `1F SCR` in the attached top mode bezel.
    - **Multi-finger touch highlights & magnetic ocean-wave grid:** Render touch highlights for all simultaneous fingers (not just pointer 0), pull grid dots magnetically inward toward fingers, animate the idle grid as random ocean waves, and keep the live `Hz` badge text centered.
  - **Screen tab landscape Option C overlay (2026-12-25, after device testing):**
    - Landscape Screen tab with a live desktop must be a full-bleed 16:9 frame with translucent low-opacity overlay chrome (emulator-style), not a layout that reserves space for controls; remove the mouse hold deck (LMB/RMB/MMB/BACK/FWD) — mouse actions belong on the trackpad surface.
    - **TAP mode only** — TRACK mode was declared useless and removed. Tap = left click, long-press = right click, 2F pinch = remote zoom, 2F drag = remote scroll when INTERACT.
    - **Remove LENS completely** from the landscape fullscreen (also hide compositor + `1F SCR` pills there — inert without a trackpad surface). Keep COUCH/DESK, SCALE %, tuning, live IME bar, sticky mods + quick keys.
    - **Workspace number buttons** inside the landscape full HUD (user phrase: "workspace numbers"), for both Existing and Remote views; focused = amber.
    - **Text-field auto-zoom:** host detects text-input focus via Wayland `zwp_input_method_v2` → phone smoothly zooms ~2.0× anchored at the last tap, framed above the system keyboard, and opens the live IME. Jumping straight to another text field (repeated `activate` without `deactivate`) must still re-zoom/re-anchor. Closing the live IME must zoom out; tapping the same already-focused text field again must detect that and zoom back in. X11 auto-zoom skipped for now, marked future work.
    - **INTERACT ⇄ VIEW toggle:** VIEW = pinch/pan modify the Android view only (local zoom/pan, 1×–4×), taps still click through the transform; INTERACT = gestures act on the desktop.
    - Portrait stacked layout unchanged.
  - **Screen tab hardware video + overlay islands (2026-12-26):**
    - 60–120 fps hardware H.264 stream for the existing screen over LAN, falling back to JPEG when the stream is unavailable.
    - HUD is separate islands (not one continuous strip) so gaps pass taps to the desktop; smaller 28–30 dp controls; while the live IME is on, only the IME island stays (HUD/couch/tuning/mod strip hidden).
  - **Focus / typing viewport (2026-12-26):**
    - Do not re-open the IME on arbitrary taps; only zoom when a real text-field focus follows a recent tap. Auto-frame typing above the keyboard and restore the exact prior view on keyboard close, confirmed focus loss, or confirmed post-Enter clear (keep the keyboard open on clear). No field contents leave the host; sensitive fields suppressed.
  - **Touchscreen / tablet mode (2026-12-27):**
    - Existing Wayland desktop gets raw multitouch (10 slots) on the Screen tab; Remote stays pointer/pad. `TOUCH ⇄ PAD` toggle (Existing only); pad mode docks the trackpad panel left (46%, max 460 dp) with the vertical scroll rail on the far-right edge.
  - **Touch latency priority lanes (user-approved 2026-12-27):** touch as its own small binary frame, cached device authorization, ordered down/up/cancel with coalesced moves, dedicated Android touch thread, off-main frame decode/JSON parse.
  - **Mobile-aware stream + instrumentation (user-approved 2026-12-27, Option B + C):** choose stream profile from the phone's active transport (wifi/ethernet high, cellular low, else balanced), latest-wins video with ~150 ms backlog and newest-keyframe jump, host inject-time stats in the HUD, JPEG fallback poll backoff.
- **Screen transport low-latency / Tailscale + user-changeable presets (2027-01-01):** optimize screen transport further for low latency and Tailscale-bound connections (MTU 1280 UDP lane, TCP `TCP_NOTSENT_LOWAT`/`TIOCOUTQ`, NVENC ULL + tight VBV + HEVC + downscaling), and expose user-changeable presets (`auto`/`ultra`/`lan`/`tailscale`/`balanced`/`low`, plus transport & codec) with live switching.
- **Plain-English dropdown UI (2027-01-01):** avoid squeezed button rows; present screen quality settings as intuitive dropdowns with human-friendly labels/descriptions (`Auto (Recommended)`, `Home Wi-Fi`, `Remote (Low Latency)`, etc.) rather than cryptic acronyms.
- **LAN-first QR pairing fallback (2027-01-01):** when connecting via QR scanner (`cevd pair`), always prioritize LAN over Tailscale (even if Tailscale VPN is active on the phone or a prior session fell back to Tailscale); only try Tailscale if LAN fails.

## Standing User & Environment Constraints

- **Never run `adb install` or install APKs** without explicit user direction. **Exception (granted 2026-12-25):** the user explicitly authorized installing CeV APKs on the USB-connected adb device (`38441a54`) without asking each time. Still never install on any other device or run adb install for other projects without direction.
- **Never run `sudo` / elevated ops** — present copy-paste commands for the user (e.g., `firewall-cmd`).
- **Never `git push`** unless explicitly asked; show generated scripts/artifacts for review before pushing.
- **Never touch or restart other running services** (VoiceNotes, Nextcloud, etc.).
- **Architecture preference:** Fix root causes at the architectural level; reject patchwork mitigations.

## Agent-Inferred Decisions (Not Explicitly Mandated)

- Obsidian Stone-950 (`#0C0A09`) + Amber (`#F59E0B`) default palette paired with `#000000` AMOLED Stealth palette (matching FeV's Neural Dashboard aesthetic).
- Default macro list in `config.rs` seeded from `~/.config/niri/rebinds.kdl` (`ryoku-app terminal`, `ryoku-shell launcher/clipboard/lock`, Niri tiling actions).
- `NIRI` 1-finger swipe mode + quick-nav strip chosen as the vertical Niri gesture solution alongside 3F L/R to avoid HyperOS's OS-level 3-finger screenshot interception.
- `NIRI` and `GYRO` trackpad pills made mutually exclusive for 1-tap switching between 1F Niri swipes and 1F Gyro scroll (`1F SCR` also toggles 1F vertical scroll independently of gyro).
- Option C chosen for live-keyboard cursor/focus sync (tappable cursor + per-window buffers + physical `evdev` / Wayland `im_v2` desync detection + GUI `PULL`) after live Wayland/AT-SPI2 probes proved desktop apps do not emit `surrounding_text`.
