# CeV Battery Optimization (Option B: Full-Stack Adaptive Demand-Driven Pipeline) Implementation Plan

**Goal:** Eliminate CeV's 25.9% HyperOS battery drain across both background/idle and active foreground usage while preserving sub-frame trackpad/gyro responsiveness and adding 30s idle disconnect with automatic action replay on reconnect.

**Architecture:**
1. **Protocol (`cev-proto` + `cevd`):** Add `Frame::ClientState { active: bool }` (`0x17`) so `cevd` suppresses `StateSync`, `MediaSync`, and `input_watch` `TextSync` pushes (and pauses `media_watcher` polling) whenever no connected client is active, then pushes fresh state when `active` returns to `true`.
2. **Native Core (`cev-core`):** Replace idle polling loops (`tcp_rx.recv_timeout(250ms)`, `udp_rx` `poll(500ms)`, `tcp_reader` 15s timeout) with blocking/eventfd-woken I/O (`0` idle wakeups/sec), make `EVENT_CHANNEL` persistent so `nativePollEvent` never blocks `connect_internal`, route all motion/scroll through `cev-cli-motion` coalescing (`0ms` first-sample wake + `6ms` ~166Hz steady-state pacing), and add a race-free `PENDING_ACTIONS` queue (5s TTL, coalesced motion/scroll/volume) that replays queued user actions immediately after `Hello -> Welcome` on auto-reconnect.
3. **Android (`com.fev.cev`):** Release `WifiLock` on `onPause`/`onStop` and remove `WifiLock` from `CeVKeepAliveService`; enforce a 30s idle disconnect in both background (via `CeVKeepAliveService` grace timer) and foreground (clearing `FLAG_KEEP_SCREEN_ON`, dropping refresh rate, disarming gyro); wake and auto-reconnect immediately on any user interaction via `NativeCore.send*` wrappers; boost display refresh rate to max Hz only during active trackpad/gyro use; cache `displayRotation` via `DisplayListener` and sample gyro at 125Hz (`8000µs`); isolate Compose telemetry state into leaf composables and draw-phase cursor blink.

**Tech Stack:** Rust (`cev-proto`, `cev-core`, `cevd`), Kotlin + Jetpack Compose (`com.fev.cev`), Android `DisplayManager`, `SensorManager`, `WifiManager`, Linux `eventfd` / `TCP_USER_TIMEOUT`.

---

### Task 1: Extend `cev-proto` with `Frame::ClientState` (`0x17`)
- **Files:** `crates/cev-proto/src/wire.rs`
- **Changes:** Add `Frame::ClientState { active: bool }` (`0x17`, 2 bytes) with encode/decode and roundtrip unit test.
- **Verify:** `cargo test -p cev-proto`

### Task 2: Gate `cevd` broadcasts and watchers on active clients
- **Files:** `crates/cevd/src/server.rs`, `crates/cevd/src/media.rs`
- **Changes:**
  - Track `active: bool` per client in `SharedState::tcp_clients` and maintain `has_active_clients: Arc<AtomicBool>`.
  - Handle `Frame::ClientState { active }`: update client state, recompute `has_active_clients`, and on `false -> true` push latest `StateSync` and `MediaSync` to that client.
  - Skip inactive clients in `broadcast_frame` and pass `has_active_clients` to `spawn_media_watcher`, `spawn_physical_input_watcher`, and `spawn_wayland_im_watcher`.
  - Add unit test verifying `ClientState { active: false }` suppresses broadcasts and `ClientState { active: true }` resumes + replays state.
- **Verify:** `cargo test --workspace`

### Task 3: Upgrade `cev-core` for zero idle wakeups, 6ms coalescing, and `PENDING_ACTIONS` replay
- **Files:** `crates/cev-core/src/lib.rs`
- **Changes:**
  - Persistent `EVENT_CHANNEL` (`OnceLock`) + `nativeWakeEventPoller()`.
  - Zero-wakeup threads: blocking `tcp_rx.recv()` + `TcpOut::Shutdown`, `libc::eventfd` + `poll(..., -1)` in `cev-cli-udp-rx`, `TCP_USER_TIMEOUT` + `tcp.shutdown(Shutdown::Both)` in `cev-cli-tcp-rx`.
  - Route all `MouseMove`/`MouseScroll` through `cev-cli-motion` (`0ms` first-sample wake, `6ms` steady-state coalescing).
  - Add `PendingQueue` (`PENDING_ACTIONS`, 5s TTL, max 64 discrete frames + coalesced motion/scroll/volume, `AUTO_QUEUE_ENABLED`), flushed atomically inside `connect_internal` before installing `SESSION`.
  - Add JNI exports: `nativeSendClientState`, `nativeDisconnectIdle`, `nativeSetAutoQueue`, `nativeClearPendingActions`, `nativeWakeEventPoller`.
  - Add unit tests for `PendingQueue` coalescing, TTL expiry, and ordering.
