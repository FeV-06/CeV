# Landscape Side-by-Side & Tablet Touch Mode Plan

**Date:** 2027-01-01
**Scope:** Existing Wayland (`niri` / `Hyprland`) landscape Screen tab (`MainActivity.kt`, `DisplayScreen.kt`, `TrackpadScreen.kt`)

## 1. Shell-Slim Side-by-Side Non-Fullscreen Landscape
- **`MainActivity.kt`**:
  - When `isLandscape && activeTab == CeVTab.DISPLAY && !displayFullscreen`, hide `WorkspaceStrip` in the Scaffold `topBar` to reclaim ~40dp of vertical height.
- **`DisplayScreen.kt`** (`!fullscreen && landscape`):
  - Replace the stacked `Column` (header row + `EXISTING`/`REMOTE`/`STOP` row + cramped `DesktopViewer`) with a side-by-side `Row`:
    - **Left (`weight(0.62f)`, `fillMaxHeight()`)**: Rounded `12.dp` black frame hosting an unobstructed `LiveFrame` (or `EmptyState` when `mode == null`), with a compact `FULL` pill in the top-end corner when active. No overlay HUD islands or `TrackpadScreen` overlay inside the preview.
    - **Right (`weight(0.38f)`, `fillMaxHeight()`, scrollable)**: Control & Keys deck with `StatusPill`, `EXISTING`/`REMOTE`/`STOP`, telemetry (`ModeBadge`, `TelemetryBlock`, `InjectBadge`), `TOUCH`/`PAD` toggle (when `mode == "existing"`), and inline `KeysStrip`.

## 2. Zero-Chrome Tablet Touch Mode (Fullscreen Landscape)
- **Zero-Chrome Canvas + Pull-Down HUD (`DisplayScreen.kt`)**:
  - When `fullscreen && landscape && touchActive`, default `hudHidden = true` and auto-rehide after 3s of HUD inactivity (`hudAwake` -> `hudHidden`).
  - Top-center subtle pill handle + top-edge swipe-down gesture (top 32dp) reveals the HUD islands (`mode`/telemetry/workspaces, `PAD`, `END`, `EXIT`, `COUCH`/tuning); swipe-up or `HIDE` dismisses it.
- **20:9 Pillarbox Margin Docks (`TrackpadScreen.kt` + `DisplayScreen.kt`)**:
  - **Right margin (`Alignment.CenterEnd`)**: `VerticalModStrip` (`SUP`/`CTL`/`ALT`/`SHF`/`REL` + `KB`) stays docked even when `!chromeVisible` (`0.45f` alpha when HUD is hidden, `0.94f` when awake).
  - **Left margin (`Alignment.CenterStart`)**: Mode rail (`0.55f` alpha when HUD is hidden) with `1F SCR` (1F drag → wheel scroll, 1F tap still clicks), `NIRI`/`HYPR` (1F swipe → compositor column/workspace navigation, mutually exclusive with `1F SCR`), `OVW` (Overview toggle), and `PAD` (1-tap fallback to Trackpad + `EdgeScrollRail`).
- **Native Tablet Gestures (`LiveFrame` in `DisplayScreen.kt`)**:
  - **1F**: Raw `Frame::Touch` (`0x1A`) + 500ms long-press right-click (or `1F SCR` / `NIRI` swipe when toggled in the left margin).
  - **2F**: Adaptive **local pinch-to-zoom & pan** OR **2F smooth scroll** (0.90 inertia); quick 2F tap resets zoom.
  - 3F swipes replaced by the deterministic left-margin toggles (`1F SCR`, `NIRI`/`HYPR`, `OVW`, `PAD`) so nothing obstructs the 16:9 frame.

## Verification
- `./scripts/build-all.sh` (or `:app:compileReleaseKotlin`, `:app:testDebugUnitTest`, `:app:lintVitalRelease`, `cargo test --workspace`) succeeds and produces an up-to-date `dist/CeV-0.3.0.apk`.
