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

- **Root:** `/home/fev/GitRepos/CeV` (private GitHub repo `https://github.com/FeV-06/CeV`, `main` at `0728476` ahead of `origin/main` `aa6192e` + uncommitted Android UI/UX changes; release tag `v0.2.0` at `b763658`)
- **Stack:** Rust workspace (`cev-proto`, `cev-core` `cdylib` JNI `arm64-v8a`, `cevd` Linux daemon, `0.2.0`) + Native Android Kotlin/Jetpack Compose (`com.fev.cev`, `versionCode = 2`, `versionName = "0.2.0"`, Gradle 8.13, AGP 8.5.2, Kotlin 2.0.20, NDK 27.1)
- **Desktop Target:** Arch Linux, `niri 26.04` (`$NIRI_SOCKET`) or `hyprland 0.57.0` (`$HYPRLAND_INSTANCE_SIGNATURE`, Lua `hl.dsp.*`/`eval` + legacy `.conf`), `/dev/uinput` + `/dev/input/event*` (`input` group), Wayland (`zwp_input_method_v2`, `wl-clipboard`), PipeWire (`wpctl`), MPRIS (`playerctl`), `firewalld` (`public` zone)
- **Build Entrypoint:** `/home/fev/GitRepos/CeV/scripts/build-all.sh` → outputs `dist/cevd` (also installed to `~/.local/bin/cevd`) and `dist/CeV-0.2.0.apk`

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

Read `references/remote-display-current.md` FIRST for current remote-desktop work; it supersedes the historical `remote-display-2026-12-13.md` and older snapshot claims. Host/client prototype is now integrated and built: unique device credentials and grants, fresh connection keys, explicit session ownership, nested virtual desktop, encrypted continuous JPEG viewer and text/pointer/scroll/drag controls. Full plan is NOT complete: lock-screen unlocking and real hibernate/phone acceptance remain unresolved, and hardware-encoded video is unfinished. Loading this skill never starts work without the user's latest instruction.

## Supporting References

- `references/architecture.md` — Crate/app structure, `0xC2` wire protocol, transport, uinput, Niri, media & input-watch pipelines
- `references/implementation-knowledge.md` — Key files, JNI exports, build toolchain pins, CLI commands, config paths
- `references/user-requirements.md` — Explicit user requirements vs. agent decisions, constraints, UI/UX rules
- `references/engineering-decisions.md` — Architectural choices, rationale, alternatives rejected, trade-offs
- `references/lessons-learned.md` — Root causes of solved bugs, HyperOS/Wayland/Android/Rust/Niri/Hermes pitfalls
- `references/current-development-state.md` — Detailed status matrix, last test/build evidence, pending verification
