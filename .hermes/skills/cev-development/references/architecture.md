# CeV Architecture

## Workspace Layout (`/home/fev/GitRepos/CeV`)

- `Cargo.toml` — Rust 2024 workspace (`cev-proto`, `cev-core`, `cevd`), release profile (`opt-level = 3`, `lto = "thin"`, `codegen-units = 1`, `strip = "symbols"`, `panic = "abort"`).
- `.cargo/config.toml` — Cross-compile rustflags (`+neon`) for `aarch64-linux-android`; `scripts/build-rust-android.sh` auto-detects `$ANDROID_HOME` and NDK (`27.1.12297006` or newest) and exports `CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER` + `AR_aarch64_linux_android`.
- `crates/cev-proto/` — Shared protocol, crypto, keycodes, and Niri/Hyprland action IDs (`NiriActionId` / `WmActionId` `1..=126`, compiles on both Linux and Android).
- `crates/cev-core/` — Android `cdylib` (`libcev_core.so`) exposing JNI bindings under `com.fev.cev.nativecore.NativeCore`.
- `crates/cevd/` — Desktop Linux CLI & daemon (`cevd`).
- `android/` — Native Kotlin + Jetpack Compose Android app (`com.fev.cev`, `minSdk = 26`, `compileSdk = 35`, `targetSdk = 35`, `arm64-v8a`).
- `scripts/` — `build-rust-android.sh` and `build-all.sh`.
- `PRODUCT.md`, `DESIGN.md` — Product truth and Obsidian/AMOLED design system tokens.

## Wire Protocol & Security (`crates/cev-proto`)

- **Envelope (`0xC2`, `HEADER_LEN = 14`, `TAG_LEN = 16`):**
  - `[magic_ver: u8 = 0xC2 | flags: u8 | session_id: u32 LE | seq: u64 LE | ciphertext | Poly1305 tag(16)]`
  - `session_id` is normalized via `(raw & !1) | 2` (always even, non-zero).
  - 96-bit ChaCha20-Poly1305 nonce: `[sid_dir: u32 LE | seq: u64 LE]` where `sid_dir = session_id & !1` (Client→Server) or `session_id | 1` (Server→Client), guaranteeing disjoint nonces across directions and sessions.
  - 14-byte header is authenticated as AAD; `ReplayWindow` (64-bit sliding bitmap for UDP, strict monotonic for TCP) is checked before decrypt and updated **only** after AEAD tag verification succeeds.
- **Pairing (`0xCE` over TCP on port `49152`):**
  - `PairInit (0x01)` → `PairChallenge (0x02)` → `PairConfirm (0x03)` → `PairGrant (0x04)` (or `PairError 0xFF`).
  - Ephemeral X25519 + HKDF-SHA256 (`"cev-pair-v1"`) bound to a 6-digit PIN (5 attempts max, 180–300s TTL) encrypts the persistent 32-byte PSK (`~/.config/cev/key`).
  - Also supports `cev://<host>:<port>?k=<64-hex-psk>&n=<name>` URI / terminal QR import.
