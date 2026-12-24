# Current Development State

## Completed & Verified on Host (2026-11-29)

- **Android Shell, Top HUD, Navigation & `ConnectSheet` UI/UX Refinement:**
  - **`MainActivity.kt`, `Theme.kt`, `CeVIcons.kt`:**
    - Enabled `enableEdgeToEdge` with transparent dark system bars, `isNavigationBarContrastEnforced = false`, and dynamic `window.decorView` background synced to `settings.amoledMode` for true `#000000` AMOLED system bars.
    - Replaced single-line `StatusPill` with a `46dp` 2-line pill (host name in `Roboto` SemiBold + status/transport/RTT in `Monospace` + `ChevronRight`), standardized the 4 right-side HUD pills (`Media`, `AMOLED`, `Rotate`, `OVW`) to `46dp` height (`OVW` neutral when closed), and moved `REL` into `StickyModBar`.
    - Upgraded `WorkspaceStrip` to `34dp` auto-scrolling `LazyRow` chips (fixing the dark border ring on the active amber chip) + pinned `230dp` focused-window chip on the right.
    - Replaced 4-sided `bottomBar` border with a top `HorizontalDivider`, switched tab labels to `Roboto` SemiBold (`Trackpad`, `Keyboard`, `Hypr & Media`/`Niri & Media`), and replaced `bottomBar` `imePadding()` with `maxOf(bottomBar, ime)` content padding so the soft keyboard slides over the tab bar.
    - Overlaid `ConnectSheet` with `AnimatedVisibility` (preserving underlying tab state) and gated `isForeground = isForeground && !showConnectSheet`.
    - Populated full M3 `darkColorScheme` container/surface tokens (`secondaryContainer`, `surfaceContainer*`, `outlineVariant`), added shared `cevSliderColors()`/`cevSwitchColors()`/`cevTextFieldColors()`, added `ChevronRight` & `Link` icons, and standardized `10dp` horizontal shell gutters across all tabs.
  - **`StickyModBar.kt`:** Added conditional `REL` pill beside the IME toggle when `mods.anyActive()` + `REL` in the quick-key strip, right-edge scroll fade gradient, and `SystemImeBridgeBar` `statusNote` visibility when `liveText.text` is non-empty.
  - **`ConnectSheet.kt` & `OnboardingScreen.kt`:** Added `BackHandler`, split `ConnectSheet` into `Hosts & Link` and `Tuning & Device` segmented tabs, added `40dp` `DISCONNECT` pill, `CircularProgressIndicator` LAN scan state, active host badge + `SnackbarHost` undo on host delete, `KeyboardType.Number` on PIN dialogs, and removed raw markdown backticks.
- **Android Hardware Trackpad Instrument (`TrackpadScreen.kt`):**
  - Moved `HYPR`/`NIRI`, `GYRO`, `1F SCR`, and `1.35x` tuning toggle into an attached `36dp` Top Mode Bezel outside `TrackpadTouchView` bounds, plus a live `CENTER` pill (`NativeCore.centerCursor()`) when `GYRO` is active.
  - Centered `TrackpadHzBadge`, `DRAG` badge, and `TrackpadGestureLabel` via `PlatformTextStyle(includeFontPadding = false)` + `LineHeightStyle(Center, Trim.Both)`.
  - Rebalanced click deck: Portrait `BACK` (`0.7f`) · `LMB` (`1.45f`) · `MMB` (`0.85f`) · `RMB` (`1.45f`) · `FWD` (`0.7f`) at `50dp` height; Landscape `LMB`/`RMB`, full-width `MMB`, `BACK`/`FWD`.
  - `TrackpadTouchView`: 10-pointer multi-finger reticles with `150ms` fade-out + 2F span line & pinch midpoint ring; dynamic right-edge `28dp` magnetic scroll rail (`ACTION_DOWN` on rail -> `EDGE SCROLL` with magnetic ticks, glowing thumb, and `CLOCK_TICK` detents; sweeps starting outside rail continue moving cursor across the rail); single-pass precomputed `30dp` dot grid (`gridX`/`gridY`) with 3-wave idle ocean swells (`33ms` foreground-only loop, `0` redraws when backgrounded/idle/covered) and `112dp` / `11.5dp` inward magnetic pull toward all active/fading fingers.
