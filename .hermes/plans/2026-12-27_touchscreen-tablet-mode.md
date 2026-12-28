# Touchscreen / tablet mode for the Screen tab (2026-12-27)

## Goal
Give the existing Wayland desktop (niri or Hyprland) a real touchscreen driven by the phone,
replacing the frame's absolute-click with raw multitouch; keep a Trackpad alternate mode.

## Decisions (user-confirmed 2026-12-27)
- Both niri and Hyprland, Existing (physical) desktop. Remote nested mode stays pointer/pad only.
- Replace frame absolute click with raw multitouch (10 slots, protocol B); compositor interprets gestures.
- Trackpad alternate mode: pad panel docked on the left; its vertical scroll rail on the far right edge.
- Multi-monitor: touch maps to the output the stream shows (first wl_output); no per-output picker yet.

## Implementation
- `crates/cevd/src/touch.rs`: uinput device "CeV Virtual Touchscreen", INPUT_PROP_DIRECT,
  BTN_TOUCH, ABS_X/Y + ABS_MT_SLOT/TRACKING_ID/POSITION_X/POSITION_Y (0..65535), MT protocol B,
  down/move_to/up/cancel_all, Drop releases contacts.
- `remote_display.rs`: `RemoteDisplay::touch` (`d|m|u:<slot>:<x>:<y>` or `c`), only Existing Wayland;
  device created lazily, cancelled in `release_existing`, dropped in `end`.
- `server.rs`: `cev.display.touch:` dispatch before lens; authorized by owner; no TextSync reply (high-rate stream).
- `DisplayScreen.kt`:
  - `LiveFrame` now forwards pointer down/move/up to `cev.display.touch:*` (pointer id → slot);
    VIEW mode keeps local 2F zoom/pan and cancels forwarded contacts. `onTap` only anchors text-focus/activity.
  - `touchMode` (rememberSaveable, default true) + `touchActive = touchMode && mode == "existing"`.
  - Landscape pad mode: `TrackpadScreen(stackedLayout = true)` in a left panel (46% width, max 460dp)
    + `EdgeScrollRail` (30dp) at the far right edge; HUD islands shift clear of the panel/rail.
  - Portrait touch mode: frame fills the screen; pad mode keeps the stacked instrument.
  - TOUCH/PAD toggle in landscape right island and portrait top-center (Existing mode only).

## Verification
- `cargo check -p cevd` OK; `cargo test --workspace --quiet` passed (cevd 29 passed, 6 ignored).
- touch tests: device creation verified via sysfs (`properties=2` INPUT_PROP_DIRECT, ABS_MT_* bits set).
- `./scripts/build-all.sh` succeeded 12:06: `dist/cevd` 2.8M, `dist/CeV-0.3.0.apk` 2.7M; APK copied to `~/cev-apk/`.

## Pending / not verified
- No adb device attached: phone install, on-device multitouch and pad/rail layout check pending.
- Running `cevd` is the old binary; user-run restart required for the new command.
- Multi-monitor mapping and Hyprland `input:touchdevice:output` binding not implemented.
