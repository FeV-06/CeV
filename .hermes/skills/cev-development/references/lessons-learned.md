# Lessons Learned & Pitfalls

## Remote display, input errors and idle lifecycle

- **Rejected input must not clear the captured frame.** In the Android viewer, an error reply to an input command (move/click/scroll) was handled like a frame error and nulled the bitmap; the 100 ms `video-existing` poll restored it, producing a flash per event and rapid flicker while dragging the mini trackpad. Only actual frame errors may clear the bitmap; input errors update the status line only. Scope: `DisplayScreen.kt` / `DisplayFrames.receive`.
- **Existing Wayland desktop was view-only because input was unimplemented, not by design.** Every `View::Existing(_)` input path returned `"existing Wayland desktop is view-only"`, which both broke cursor motion and triggered the flicker above on each click. Reuse `remote_pointer::Pointer` (`zwlr_virtual_pointer_manager_v1`) against the physical session's `wayland-1` socket and `wtype` with the session env. Check `loginctl show-session <id> -p Type` and `WAYLAND_DISPLAY` before assuming X11.
- **Passive viewing is not idleness.** The foreground idle-disconnect monitor only checked `isConnected`/`isForeground`/`idleDisconnectSecs`, so it tore down an active desktop session 30 s after the last touch — while the user was just watching. Pause the timer while a display session is active, and give the DISPLAY tab the adaptive high-refresh path too.
- **Aspect-ratio layout must degrade, not squeeze.** Side rails only fit when the desktop frame is pillarboxed with enough rail width; compute placement from live `BoxWithConstraints` (rails >= ~92 dp, bottom band >= ~210 dp, else floating) and expose a manual Auto/Rails/Float switcher for panels whose aspect is close to the desktop's.

## Screen-tab Option C overlay & text-field auto-zoom (2026-12-25)

- **A repeated Wayland `im_v2` `activate` without `deactivate` is a field jump, not a no-op.** The host watcher previously notified only on `!was_active`, so jumping straight between two text fields never reached the phone. Call `on_focus(true)` on **every** `activate`, and key the Android zoom effect on an incrementing serial (`DisplayFrames.textFocusSerial`), not the boolean `textFocus` — otherwise the effect never re-runs while focus stays true.
- **Zoom/unzoom must follow the IME inset, not just the focus flag.** `imeOpen = imeVisible && imePx > 1f`; closing the live bar or dismissing Gboard fires no host event, so derive unzoom from the inset. Sample the inset through a `SideEffect` ref and wait for it to settle (bounded loop, ≤900 ms) before computing the zoom target — keying the animation on the raw inset restarts it on every animation frame.
- **Re-tapping an already-focused field emits no host event.** When `textFocus && !autoZoomed && !imeOpen`, open the live IME optimistically (`optimisticIme = true` + `onToggleIme()`), or bump `imeShowTick` so `SystemImeBridgeBar`'s `LaunchedEffect(autoFocus, showTick)` re-requests focus and shows the keyboard; clear `optimisticIme` and close the IME if the host later reports `text_focus active=false`.
- **Terminals hold a text-input active.** `foot` (and likely other terminals) triggers `text_focus` and auto-zooms whenever the Screen tab is in landscape with the live IME open. A host-side app-id filter was noted as optional future work, not implemented.
- **Existing-mode live verification can be blocked by the host, not the code.** When every DRM output is `disconnected`, `niri msg outputs` is empty and `grim` fails with `no wl_output`; check `niri msg outputs` / `grim` before blaming the Android viewer.
- **Orientation during adb verification:** `settings put system user_rotation` is overridden when the app's `requestedOrientation` is locked by `settings.orientationMode`. Tap the in-app Rotate pill (cycle `P → L → auto`) or set the app setting; restore `accelerometer_rotation=1`, `user_rotation=0` afterwards.
- **`adb` is not on PATH on this host:** use `~/Android/Sdk/platform-tools/adb`; USB device serial is `38441a54` (Redmi Note 9 Pro Max, Tailscale adb at `100.91.156.92:5555`). Tap coordinates on Compose overlays should come from `uiautomator dump` bounds (pipe through `tr '>' '>\n'`), and landscape screencaps are 2400×1080.

