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

## Session Tooling

- Track multi-step work with the `todo_list` plugin tool (call via `tool_call` with `calls: [{name, arguments}]`). Do **not** create or use kanban cards/tools (`kanban_block`, `kanban_create`, …) for CeV dev work; and after writing the task list keep executing — task creation is never a stopping point.
- When any tool call is rejected for bad/unknown parameters, read the `Valid parameters:` list in the error and change the call; retrying the same payload is a loop. Never answer a failed tool call with a hand-written `[tool result: …]` or by replaying the error as prose.
- `patch` takes exactly one shape: `path` + `old_string` + `new_string`, or a lone V4A `patch` body — never both. A hunk that matches twice fails the whole patch; add surrounding context (or `replace_all`) instead of resending the same text. `write_file` refuses to overwrite a file whose last read was paginated (partial view) — read the whole file first, or use `patch` for the targeted edit.
- Emit tool calls as a plain JSON array of `{"name": "<tool>", "arguments": {...}}` objects (no prose, no code fences around the array). `arguments` is always a JSON object with the tool's named fields — never a `_raw` string and never a JSON-encoded string. Batch independent read-only calls (grep, sed, ps, read_file) into one array instead of one call per turn.
- Two copies of this skill exist: `/home/fev/.hermes/skills/cev-development/` (what `skill_view` loads) and `/home/fev/GitRepos/CeV/.hermes/skills/cev-development/` (tracked in git). Edit the repo copy, then copy `SKILL.md` + changed `references/` files into `~/.hermes/skills/cev-development/`; otherwise the loaded skill silently drifts behind.

## Future Agent Protocol

1. Verify manual invocation; read only the `references/*.md` files relevant to your assigned task.
2. Respect explicit user requirements and constraints in `references/user-requirements.md` (especially: never run `sudo` or `git push` without explicit user direction; `adb install` is allowed only for CeV APKs on the USB device `38441a54`, granted 2026-12-25).
3. Do not repeat documented failed approaches or rediscover documented architecture (`references/lessons-learned.md`, `references/engineering-decisions.md`).
4. Inspect only the live files relevant to your task and verify potentially stale state before editing.
5. The user's latest instructions and verified live project state take precedence over historical notes.
6. Prefer the minimal diff that fixes the reported defect. This user rejects over-engineering — custom `View`/`InputConnection` replacements, new overlay systems, speculative abstractions. Simplest working fix first; if a plan grows past a small patch, stop and reconsider.
7. Never report edits, build results, or test outcomes you did not actually run or read back. After patching, grep/read the live file to confirm the change landed, and report only commands you executed with their real exit status.
8. For UI work, reuse the existing component rather than building a parallel copy (e.g. one `TrackpadTouchView` driven by a pointer sink instead of a second mini pad). Thread the second backend through the shared composable as defaulted parameters (`sink`, `keyBridge`, `desktop`, `stackedLayout`) so the existing caller is untouched, and gate desktop-only chrome behind the flag rather than forking the layout. When layout choices are open, build a small self-contained HTML mockup showing the candidate designs for the user to pick before writing Compose. Keep the active plan in `.hermes/plans/` updated as decisions and live-device evidence arrive.
9. Before claiming a UI change shipped, check the artifact is newer than the source: compare `ls -la` mtimes of the edited `.kt` files against `dist/CeV-*.apk` / `dist/cevd`. An uncommitted working tree can hold edits that never compiled (local composable declared after use, `maxWidth` captured inside a nested lambda in `BoxWithConstraints`), so the APK on disk is still the previous build — rebuild, don't just report.
10. Fullscreen immersive Android: Compose `LocalSoftwareKeyboardController.show()` alone is dropped while system bars are hidden. Any soft-keyboard open path goes through one `showIme()` helper: `focusRequester.requestFocus()` → Compose `show()` → `WindowCompat.getInsetsController(window, view).show(WindowInsetsCompat.Type.ime())` → `view.postDelayed { InputMethodManager.showSoftInput(view, SHOW_IMPLICIT) }`. Use it for the auto-focus effect and every tap path.
11. In the live landscape Screen overlay, while the live IME is on, the HUD/status islands and the full mod strip are hidden on purpose; only the IME island (`StickyModBar(modsOnly = true)` + `SystemImeBridgeBar`) stays. Don't "fix" the missing islands — that is the requested behaviour.

