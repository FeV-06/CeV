# Remote desktop: port the real trackpad instrument — 2026-12-18

## Goal
Replace the fake 104dp `TRACK` mini pad in the Screen tab with the Trackpad tab's real instrument (same `TrackpadTouchView` + bezel + hold-button deck + sticky mods), landscape first, then portrait. Desktop frame stays directly tappable for absolute clicks.

## User decisions (2026-12-18)
- Reuse the existing trackpad implementation; do NOT build a second trackpad.
- No GYRO / CENTER in desktop view.
- Keep: ocean-wave grid + magnetic pull, multi-finger reticles, 2F scroll, edge scroll rail, drag lock (double-tap), 1F SCR, compositor swipe pill, tuning drawer, Hz badge, gesture label, sticky mods + live text, hold buttons LMB/RMB/MMB/BACK/FWD, compositor quick-nav strip.
- Skip: GYRO, CENTER, Couch/Lens, **2F pinch zoom** (no remote zoom command; gesture becomes inert on DisplaySink — no label, no emit).
- Direct tap on the desktop frame = absolute click (keep).
- User wants all candidate designs visualised in HTML before choosing.
- **Layout model (final, 2026-12-18):** AUTO / RAILS / FLOAT are deprecated and removed.
  - **A · Split** and **B · Frame + slide-over** are both built; the user permanently picks A or B in Settings (ConnectSheet › Tuning & Device).
  - **C · Pad-first + PIP** is available in both A and B as a one-tap toggle (top-bar pill), returning to the previous A/B layout.
  - **D · Portrait** is the portrait layout (frame on top, real instrument below).
  - **E** = instrument states (drag lock, edge scroll, IME open hides deck, gesture label) — all ported.
- Host: OK to add `cev.display.hold:<left|right|middle|back|forward>:<0|1>` + MMB/BACK/FWD + compositor swipe. Existing Wayland stays view-only.

## Live device evidence (adb, 2026-12-18)
- Redmi Note 9 Pro Max, 1080x2400 @ 440dpi (density 2.75); landscape 2400x1080.
- Landscape non-fullscreen: viewer 2344x276 px; 16:9 frame 491x276 px. Unusable size.
- Landscape fullscreen: frame 1920x1080 at x=240..2160; side margins 240 px = 87dp < 92dp threshold, so AUTO always falls back to FLOATING; RAILS mode also collapses to floating.
- Fake mini pad = 104dp square, only LMB/RMB/DRAG/EXIT/END; controls overlap the frame in fullscreen.
- Portrait non-fullscreen AUTO captured (20). Portrait RAILS/FLOAT taps (22/23) and portrait fullscreen (24-26) captured; taps did not always register (identical captures) — treat portrait layout selection as unverified on device.
- Device orientation was forced via `settings put system user_rotation` + `accelerometer_rotation 0`; the app's own rotate pill did not change orientation while `orientationMode=0`. Device restored to landscape (user_rotation=1).
- Captures: `~/.hermes/cache/scratch/cev-shots/` (00,01,10-15,20-28).

## Architecture (reuse, not rebuild)
- Introduce a pointer sink so `TrackpadTouchView` emits abstract events instead of calling `NativeCore` directly.
  - `LocalSink` -> `NativeCore.sendMouseDelta` / `sendMouseButton` / `sendScroll` / `sendPinchZoom` / `sendNiriAction` (existing Trackpad tab).
  - `DisplaySink` -> `cev.display.move` / `hold` / `scroll` / `click` / `input` (Screen tab).
- `TrackpadSurface` composable takes sink + flags: gyro=false, couch=false, niri only when the active view's compositor is known, 1F SCR mapped to `cev.display.scroll`.
- `TrackpadTouchView`: same `onTouchEvent`, `onDraw`, ocean grid, edge rail, multi-finger, pinch, drag lock. Only the `emit*` calls change target.
- Keys: sticky mods + live text on Screen tab need a Display input bridge (`cev.display.input:key:<Key>`, text chunks) instead of evdev / `NativeCore.sendText`.
- `DisplayScreen` landscape layout uses the chosen design (A/B/C/D in mockup HTML).