## Focus / typing viewport (2026-12-26)

- **Optimistic re-open on an arbitrary tap caused background-tap false activation.** Remove the "tap the frame while focused → reopen IME + zoom" shortcut; record a tap candidate with `SystemClock.elapsedRealtime()` and only use it if a real host `text_focus active=true` arrives within 1500 ms (`TypingViewport.tap`/`focus`).
- **Never transmit field text for clear detection.** `surrounding_text` is parsed by string length only (`payload[4..]`), copied/logged/sent nowhere; `hint & 0xc0` or `purpose == 8|9` marks sensitive fields and suppresses content state. Absent updates are unknown, not empty; a focus change resets known content.
- **Post-Enter clear needs a narrow, armed window.** Only an unmodified Enter while content was non-empty arms clear; any edit, new focus, disconnect or timeout disarms. A confirmed nonempty→empty within 2500 ms restores the saved viewport but keeps the keyboard open; multiline Enter must not unzoom unless clear is confirmed. Restore the exact saved `(scale, panX, panY)` snapshot, not a recomputed view.
- **Batch `zwp_input_method_v2` state on `done`.** activate/deactivate/surrounding_text/content_type arrive as a commit group; applying them per-event produces stale empty/focus values and noisy events. `TextBatch` in `input_watch.rs` commits on op 5 (`done`).

## Bugs Diagnosed & Fixed

1. **Mouse randomly froze while clicks/keys worked, then "fixed itself":**
   - *Root cause:* `cevd`'s UDP loop held one global `ReplayWindow` across daemon lifetime. Reconnecting reset client `tx_seq` to `1`, so UDP `MouseMove` packets were dropped as `ReplayOrStale` until `tx_seq` climbed past `max_seq - 64`, while TCP got a fresh `ReplayWindow` per connection.
   - *Fix:* `0xC2` per-session `session_id` registered on TCP `Hello` and cleaned up on disconnect.

2. **500–700ms latency spikes on Wi-Fi:**
   - *Root cause:* Missing `WAKE_LOCK` + `WifiManager.WIFI_MODE_FULL_LOW_LATENCY` allowed MediaTek Wi-Fi DTIM power-save sleep; uncoalesced packet bursts queued behind radio/ADB stalls; `2F SCROLL` triggered Compose recompositions on every sample.
   - *Fix:* `WIFI_MODE_FULL_LOW_LATENCY`, `IP_TOS = 0x10`, lock-free `cev-cli-motion` coalescing thread, and guarded `emitState` in `TrackpadTouchView`.

3. **Double-tap-and-hold text selection disappeared on release:**
   - *Root cause:* Finger bounce on lift after `DRAG RELEASE` registered as a micro-tap (`< 18px`, `< 240ms`) and fired an accidental `LMB` click that cleared the selection.
   - *Fix:* 220ms `lastDragReleaseMs` post-drag tap cooldown + dedicated 1-tap `DRAG` lock button.

4. **Simultaneous 3-finger placement failed / triggered scroll first:**
   - *Root cause:* Android delivers `ACTION_DOWN` → `ACTION_POINTER_DOWN(2)` → `ACTION_POINTER_DOWN(3)` sequentially; 2-finger scroll fired in the ~15ms before finger 3 landed, and lifting one finger early dropped back into 1F/2F move.
   - *Fix:* 25ms `twoFingerDownMs` settle window before 2F scroll, `maxPointers < 3` lockout on 1F/2F for the rest of the gesture, and `32f`/`280ms` multi-finger tap slop.

5. **In-app sticky modifiers (`SHIFT*`, `SUPER*`) ignored on `KeyboardScreen` & Gboard:**
   - *Root cause:* `KeyCap` used `.pointerInput(label)` which captured stale initial `mods` (`StickyMods()` all off); `SystemImeBridgeBar` `onPreviewKeyEvent` bypassed `mods` and `asciiCharToEvdev` ignored uppercase shift state.
   - *Fix:* `rememberUpdatedState` in `KeyCap`, `HoldActionButton`, and `SystemImeBridgeBar`; `asciiCharToEvdev` returns `(evdevCode, needsShift)` combined with `mods.toBitmask()`.