- **Frame Types (`wire.rs`):**
  - `0x01 MouseMove { dx_q4: i16, dy_q4: i16 }` (Q12.4 sub-pixel fixed point)
  - `0x02 MouseButton { button, pressed }` (`Left/Right/Middle/Side/Extra`)
  - `0x03 MouseScroll { dx_hi: i16, dy_hi: i16 }` (120 units = 1 wheel detent)
  - `0x04 KeyEvent { code: u16, state: u8 }` (Linux evdev keycode; `0=up, 1=down, 2=repeat`)
  - `0x05 KeyCombo { mods: u8, count: u8, codes: [u16; 4] }`
  - `0x06 TextInput { text }` (UTF-8)
  - `0x07 NiriAction { action: NiriActionId, arg_i32, arg_str }`
  - `0x08 MacroTrigger { name }`
  - `0x09 Ping { client_ts_us }` / `0x0A Pong { client_ts_us, caps }`
  - `0x0B Hello { proto_ver, client_name }` / `0x0C Welcome { server_name, niri_available, caps }`
  - `0x0D MediaControl { cmd: MediaCmd, value: u8 }`
  - `0x10 StateSync { json }` (Niri workspaces, focused window, overview state, configured macros)
  - `0x11 ReleaseAll`
  - `0x12 MediaSync { json }` (PipeWire volume/mute/mic-mute + MPRIS player/status/title/artist)
  - `0x13 CenterCursor`
  - `0x14 PullText` (Client→Server request to pull focused GUI text box via `Ctrl+A` → `Ctrl+C` → `wl-paste`)
  - `0x15 TextSync { json }` (Server→Client desync notification or pulled text payload)
  - `0x16 MoveCursor { delta: i32 }` (Client→Server step text cursor via `KEY_LEFT`/`KEY_RIGHT`)
  - `0x17 ClientState { active: bool }` (Client→Server foreground/active hint; suppresses background telemetry pushes)
  - `0x18 PinchZoom { delta_hi: i16, phase: u8 }` (Client→Server 2-finger pinch zoom; `phase`: `0=step`, `1=start`, `2=end`)

## Transport & Data Flow

- **Dual-Channel Transport (Port `49152` UDP+TCP, Discovery `49153` UDP):**
  - **Wi-Fi LAN:** Synchronous TCP `Hello` → `Welcome` registers `session_id` in `cevd`'s `udp_sessions` map; motion/scroll/ping/center-cursor use non-blocking UDP (`IP_TOS = 0x10`); clicks/keys/combos/text/Niri/media/state-sync/text-sync/pull/move-cursor/client-state/pinch-zoom use `TCP_NODELAY`.
  - **USB (`adb reverse tcp:49152 tcp:49152`):** `tcp_only = true` routes all frames over `TCP_NODELAY` with batch draining in `cev-cli-tcp-tx`.
  - **Automatic UDP Fallback:** `nativePing()` tracks `udp_unanswered_since_ms`; if a UDP probe goes unanswered for `> 3s`, `use_udp_motion` switches to `false` (`TCP (UDP fallback)`) and keeps probing UDP to auto-recover (pausing pings completely when backgrounded so background sleep never triggers false fallback).
- **Lock-Free Motion Coalescing & Zero-Wakeup Threads (`cev-core`):**
  - `nativeSendMouseDelta` and `nativeSendScroll` atomically `fetch_add` into `pending_dx_q4/dy_q4/sx_hi/sy_hi` and `unpark()` `cev-cli-motion` (`0ms` first-sample wake, `6ms` / ~166Hz steady-state coalescing, zero UI-thread socket calls).
  - `cev-cli-tcp-tx` uses blocking `tcp_rx.recv()` + `TcpOut::Shutdown`; `cev-cli-udp-rx` uses `eventfd` + `poll(..., -1)`; `cev-cli-tcp-rx` uses `TCP_USER_TIMEOUT = 15000` + `SO_KEEPALIVE` + `shutdown(Shutdown::Both)` (0 idle wakeups/sec).
  - `EVENT_CHANNEL` is persistent across sessions so `nativePollEvent` never blocks `nativeConnect`.
  - `PENDING_ACTIONS` (`PendingQueue`, max 64 items, `5s` discrete TTL / `2s` motion TTL, coalescing motion/scroll/volume/cursor/pinch steps) queues user actions while idle-disconnected and flushes atomically inside `connect_internal` before installing `SESSION`.

## Desktop Subsystems (`crates/cevd`)