- **Verify:** `cargo test --workspace` and `./scripts/build-rust-android.sh` + `nm -D` symbol check.

### Task 4: Update `NativeCore.kt`, `CeVModels.kt`, and `CeVKeepAliveService.kt`
- **Files:** `android/app/src/main/java/com/fev/cev/nativecore/NativeCore.kt`, `android/app/src/main/java/com/fev/cev/data/CeVModels.kt`, `android/app/src/main/java/com/fev/cev/service/CeVKeepAliveService.kt`
- **Changes:**
  - Add new JNI declarations, `onUserActivity` callback, `lastActivityElapsedMs`, and `send*` wrappers in `NativeCore.kt`.
  - Add `idleDisconnectSecs: Int = 30` and `adaptiveRefreshRate: Boolean = true` to `CeVSettings`.
  - Remove `WifiLock` from `CeVKeepAliveService`; add 30s background grace timer (`ACTION_ENTER_BACKGROUND_GRACE` / `ACTION_CANCEL_BACKGROUND_GRACE`) calling `nativeReleaseAll()` + `nativeDisconnectIdle()` + `stopSelf()`.
- **Verify:** Kotlin compilation check via `./gradlew compileReleaseKotlin`.

### Task 5: Optimize `MainActivity.kt` lifecycle, adaptive refresh rate, idle disconnect, and Compose isolation
- **Files:** `android/app/src/main/java/com/fev/cev/MainActivity.kt`
- **Changes:**
  - Release `WifiLock` in `onPause()`/`onStop()`, re-acquire in `onResume()` only when connected/connecting.
  - Adaptive refresh rate (`setHighRefreshRate`) boosted only during active `TrackpadScreen` touch/gyro and dropped to 60Hz after 1.5s idle or on other tabs / `ON_STOP`.
  - 30s foreground idle disconnect + smart `FLAG_KEEP_SCREEN_ON` (cleared on idle disconnect, restored on interaction).
  - Immediate wake-and-reconnect on `NativeCore.onUserActivity` (replaying `PENDING_ACTIONS` in `cev-core`), exponential reconnect backoff up to 30s.
  - Pause `nativePing()` when `!isForeground` (5s foreground cadence, 2s only during UDP recovery probe); pause `nativePollEvent` when `!isForeground && !isConnected`.
  - Send `ClientState(active)` on `ON_STOP`/`ON_START`; isolate `rttMs`, `niriSnapshot`, `mediaSnapshot`, `liveBuffers` into `@Stable` state holder / leaf composables.
- **Verify:** Kotlin compilation check via `./gradlew compileReleaseKotlin`.

### Task 6: Optimize `TrackpadScreen.kt`, `StickyModBar.kt`, `KeyboardScreen.kt`, `NiriDeckScreen.kt`, `MediaStrip.kt`, and `ConnectSheet.kt`
- **Files:** `android/app/src/main/java/com/fev/cev/ui/screens/TrackpadScreen.kt`, `android/app/src/main/java/com/fev/cev/ui/components/StickyModBar.kt`, `android/app/src/main/java/com/fev/cev/ui/screens/KeyboardScreen.kt`, `android/app/src/main/java/com/fev/cev/ui/screens/NiriDeckScreen.kt`, `android/app/src/main/java/com/fev/cev/ui/components/MediaStrip.kt`, `android/app/src/main/java/com/fev/cev/ui/screens/ConnectSheet.kt`
- **Changes:**
  - Route all action calls through `NativeCore.send*` and notify activity on `ACTION_DOWN` / UI interactions.
  - `TrackpadScreen`: gate gyro on `gyroActive && isForeground && isConnected`, disarm `gyroLocked` on idle disconnect, cache `displayRotation` via `DisplayManager.DisplayListener`, sample gyro at `8000µs` (125Hz), reset idle timer only on non-deadzone gyro motion, isolate `HzBadge` from `AndroidView.update`, throttle `invalidate()` to >= 1px reticle delta, report active touch/gyro for adaptive refresh rate.
  - `StickyModBar`: draw-phase cursor blink (`cursorVisible` read inside `drawWithContent`), pause blink when `!isForeground || liveText.desynced`.
  - `ConnectSheet`: add `30s Idle Disconnect` and `Adaptive Refresh Rate` toggles.
- **Verify:** Full `./scripts/build-all.sh`, `cargo test --workspace`, `nm -D`, `aapt dump badging`, and atomic install of `cevd` to `~/.local/bin/cevd`.
