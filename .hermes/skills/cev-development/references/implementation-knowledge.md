# Implementation Knowledge

## Key Files & Responsibilities

### Rust Crates
- `crates/cev-proto/src/crypto.rs` — `SessionCipher`, `ReplayWindow`, `peek_header`, `seal_into_session`, `open_in_place_any_session`, X25519 + HKDF pairing helpers.
- `crates/cev-proto/src/wire.rs` — `Frame<'a>`, `MouseButton`, `MediaCmd`, `DISCOVERY_MAGIC = b"CEV_DISC_V1"`.
- `crates/cev-proto/src/keycode.rs` — Linux evdev keycodes, `MOD_*` bitmasks, `ascii_to_evdev`, `android_keycode_to_evdev`.
- `crates/cev-proto/src/niri.rs` — `NiriActionId` (`WmActionId` alias) enum (`1..=126`, incl. `121..=126` Hyprland special workspace/pin/cycle/split).
- `crates/cev-core/src/lib.rs` — 28 JNI exports (`Java_com_fev_cev_nativecore_NativeCore_*`), `ClientSession`, `cev-cli-motion` coalescing thread (`0ms` wake + `6ms` pacing), zero-wakeup `cev-cli-tcp-tx/rx` & `eventfd`-woken `cev-cli-udp-rx`, persistent `EVENT_CHANNEL`, `PendingQueue` (`PENDING_ACTIONS`), LAN discovery, PIN pairing.
- `crates/cevd/src/main.rs` — `clap` CLI (`serve`, `pair`, `adb`, `install-service`, `uninstall-service`, `status`, `setup`, `test-input`, `--version`).
- `crates/cevd/src/setup.rs` — `cevd setup` Arch + Niri/Hyprland preflight doctor (`/dev/uinput`, Niri/Hyprland IPC, `find_in_path` tool checks, `$PATH` check, `systemctl --user import-environment`, `firewalld`, `cevd.service`, pairing QR/PIN).
- `crates/cevd/src/server.rs` — `SharedState` (`TcpClientEntry` + `has_active_clients`), UDP loop (`SO_RCVBUF = 262144`, `IP_TOS = 0x10`), TCP listener, discovery responder, Unix control socket (`$XDG_RUNTIME_DIR/cevd-ctl.sock`), `spawn_auto_adb_watcher`, `pull_focused_gui_text` (with `detect_wayland_display()` fallback), `is_terminal_app_id`, `parse_lan_ips_from_ip_output`, `build_pairing_uri`.
- `packaging/arch/` — AUR `PKGBUILD` (`makedepends=('cargo')`, `niri`/`hyprland` in `optdepends`), `cev.install`, `70-cev-uinput.rules`, `cev-uinput.conf`, `cevd.service`.
- `crates/cevd/src/uinput_dev.rs` — `VirtualInput`, `emit_batch_one_syscall`, `pinch_zoom`, `move_cursor_chars`, `parse_combo_string`.
- `crates/cevd/src/input_watch.rs` — `spawn_physical_input_watcher` (`/dev/input/event*` via `evdev` + `libc::poll`) and `spawn_wayland_im_watcher` (`zwp_input_method_v2` box-switch detector with `find_wayland_socket()` reconnect loop across logout/login).
- `crates/cevd/src/compositor.rs` — `CompositorKind`, `CompositorClient`, `find_in_path`, `detect_wayland_display`, `spawn_compositor_watcher` (auto-detects Niri vs Hyprland vs generic `/dev/uinput` fallback).
- `crates/cevd/src/hypr_ipc.rs` — `HyprClient` (`.socket.sock` + `.socket2.sock`, Lua `hl.dsp.*`/`eval` vs legacy `.conf` auto-detection with socket-change invalidation, `parse_monitors_center_norm`, `build_snapshot_from_values` incl. named workspaces `id < 0`, `caelestia:showall`/`ryoku:overview`/`hyprexpo`/special-workspace overview, `run_hypr_event_loop`).
- `crates/cevd/src/niri_ipc.rs` — `NiriClient`, `NiriSnapshot` (`compositor`, `capabilities`), `rotate_focused_output`, `focused_output_center_norm`.
- `crates/cevd/src/media.rs` — `pactl subscribe` + `playerctl --follow` + `Condvar` watcher (`query_media_snapshot`, `execute_media_control`, `spawn_media_watcher`).
- `crates/cevd/src/config.rs` — `~/.config/cev/config.toml` (`CeVConfig`, `MacroDef`, `MacroAction::Hypr`, portable Ryoku/Caelestia/Arch `default_macros()`) and `~/.config/cev/key` (`0600` 64-char hex PSK).