- **Verification (2026-11-29):**
  - `/home/fev/GitRepos/CeV/scripts/build-all.sh`: clean release build (`dist/CeV-0.2.0.apk` `2.6M` R8-minified, `dist/cevd` `2.0M`, `libcev_core.so` `730K`), `compileReleaseKotlin` and `lintVitalRelease` passed with zero warnings.
  - `aapt dump badging /home/fev/GitRepos/CeV/dist/CeV-0.2.0.apk`: verified `com.fev.cev` `versionCode='2'` `versionName='0.2.0'`.
  - Live `adb exec-out screencap` + `vision_analyze` on `2412DPC0AI` verified the Shell/HUD/Bezel/Click-Deck layout and caught the `87Hz` vertical offset + static-dot ghosting fixed in the latest build.
  - Hyprland compositor support confirmed working properly on hardware by user.

## Completed & Verified on Host (2026-11-28)

- **First-Run Onboarding, `cevd setup` Doctor, AUR Packaging & Offline QR Pairing:**
  - **Desktop (`crates/cevd` + `packaging/arch/`):**
    - `server.rs`: `parse_lan_ips_from_ip_output` filters virtual bridge/container NICs (`docker*`, `br-*`, `veth*`, `virbr*`, `podman*`, `waydroid*`, etc.) and sorts physical LAN IPs ahead of overlay/Tailscale IPs; `build_pairing_uri` URL-encodes hostnames and appends `&ips=...` when multiple IPs exist.
    - `setup.rs` + `main.rs`: Added `cevd setup` (`--check`, `--no-pair`, `--yes`, `--port`, `--no-auto-adb`) checking `/dev/uinput` rw, `$NIRI_SOCKET`, `wl-clipboard`/`wireplumber`/`playerctl`/`libpulse`/`adb`/`wtype`, `firewalld` (`systemctl is-active` + `firewall-cmd --list-ports`), enabling `cevd.service` (respecting packaged `/usr/lib/systemd/user/cevd.service` vs `~/.config/systemd/user/cevd.service`), and printing pairing QR + 6-digit PIN.
    - `packaging/arch/`: Added `PKGBUILD`, `cev.install`, `70-cev-uinput.rules`, `cev-uinput.conf`, and `cevd.service` for AUR (`yay`/`paru`/`pacseek`).
  - **Android (`com.fev.cev`):**
    - Added offline CameraX `1.4.2` + `com.google.zxing:core:3.5.4` (zero Play Services / ML Kit `.so` bloat) + optional `CAMERA` permission (`required="false"`).
    - `CeVModels.kt`: Added `SavedHost.fallbackHosts`, subnet-aware multi-IP `parseCevUri`, and `CeVPreferences.isOnboardingCompleted`/`setOnboardingCompleted` (auto-migrating existing paired users).
    - `QrScannerSheet.kt`: CameraX `PreviewView` + `ImageAnalysis` Y-plane `QRCodeReader` with normal + inverted luminance passes (handles dark-background terminal QR codes), animated scan beam, torch toggle, `BackHandler`, explicit `provider.unbindAll()` + `analysis.clearAnalyzer()` on scan/dispose, and `CAMERA` permission/Settings fallback.
    - `OnboardingScreen.kt`: 4-step hardware-instrument wizard (`AnimatedContent` + `BackHandler`, dot-matrix `HardwareLinkHero` schematic, unified terminal command block, QR hero stage, grouped permissions + live `Obsidian`/`AMOLED` theme swatches, `Canvas` gesture tiles + tactile mini keycaps + dot-matrix live test pad).
    - `MainActivity.kt` & `ConnectSheet.kt`: First-run onboarding launch, multi-IP fallback connect, `SCAN QR` + `RUN ONBOARDING GUIDE` in `ConnectSheet`.
    - `TrackpadScreen.kt`: Improved 2-finger pinch vs scroll disambiguation for both right-hand and left-hand pinches (`twoFingerPid0/1` symmetric vector math, `opposing` dot-product check, `6.5dp`/`8.5dp` pinch priority ahead of `10dp` parallel scroll after `35ms` settle, `180ms` scroll-to-pinch rescue promotion, `6.5f` pinch gain).
