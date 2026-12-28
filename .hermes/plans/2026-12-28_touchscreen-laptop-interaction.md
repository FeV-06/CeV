# Touchscreen-laptop interaction for the Existing screen tab

Date: 2026-12-28
Status: implemented 2026-12-28 22:57

## Goal

Make the landscape Screen tab (Existing Wayland desktop, TOUCH mode) behave like a
touchscreen laptop, and remove the visible live-IME echo rectangle from the Screen tab
while keeping all of its typing functionality. The Trackpad tab and the Screen tab's PAD
mode keep the echo bar.

Approved preview: `/home/fev/.hermes/cache/scratch/touchscreen-laptop-preview.html`
(user: "Looks good to me").

## Decisions (user-confirmed)

1. INTERACT / VIEW toggle stays as-is (VIEW = local 2F zoom/pan on the phone).
2. Right-click = long-press only (no 2F tap).
3. Single finger stays raw `wl_touch` (unchanged low-latency lane).
   Two-finger vertical drag = wheel scroll (`cev.display.scroll`), works in every app.
4. Modifier strip stays, moved to a slim vertical pill docked at the right edge,
   vertically centered (above the keyboard while the IME is open):
   SUP / CTL / ALT / SHF / REL / keyboard toggle.
5. No 3-finger gestures. Compositor gestures mirror the trackpad's NIRI/WM toggle:
   a NIRI (compositorLabel) chip in the top-right HUD island; when on, 1-finger swipes
   fire focus-column-left/right and focus-workspace-up/down with the trackpad's
   direction mapping; taps still pass through.
6. IME echo rectangle removed from the Screen tab overlay only. Hidden capture field,
   `showIme()`, focus streaming, Enter/Backspace/arrows stay intact.

## Gesture model (landscape Existing touch mode only)

- 1F raw touch: down/move/up forwarded via `Frame::Touch` `0x1A` as today.
- Long-press (500 ms, no move beyond touch slop, single finger): cancel-all contacts,
  `cev.display.rclick:<nx>,<ny>`.
- 2F vertical drag: when a second pointer lands, cancel-all contacts, send
  `cev.display.move-to:<nx>,<ny>` (virtual pointer under the fingers), then feed
  centroid dy into the same scroll math as `EdgeScrollRail`
  (`dy * scrollSensitivity * 4.2 * naturalSign`, DisplaySink converts to notches and
  sends `cev.display.scroll:<n>`). On release, short decaying inertia (16 ms steps).
- NIRI swipe mode (chip active): 1F moves are held back; once travel > ~24 dp the
  contact is cancelled and `NativeCore.sendNiriAction` fires
  FOCUS_COLUMN_LEFT (dx>0) / FOCUS_COLUMN_RIGHT (dx<0) / FOCUS_WORKSPACE_UP (dy<0) /
  FOCUS_WORKSPACE_DOWN (dy>0). Taps (no travel) still send raw down+up.
- VIEW mode keeps the existing local pinch/pan path and cancels forwarded contacts.
- Portrait stacked layout, PAD mode, Remote mode, Trackpad tab: untouched.

## Implementation

### Host (Rust)
- `crates/cevd/src/remote_pointer.rs`: `Pointer::motion_absolute(x, y)` (wl_pointer
  motion_absolute 0..65535, frame, flush).
- `crates/cevd/src/x11_desktop.rs`: `Desktop::move_to(nx, ny)` via existing `warp`.
- `crates/cevd/src/remote_display.rs`: `RemoteDisplay::move_to(value)` parsing `x,y`
  (≤ 65535) and dispatching Remote / X11 / Existing Wayland.
- `crates/cevd/src/server.rs`: `cev.display.move-to:` dispatch next to `move:`.

### Android
- `StickyModBar.kt`
  - `SystemImeBridgeBar(..., barVisible: Boolean = true)`: extract the hidden
    `BasicTextField` into a local `CaptureField(fieldModifier)`; when `!barVisible`
    render only a 1 dp invisible Box with the field and return (state, focus,
    `showIme()`, key/text dispatch unchanged).
  - `ModChip(label, state, onClick, width: Dp? = null, height: Dp = 30.dp)`.
  - New `VerticalModStrip(mods, onModsChange, imeVisible, onToggleIme, haptics, bridge)`:
    34 dp wide chips SUP/CTL/ALT/SHF/REL + divider + keyboard toggle icon.
- `TrackpadScreen.kt` overlay branch:
  - `imeVisible`: `SystemImeBridgeBar(..., barVisible = false)` + `VerticalModStrip`
    aligned CenterEnd with `padding(bottom = imeInsetDp)`; remove the modsOnly
    StickyModBar and the echo bar from this branch.
  - non-IME chrome: replace the bottom `StickyModBar` with `VerticalModStrip` at
    CenterEnd (chromeAlpha).
- `DisplayScreen.kt`
  - `LiveFrame`: new params `gestureLayer`, `swipeMode`, `onWheelBegin`, `onWheel`,
    `onRightClick`, `onSwipe` (all defaulted off; FramePane/portrait unchanged).
    Pointer loop adds the gesture state machine before the legacy raw path.
  - `DesktopViewer`: `niriSwipeMode` state (reset on mode change), NIRI chip in the
    top-right island when `mode == "existing" && touchActive`, swipe hint chip, wheel
    accumulator, `move-to` / `rclick` / `sendNiriAction` wiring.

## Verification

- `cargo test --workspace --quiet`
- `./scripts/build-all.sh` (dist/cevd, dist/CeV-0.3.0.apk), copy APK to `~/cev-apk/`
- mtime check: APK newer than edited .kt files; daemon SHA vs dist/cevd
- Not verified on hardware (no adb device / daemon restart is user-run)

## Build evidence (2026-12-28 22:57 IST)

- `:app:compileReleaseKotlin` BUILD SUCCESSFUL (only pre-existing allNetworks deprecation warning)
- `./scripts/build-all.sh` BUILD SUCCESSFUL → `dist/cevd` 2.8M, `dist/CeV-0.3.0.apk` 2.7M,
  APK copied to `~/cev-apk/CeV-0.3.0.apk`
- `cargo test --workspace --quiet` passed: 2 + 6 + 31 passed, 6 ignored
- Still pending: on-device verification; user-run `cevd` restart and `adb install -r`