6. **Top-left status pill truncated to `archfev · ...` & live keyboard truncated with `...`:**
   - *Root cause:* `Row` had both `weight(1f, fill = false)` on the status pill and a competing `Spacer(Modifier.weight(1f))` splitting space 50/50; live echo used `maxLines = 2, overflow = TextOverflow.Ellipsis`.
   - *Fix:* Removed competing `Spacer` weight; replaced dual stacked IME boxes with one horizontally auto-scrolling `Row` (`horizontalScroll(echoScroll)` + `animateScrollTo(maxValue)`).

7. **2F tap right-click failed on high-Hz touchscreens:**
   - *Root cause:* Lifting one finger slightly before the other dropped `pointerCount` to `1` while `maxPointers == 2 < 3`, triggering 1F move/scroll during the lift gap; raw `32px` path-sum `totalTravel` exceeded slop from 240Hz digitizer jitter; `25ms` settle entered 2F scroll during taps.
   - *Fix:* Locked 1F branches to `maxPointers == 1`, switched tap slop to per-pointer `maxDisp` with density-scaled thresholds (`18dp`/`320ms` multi-finger, `8dp`/`240ms` 1F), and gated 2F scroll behind `45ms` settle + `8dp` movement (`twoFingerScrollEngaged`).

8. **Live keyboard Shift+Enter / Backspace 3-step desync:**
   - *Root cause:* `appendEcho(" ↵ ")` appended 3 characters (`' '`, `'↵'`, `' '`) per Enter while `popEcho()` dropped only 1 character (`dropLast(1)`), `onPreviewKeyEvent` ignored `state == 2` key repeat, and `txt.trimStart()` stripped `"\n"` when inserted before the sentinel space.
   - *Fix:* Store `"\n"` (1 char) in `LiveTextState`, render `" ↵ "` visually via `buildAnnotatedString`, pop full Unicode code points (`codePointBefore`), handle `state != 0` key repeat, and strip only the sentinel space cleanly.

9. **Compose `BasicTextField` overlay intercepting taps on `Text`:**
   - *Root cause:* Placing `BasicTextField(..., alpha(0f))` after `Row(Text)` inside a `Box` caused `BasicTextField` to consume all touch events before `Text`'s `detectTapGestures` could run.
   - *Fix:* Place `BasicTextField` first (`matchParentSize().alpha(0f)`) underneath the `Row`/`Text` in `liveMode`.