## Project Snapshot

- **Root:** `/home/fev/GitRepos/CeV` (private GitHub repo `https://github.com/FeV-06/CeV`, `main` at `9fd83c1`; release tag `v0.2.0` at `b763658`; all 2026-12-18..27 remote-display / Screen-tab overlay / video-stream / touch work is uncommitted in the working tree — 21 modified files plus 12 untracked: 6 plans, `couch-mode.md`, `touch.rs`, `video_stream.rs`, `VideoStream.kt`, `TypingViewport.kt`, `TypingViewportTest.kt`)
- **Stack:** Rust workspace (`cev-proto`, `cev-core` `cdylib` JNI `arm64-v8a`, `cevd` Linux daemon, `0.3.0`) + Native Android Kotlin/Jetpack Compose (`com.fev.cev`, `versionCode = 3`, `versionName = "0.3.0"`, Gradle 8.13, AGP 8.5.2, Kotlin 2.0.20, NDK 27.1)
- **Desktop Target:** Arch Linux, `niri 26.04` (`$NIRI_SOCKET`) or `hyprland 0.57.0` (`$HYPRLAND_INSTANCE_SIGNATURE`, Lua `hl.dsp.*`/`eval` + legacy `.conf`), `/dev/uinput` + `/dev/input/event*` (`input` group), Wayland (`zwp_input_method_v2`, `wl-clipboard`), PipeWire (`wpctl`), MPRIS (`playerctl`), `firewalld` (`public` zone)
- **Build Entrypoint:** `/home/fev/GitRepos/CeV/scripts/build-all.sh` → outputs `dist/cevd` (also installed to `~/.local/bin/cevd`) and `dist/CeV-0.3.0.apk`

## Latest Development Checkpoint (2026-11-29)

- **Completed:**
  - **Android Shell, Top HUD, Navigation & `ConnectSheet` Refinement (2026-11-29):**
    - `MainActivity.kt` & `Theme.kt` & `CeVIcons.kt`: Enabled `enableEdgeToEdge` + `isNavigationBarContrastEnforced = false` + dynamic `window.decorView` background for true `#000000` AMOLED system bars; upgraded `StatusPill` to a `46dp` 2-line pill (host name + status/RTT + chevron, zero truncation) alongside 4 `46dp` HUD pills (`Media`, `AMOLED`, `Rotate`, `OVW` neutral when closed); upgraded `WorkspaceStrip` to `34dp` auto-scrolling `LazyRow` chips with fixed active border + pinned `230dp` focused-window chip; replaced 4-sided `bottomBar` border with `HorizontalDivider`, switched tab labels to `Roboto` SemiBold (`Trackpad`, `Keyboard`, `Hypr & Media`/`Niri & Media`), and replaced `bottomBar` `imePadding()` with `maxOf(bottomBar, ime)` content padding so the soft keyboard slides over the tab bar; overlaid `ConnectSheet` with `AnimatedVisibility` (preserving tab state) and gated `isForeground && !showConnectSheet`; populated full M3 `darkColorScheme` `surfaceContainer*`/`secondaryContainer`/`outlineVariant` tokens + shared `cevSliderColors()`/`cevSwitchColors()`/`cevTextFieldColors()` and standardized `10dp` horizontal shell gutters.
    - `StickyModBar.kt`: Moved `REL` out of Top HUD into `StickyModBar` (auto-appearing beside IME toggle when `mods.anyActive()` + in quick-key strip), added right-edge scroll fade gradient, and fixed `SystemImeBridgeBar` `statusNote` visibility when `liveText.text` is non-empty.
    - `ConnectSheet.kt` & `OnboardingScreen.kt`: Added `BackHandler`, split `ConnectSheet` into `Hosts & Link` and `Tuning & Device` tabs, added `40dp` `DISCONNECT` pill, `CircularProgressIndicator` LAN scan state, active host badge + `SnackbarHost` undo on host delete, `KeyboardType.Number` on PIN dialogs, and removed raw markdown backticks.
  - **Android Hardware Trackpad Instrument (`TrackpadScreen.kt`, 2026-11-29):**
    - Moved `HYPR`/`NIRI`, `GYRO`, `1F SCR`, and `1.35x` tuning toggle into an attached `36dp` Top Mode Bezel outside `TrackpadTouchView` bounds, plus a live `CENTER` pill (`NativeCore.centerCursor()`) when `GYRO` is active; centered `TrackpadHzBadge`, `DRAG` badge, and `TrackpadGestureLabel` via `PlatformTextStyle(includeFontPadding = false)` + `LineHeightStyle(Center, Trim.Both)`.
    - Rebalanced click deck: Portrait `BACK` (`0.7f`) · `LMB` (`1.45f`) · `MMB` (`0.85f`) · `RMB` (`1.45f`) · `FWD` (`0.7f`) at `50dp` height; Landscape `LMB`/`RMB`, full-width `MMB`, `BACK`/`FWD`.
    - `TrackpadTouchView`: Added 10-pointer multi-finger reticles with `150ms` fade-out + 2F span line & pinch midpoint ring; added dynamic right-edge `28dp` magnetic scroll rail (`ACTION_DOWN` on rail -> `EDGE SCROLL` with magnetic ticks, glowing thumb, and `CLOCK_TICK` detents; sweeps starting outside rail continue moving cursor across the rail); replaced static `dotGridBitmap` with a single-pass precomputed `30dp` dot grid (`gridX`/`gridY`) featuring 3-wave idle ocean swells (`33ms` foreground-only loop, `0` redraws when backgrounded/idle/covered) and `112dp` / `11.5dp` inward magnetic pull toward all active/fading fingers.
  - **Prior Completed Milestones (2026-11-26 – 2026-11-28):** Full v0.1 + v0.2, `0xC2` per-session AEAD + UDP fallback, Option B demand-driven power pipeline (`0x17 ClientState`, 30s idle disconnect, `PENDING_ACTIONS` replay), 2F pinch-to-zoom (`0x18 PinchZoom`), live keyboard Option C cursor/box sync (`0x14`–`0x16`), offline CameraX + ZXing QR pairing + 4-step onboarding, `cevd setup` + AUR `PKGBUILD`, `v0.2.0` release packaging, and **Hyprland compositor support** (confirmed working on hardware by user).
