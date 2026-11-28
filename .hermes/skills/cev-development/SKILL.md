---
name: cev-development
description: "Manual-only: load only on /cev-development or request."
version: 1.0.0
author: fev
license: MIT
metadata:
  hermes:
    tags: [project-development, handoff, manual-only, rust, android, niri, hyprland]
---

# CeV Development Context

Persistent development handoff for **CeV** (`/home/fev/GitRepos/CeV`) — an ultra-low-latency remote mouse, keyboard, gyro air-mouse, media controller, and Niri / Hyprland compositor deck for Arch Linux + Android.

## When to Use

Use **only** when the user explicitly invokes `/cev-development` or explicitly asks to load `cev-development`. Never load speculatively.

## Manual-Only Gate

- **Load and act ONLY when explicitly invoked** via `/cev-development` or an explicit user request naming `cev-development`.
- **Abort immediately** if loaded speculatively without explicit user invocation.
- Loading this skill initializes context only — do **not** start pending tasks without the user's latest instruction.

## Future Agent Protocol

1. Verify manual invocation; read only the `references/*.md` files relevant to your assigned task.
2. Respect explicit user requirements and constraints in `references/user-requirements.md` (especially: never run `adb install`, `sudo`, or `git push` without explicit user direction).
3. Do not repeat documented failed approaches or rediscover documented architecture (`references/lessons-learned.md`, `references/engineering-decisions.md`).
4. Inspect only the live files relevant to your task and verify potentially stale state before editing.
5. The user's latest instructions and verified live project state take precedence over historical notes.

## Project Snapshot

- **Root:** `/home/fev/GitRepos/CeV` (private GitHub repo `https://github.com/FeV-06/CeV`, `main` synced with `origin/main` at `aa6192e`; release tag `v0.2.0` at `b763658`)
- **Stack:** Rust workspace (`cev-proto`, `cev-core` `cdylib` JNI `arm64-v8a`, `cevd` Linux daemon, `0.2.0`) + Native Android Kotlin/Jetpack Compose (`com.fev.cev`, `versionCode = 2`, `versionName = "0.2.0"`, Gradle 8.13, AGP 8.5.2, Kotlin 2.0.20, NDK 27.1)
- **Desktop Target:** Arch Linux, `niri 26.04` (`$NIRI_SOCKET`) or `hyprland 0.57.0` (`$HYPRLAND_INSTANCE_SIGNATURE`, Lua `hl.dsp.*`/`eval` + legacy `.conf`), `/dev/uinput` + `/dev/input/event*` (`input` group), Wayland (`zwp_input_method_v2`, `wl-clipboard`), PipeWire (`wpctl`), MPRIS (`playerctl`), `firewalld` (`public` zone)
- **Build Entrypoint:** `/home/fev/GitRepos/CeV/scripts/build-all.sh` → outputs `dist/cevd` (also installed to `~/.local/bin/cevd`) and `dist/CeV-0.2.0.apk`

## Latest Development Checkpoint (2026-11-28)