10. **25.9% HyperOS battery drain (`450 mAh` #1 app in `dumpsys batterystats`):**
    - *Root cause (verified via `cevd.service` logs + `dumpsys batterystats` + `dumpsys wifi`):* `FLAG_KEEP_SCREEN_ON` (`WindowManager/displayId:0`) held the OLED screen awake for `3h 16m` (`435 mAh` / `96.7%` of CeV's drain); `CeVKeepAliveService` (`START_STICKY`) stayed alive `14h 56m` and held a second `WIFI_MODE_FULL_LOW_LATENCY` lock (`lockCount=2` in `dumpsys wifi`); `nativePing()` ran every 2s 24/7; `try_send_udp_direct` bypassed coalescing at 240–480Hz (`171,471` TX packets); `cev-core` threads polled on `250ms`/`500ms` timeouts; `MainActivity` locked 120Hz permanently.
    - *Fix:* Option B demand-driven pipeline (`0x17 ClientState`, 30s foreground/background idle disconnect clearing `FLAG_KEEP_SCREEN_ON` & `WifiLock`, `PENDING_ACTIONS` replay on wake, zero-wakeup `cev-core` threads, `6ms` coalescing, adaptive 120Hz, `DisplayListener` 125Hz gyro, Compose leaf isolation).

11. **`nativePollEvent` blocking `nativeConnect` & 240Hz `onUserActivity` wakeups:**
    - *Root cause:* Holding `EVENT_RX` mutex across `rx.recv_timeout(...)` inside `nativePollEvent` blocked `connect_internal()` from swapping `EVENT_RX` for up to the full poll timeout; invoking `wakeChannel.trySend(Unit)` unconditionally inside `onUserActivity` would wake a coroutine at 240Hz during active touch.
    - *Fix:* Use a single persistent `EVENT_CHANNEL` (`OnceLock`) + `nativeWakeEventPoller()` sentinel, and guard `wakeChannel.trySend(Unit)` behind an `AtomicBoolean` `wakeArmed` flag (`true` only when disconnected/idle-disconnected and auto-reconnect is armed).

12. **2-finger pinch misclassified as 2F scroll (especially one-handed right/left hand pinches):**
    - *Root cause:* `TrackpadTouchView` checked `maxDisp >= 8dp` for 2F scroll against `spanDelta >= 14dp` for pinch, and `maxDisp` included pre-2F single-finger drift before finger 2 landed. In one-handed thumb+index pinches (where the thumb stays anchored or drifts slightly while the index sweeps), `maxDisp` crossed `8dp` before `spanDelta` reached `14dp`, permanently locking `twoFingerScrollEngaged = true`.
    - *Fix:* Snapshot `twoFingerPid0/1` and `twoFingerStartX0/Y0/X1/Y1` at `ACTION_POINTER_DOWN(2)` for symmetric left/right-hand vector math (`d0`, `d1`, `dot = d0·d1`, `centerDisp`, `spanDelta`); prioritize pinch (`opposing && spanDelta >= 6.5dp` or `spanDelta >= 8.5dp && spanDelta >= centerDisp * 1.05f`) ahead of parallel scroll (`!opposing && centerDisp >= 10dp && spanDelta < centerDisp * 0.55f`) after `35ms` settle, plus a `180ms` scroll-to-pinch rescue promotion and `6.5f` pinch gain.

13. **CameraX stayed bound in background after `QrScannerSheet` closed (`13.4 mAh` / `1m 9s` `camera:bg` drain in `dumpsys batterystats`):**
    - *Root cause:* `QrScannerSheet` bound `ProcessCameraProvider` to `MainActivity`'s `lifecycleOwner`, which stays `RESUMED` after `QrScannerSheet` leaves composition, and `onDispose` only shut down `analyzerExecutor` without calling `provider.unbindAll()` or `analysis.clearAnalyzer()`.
    - *Fix:* Track `boundProvider`, `boundAnalysis`, and `isDisposed`; unbind immediately on valid QR decode and inside `DisposableEffect.onDispose`, and guard `ProcessCameraProvider.getInstance` listener against `isDisposed`.

14. **M3 `1.3.0` sliders/switches rendered lavender-gray tracks & `ConnectSheet` Back exited app:**
    - *Root cause:* `Theme.kt` omitted `secondaryContainer`, `surfaceContainer*`, and `outlineVariant` in `darkColorScheme(...)`, causing M3 `1.3.0` `Slider`/`Switch` to fall back to purple baseline tokens; `MainActivity` swapped `ConnectSheet` via early return without a `BackHandler`, and `imePadding()` on `bottomBar` lifted the 3-tab bar above Gboard.
    - *Fix:* Populate full M3 container tokens + shared `cevSliderColors()`/`cevSwitchColors()`/`cevTextFieldColors()`, overlay `ConnectSheet` with `AnimatedVisibility` + `BackHandler`, and apply `maxOf(bottomBar, ime)` padding to the `Scaffold` content container.

15. **Small monospace badge text (`87Hz`) sat low inside `22dp` pills on HyperOS:**
    - *Root cause:* Default `includeFontPadding = true` and un-trimmed ascent/descent metrics on OEM monospace fonts pushed `9sp` glyphs toward the bottom border of fixed-height `22dp` pills.
    - *Fix:* Apply `PlatformTextStyle(includeFontPadding = false)` + `LineHeightStyle(Alignment.Center, Trim.Both)` with matched `lineHeight` on `TrackpadHzBadge`, `DRAG` badge, and `TrackpadGestureLabel`.

16. **Static `dotGridBitmap` + displaced glow overlay caused double-dot ghosts instead of inward magnetic pull:**
    - *Root cause:* Drawing displaced amber dots on top of a pre-rendered static `dotGridBitmap` left the original unmoved dots visible behind them.
    - *Fix:* Precompute `gridX`/`gridY` `FloatArray`s in `onSizeChanged` and draw each dot once in `onDraw` with combined 3-wave ocean swell + `112dp`/`11.5dp` inward magnetic pull (zero `onDraw` allocations, `33ms` foreground-only idle loop, `0` redraws when backgrounded/idle/covered).

17. **Fast/composing Android IME typing dropped characters on slower phones:**
    - *Root cause:* `SystemImeBridgeBar` reset `fieldValue = TextFieldValue(" ", TextRange(1))` on every `onValueChange`. On a slower device fast or composing IME updates arrived before recomposition, so the reset raced the IME and characters were dropped or duplicated; a faster phone hid the race.
    - *Fix:* Keep the IME buffer as `next` and diff against the previous `fieldValue.text` (common prefix): send backspaces for deletions and `dispatchLiveText(suffix)` for appended text, re-seeding the `" "` sentinel only when the buffer goes empty. A custom `AndroidView`/`InputConnection` replacement is overkill and was rejected.
    - *Pattern:* Fix IME races with a minimal diff-based dispatch; verify on the slow device, not only the fast one.

## Platform & Toolchain Quirks

- **HyperOS / MIUI 3-finger vertical override:** `MiuiThreeGestureListener` in `system_server` steals simultaneous 3-finger vertical swipes (`ACTION_CANCEL`). Unprivileged apps cannot disable it; users must disable "Slide 3 fingers down to take a screenshot" in HyperOS settings or use CeV's `NIRI` 1F swipe mode.
- **Wayland `zwp_input_method_v2` & `wl-copy` quirks on `niri 26.04`:** `niri` exposes `zwp_text_input_v3` + `zwp_input_method_v2` only; `Hermes`, `Vivaldi-flatpak`, and `foot` emit `activate`/`deactivate`/`done` without `surrounding_text`. `wl-copy` forks a background daemon that inherits stdout/stderr pipes — always pass `Stdio::null()` for stdout/stderr when spawning `wl-copy` from Rust so `.wait()` never hangs.
- **Compose `@Composable` color getters:** `CeVColors.Amber` is `@Composable` and cannot be read inside `remember { ... }` lambdas — capture `val amberColor = CeVColors.Amber` outside `remember`.
- **Rust 2026 crate APIs in workspace:** `jni 0.22.4` uses `EnvUnowned<'caller>` + `.with_env(...).resolve::<ThrowRuntimeExAndDefault>()` (`jboolean` is `bool`, `JString::mutf8_chars(env)` avoids `JavaVM::singleton()`); `chacha20poly1305 0.11.0` uses `AeadInOut` + `InOutBuf`; `x25519-dalek 3.0.0` uses `getrandom 0.4`.
- **Replacing running `cevd` binary:** Direct `cp` fails with `Text file busy` while `cevd` is running; stage to `cevd.new` and `mv` atomically.
- **Systemd user environment:** `NIRI_SOCKET`, `WAYLAND_DISPLAY`, `XDG_RUNTIME_DIR`, `DBUS_SESSION_BUS_ADDRESS`, and `~/.local/bin` are present in `systemctl --user`, but `~/Android/Sdk/platform-tools` is not — `find_adb_bin()` explicitly checks that fallback path.
- **`firewall-cmd` D-Bus timeout vs `systemctl is-active`:** `firewall-cmd --state` can fail with exit `254` (`Did not receive a reply`) even while `firewalld` is running; always check `systemctl is-active --quiet firewalld` first so `cevd setup` never falsely reports `firewalld` inactive.
- **Terminal QR contrast inversion:** `cevd`'s `print_pairing_banner` renders dark QR modules with `Dense1x2::Light` for dark terminals, producing inverted contrast; ZXing `QRCodeReader` must try both `source` and `source.invert()` so both dark and light terminal themes scan immediately.
- **Hyprland 0.56+/0.57+ Lua config mode vs legacy `.conf`:** On Lua-configured Hyprland (`CONFIG_LUA`, e.g. Ryoku Hyprland 0.57.0), `.socket.sock` rejects plain `dispatch workspace N` and `keyword monitor ...` — dispatches must use `dispatch hl.dsp.*` and live monitor transforms must use `eval hl.monitor({ output = ..., mode = ..., position = ..., scale = ..., transform = ... })`. Probe `eval return 1` once on `.socket.sock` to auto-select Lua vs legacy `.conf` syntax, and account for `scale` + `transform % 2 == 1` width/height swap when computing monitor centers from `j/monitors`.
- **Stale compositor sockets & named Hyprland workspaces:** Checking `pb.exists()` alone on `$XDG_RUNTIME_DIR/niri.*.sock` or `hypr/*/.socket.sock` can misdetect a crashed session; always verify `UnixStream::connect` succeeds, and reconnect `spawn_wayland_im_watcher` across compositor logout/login. In Hyprland, named workspaces have negative IDs (`id < 0`) without a `special:` prefix — filter only `special:` and `id == 0`, and dispatch `FOCUS_WORKSPACE_NAME` when `ws.name` is non-blank.
- **Clean Arch Linux install pitfalls (`rustup` vs `rust`, `~/.local/bin`, `which`, `WAYLAND_DISPLAY`):**
  - Arch's `rust` and `rustup` packages conflict (`rustup` provides `rust` + `cargo` and is required for `rustup target add aarch64-linux-android`); `PKGBUILD` uses `makedepends=('cargo')` and `README.md` recommends `rustup` + `rustup default stable`.
  - `~/.local/bin` is not in `$PATH` on a fresh Arch install (`cevd: command not found`); `README.md` installs to `/usr/local/bin/cevd` and `cevd setup` warns with the exact `sudo install` command if `cevd` is missing from `$PATH`.
  - `which` is not in Arch's `base` package; `cevd` uses pure-Rust `find_in_path()` (`compositor.rs`) instead of spawning `which`.
  - Clean Hyprland/Caelestia sessions may not import `WAYLAND_DISPLAY` into `systemd --user`; `cevd setup` runs `systemctl --user import-environment` and `cevd` injects `detect_wayland_display()` when spawning `wl-paste`/`wl-copy`/`wtype`/`sh -c`.
  - `.cargo/config.toml` must not hardcode `/home/fev/Android/Sdk/...`; `scripts/build-rust-android.sh` auto-detects `$ANDROID_HOME` and NDK dynamically.
- **Hermes project-local skills:** `skill_manage` writes to `~/.hermes/skills/`, not `<project>/.hermes/skills/`; project-local skills require `.git` + `skills.trusted_project_dirs` in `~/.hermes/config.yaml` for `/skill-name` auto-discovery.

## Input latency still high after priority lanes → mobile-aware stream (2026-12-27)
- **Evidence (live, 13:45–13:48 IST):** phone `poco-x7-pro` connected over **mobile data** (Jio IPv6 endpoint only), Tailscale `Relay = bom`, `tailscale ping` 86–163 ms with heavy jitter; `cevd` was already the new binary (restarted 13:18, PID 205090) and the virtual touchscreen was present (`event18`), so the touch path itself was not the bottleneck. Video stream runs 120 fps / 12 Mbps with `VIDEO_BACKLOG_LIMIT = 1_500_000` and drop-until-keyframe; JPEG fallback polls every 100 ms hex-encoded. A 1.5 MB backlog at relay throughput alone is hundreds of ms of stale frames queued ahead of any input.
- **Lesson:** measure the transport before optimising the code path. A jittery relay + deep video backlog dominates input perceived latency; a phone on cellular is not a valid test of touch-path tuning.
- **Implemented 13:54 (Option B + instrumentation):** phone picks `high`/`balanced`/`low` from `ConnectivityManager` transports ignoring the Tailscale VPN; backlog limit scales with bitrate (~150 ms) and the pump jumps to the newest keyframe; NVENC GOP is `fps/4`; JPEG fallback backs off (100/250/500 ms → 1 s on error); host exposes `cev.display.stats` (`inject_us`, queued, active, fps, bitrate) shown as `InjectBadge`.
- **Lesson:** a fixed 120 fps/12 Mbps stream on an 86–163 ms relay with a 1.5 MB backlog guarantees stale video ahead of input; derive fps/bitrate from the phone's transport and make the backlog latest-wins, and measure host inject time separately from network RTT.
- **Still open:** on-device latency check; hop timestamps for touch down/send/receive/uinput not yet implemented.