- **Hyprland Compositor Support (2026-11-28):**
  - **Protocol (`crates/cev-proto`):** Added `WmActionId` alias and action IDs `121..=126` (`ToggleSpecialWorkspace`, `MoveToSpecialWorkspace`, `PinWindow`, `CycleNextWindow`, `CyclePrevWindow`, `ToggleSplit`) + roundtrip tests.
  - **Desktop (`crates/cevd` + `packaging/arch/`):**
    - `hypr_ipc.rs`: Pure Unix `.socket.sock` + `.socket2.sock` client with zero subprocess polling; auto-detects Hyprland 0.56+/0.57+ Lua mode (`eval return 1` -> `dispatch hl.dsp.*` / `eval hl.monitor(...)`) vs legacy `.conf` mode (`dispatch ...` / `keyword monitor ...`) and invalidates cached `lua_mode` on socket change/error; computes scale+transform-aware `focused_output_center_norm()`; maps `activewindow.class` + hex `address` for terminal `PULL` safety & per-window buffers; preserves named Hyprland workspaces (`id < 0`, non-`special:`) alongside numbered workspaces; detects `ryoku:overview` / `hyprexpo` / `special:scratch` for overview and `ryoku-cmd-ryoshot` / `hyprshot` / `grimblast` / `grim` for screenshots; tracks `activespecial` for `overview_open`.
    - `compositor.rs` & `input_watch.rs`: Unified `CompositorKind` (`Niri`, `Hyprland`, `None`), `CompositorClient`, `find_in_path` (zero `which` dependency), `detect_wayland_display` (injected into `wl-paste`/`wl-copy`/`wtype`/`sh -c` when `WAYLAND_DISPLAY` is absent from `systemd --user`), and `spawn_compositor_watcher` (with `UnixStream::connect` liveness checks so stale sockets never shadow live sessions, plus detached `sh -c` `SpawnSh` fallback); `spawn_wayland_im_watcher` reconnects across compositor logout/login via `find_wayland_socket()`.
    - `config.rs`, `server.rs`, `setup.rs`, `main.rs`, `packaging/arch/PKGBUILD`: Added `MacroAction::Hypr`, portable `default_macros()` detecting Ryoku / Caelestia / standard Arch tools (`kitty`/`foot`/`alacritty`, `fuzzel`/`wofi`/`rofi`, `hyprlock`/`swaylock`), `systemctl --user import-environment` + `$PATH` check in `cevd setup`, `caelestia:showall` + `caelestia screenshot` support in `hypr_ipc.rs`, `makedepends=('cargo')` in `PKGBUILD` (compatible with `rustup`), and portable NDK auto-detection in `scripts/build-rust-android.sh` (removed hardcoded `/home/fev` path from `.cargo/config.toml`).
  - **Android (`com.fev.cev`):**
    - `CeVModels.kt` & `NativeCore.kt`: Extended `NiriSnapshot` with `compositor` + `capabilities` (`isHyprland`, `compositorLabel`) and added `FOCUS_WORKSPACE_NAME = 74` + `121..=126` constants to `NiriActions`.
    - `MainActivity.kt`, `TrackpadScreen.kt`, `NiriDeckScreen.kt`, `OnboardingScreen.kt`, `ConnectSheet.kt`: Dynamic `HYPR & MEDIA` / `NIRI & MEDIA` tab, `HYPR` / `NIRI` trackpad pill + quick-nav strip, Hyprland-native deck buttons (`SPLIT`, `GROUP`, `PIN`, `SCRATCH`, `→ SCRATCH`, `PREV WIN`, `NEXT WIN`), named workspace chip dispatch (`FOCUS_WORKSPACE_NAME`), telemetry reset on host switch / manual disconnect, and updated onboarding/discovery copy.
- **Versioning, Clean-Arch README, Private GitHub Repo & `v0.2.0` Release (2026-11-28):**
  - Assigned `0.2.0` across `Cargo.toml` (`Cargo.lock`), `android/app/build.gradle.kts` (`versionCode = 2`, `versionName = "0.2.0"`), `packaging/arch/PKGBUILD` (`pkgver=0.2.0`, `url="https://github.com/FeV-06/CeV"`, installs `LICENSE`), and `scripts/build-all.sh` (reads `versionName` dynamically).
  - Added `cevd --version` via `clap`, `LICENSE` (MIT), `/android/local.properties` to `.gitignore`, and a clean-Arch first-time-user `README.md` (covering Niri + Hyprland, `pacman` deps, `/dev/uinput` udev + `modules-load.d`, `firewalld`, `cevd setup`, APK onboarding, gestures, config, and troubleshooting).
  - Initialized git in `/home/fev/GitRepos/CeV`, created private GitHub repo `FeV-06/CeV`, published GitHub Release `v0.2.0` (`b763658`) with `CeV-0.2.0.apk`, and pushed Hyprland + clean-Arch/Caelestia commits to `origin/main` (`aa6192e`; note: GitHub Release `v0.2.0` still holds the pre-Hyprland APK until a new release/tag is cut).