### Android App (`android/app/src/main/java/com/fev/cev/`)
- `nativecore/NativeCore.kt` — 28 JNI `external fun` declarations (including `nativeSendPinchZoom`, `nativeSendClientState`, `nativeDisconnectIdle`, `nativeSetAutoQueue`, `nativeClearPendingActions`, `nativeWakeEventPoller`), `send*` activity-tracking wrappers, `onUserActivity` wake hook, `PinchPhase`, `MouseBtn`, `MediaCmds`, `ModBits`, `EvdevKeys`, `NiriActions` (incl. `FOCUS_WORKSPACE_NAME = 74` and `121..=126` Hyprland actions).
- `data/CeVModels.kt` — `SavedHost`, `DiscoveredHost`, `NiriSnapshot` (`compositor`, `capabilities`, `isHyprland`, `compositorLabel`), `MediaSnapshot`, `TextSyncEvent`, `LiveTextState`, `CeVSettings` (incl. `idleDisconnectSecs = 30`, `adaptiveRefreshRate = true`), `StickyMods`, `CeVPreferences`, `parseCevUri`, `getSubnetBroadcasts`.
- `ui/theme/Theme.kt` — `CeVPalette`, `ObsidianPalette`, `AmoledPalette`, `LocalCeVPalette`, `CeVColors`, `CeVTheme`.
- `ui/components/StickyModBar.kt` — `StickyModBar`, `ModChip`, `SystemImeBridgeBar` (tappable cursor via `onTextLayout` + `drawWithContent`, draw-phase cursor blink paused when backgrounded/desynced, `buildAnnotatedString` `" ↵ "` rendering over `"\n"`, `LIVE`/`LINE` toggle, `PULL`/`SYNC` + `CLR`, sticky mod combo dispatch), `sendKeyWithMods`.
- `ui/components/MediaStrip.kt` — `MediaStrip` (track/artist, Prev/Play-Pause/Next, Mute, Mic Mute, 0–150% PipeWire volume slider).
- `ui/screens/TrackpadScreen.kt` — `TrackpadScreen` (portrait + landscape split, dynamic `compositorLabel` `NIRI`/`HYPR`/`WM` pill + quick-nav strip), `TrackpadHudState` + isolated `TrackpadHzBadge`/`TrackpadGestureLabel`, `TrackpadTouchView` (unbuffered `MotionEvent`, `historySize`, `systemGestureExclusionRects`, `maxPointers == 1` lockout, density-scaled `maxDisp` tap slop, `35ms` symmetric 2F vector disambiguation: `opposing`/`6.5dp`–`8.5dp` pinch priority + `180ms` scroll-to-pinch rescue vs `10dp` parallel 2F scroll, `NIRI`/`HYPR` 1F swipe mode with `FOCUS_WORKSPACE_UP` on upward swipe, Gyro 1F vertical scroll `emitSingleFingerScrollSample`, 220ms post-drag tap cooldown, `>= 1px` reticle `invalidate()` throttle), `DisplayListener`-cached rotation + `8000µs` (125Hz) gyro air-mouse + `centerCursor()`, inline tuning drawer.
- `ui/screens/KeyboardScreen.kt` — Full tactile QWERTY + F1–F12/Media toggle + sticky modifiers (`rememberUpdatedState` in `KeyCap`) + `applyKeyToLiveText` sync.
- `ui/screens/NiriDeckScreen.kt` — Dynamic Niri/Hyprland Focus/Move D-pads, layout/sizing (`SPLIT`/`GROUP`/`PIN`/`SCRATCH` on Hyprland; `PRESET W`/`TABBED`/`EXPAND` on Niri), display rotation (`OUTPUT_TRANSFORM`), system capture/power, dynamic `config.toml` macros, landscape 2-column split.
- `ui/components/QrScannerSheet.kt` — Offline CameraX `1.4.2` + ZXing `core:3.5.4` QR scanner (normal + inverted luminance passes, animated scan beam, torch toggle, `BackHandler`, `CAMERA` permission/Settings fallback).
- `ui/screens/OnboardingScreen.kt` — 4-step hardware-instrument onboarding wizard (`AnimatedContent` + `BackHandler`, `HardwareLinkHero` schematic, unified terminal setup block, QR hero stage, grouped permissions + live `Obsidian`/`AMOLED` theme swatches, `Canvas` gesture tiles + tactile mini keycaps + dot-matrix live test pad).
- `ui/screens/ConnectSheet.kt` — USB ADB card, LAN discovery, 6-digit PIN pairing dialog, `SCAN QR` + `cev://` URI import, `RUN ONBOARDING GUIDE`, input/display/power tuning (`30s Idle Disconnect`, `Adaptive 120Hz`, `Background Grace Service`).
- `service/CeVKeepAliveService.kt` — `connectedDevice` FGS with `30s` background grace timer (`ACTION_ENTER_BACKGROUND_GRACE` / `ACTION_CANCEL_BACKGROUND_GRACE`), zero `WifiLock`s, notification `Disconnect` action.
- `service/CeVTileService.kt` — Android Quick Settings tile (`BIND_QUICK_SETTINGS_TILE`).
- `MainActivity.kt` — Adaptive refresh rate (`setHighRefreshRate` 120Hz on active trackpad/gyro, 60Hz otherwise), foreground-only `WIFI_MODE_FULL_LOW_LATENCY`, smart `FLAG_KEEP_SCREEN_ON` cleared on 30s idle disconnect, `onUserInteraction()` + `AtomicBoolean` `wakeArmed` immediate wake-reconnect, `CeVTelemetryState` + leaf composables (`StatusPill`, `WorkspaceStrip` with named workspace `FOCUS_WORKSPACE_NAME` dispatch, `OverviewHudPill`), host-switch/manual-disconnect telemetry reset, foreground-only `5s` ping loop, gated event poller (`isForeground || isConnected`), per-window `liveBuffers` keyed by `activeWindowId`, dynamic `${compositorLabel} & MEDIA` tab, `OnboardingScreen` first-run gate.

