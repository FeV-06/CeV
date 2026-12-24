# Engineering Decisions

## 1. Kotlin/Compose UI + Rust `cdylib` JNI vs. 100% Rust Android UI
- **Decision:** Kotlin + Jetpack Compose UI calling Rust `cev-core` via JNI (`jni 0.22.4`).
- **Rationale:** Pure-Rust Android UIs (`egui`/`winit`) fight Android's IME/Gboard composing pipeline, `requestUnbufferedDispatch`, `TileService`, and `SensorManager`. Kotlin handles Android platform APIs natively while Rust owns crypto, sockets, and framing.

## 2. Pure `std` Threads vs. `tokio` Async Runtime
- **Decision:** Pure `std::net` + dedicated OS threads in both `cevd` and `cev-core`.
- **Rationale:** Zero async executor scheduling jitter, fast compile times, tiny `libcev_core.so` (730 KB stripped), and direct `libc::write` / `sendto` hot paths.

## 3. Per-Session `session_id` (`0xC2`) vs. Global `ReplayWindow`
- **Decision:** 14-byte `0xC2` header carrying a random even `session_id: u32`, registered synchronously via TCP `Hello` → `Welcome` into `cevd`'s `udp_sessions: HashMap<u32, ReplayWindow>` and removed on TCP disconnect.
- **Rationale:** A single global UDP `ReplayWindow` caused reconnects (where `tx_seq` resets to `1`) to drop all UDP motion packets as `ReplayOrStale` while TCP clicks worked. Per-session windows eliminate reconnect freezes and prevent cross-session replay.

## 4. Lock-Free Atomic Motion Coalescing (`cev-cli-motion`)
- **Decision:** `nativeSendMouseDelta` / `nativeSendScroll` accumulate into `AtomicI32` slots and `unpark()` a dedicated sender thread (`0ms` first-sample wake, `6ms` / ~166Hz steady-state coalescing).
- **Rationale:** Calling `sendto` or queuing unbounded `MouseMove` packets on Wi-Fi/ADB stalls caused 500–700ms lag spikes. Atomic coalescing guarantees zero UI-thread blocking and zero backlog buildup during radio/USB hiccups.

## 5. Native `TrackpadTouchView` (`AndroidView`) vs. Compose `pointerInput`
- **Decision:** Custom `View` inside `AndroidView` calling `requestUnbufferedDispatch(event)` + `requestUnbufferedDispatch(InputDevice.SOURCE_ANY)`, draining `event.historySize`, and setting `systemGestureExclusionRects`.
- **Rationale:** Compose `awaitPointerEvent()` is VSync-batched (60Hz/120Hz) and triggers Compose recompositions on touch state updates. Native `View` delivers raw digitizer interrupts (240Hz–480Hz+) and draws the reticle on Android `Canvas` with zero Compose overhead.

## 6. Virtual Absolute Pointer (`CeV Virtual AbsPointer`) for Gyro Centering
- **Decision:** Separate `uinput` device with `ABS_X`/`ABS_Y` (`0..65535`) + `BTN_LEFT` (no `BTN_TOUCH`), normalized against `$NIRI_SOCKET` `Outputs` + `FocusedOutput` bounding box.
- **Rationale:** Niri IPC has no `WarpCursor` action, and relative `REL_X/Y` cannot target the center of a specific monitor reliably across multi-monitor layouts. Keeping `ABS_X/Y` on a separate device avoids turning `CeV Virtual Mouse` into an absolute device.

## 7. `NIRI` 1-Finger Swipe Mode vs. Fighting HyperOS 3-Finger Vertical Interception
- **Decision:** Toggleable `NIRI` mode on the trackpad (1F L/R/U/D swipes + tap Overview + quick-nav strip) while keeping 3F L/R in normal mode.
- **Rationale:** HyperOS `system_server` (`MiuiThreeGestureListener`) intercepts simultaneous 3-finger vertical swipes before any unprivileged app receives them (`ACTION_CANCEL`).