- **Completed:** Full v0.1 + v0.2 + 2026-11-26 trackpad/Niri/cursor-sync + 2026-11-27/28 Option B battery optimization, 2F pinch-to-zoom, onboarding/QR pairing, `v0.2.0` release packaging, and **Hyprland compositor support** built and verified on host:
  - **Hyprland Compositor Support (2026-11-28):**
    - `cev-proto`: Added `WmActionId` alias and action IDs `121..=126` (`ToggleSpecialWorkspace`, `MoveToSpecialWorkspace`, `PinWindow`, `CycleNextWindow`, `CyclePrevWindow`, `ToggleSplit`) while keeping `1..=120` backward-compatible.
    - `cevd`: Added `hypr_ipc.rs` (pure Unix `.socket.sock` + `.socket2.sock` event stream, auto-detecting Hyprland 0.56+/0.57+ Lua `hl.dsp.*`/`eval` vs legacy `.conf` `dispatch`/`keyword` with socket-change cache invalidation, scale+transform-aware `focused_output_center_norm()`, `activewindow` `class` + hex `address` mapping for terminal `PULL` safety & per-window buffers, named workspace `id < 0` support, `ryoku:overview`/`caelestia:showall`/`hyprexpo`/special-workspace overview detection, `ryoku-cmd-ryoshot`/`caelestia`/`hyprshot`/`grimblast`/`grim` screenshots, and `eval hl.monitor(...)` rotation), `compositor.rs` (`CompositorKind`, `CompositorClient`, `find_in_path` replacing `which`, `detect_wayland_display` env injection, `spawn_compositor_watcher`, detached `sh -c` `SpawnSh` fallback), and `input_watch.rs` (`spawn_wayland_im_watcher` reconnect loop across logout/login). Updated `config.rs` (`MacroAction::Hypr` + portable Ryoku/Caelestia/Arch `default_macros()`), `setup.rs` (`systemctl --user import-environment` + `$PATH` check), `main.rs`, `packaging/arch/PKGBUILD` (`niri` moved to `optdepends` alongside `hyprland`, `makedepends=('cargo')` for `rustup` compatibility), `.cargo/config.toml`, and `scripts/build-rust-android.sh` (portable NDK auto-detection).
    - Android: Extended `NiriSnapshot` with `compositor` + `capabilities` (`isHyprland`, `compositorLabel`), added `FOCUS_WORKSPACE_NAME = 74` + `121..=126` to `NativeCore.kt`, and adapted `MainActivity.kt` (`HYPR & MEDIA` / `NIRI & MEDIA`, named workspace dispatch, host-switch/manual-disconnect telemetry reset), `TrackpadScreen.kt` (`HYPR` / `NIRI` pill + quick-nav strip), `NiriDeckScreen.kt` (Hyprland focus/move/split/group/pin/scratchpad buttons), `OnboardingScreen.kt`, and `ConnectSheet.kt`.
  - `0xC2` per-session AEAD protocol (`ChaCha20-Poly1305` + X25519 6-digit PIN pairing) + automatic UDP health check with `TCP_NODELAY` fallback.
  - **Option B Demand-Driven Power Pipeline (diagnosed from live `dumpsys batterystats` showing `450 mAh` #1 drain: `435 mAh` `FLAG_KEEP_SCREEN_ON` + `lockCount=2` `WIFI_MODE_FULL_LOW_LATENCY` + 14h background `CeVKeepAliveService` + `171k` TX packets):**
    - Wire frame `0x17 ClientState { active: bool }`: `cevd` gates `StateSync`, `MediaSync`, `input_watch` `TextSync`, and `media_watcher` polling on `has_active_clients`, pushing fresh snapshots on `active: true`.
    - `cev-core`: persistent `EVENT_CHANNEL` + `nativeWakeEventPoller()`, zero-idle-wakeup threads (`tcp_rx.recv()` + `TcpOut::Shutdown`, `eventfd` + `poll(..., -1)` in `cev-cli-udp-rx`, `TCP_USER_TIMEOUT` + `shutdown` in `cev-cli-tcp-rx`), `6ms` (~166Hz) coalescing with `0ms` first-sample wake, and race-free `PENDING_ACTIONS` replay queue (`5s` discrete / `2s` motion TTL) flushed atomically on reconnect.
    - Android: `CeVKeepAliveService` stripped of `WifiLock` with a `30s` background grace timer (`ACTION_ENTER_BACKGROUND_GRACE`); `MainActivity` releases `WifiLock` on `onPause`/`onStop`, enforces `30s` foreground idle disconnect (clearing `FLAG_KEEP_SCREEN_ON`, dropping to 60Hz, disarming gyro), wakes & replays queued actions immediately on any `NativeCore.send*` / `onUserInteraction()`, boosts 120Hz only during active trackpad/gyro use, pauses `nativePing()` in background (`5s` foreground cadence), pauses `nativePollEvent` when backgrounded & disconnected, isolates telemetry into `@Stable` `CeVTelemetryState` + leaf composables, caches `displayRotation` via `DisplayListener` at `125Hz` (`8000µs`) gyro sampling, and moves cursor blink to draw phase.
  - **2-Finger Pinch-to-Zoom:** Wire frame `0x18 PinchZoom { delta_hi: i16, phase: u8 }` + `nativeSendPinchZoom` + `VirtualInput::pinch_zoom` (`KEY_LEFTCTRL` held across `Start`/`Step`/`End` + `REL_WHEEL_HI_RES`/`REL_WHEEL` detents, cleaned up in `release_all()`) + `TrackpadTouchView` symmetric left/right-hand 2F vector disambiguation (`twoFingerPid0/1`, `opposing` dot-product check, `6.5dp`/`8.5dp` pinch priority ahead of `10dp` parallel scroll after `35ms` settle, `180ms` scroll-to-pinch rescue, `6.5f` pinch gain).
  - **First-Run Onboarding, `cevd setup`, AUR Packaging & Offline QR Pairing (2026-11-28):**
    - `cevd`: `parse_lan_ips_from_ip_output` filters virtual bridge/container NICs and prioritizes physical LAN ahead of Tailscale/VPN; `build_pairing_uri` URL-encodes hostnames and appends `&ips=...`; `cevd setup` (`--check`, `--no-pair`, `--yes`, `--port`, `--no-auto-adb`) checks `/dev/uinput`, `$NIRI_SOCKET`, `wl-clipboard`/`wireplumber`/`playerctl`/`libpulse`/`adb`/`wtype`, `firewalld` (`systemctl is-active` + `firewall-cmd --list-ports`), enables `cevd.service`, and prints pairing QR + PIN; `cevd --version` enabled via `clap`.
    - `packaging/arch/`: `PKGBUILD` (`pkgver=0.2.0`, `url="https://github.com/FeV-06/CeV"`, installs `LICENSE`), `cev.install`, `70-cev-uinput.rules`, `cev-uinput.conf`, `cevd.service` for AUR (`yay`/`paru`/`pacseek`).
    - Android: Offline CameraX `1.4.2` + ZXing `core:3.5.4` `QrScannerSheet` (normal + inverted luminance passes per frame, animated scan beam, torch toggle, `BackHandler`, explicit `provider.unbindAll()` + `analysis.clearAnalyzer()` + `isDisposed` guard fixing `13.4 mAh` `camera:bg` leak, zero Play Services), `SavedHost.fallbackHosts` + subnet-aware `parseCevUri`, 4-step hardware-instrument `OnboardingScreen` (`AnimatedContent` + `BackHandler`, dot-matrix `HardwareLinkHero`, unified terminal block, QR hero stage, live `Obsidian`/`AMOLED` theme swatches, `Canvas` gesture tiles + dot-matrix live test pad), `ConnectSheet` `SCAN QR` + `RUN ONBOARDING GUIDE`, and auto-skip migration for existing paired users.
    - **Repo, Versioning & Release (`v0.2.0`):** Assigned `0.2.0` across `Cargo.toml`, `android/app/build.gradle.kts` (`versionCode = 2`, `versionName = "0.2.0"`), `packaging/arch/PKGBUILD`, and dynamic `scripts/build-all.sh`; added `LICENSE` (MIT), `/android/local.properties` to `.gitignore`, and clean-Arch first-time-user `README.md`; initialized git, pushed systematically to private GitHub repo `FeV-06/CeV`, and published GitHub Release `v0.2.0` with `CeV-0.2.0.apk`.
  - Prior 2026-11-26 features: Gyro 1F vertical scroll, Niri upward swipe `FOCUS_WORKSPACE_UP`, reliable `2F TAP → RMB`, and live keyboard Option C cursor/box sync (`0x14`–`0x16`, `input_watch.rs`, `wl-clipboard` GUI `PULL`).
- **Last Observed Verification:** `cargo test --workspace` (**15/15 passed**: `cev-core` 1, `cev-proto` 3, `cevd` 11 incl. mock Hyprland Lua & legacy `.conf` socket tests and named workspace snapshot), `./scripts/build-all.sh` (clean release build: `dist/cevd` `2.0M` `cevd 0.2.0`, `libcev_core.so` `730K`, `dist/CeV-0.2.0.apk` `2.5M` R8-minified), `unzip -l` & `aapt dump badging` verified APK (`versionCode='2'`, `versionName='0.2.0'`, `CAMERA` permission, zero Play Services/ML Kit `.so` bloat), `PATH="/usr/bin:/bin" ./dist/cevd setup --check` (verified `which`-free tool detection + `$PATH` warning), `./dist/cevd status`, `./dist/cevd test-input`, and `bash -n packaging/arch/PKGBUILD packaging/arch/cev.install scripts/build-rust-android.sh scripts/build-all.sh` passed; `~/.local/bin/cevd` updated atomically and `cevd.service` running (`PID 155487`); `main` pushed to `origin/main` (`aa6192e`).
- **Exact Stopping Point:** Hyprland + Niri multi-compositor support and clean-Arch/Caelestia fixes pushed to `origin/main` (`aa6192e`) and running in `cevd.service` on host; `dist/CeV-0.2.0.apk` built locally with Hyprland UI (note: GitHub Release `v0.2.0` at `b763658` still holds the pre-Hyprland APK until a new release/tag is cut); awaiting `adb install -r` and live Hyprland + Android hardware verification.

## Supporting References

- `references/architecture.md` — Crate/app structure, `0xC2` wire protocol, transport, uinput, Niri, media & input-watch pipelines
- `references/implementation-knowledge.md` — Key files, JNI exports, build toolchain pins, CLI commands, config paths
- `references/user-requirements.md` — Explicit user requirements vs. agent decisions, constraints, UI/UX rules
- `references/engineering-decisions.md` — Architectural choices, rationale, alternatives rejected, trade-offs
- `references/lessons-learned.md` — Root causes of solved bugs, HyperOS/Wayland/Android/Rust/Niri/Hermes pitfalls
- `references/current-development-state.md` — Detailed status matrix, last test/build evidence, pending verification