- **Last Observed Verification:** `/home/fev/GitRepos/CeV/scripts/build-all.sh` succeeded (`dist/CeV-0.2.0.apk` `2.6M` R8-minified, `dist/cevd` `2.0M`, `libcev_core.so` `730K`) with `compileReleaseKotlin` and `lintVitalRelease` passing cleanly; `aapt dump badging` verified `com.fev.cev` `versionCode='2'` `versionName='0.2.0'`; live `adb exec-out screencap` + `vision_analyze` verified the Shell/HUD/Bezel/Click-Deck layout on `2412DPC0AI` prior to the final `Hz`-centering + ocean-wave + inward-magnetic-pull build.
- **Exact Stopping Point:** Hyprland confirmed working by user; Android Shell/HUD/`ConnectSheet` + Hardware Trackpad Instrument UI/UX built into `dist/CeV-0.2.0.apk` (uncommitted local changes in `android/`); awaiting `adb install -r` and live hardware verification of the centered `Hz` badge, ocean-wave idle grid, and inward magnetic pull (plus optional next UI pass on `KeyboardScreen` / `NiriDeckScreen`).

## Remote-display checkpoint — 2026-12-13

Read `references/remote-display-current.md` FIRST for current remote-desktop work; it supersedes the historical `remote-display-2026-12-13.md` and older snapshot claims. Host/client prototype is now integrated and built: unique device credentials and grants, fresh connection keys, explicit session ownership, nested virtual desktop, encrypted continuous JPEG viewer and text/pointer/scroll/drag controls. Full plan is NOT complete: lock-screen unlocking and real hibernate/phone acceptance remain unresolved, and hardware-encoded video is unfinished. Existing Wayland (niri) desktop input is now implemented through `zwlr_virtual_pointer_manager_v1` plus `wtype`; the viewer uses constraint-driven side-rail / bottom-dock / floating decks with a manual layout switcher; the idle-disconnect timer pauses while a display session is active; input errors never blank the frame. Loading this skill never starts work without the user's latest instruction.

