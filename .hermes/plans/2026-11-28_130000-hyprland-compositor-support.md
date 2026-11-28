# Hyprland Compositor Support Implementation Plan

**Goal:** Make CeV first-class compatible with Hyprland (both Hyprland 0.56+/0.57+ Lua config mode and legacy `.conf` mode, including Ryoku Hyprland) alongside Niri and generic `/dev/uinput` Wayland fallback, with zero subprocess polling.

**Architecture:**
1. **Protocol (`crates/cev-proto`):** Keep `0xC2` wire opcodes and `NiriActionId` `1..=120` backward-compatible, add `WmActionId` alias and Hyprland-native action IDs `121..=126` (`ToggleSpecialWorkspace`, `MoveToSpecialWorkspace`, `PinWindow`, `CycleNextWindow`, `CyclePrevWindow`, `ToggleSplit`).
2. **Desktop Daemon (`crates/cevd`):** Introduce `crates/cevd/src/hypr_ipc.rs` (pure Unix socket `.socket.sock` + `.socket2.sock` event stream, auto-detecting Lua `hl.dsp.*`/`eval` vs legacy `dispatch`/`keyword`, computing transform/scale-aware `focused_output_center_norm()`, mapping `activewindow` `class` + hex `address` for terminal `PULL` safety and per-window buffers, and handling `OutputTransform`, `dpms`, `ryoku:overview`/`hyprexpo`/special workspace, and screenshots) and `crates/cevd/src/compositor.rs` (`CompositorKind`, `CompositorClient`, `WmSnapshot` with `compositor` + `capabilities`, `spawn_compositor_watcher`). Update `server.rs`, `config.rs`, `setup.rs`, `main.rs`, and `packaging/arch/PKGBUILD` (`niri` moved to `optdepends`).
3. **Android (`com.fev.cev`):** Extend `NiriSnapshot` with `compositor` and `capabilities`, add `121..=126` constants to `NativeCore.kt`, adapt `MainActivity.kt`, `TrackpadScreen.kt`, `NiriDeckScreen.kt`, `OnboardingScreen.kt`, and `ConnectSheet.kt` dynamically for Hyprland vs Niri.
4. **Docs & Skill:** Update `README.md` and `cev-development` skill (global + project-local).

**Tech Stack:** Rust (`cev-proto`, `cevd`, `niri-ipc`, `serde_json`, Unix sockets), Hyprland IPC (`.socket.sock` + `.socket2.sock`, Lua `hl.dsp.*`/`eval` + legacy `dispatch`/`keyword`), Kotlin + Jetpack Compose (`com.fev.cev`).

---

### Task 1: Extend `cev-proto` with `WmActionId` Alias and Hyprland Action IDs (`121..=126`)
- **Files:** `crates/cev-proto/src/niri.rs`, `crates/cev-proto/src/wire.rs`
- **Changes:** Add `ToggleSpecialWorkspace = 121`, `MoveToSpecialWorkspace = 122`, `PinWindow = 123`, `CycleNextWindow = 124`, `CyclePrevWindow = 125`, `ToggleSplit = 126` to `NiriActionId` + `from_u16`, export `pub type WmActionId = NiriActionId;`, and add roundtrip test coverage in `wire.rs`.
- **Verify:** `cargo test -p cev-proto`

### Task 2: Implement `crates/cevd/src/hypr_ipc.rs` (Pure Unix Socket1 + Socket2 Client)
- **Files:** `crates/cevd/src/hypr_ipc.rs` (new)
- **Changes:**
  - `find_hypr_dir()` checking `$XDG_RUNTIME_DIR/hypr/$HYPRLAND_INSTANCE_SIGNATURE` and scanning `$XDG_RUNTIME_DIR/hypr/*/.socket.sock`.
  - `HyprClient` with `.socket.sock` request/reply, cached Lua vs legacy `.conf` detection (`eval return 1`), `execute_id`, `execute_named`, `spawn_sh`, `rotate_focused_output` (`eval hl.monitor(...)` / `keyword monitor ...`), `focused_output_center_norm` (accounting for `scale` and `transform % 2 == 1`), `build_snapshot_from_json`, and `spawn_hypr_watcher` reading `.socket2.sock` events.
  - Unit tests for Lua vs legacy command formatting, monitor center normalization with scale/rotation, JSON snapshot parsing, and mock Unix socket roundtrip.