- **Verification (2026-11-28):**
  - Live `adb shell dumpsys batterystats com.fev.cev` (`u0a398`, 4h 36m on battery, 1h 34m active foreground): Option B cut background/FGS drain to near zero (`CeVKeepAliveService` `10m 7s` total vs `14h 56m`, `Background: 51ms`, `cpu:bg=0.44 mAh`, `cpu:fgs=0.44 mAh`, `wakelock=13ms`, `WiFi Sleep=70.1%`, `0` held `WifiLock`s, `Sensor 4` unused); `200 mAh` of `224 mAh` was normal foreground OLED screen-on time, and the `13.4 mAh` (`1m 9s`) `camera:bg` leak caught in the dump was fixed in `QrScannerSheet.kt`.
  - `cargo test --workspace`: **15/15 passed** (`cev-core` 1, `cev-proto` 3, `cevd` 11 incl. mock Hyprland Lua & legacy `.conf` socket tests and named workspace snapshot).
  - `./scripts/build-all.sh`: clean release build (`dist/cevd` 2.0 MB `cevd 0.2.0`, `libcev_core.so` 730 KB `arm64-v8a`, `dist/CeV-0.2.0.apk` 2.5 MB R8-minified).
  - `unzip -l dist/CeV-0.2.0.apk` & `aapt dump badging`: verified `versionCode='2'`, `versionName='0.2.0'`, `CAMERA` permission, `libcev_core.so`, and zero Play Services/ML Kit `.so` bloat.
  - `PATH="/usr/bin:/bin" ./dist/cevd setup --check`, `./dist/cevd status`, `./dist/cevd test-input`, and `bash -n packaging/arch/PKGBUILD packaging/arch/cev.install scripts/build-rust-android.sh scripts/build-all.sh` passed (`exit 0`).
  - `~/.local/bin/cevd` updated atomically on disk (`0.2.0`) and `cevd.service` restarted (`PID 155487`, active).
- **Implementation plans saved:**
  - `/home/fev/GitRepos/CeV/.hermes/plans/2026-11-26_013000-live-keyboard-cursor-sync.md`
  - `/home/fev/GitRepos/CeV/.hermes/plans/2026-11-27_000000-battery-optimization-option-b.md`
  - `/home/fev/GitRepos/CeV/.hermes/plans/2026-11-28_021235-onboarding-and-qr-pairing.md`
  - `/home/fev/GitRepos/CeV/.hermes/plans/2026-11-28_130000-hyprland-compositor-support.md`

## Completed & Verified on Host (2026-11-27)

- **Battery Optimization (Option B — Full-Stack Adaptive Demand-Driven Pipeline):**
  - **Root cause diagnosed from `cevd.service` logs:** Phone (`Xiaomi 2412DPC0AI`) stayed connected continuously for 14+ hours (`04:44:37`–`18:49:05`) in the background because `CeVKeepAliveService` (`START_STICKY`) never stopped on `ON_STOP`, two `WIFI_MODE_FULL_LOW_LATENCY` `WifiLock`s stayed held continuously, `nativePing()` ran every 2s 24/7, `cevd` pushed Niri/Media/`input_watch` frames to backgrounded clients, `cev-core` threads polled on 250ms/500ms timeouts, `MainActivity` locked 120Hz + `FLAG_KEEP_SCREEN_ON` permanently, and `nativeSendMouseDelta` bypassed coalescing at 240–480Hz on the UI thread.
  - **Implemented & verified:**
    - `cev-proto`: `Frame::ClientState { active: bool }` (`0x17`) and `Frame::PinchZoom { delta_hi: i16, phase: u8 }` (`0x18`) + roundtrip tests.
    - `cevd`: `TcpClientEntry` active tracking + `has_active_clients` gating `broadcast_frame`, `media_watcher`, and `input_watch` (`desktop_input`/`box_switch`), immediate `StateSync` + `MediaSync` resync on `active: true`, and `VirtualInput::pinch_zoom` (`KEY_LEFTCTRL` + `REL_WHEEL_HI_RES`/`REL_WHEEL` with `release_all()` cleanup).
    - `cev-core`: persistent `EVENT_CHANNEL` (eliminating `nativePollEvent` blocking `nativeConnect`), zero-idle-wakeup threads (`tcp_rx.recv()` + `TcpOut::Shutdown`, `eventfd` + `poll(..., -1)` in `cev-cli-udp-rx`, `TCP_USER_TIMEOUT` + `shutdown` in `cev-cli-tcp-rx`), 6ms (~166Hz) coalescing with 0ms first-sample wake, `nativeSendPinchZoom`, and race-free `PENDING_ACTIONS` replay queue (5s discrete TTL / 2s motion TTL) flushed on reconnect.
    - Android: `CeVKeepAliveService` stripped of `WifiLock` and given a 30s background grace timer (`ACTION_ENTER_BACKGROUND_GRACE`); `MainActivity` releases `WifiLock` on `onPause`/`onStop`, enforces 30s foreground idle disconnect (clearing `FLAG_KEEP_SCREEN_ON`, dropping to 60Hz, disarming gyro), wakes & auto-reconnects immediately on any `NativeCore.send*` / `onUserInteraction()` (replaying queued actions), boosts 120Hz only during active trackpad/gyro use, pauses `nativePing()` in background (5s foreground cadence), pauses `nativePollEvent` when backgrounded & disconnected, isolates telemetry into `@Stable` `CeVTelemetryState` + leaf composables, caches `displayRotation` via `DisplayListener` at 125Hz (`8000µs`) gyro sampling, moves cursor blink to draw phase, and adds 2-finger pinch-in/pinch-out zoom (`TrackpadTouchView` span vs midpoint disambiguation).