## Host protocol gaps (cevd)
- `cev.display.hold:<left|right|middle|back|forward>:<0|1>` — press/release for drag lock and hold buttons.
- MMB / BACK / FWD: X11 XTEST buttons 2/8/9; Wayland `BTN_MIDDLE` / `BTN_SIDE` / `BTN_EXTRA` on `remote_pointer`.
- Pinch: no remote zoom; either skip or map to Ctrl+scroll (needs modifier support).
- Compositor swipe (niri/hyprland): send to nested compositor socket in Remote view, physical compositor in Existing view; view-only guard stays for existing Wayland.
- Relative motion already exists (`cev.display.move`, XTEST + virtual pointer). Verify speed matches trackpad sensitivity (X11 uses px, Wayland relative).

## Phases
1. Sink refactor in `TrackpadScreen`/`TrackpadTouchView`; Trackpad tab behavior unchanged (build + verify). — **DONE (2026-12-19)**
2. Host commands: hold, MMB, BACK, FWD (+ tests). — **DONE** (`cev.display.hold`, `cev.display.key`, `cev.display.action` already in cevd; added `button_maps_and_key_token_validation` test; 24 cevd tests pass).
3. Screen tab landscape: chosen split/overlay design, real instrument, frame tap preserved. — **DONE** (`DisplayScreen.kt` rewritten: A Split, B Slide-over with `PAD ›`, C Pad-first PIP, top-bar toggles; `DisplayScreen` now takes mods/liveText/IME state wired from MainActivity).
4. Portrait reuse + IME/live text bridge to remote. — **DONE** (`stackedLayout` portrait D layout; `KeyBridge`/`LocalKeyBridge`/`DisplayKeyBridge` in StickyModBar; echo-only live text).
5. Build, user runs `adb install -r`, verify all layouts + orientations on hardware. — **build DONE 2026-12-19 20:12** (`dist/CeV-0.2.0.apk` 2.7M, `dist/cevd` 2.6M; `cargo test --workspace` 1+6+24 pass; `compileReleaseKotlin` exit 0; `git diff --check` clean). **Pending: user adb install + hardware verification.**

## Implementation notes (2026-12-19)
- `PointerSink` gained `pinchEnabled` (DisplaySink=false → pinch inert, no label, no emit); `sink` threaded through `TrackpadScreen`, `TrackpadTouchView`, `HoldMouseButton`.
- `TrackpadScreen` gained `desktop`, `sink`, `keyBridge`, `stackedLayout` params; `couch` is now nullable; GYRO/CENTER/Couch/Lens hidden when `desktop=true`.
- `CeVSettings.displayLayout` (0/1/2) replaced by `displayMode` (0=Split, 1=Slide-over); Settings has a Desktop Layout selector in ConnectSheet › Tuning & Device. Old `displayLayout` pref is ignored by `ignoreUnknownKeys`.
- `DisplaySink.niriAction` now also maps `TOGGLE_OVERVIEW`; `DisplayScreen` passes `compositorLabel = "NIRI"` and existing `cev.display.action` only works in Remote view (nested Niri socket); existing X11/Wayland action still errors (no physical compositor socket wiring yet).

## Open questions (ask user)
- (none)

## Resolved
- Portrait = D (full instrument below frame). ✓
- Pinch = skip. ✓
- AUTO/RAILS/FLOAT = removed; A/B permanent via Settings, C one-tap toggle. ✓
- Compositor swipe = yes, existing Wayland stays view-only. ✓
- Sticky mods on Screen tab = yes: add `cev.display.key:<modmask>:<key>` to cevd (wtype `-M`/`-m`, xdotool key with modifiers). ✓
- Live text on Screen tab = echo-only composer (typing streams via `cev.display.input`; no cursor sync/PULL/SYNC). ✓