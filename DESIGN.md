# Design System — CeV

## Mode & Visual Direction

- **Mode:** Operate (tactile hardware-controller utility).
- **Inspiration:** Teenage Engineering hardware restraint, Nothing OS dot-matrix telemetry, Raycast/Linear dark precision, and KDE Connect / Unified Remote ergonomics.
- **Core Principle:** The interface disappears into the task. High-contrast dark surfaces, crisp monospace telemetry strictly for measurements/shortcuts/status, and tactile 48dp+ controls anchored in the thumb zone.

## Color Tokens

### Obsidian Studio (Default)
- `bgApp`: `#0C0A09` (Stone-950)
- `surfaceRecessed`: `#141210`
- `surfaceCard`: `#1C1917`
- `surfaceElevated`: `#262220`
- `border`: `#292524`
- `borderSubtle`: `#24201E`
- `accent`: `#F59E0B` (Amber-500)
- `accentMuted`: `#261B0E`
- `accentStroke`: `#78350F`
- `textPrimary`: `#F5E6D3`
- `textSecondary`: `#A89A8E`
- `textMuted`: `#78716C`
- `online`: `#22C55E`
- `offline`: `#EF4444`

### AMOLED Stealth (Dark-Room / Couch Mode)
- `bgApp`: `#000000` (True black — zero pixel emission)
- `surfaceRecessed`: `#000000`
- `surfaceCard`: `#0A0A0A`
- `surfaceElevated`: `#141414`
- `border`: `#1F1F1F`
- `borderSubtle`: `#141414`
- `accent`: `#D97706` (Dimmed Amber-600 to prevent glare)
- `accentMuted`: `#1A1105`
- `accentStroke`: `#5C2D0C`
- `textPrimary`: `#D6C7B6`
- `textSecondary`: `#8C7F73`
- `textMuted`: `#57534E`

## Typography & Hierarchy

- **UI Labels & Navigation:** System sans (`Roboto`), `FontWeight.SemiBold`, `11sp–14sp` (`sp` units for accessibility scaling).
- **Telemetry, Keycaps, Shortcuts & Live Echo:** `FontFamily.Monospace` strictly for RTT (`ms`), touch rate (`Hz`), workspace indices, keycaps, and live typed text echo.

## Layout & Ergonomics

- **Top HUD (2 compact rows max):**
  1. Link status pill (dot + host + transport + RTT) + quick action pills (`Media ♪`, `AMOLED`, `Rotate`, `Overview`, `Release All`).
  2. Live Niri workspace strip + focused window chip (hidden cleanly when offline/empty).
- **Portrait vs. Landscape Adaptation:**
  - **Portrait:** Vertical stack — sticky modifier/IME bar -> trackpad/keyboard/deck -> 48dp+ mouse buttons -> bottom navigation bar.
  - **Landscape:** Side-by-side split — wide trackpad/keyboard on left, vertical mouse buttons + gyro trigger + tuning/modifiers on right thumb column.
- **Touch Targets:** Minimum `48dp` height on primary buttons, mouse buttons, media controls, and bottom navigation items, with `6dp–8dp` spacing.