## 8. Option C (Tappable Cursor + Per-Window Buffers + Desync Watchers + GUI `PULL`) vs. Wayland `surrounding_text` / AT-SPI2
- **Decision:** Implement cursor-indexed `LiveTextState` per Niri `focusedWindow.id`, tap-to-position cursor (`MoveCursor`), physical `evdev` + Wayland `zwp_input_method_v2` `activate`/`deactivate` desync detection, and terminal-guarded `wl-clipboard` `PULL`.
- **Rationale (verified by live 25s Wayland & AT-SPI2 probes on `niri 26.04`):**
  - `org.a11y.Status.IsEnabled` is `false` (no apps expose AT-SPI2 trees; `AyuGram` has zero `text_input` support; `foot` PTY prompts cannot expose line buffers).
  - Live `zwp_input_method_v2` capture across `com.nousresearch.hermes` (Hermes Desktop), `Vivaldi-flatpak`, and `foot` emitted **zero** `surrounding_text` events, whereas `deactivate` → `activate` transitions reliably signaled text-box switches in `Hermes` and `Vivaldi` (while `foot` emitted `done` on keystrokes without `activate`/`deactivate`).
  - `PullText` explicitly checks `is_terminal_app_id` so `Ctrl+C` (`SIGINT`) is never sent to a terminal, and restores the user's previous clipboard via `wl-copy` with `Stdio::null()`.

## 9. Option B Demand-Driven Power Pipeline + `PENDING_ACTIONS` Replay vs. Persistent Background `WifiLock`
- **Decision:** Implement full-stack demand-driven power scaling (`0x17 ClientState`, 30s foreground/background idle disconnect, `PENDING_ACTIONS` replay queue in `cev-core`, zero-wakeup Rust threads, foreground-only `WifiLock`, adaptive 120Hz on active trackpad/gyro, `DisplayListener`-cached 125Hz gyro, Compose leaf isolation, draw-phase cursor blink).
- **Rationale (verified via `cevd.service` logs + live `adb shell dumpsys batterystats` / `dumpsys wifi` on `2412DPC0AI`):**
  - `com.fev.cev` (`u0a397`) was the #1 battery consumer at `450 mAh` (`435 mAh` from `WindowManager/displayId:0` `FLAG_KEEP_SCREEN_ON` held `3h 16m`, `lockCount=2` `WIFI_MODE_FULL_LOW_LATENCY` held `3h 16m` + `14h 56m` `CeVKeepAliveService` uptime, `171,471` TX packets from uncoalesced 480Hz direct UDP + 2s pings).
  - Dropping `WIFI_MODE_FULL_LOW_LATENCY` completely (Option C) risks reintroducing 500–700ms MediaTek DTIM spikes; gating `WifiLock`, `FLAG_KEEP_SCREEN_ON`, 120Hz, and `cevd` pushes strictly on active demand + 30s idle disconnect with `PENDING_ACTIONS` replay eliminates both background and idle foreground drain without sacrificing active latency or losing wake-up taps.

## 10. `PinchZoom` (`KEY_LEFTCTRL` + `REL_WHEEL_HI_RES`/`REL_WHEEL` with `Start`/`Step`/`End`) vs. Virtual `ABS_MT` Touchpad
- **Decision:** Add `Frame::PinchZoom { delta_hi: i16, phase: u8 }` (`0x18`) over `TCP_NODELAY`, holding `KEY_LEFTCTRL` on `CeV Virtual Keyboard` across `Start`/`Step`/`End` while emitting `REL_WHEEL_HI_RES` + `REL_WHEEL` detents on `CeV Virtual Mouse` (without `natural_scroll` inversion).
- **Rationale:** Synthesizing Wayland `zwp_pointer_gestures_v1` pinch requires emulating a full `ABS_MT` touchpad (`libinput` heuristics + ignored by XWayland/many Linux apps), whereas sending `Ctrl` + `MouseScroll` from Android across separate TCP/UDP channels risks UDP overtaking TCP `Ctrl` down/up. Atomic `PinchZoom` phases inside `cevd` keep `CeV Virtual Mouse` pure `ID_INPUT_MOUSE`, guarantee `Ctrl` ordering with `2ms` settle guards, and clean up `zoom_ctrl_held` in `release_all()`.