**Screen-tab trackpad port (implemented, awaiting hardware verification):** the Screen tab now hosts the Trackpad tab's real instrument (`TrackpadTouchView` + bezel + hold-button deck + sticky mods) through a pointer sink (`LocalSink` → `NativeCore` HID; `DisplaySink` → `cev.display.*`) and a `KeyBridge` (`LocalKeyBridge` / `DisplayKeyBridge`). GYRO/CENTER/Couch/Lens and 2F pinch are inert for desktop; direct tap on the frame stays as absolute click. Landscape layout is `CeVSettings.displayMode` (0 Split, 1 Slide-over) plus a pad-first PIP toggle; portrait stacks frame over instrument. Read `references/remote-display-current.md` § "Screen-tab trackpad port" for the parameter contract, known gaps (compositor action is Remote-only) and device/adb facts. Active plan: `.hermes/plans/2026-12-18_remote-desktop-trackpad-port.md`.

## Screen-tab Option C overlay checkpoint — 2026-12-25

Landscape Screen tab while a desktop session is live is now a **full-bleed 16:9 frame with translucent auto-dim overlay chrome** — this supersedes the Split / Slide-over landscape layout for live landscape sessions; portrait stays stacked. **TAP-only**: TRACK mode, the mouse hold deck, and LENS were removed. Kept in the overlay: mode/fps/RTT, **workspace number chips** (existing view via telemetry + `FOCUS_WORKSPACE_INDEX/NAME`; remote via `cev.display.workspaces` poll every 1.2 s + `cev.display.action:focus-workspace:<idx>`), zoom chip, **INTERACT ⇄ VIEW** (VIEW = local zoom/pan of the Android view only, taps still click through the transform), HIDE, END, EXIT, COUCH/DESK + SCALE + tuning, live IME bar, sticky mods. Host `zwp_input_method_v2` focus (`{"kind":"text_focus","active":bool}`) auto-zooms 2.0× anchored at the last tap above the IME, re-anchors on field jumps (host re-emits on every `activate`; Android keys the effect on `DisplayFrames.textFocusSerial`), unzooms when the IME closes (`imeOpen = imeVisible && ime > 0`), and re-tapping a still-focused field re-opens the IME (`optimisticIme` / `imeShowTick`). Host ops added: `cev.display.rclick:x,y`, `cev.display.zoom:<steps>`, `cev.display.workspaces`, and `cev.display.action:<name>[:<arg>]` (`focus-workspace` / `focus-workspace-name`). Build 07:33, `dist/CeV-0.3.0.apk` installed via adb, cevd restarted 07:34; **Remote mode verified live** on USB device 38441a54 (nested niri on headless weston); **Existing mode blocked** (host DRM outputs disconnected, `grim` no wl_output). X11 auto-zoom is marked future work. Detail: `references/remote-display-current.md` § Option C overlay HUD and `.hermes/plans/2026-12-25_screen-overlay-option-c.md`.

## Option B hardware video stream checkpoint — 2026-12-26

60–120 fps H.264 stream for the existing screen is implemented end-to-end in the working tree: `Frame::VideoChunk` (`0x19`) in `cev-proto`, `cevd/src/video_stream.rs` (pipelined `wl_shm` wlr-screencopy → ffmpeg NVENC low-latency → AUD-split AUs) + `server.rs` `cev.display.stream:existing|remote|stop` pump with backlog backpressure, `cev-core` chunk reassembly + JNI `nativePollVideo`, `VideoStream.kt` MediaCodec → `TextureView`, `DisplayScreen.kt` `LiveFrame` switch with JPEG fallback. Host verified live on `wayland-1` 2560x1440@120: 111.8 fps, 6 keyframes in 3 s, captured Annex-B decodes with ffmpeg; `cargo test --workspace` passed; `./scripts/build-all.sh` + `:app:lintVitalRelease` succeeded (10:33 build). **Phone-side decode and end-to-end stream unverified** (no adb device attached; running cevd is the pre-stream 10:18 binary — needs user-run restart + install). Detail: `references/remote-display-current.md` § Option B hardware video stream and `.hermes/plans/2026-12-26_video-stream-option-b.md`.

## Overlay islands + live-IME chrome checkpoint — 2026-12-26 (follow-up)

