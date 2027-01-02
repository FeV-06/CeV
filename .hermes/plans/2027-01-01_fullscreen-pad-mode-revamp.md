# Full-Screen Relative PAD Mode Revamp Plan

**Date:** 2027-01-01
**Scope:** Landscape fullscreen `PAD` mode (`DisplayScreen.kt`)

## Problem
Currently, `padShown` (`!touchActive && mode != null`) in landscape docks an opaque `TrackpadScreen(stackedLayout = true)` over the left 46% of the full-bleed `LiveFrame`, hiding the left half of the desktop.

## Design (Option 1: Full-Screen Relative Pad, Zero Obstruction)
1. **`LiveFrame` Relative-Pad Mode (`relativePad: Boolean = false`)**:
   - Keep the 16:9 desktop frame 100% full-bleed and unobstructed.
   - When `relativePad = true` (active in `padShown` landscape):
     - **1F drag**: Relative cursor delta (`onPadMove(dx, dy)`) scaled by `settings.trackpadSensitivity` (and `1F SCR` toggle converts 1F drag to wheel scroll).
     - **1F tap**: Left-click (`onPadClick(1)`).
     - **1F double-tap & hold/drag**: Drag-and-drop (holds LMB while dragging, releases on up).
     - **2F**: Adaptive local pinch-to-zoom/pan OR smooth 2F scroll (`onWheel`), and quick **2F tap** = right-click (`onPadClick(2)`).
     - **`NIRI` / `HYPR` swipeMode**: 1F swipe fires `onSwipe(dx, dy)`.
2. **Backend Routing (`padSink`)**:
   - `val padSink = if (mode == "existing") LocalSink else sink`
   - Existing Wayland uses `LocalSink` (`NativeCore.sendMouseDelta` / `sendMouseButton` / `sendScroll`), which works natively with the host's uinput virtual mouse. Remote uses `DisplaySink` (`cev.display.*`).
3. **20:9 Margin Controls (No Overlap on Desktop)**:
   - Remove the opaque left-46% `TrackpadScreen` overlay and `padPanelWidth` HUD offset.
   - Keep `TrackpadScreen(overlay = true)` for `VerticalModStrip` + `SystemImeBridgeBar` + `Couch`/`Tuning` islands.
   - Left 20:9 margin (`Alignment.CenterStart`) hosts the unified mode rail (`1F SCR`, `NIRI`/`HYPR`, `OVW`, `TOUCH`/`PAD`) plus a compact **Mouse Click Stack** (`LMB`, `MMB`, `RMB` press-and-hold buttons) when in `PAD` mode.
   - Right 20:9 margin (`Alignment.CenterEnd`) keeps `VerticalModStrip`.

## Verification
- `:app:testDebugUnitTest`, `:app:lintVitalRelease`, and `./scripts/build-all.sh` pass with updated `dist/CeV-0.3.0.apk`.