## Build, Test & Runtime Commands

- **Rust tests:** `cargo test --workspace` (15/15 tests: `cev-core` 1, `cev-proto` 3, `cevd` 11 incl. `hypr_ipc` Lua/legacy formatting, scale+rotation monitor center, snapshot mapping, and mock Unix socket roundtrips).
- **Android Rust `.so`:** `./scripts/build-rust-android.sh` → `android/app/src/main/jniLibs/arm64-v8a/libcev_core.so`.
- **Full build:** `./scripts/build-all.sh` → `dist/cevd` + `dist/CeV-<versionName>.apk` (currently `dist/CeV-0.2.0.apk`, `versionCode = 2`).
- **Install desktop binary safely while running:** `sudo install -Dm755 dist/cevd /usr/local/bin/cevd` (recommended on clean Arch so `cevd` is in default `$PATH`) or `cp dist/cevd ~/.local/bin/cevd.new && chmod +x ~/.local/bin/cevd.new && mv ~/.local/bin/cevd.new ~/.local/bin/cevd` (avoids `Text file busy`).
- **Runtime desktop deps:** `wl-clipboard` (`wl-paste`, `wl-copy` 2.3.0) for GUI `PULL`, `wpctl` + `playerctl` for media strip, `wtype` (optional) for non-ASCII fallback.
- **Gradle / SDK pins:** Gradle `8.13`, AGP `8.5.2`, Kotlin `2.0.20`, Compose BOM `2024.09.00`, Java 21 (`/usr/lib/jvm/java-21-openjdk`), `ANDROID_HOME=/home/fev/Android/Sdk`, NDK `27.1.12297006`.
- **Systemd user unit:** `~/.config/systemd/user/cevd.service` (`cevd install-service` / `cevd uninstall-service`). Note: `find_adb_bin()` checks `PATH`, `$HOME/Android/Sdk/platform-tools/adb`, and `/usr/bin/adb` because `systemd --user` lacks `Android/Sdk/platform-tools` in `PATH`.
- **Firewalld (`public` zone on `eno1`):** LAN Wi-Fi requires `49152/tcp`, `49152/udp`, `49153/udp` open; USB `adb reverse` uses `127.0.0.1` (`lo`) and bypasses `firewalld`.