Landscape full-screen overlay HUD is now **separate islands, not a continuous top strip**: left = `EXISTING/REMOTE` + fps/ms island with the workspace-number chip row as its own island below it; right = zoom chip / `INTERACT`/`VIEW` / `HIDE` / `END` / `EXIT`; couch pills and tuning stay their own side islands at `chromeTopInset`. Gaps between islands must pass taps to the desktop frame underneath. Buttons shrunk: `DeckButton` compact 28dp, `StickyModBar`/`ModChip`/`QuickKeyChip` 30dp, 7dp radius, 9.5sp mono, IME toggle 34×30. While the live IME is on, every HUD/couch/tuning island and the full mod strip are hidden; only the IME island remains — `StickyModBar(modsOnly = true)` (IME toggle, SUPER/CTRL/ALT/SHIFT, REL) over `SystemImeBridgeBar`. The 10:39 working-tree edits had never compiled (two Kotlin scope/order errors fixed this round), so the APK was still the 10:33 build — rebuilt and copied to `/home/fev/cev-apk/`. Host Existing-mode text injection re-verified live with `wtype` into a focused `zenity --entry` on physical niri (`wayland-1`). Phone install + on-device IME check still pending (phone not on adb). Detail: `references/remote-display-current.md` § Overlay islands and live-IME chrome and `.hermes/plans/2026-12-25_screen-overlay-option-c.md`.

## Touchscreen / tablet mode checkpoint — 2026-12-27

Existing Wayland (niri/Hyprland) now gets a real touchscreen: `crates/cevd/src/touch.rs` creates a uinput
multitouch device "CeV Virtual Touchscreen" (`INPUT_PROP_DIRECT`, BTN_TOUCH, ABS_X/Y + ABS_MT_SLOT/TRACKING_ID/POSITION_X/POSITION_Y 0..65535, protocol B). Host command `cev.display.touch:<d|m|u>:<slot>:<x>:<y>` or `c` (cancel) routes through `RemoteDisplay::touch` (Existing Wayland only; Remote returns an error), authorized by the display owner, with no TextSync reply per event. Device is lazy-created, cancelled on `release_existing` (pause) and dropped in `end`.

Android `DisplayScreen.kt`: the frame's absolute-click tap/long-press is replaced by raw multitouch forwarding (pointer id → MT slot, coordinates normalized to the frame rect); VIEW mode keeps local 2F zoom/pan and cancels forwarded contacts. `touchMode` (default true, Existing only; Remote always pad) toggles TOUCH ⇄ PAD. Landscape pad mode docks `TrackpadScreen(stackedLayout = true)` on the left (46% width, max 460dp) with a separate `EdgeScrollRail` (30dp, same 4.2 × scrollSensitivity × natural-sign math, 28dp detents) on the far-right edge; HUD islands shift to clear panel/rail. Portrait touch mode lets the frame fill the screen; pad mode keeps the stacked instrument. Multi-monitor mapping to the streamed output is not implemented. Built 2026-12-27 12:06 (`dist/cevd`, `dist/CeV-0.3.0.apk`, copied to `~/cev-apk/`); `cevd` has since been restarted 13:56 (PID 293672) on the 13:54 mobile-aware build. On-device input delay was high while the phone was on mobile data (Tailscale relay, 86–163 ms jitter); see the mobile-aware stream section. Plan: `.hermes/plans/2026-12-27_touchscreen-tablet-mode.md`.

## Focus / typing viewport checkpoint — 2026-12-26

Conservative typing viewport replaces the optimistic tap-reopen auto-zoom. Host `input_watch.rs` `TextBatch` batches `zwp_input_method_v2` activate/deactivate/surrounding_text/content_type/done; it inspects only the string length (never copies, logs or sends text), treats `hint & 0xc0` or purpose 8/9 as sensitive and suppresses content state, and `server.rs` emits `{"kind":"text_focus","active":bool}` and `{"kind":"text_empty","empty":bool}` only to the display owner (`send_display_owner_text`). Android `DisplayFrames` has `textEmpty`/`textEmptySerial`; `TypingViewport.kt` (`TypingViewport` + `typingTarget`) correlates a tap within 1500 ms with a later focus activation, saves/restores the exact `(scale, panX, panY)` snapshot, arms post-Enter clear only for an unmodified Enter while non-empty (2500 ms window), suppresses unzoom when a confirmed nonempty→empty update follows Enter, and restores the viewport without closing the keyboard. `DisplayScreen.kt` removes optimistic reopen on arbitrary taps and computes a conservative zoom target from the live IME inset. Unit tests: `TypingViewportTest.kt`; Rust 36 passed / 6 ignored; `testDebugUnitTest`, `assembleRelease`, `:app:lintVitalRelease` passed. **Not verified end-to-end on phone/host**; no adb install or daemon restart at that build. Plan: `.hermes/plans/2026-12-26_134832-focus-typing-viewport.md`.