## 11. Offline CameraX + ZXing QR Scanner vs. Google Play Services / ML Kit
- **Decision:** Use `androidx.camera:camera-*:1.4.2` + `com.google.zxing:core:3.5.4` (`QRCodeReader` on Y-plane with normal + `source.invert()` passes) instead of `play-services-code-scanner` or bundled ML Kit.
- **Rationale:** CeV ships as an independent APK on GitHub Releases and must work on de-Googled ROMs (GrapheneOS/LineageOS) without Play Services while staying lean (`2.5 MB` total R8-minified APK vs ~15 MB ML Kit native `.so` bloat). Trying `source.invert()` handles `cevd`'s dark-terminal `Dense1x2::Light` QR contrast automatically.

## 12. Hardware-Instrument Onboarding Visual Language (`DESIGN.md` Alignment)
- **Decision:** Style `OnboardingScreen` with CeV's dot-matrix recessed canvases, animated `HardwareLinkHero` schematic, unified terminal command block, live `Obsidian`/`AMOLED` theme swatches, custom `Canvas` gesture tiles, tactile mini keycaps, dot-matrix live test pad, and `AnimatedContent` + `BackHandler` navigation — reserving `FontFamily.Monospace` strictly for commands, telemetry, and keycaps while using sans-serif for headings and body copy.
- **Rationale:** Stacked identical monospace cards read like a raw settings dump and violated `DESIGN.md`'s typography split; visual hardware motifs teach CeV's gestures and theme modes at a glance without adding extra steps.

## 13. Native Hyprland `.socket.sock` / `.socket2.sock` + Lua/Legacy Auto-Detection vs. `hyprctl` Polling / `ryoku wm` Seam
- **Decision:** Implement `hypr_ipc.rs` directly over Hyprland's Unix `.socket.sock` (JSON queries + dispatch/eval) and `.socket2.sock` (push event stream) behind a unified `CompositorClient` (`compositor.rs`), probing `eval return 1` once to auto-select Hyprland 0.56+/0.57+ Lua (`dispatch hl.dsp.*` / `eval hl.monitor(...)`) vs legacy `.conf` (`dispatch ...` / `keyword monitor ...`), while extending `NiriSnapshot` with `compositor` + `capabilities` and `NiriActionId` with `121..=126`.
- **Rationale:** Preserves CeV's zero-subprocess-polling architecture, works on both vanilla Arch + Hyprland and Ryoku Hyprland (`ryoku:overview` / `ryoku-cmd-ryoshot` detected dynamically), keeps `0xC2` wire compatibility intact, and avoids locking CeV to Ryoku's Go CLI.

## 14. Attached Trackpad Mode Bezel + Dynamic Right-Edge Magnetic Rail + Single-Pass Ocean-Wave Grid
- **Decision:** Move interactive pad mode pills (`HYPR`/`NIRI`, `GYRO`, live `CENTER`, `1F SCR`, `1.35x`) into an attached `36dp` bezel above `TrackpadTouchView`, rebalance portrait mouse buttons to `BACK · LMB · MMB · RMB · FWD`, gate right-edge `28dp` scroll strictly on `ACTION_DOWN` inside the rail, and replace `dotGridBitmap` with a single-pass precomputed `30dp` `FloatArray` grid rendering 3-wave idle ocean swells (`33ms` foreground-only loop) + `112dp`/`11.5dp` inward magnetic pull + 10-pointer reticles.
- **Rationale:** Eliminates accidental cursor jumps when tapping mode pills, keeps cursor sweeps crossing the right edge uninterrupted, avoids static-dot ghosting during inward magnetic pull, and preserves Option B battery discipline (`0` redraws when backgrounded, idle-disconnected, or covered by `ConnectSheet`).

## 15. Edge-to-Edge AMOLED System Bars + Segmented `ConnectSheet` Overlay + Full M3 Container Tokens
- **Decision:** Enable `enableEdgeToEdge` with `isNavigationBarContrastEnforced = false` and dynamic `decorView` background, overlay `ConnectSheet` via `AnimatedVisibility` + `BackHandler` split into `Hosts & Link` and `Tuning & Device` tabs, replace `bottomBar` `imePadding()` with `maxOf(bottomBar, ime)` content padding, and populate all M3 `darkColorScheme` `surfaceContainer*`/`secondaryContainer`/`outlineVariant` tokens in `Theme.kt`.
- **Rationale:** Eliminates Stone-950 bands in `#000000` AMOLED mode, prevents system Back from exiting the app when `ConnectSheet` is open, stops the tab bar from stealing 56dp above Gboard, and removes M3's default lavender-gray slider/switch tints.