- **Verify:** `cargo test -p cevd hypr_ipc`

### Task 3: Add `crates/cevd/src/compositor.rs` Unified Facade & Wire into `server.rs`, `config.rs`, `setup.rs`, `main.rs`, `PKGBUILD`
- **Files:** `crates/cevd/src/compositor.rs` (new), `crates/cevd/src/niri_ipc.rs`, `crates/cevd/src/server.rs`, `crates/cevd/src/config.rs`, `crates/cevd/src/setup.rs`, `crates/cevd/src/main.rs`, `packaging/arch/PKGBUILD`
- **Changes:**
  - `CompositorKind` (`Niri`, `Hyprland`, `None`), `CompositorClient`, `WmSnapshot` (`niri_available`, `compositor`, `overview_open`, `workspaces`, `focused_window`, `macros`, `capabilities`), `spawn_compositor_watcher`.
  - Route `Frame::NiriAction`, `MacroAction::Niri`, `MacroAction::SpawnSh`, `MacroAction::Hypr`, and `cached_center` through `CompositorClient` (with detached `sh -c` fallback when no compositor IPC is active).
  - Update `cevd setup`, `cevd status`, `cevd test-input` to recognize Niri, Hyprland, or generic Wayland `/dev/uinput` mode cleanly.
  - Move `niri` from `depends` to `optdepends` in `packaging/arch/PKGBUILD` alongside `hyprland`.
- **Verify:** `cargo test --workspace` and `bash -n packaging/arch/PKGBUILD packaging/arch/cev.install`

### Task 4: Adapt Android UI (`CeVModels.kt`, `NativeCore.kt`, `MainActivity.kt`, `TrackpadScreen.kt`, `NiriDeckScreen.kt`, `OnboardingScreen.kt`, `ConnectSheet.kt`)
- **Files:** `android/app/src/main/java/com/fev/cev/data/CeVModels.kt`, `nativecore/NativeCore.kt`, `MainActivity.kt`, `ui/screens/TrackpadScreen.kt`, `ui/screens/NiriDeckScreen.kt`, `ui/screens/OnboardingScreen.kt`, `ui/screens/ConnectSheet.kt`
- **Changes:**
  - Add `compositor` and `capabilities` to `NiriSnapshot` + `isHyprland` / `compositorLabel` helpers.
  - Add `121..=126` constants to `NiriActions`.
  - Adapt `MainActivity` bottom tab (`NIRI & MEDIA` / `HYPR & MEDIA`), `TrackpadScreen` pill (`NIRI` / `HYPR`) + quick-nav strip, `NiriDeckScreen` Hyprland-native focus/move/layout/special-workspace buttons, and `OnboardingScreen` / `ConnectSheet` copy.
- **Verify:** `./scripts/build-all.sh` + `aapt dump badging`

### Task 5: Update `README.md`, `cev-development` Skill, and Run Full Verification
- **Files:** `README.md`, `~/.hermes/skills/cev-development/*`, `.hermes/skills/cev-development/*`
- **Changes:** Document Hyprland + Niri support in `README.md`, update `cev-development` skill (global + project-local), run `cargo test --workspace`, `./scripts/build-all.sh`, `cevd setup --check`, `bash -n`, and stage `dist/cevd` atomically to `~/.local/bin/cevd`.
- **Verify:** All tests pass, clean release build succeeds, `diff -ru` between global and project-local skills is empty.