## Touch latency priority lanes — 2026-12-27

Touch hot path is now a binary `Frame::Touch { phase, slot, x, y }` (`0x1A`; phase 0 down / 1 move / 2 up / 3 cancel_all) dispatched in `handle_frame` → `SharedState::handle_touch` (owner check + `RemoteDisplay::touch_raw`), not a JSON macro string. `SharedState.registry_cache` re-reads `devices.json` at most every 250 ms or on mtime/len change (used by touch, display request checks, `still_allowed`, video pump). `cev-core` has `nativeSendTouch(phase, slot, x, y)` with a `cev-cli-touch` sender thread, per-slot coalescing of adjacent moves, ordered down/up/cancel; `NativeCore.sendTouch` posts via `HandlerThread("cev-touch", THREAD_PRIORITY_URGENT_DISPLAY)` with a `touchPending: LongArray(10)`; JPEG decode and event JSON parse run on `Dispatchers.Default`. Verified 12:36: `cargo test --workspace --quiet` passed (2 + 6 + 30, 6 ignored), `:app:compileReleaseKotlin` clean, `build-all.sh` succeeded. Plan: `.hermes/plans/2026-12-27_screen-latency-priority-lanes.md`.

## Mobile-aware stream + latency instrumentation — 2026-12-27 (built 13:54)

`cev.display.stream:<mode>[:<profile>]` with `high`=120 fps/12 Mbps, `balanced`=60/5 Mbps, `low`=30/2.5 Mbps; phone picks `networkProfile(context)` from `ConnectivityManager.allNetworks` (ignores the Tailscale VPN; Wi-Fi/ethernet → high, cellular → low, else balanced). Reply adds `profile` + `bitrate`. Latest-wins video: `video_backlog_limit(bitrate)` ≈ 150 ms of video (min 64 KB), pump drains up to 16 AUs inside the lock and jumps to the newest keyframe when a burst is queued, NVENC GOP `(fps/4).max(1)`. `handle_touch` stores receive→uinput inject EMA in `SharedState.touch_inject_us`; `cev.display.stats` replies `{kind:"display_stats", inject_us, queued, active, fps, bitrate}`, polled every 1 s and shown as `InjectBadge` (`inj X.Xms · qNNK`) in the HUD. JPEG fallback poll follows the profile (100/250/500 ms) and backs off to 1 s on `streamError`. Verified 13:54: `cargo test --workspace --quiet` passed (2 + 6 + 37; 31 passed, 6 ignored; `stream_profiles_scale_with_link`), `:app:compileReleaseKotlin` clean, `build-all.sh` succeeded → `dist/cevd` 2.86 MB, `dist/CeV-0.3.0.apk` 2.80 MB copied to `~/cev-apk/` and served at https://cev.fev06.xyz/CeV-0.3.0.apk (HTTP 200, 2,800,692 bytes).

**Live state (2026-12-27 17:14 IST):** `cevd.service` PID 293672 started 13:56:20 runs `/home/fev/GitRepos/CeV/target/release/cevd` whose SHA-256 matches `dist/cevd` (`1387b9d5…84bbde`, the 13:54 build). Phone client `Xiaomi 2412DPC0AI` connected 13:57 and 16:10 over Tailscale `100.91.156.92`, disconnected 16:13. No adb device attached at 17:14. **Phone install + on-device latency check still unverified.** Plan: `.hermes/plans/2026-12-27_mobile-stream-latency.md`.

## Couch Mode