- **`uinput_dev.rs`:** Creates 3 virtual devices via `/dev/uinput`:
  1. `CeV Virtual Mouse` (`REL_X/Y`, `REL_WHEEL/HWHEEL`, `REL_WHEEL_HI_RES/HWHEEL_HI_RES`, `BTN_LEFT/RIGHT/MIDDLE/SIDE/EXTRA`) with sub-pixel Q12.4 and 120-unit scroll remainders.
  2. `CeV Virtual AbsPointer` (`ABS_X/Y` `0..65535`, `BTN_LEFT`) for `warp_abs` cursor centering (emits `(x-1, y-1)` then `(x, y)` to bypass kernel duplicate suppression).
  3. `CeV Virtual Keyboard` (keycodes `1..=248`), ASCII fast-path + `wtype` / `Ctrl+Shift+U` Unicode fallback, `move_cursor_chars(delta)` (`KEY_LEFT`/`KEY_RIGHT` with 400µs spacing), `pinch_zoom(delta_hi, phase)` (holds `KEY_LEFTCTRL` across `Start`/`Step`/`End` with `2ms` settle guard and emits `REL_WHEEL_HI_RES` + `REL_WHEEL` detents without `natural_scroll` inversion), and `pressed_keys`/`pressed_btns`/`zoom_ctrl_held` tracking for `release_all()` on disconnect.
  - Hot-path events use `emit_batch_one_syscall` (`libc::write` combining events + `SYN_REPORT` in 1 syscall).
- **`compositor.rs` + `niri_ipc.rs` + `hypr_ipc.rs`:** Unified `CompositorClient` (`CompositorKind::Niri | Hyprland | None`) and `spawn_compositor_watcher` pushing `NiriSnapshot` (`compositor`, `capabilities`, `workspaces`, `focused_window`, `macros`):
  - **Niri (`niri_ipc.rs`):** Persistent `niri_ipc::socket::Socket` (`$NIRI_SOCKET` or connectable `$XDG_RUNTIME_DIR/niri.*.sock`) + `EventStream` watcher; handles `OutputTransform` (`Request::Output`) and `focused_output_center_norm()`.
  - **Hyprland (`hypr_ipc.rs`):** Pure Unix `.socket.sock` (JSON queries + dispatch/eval) and `.socket2.sock` event stream (`workspace>>`, `activewindowv2>>`, `focusedmon>>`, `activespecial>>`, `urgent>>`, etc.) with zero subprocess polling; auto-detects Hyprland 0.56+/0.57+ Lua mode (`eval return 1` -> `dispatch hl.dsp.*` / `eval hl.monitor(...)`) vs legacy `.conf` mode (`dispatch ...` / `keyword monitor ...`); computes `focused_output_center_norm()` accounting for `scale` and `transform % 2 == 1`; maps `activewindow.class` + hex `address` for terminal `PULL` safety and per-window buffers; detects `ryoku:overview` / `hyprexpo` / `special:scratch` for overview and `ryoku-cmd-ryoshot` / `hyprshot` / `grimblast` / `grim` for screenshots.
  - **Generic fallback:** `SpawnSh` falls back to detached `sh -c` when no compositor IPC is active.
- **`media.rs`:** Event-driven `pactl subscribe` + `playerctl --follow` + `Condvar` watcher (`wpctl` + `playerctl`), gated on `has_active_clients` so inactive/backgrounded clients trigger zero polling or broadcasts.
- **`input_watch.rs`:**
  - `spawn_physical_input_watcher`: polls physical `/dev/input/event*` devices (filtering out `CeV Virtual *` / `0x1d6b:0xce01..0xce03` and bare modifier keys) via `libc::poll` and emits debounced (150ms) `TextSync` `desktop_input` desync events only when `has_active_clients` is true.
  - `spawn_wayland_im_watcher`: binds `zwp_input_method_manager_v2` on `$WAYLAND_DISPLAY` (exiting cleanly if `unavailable`) and emits debounced `box_switch` desync events on `deactivate` → `activate` transitions (ignoring `done`-only keystroke spam from terminals like `foot`) only when `has_active_clients` is true.
- **`server.rs` (`PullText`):** Checks focused Niri `app_id` via `is_terminal_app_id` (refusing terminals cleanly without sending `Ctrl+C`); for GUI apps, saves clipboard via `wl-paste --no-newline`, clears via `wl-copy --clear`, sends `Ctrl+A` → `Ctrl+C`, polls `wl-paste --no-newline` up to 150ms, collapses selection with `KEY_RIGHT`, restores previous clipboard via `wl-copy` (`Stdio::null()`), and replies with `TextSync`.