- **Verification:**
  - `cargo test --workspace`: **8/8 passed** (`cev-core` 1, `cev-proto` 3, `cevd` 4).
  - `./scripts/build-all.sh`: clean release build (`dist/cevd` 1.8 MB, `libcev_core.so` 730 KB `arm64-v8a`, `dist/CeV-0.1.0.apk` 2.3 MB R8-minified, zero warnings).
  - `nm -D android/app/src/main/jniLibs/arm64-v8a/libcev_core.so`: verified all 27 JNI exports (`nativeDisconnectIdle`, `nativeSetAutoQueue`, `nativeClearPendingActions`, `nativeWakeEventPoller`, `nativeSendClientState`, `nativeSendPinchZoom`, etc.).
  - `unzip -l dist/CeV-0.1.0.apk` & `aapt dump badging`: verified `lib/arm64-v8a/libcev_core.so` and manifest permissions/launchable activity.
  - `~/.local/bin/cevd` updated atomically on disk.
- **Implementation plans saved:**
  - `/home/fev/GitRepos/CeV/.hermes/plans/2026-11-26_013000-live-keyboard-cursor-sync.md`
  - `/home/fev/GitRepos/CeV/.hermes/plans/2026-11-27_000000-battery-optimization-option-b.md` (all 7 `todo_list` tasks completed).

## Pending User-Side Actions & Live Hardware Verification

1. **Install updated `CeV-0.2.0.apk` on phone** (built locally with Shell/HUD/`ConnectSheet` + Hardware Trackpad Instrument UI/UX; GitHub Release `v0.2.0` still holds the pre-Hyprland APK until a new release is cut): `adb install -r /home/fev/GitRepos/CeV/dist/CeV-0.2.0.apk`.
2. **Live hardware verification:**
   - Confirm centered `Hz` / `DRAG` badge alignment, idle ocean-wave dot grid, inward magnetic finger pull, multi-finger reticles, and dynamic right-edge magnetic scroll rail on `TrackpadScreen`.
   - Confirm `QrScannerSheet` releases CameraX cleanly (`0` `camera:bg` drain in `adb shell dumpsys batterystats com.fev.cev`).
   - Confirm symmetric left/right-hand 2-finger pinch-to-zoom and 2F scroll disambiguation on `TrackpadScreen`.
   - Confirm `cevd setup`, camera QR scan, and 4-step onboarding flow end-to-end.
   - Decide next Android UI/UX pass (`KeyboardScreen` and/or `NiriDeckScreen`).

## Known External / OS Limitations

- **HyperOS 3-finger vertical swipe:** Intercepted by `system_server` before reaching the app unless disabled in HyperOS gesture settings; mitigated via `NIRI` 1F swipe mode + quick-nav strip.
- **Terminal prompt `PULL`:** Terminal emulators (`foot`, `kitty`, etc.) do not expose PTY line buffers to Wayland or AT-SPI2, and `Ctrl+C` sends `SIGINT`; `cevd` explicitly blocks `PULL` on terminal `app_id`s.
- **Wayland `zwp_input_method_v2` exclusivity:** Only one IME can bind per seat; if `fcitx5`/`ibus` is started later, `cevd`'s box-switch watcher exits cleanly on `unavailable` while physical `evdev` + Niri window-switch desync detection remain active.
- **Git & Hermes project trust:** `/home/fev/GitRepos/CeV` now has `.git` initialized (`FeV-06/CeV`, private); add `/home/fev/GitRepos/CeV` to `skills.trusted_project_dirs` in `~/.hermes/config.yaml` if project-local `/cev-development` auto-discovery is desired.