For distance-viewing work, read `references/couch-mode.md`. The active host may be XFCE/X11 or niri/Wayland across sessions — check the live session first (`loginctl show-session <id> -p Type -p State -p Remote`, and the compositor's `WAYLAND_DISPLAY`), never assume from Ryoku's configured provider or the earlier desktop snapshot.

## Supporting References

- `references/architecture.md` — Crate/app structure, `0xC2` wire protocol, transport, uinput, Niri, media & input-watch pipelines
- `references/implementation-knowledge.md` — Key files, JNI exports, build toolchain pins, CLI commands, config paths
- `references/user-requirements.md` — Explicit user requirements vs. agent decisions, constraints, UI/UX rules
- `references/engineering-decisions.md` — Architectural choices, rationale, alternatives rejected, trade-offs
- `references/lessons-learned.md` — Root causes of solved bugs, HyperOS/Wayland/Android/Rust/Niri/Hermes pitfalls
- `references/current-development-state.md` — Detailed status matrix, last test/build evidence, pending verification
- `references/couch-mode.md` — Couch Mode / Lens capture, XFCE XRandR scaling, Niri nested testing notes

## Touchscreen-laptop Screen tab checkpoint — 2026-12-28

Existing Wayland touch mode in the landscape Screen tab now behaves like a touchscreen laptop
(plan: `.hermes/plans/2026-12-28_touchscreen-laptop-interaction.md`). `DisplayScreen.kt` `LiveFrame`
gained `gestureLayer` / `swipeMode` / `onWheelBegin` / `onWheel` / `onRightClick` / `onSwipe`:
1 finger stays raw `Frame::Touch` 0x1A; long-press (500 ms) cancels the contact and sends
`cev.display.rclick:x,y`; 2-finger vertical drag cancels contacts, sends
`cev.display.move-to:x,y` then wheel scroll (`cev.display.scroll:<n>`, 0.90 inertia, same
`scrollSensitivity * 4.2` math as the edge rail); the `NIRI`/`WM` chip (`niriSwipeMode`) makes
1F swipes fire `NativeCore.sendNiriAction` focus-column/workspace (dx>0 = LEFT, matching the
trackpad); VIEW keeps local 2F zoom/pan and LiveFrame's own `touchEnabled = touchActive && viewToggle`.
`SystemImeBridgeBar(barVisible = false)` drops the visible echo rectangle in the overlay while
keeping the hidden capture field + `showIme()`; the modifier strip is `VerticalModStrip` docked
`CenterEnd` (SUP/CTL/ALT/SHF/REL + keyboard toggle), visible with and without the IME (padded by
`WindowInsets.ime`). Host `cev.display.move-to:x,y` (`RemoteDisplay::move_to`,
`Pointer::motion_absolute`, `Desktop::move_to`) is Remote/X11/Existing-Wayland capable.
Verified 2026-12-28 22:57: `:app:compileReleaseKotlin` and `./scripts/build-all.sh` succeeded
(`dist/cevd` 2.8M, `dist/CeV-0.3.0.apk` 2.7M copied to `~/cev-apk/`), `cargo test --workspace`
passed (2 + 6 + 31, 6 ignored). On-device verification (and user-run `cevd` restart / adb install)
still pending.

## One-command Arch installer — 2026-12-28

`scripts/install-cevd.sh` (README "One-command desktop install") is the fresh-minimal-Arch
installer: `curl -fsSL https://raw.githubusercontent.com/FeV-06/CeV/main/scripts/install-cevd.sh | bash`.
Flow: verify `/etc/os-release` ID=arch and non-root user (uses `sudo`), `pacman -S --needed
--noconfirm wl-clipboard wireplumber playerctl libpulse wtype grim android-tools`, install
`/etc/modules-load.d/cev-uinput.conf` + `/etc/udev/rules.d/70-cev-uinput.rules` (same content as
`packaging/arch/`), `modprobe uinput`, udev reload/trigger, `usermod -aG input`, download
`cevd` from the latest GitHub release (API `tag_name` parsed with sed — no jq/python), verify ELF
+ `--version`, install `/usr/local/bin/cevd` (override `CEV_INSTALL_PATH`), open firewalld/ufw
ports 49152 tcp/udp + 49153 udp if active, then `cevd setup -y --no-pair` inside a Wayland
session (or `cevd install-service --no-start` outside), then `cevd pair` for QR/PIN. Flags:
`--version`, `--build` (rustup + git clone + cargo), `--no-pair`, `--skip-deps`. Logging goes to
stderr so helpers can return paths on stdout. Verified 2026-12-28 with mocked system commands
(pacman/install/udevadm/usermod/firewall-cmd/cevd stub): both the non-session and Wayland-session
branches run clean, real release lookup resolves v0.3.0 and the downloaded binary reports
`cevd 0.3.0`. Note: GitHub release v0.3.0 `cevd` asset predates the 12-28 touchscreen-laptop
changes — re-upload `dist/cevd` to the release for installs to include them.
