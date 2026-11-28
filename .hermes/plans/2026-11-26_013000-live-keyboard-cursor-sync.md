# Live Keyboard Cursor & Focused Text Box Sync Implementation Plan

**Goal:** Sync Android's live keyboard bar with desktop cursor edits, window/text-box switches, and desktop input desyncs, plus support tapping anywhere in the live sentence to move the desktop cursor and 1-tap `PULL` for GUI text boxes.

**Architecture:** Extend the `0xC2` wire protocol with `PullText (0x14)`, `TextSync (0x15)`, and `MoveCursor (0x16)`. On `cevd`, add an `input_watch` module combining physical `/dev/input/event*` monitoring (excluding CeV virtual devices) and best-effort Wayland `zwp_input_method_v2` `activate`/`deactivate` box-switch detection to emit `TextSync` desync events, plus `uinput` cursor stepping and `wl-clipboard` GUI `PULL` (guarded against terminals). On Android, lift `LiveTextState` per Niri window ID into `MainActivity`, render an inline blinking cursor with tap-to-position in `SystemImeBridgeBar`, and surface `DESYNC` / `PULL` / `CLR` controls.

**Tech Stack:** Rust (`cev-proto`, `cevd`, `cev-core`, `evdev`, `niri-ipc`, raw Wayland Unix socket), Kotlin + Jetpack Compose (`com.fev.cev`).

---

### Task 1: Extend `cev-proto` wire protocol (`PullText`, `TextSync`, `MoveCursor`)
- **Files:** `crates/cev-proto/src/wire.rs`
- **Changes:** Add `Frame::PullText` (`0x14`), `Frame::TextSync { json: &'a str }` (`0x15`), and `Frame::MoveCursor { delta: i32 }` (`0x16`) with encode/decode and roundtrip unit tests.
- **Verify:** `cargo test -p cev-proto`

### Task 2: Add `cevd` cursor stepping, GUI `PULL`, and `input_watch` (physical evdev + Wayland `im_v2` box-switch)
- **Files:** `crates/cevd/src/uinput_dev.rs`, `crates/cevd/src/input_watch.rs` (new), `crates/cevd/src/server.rs`, `crates/cevd/src/main.rs`
- **Changes:**
  - `VirtualInput::move_cursor_chars(&mut self, delta: i32)` emitting `KEY_LEFT`/`KEY_RIGHT` pairs.
  - `input_watch::spawn_input_watchers(...)`:
    - Physical `/dev/input/event*` watcher (skipping `CeV Virtual *` / `0x1d6b:0xce01..0xce03`) emitting debounced `desktop_input` desync events on physical mouse clicks or key presses.
    - Best-effort Wayland `zwp_input_method_v2` watcher emitting `box_switch` desync events on `deactivate` -> `activate` transitions (exiting cleanly if `unavailable`).
  - `SharedState::broadcast_text_sync` + handling `Frame::MoveCursor` and `Frame::PullText` (terminal guard via Niri `app_id`, `wl-copy --clear` + `Ctrl+A` + `Ctrl+C` + `wl-paste --no-newline` + `KEY_RIGHT` + clipboard restore).
- **Verify:** `cargo test --workspace`

### Task 3: Expose `TextSync`, `nativeMoveTextCursor`, and `nativePullText` in `cev-core` & `NativeCore.kt`
- **Files:** `crates/cev-core/src/lib.rs`, `android/app/src/main/java/com/fev/cev/nativecore/NativeCore.kt`
- **Changes:** Forward `Frame::TextSync` to `event_tx` as `{"type":"text_sync","state":...}` and add JNI functions `nativeMoveTextCursor(delta: Int)` and `nativePullText()`.
- **Verify:** `./scripts/build-rust-android.sh` + `nm -D` symbol check.

### Task 4: Implement per-window `LiveTextState`, tappable cursor, desync handling, and `PULL` UI on Android
- **Files:** `android/app/src/main/java/com/fev/cev/data/CeVModels.kt`, `android/app/src/main/java/com/fev/cev/MainActivity.kt`, `android/app/src/main/java/com/fev/cev/ui/components/StickyModBar.kt`, `android/app/src/main/java/com/fev/cev/ui/screens/TrackpadScreen.kt`, `android/app/src/main/java/com/fev/cev/ui/screens/KeyboardScreen.kt`
- **Changes:**
  - Add `LiveTextState` (`text`, `cursor`, `desynced`, `statusNote`) keyed by Niri `focusedWindow?.id` in `MainActivity`.
  - Mark active buffer `desynced` on `text_sync` (`desktop_input` / `box_switch`), Niri window switch (switching to that window's buffer), or phone `LMB` click (`TrackpadScreen`).
  - Update `SystemImeBridgeBar` to render inline blinking cursor via `onTextLayout` + `drawWithContent`, support tap-to-position cursor (`detectTapGestures` -> `nativeMoveTextCursor(delta)`), insert/backspace at `cursor`, sync `StickyModBar` quick keys (`RET`, `BKSP`, `←`, `→`), and add `PULL` + `DESYNC` badge + `CLR`.
- **Verify:** `./scripts/build-all.sh` + `cargo test --workspace` + install updated `cevd` atomically to `~/.local/bin/cevd`.
