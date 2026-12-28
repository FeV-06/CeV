# Screen tab latency — priority lanes (2026-12-27)

## Problem
Touch events are `MacroTrigger` text frames (`cev.display.touch:d:slot:x:y`) on the same
encrypted TCP connection that carries screen frames, and every hop does expensive work per
event:

- **Host** (`crates/cevd/src/server.rs`): the TCP reader thread calls `handle_frame` inline;
  `cev.display.touch:` goes to `handle_display_request`, which locks `tcp_clients`, runs
  `device_store::Registry::load()` (**disk read + JSON parse + metadata checks per event**),
  locks `remote_display`, `authorize_owner`, then parses the string and writes uinput.
  The video pump also runs `Registry::load()` for every encoded frame.
- **Android** (`DisplayScreen.kt`, `MainActivity.kt`): the Compose pointer loop calls
  `curActivity()` → `activityTick++` on every finger move, recomposing the whole viewer
  (frame + chrome) and restarting the 2.5 s HUD effect; `sendTouch` does JNI string
  allocation + AEAD seal on the UI thread. The event poller (`MainActivity` LaunchedEffect on
  Main) parses JSON and hex-decodes/decodes JPEG frames (`display_frame`) on the UI thread.

## Decisions (user-approved 2026-12-27: Option B + Option A fixes)
1. Touch is its own small binary frame `Frame::Touch { phase, slot, x, y }` (0x1A, 6 bytes) —
   no JSON, no macro string, no `handle_display_request`.
2. Host authorization is cached (registry mtime + TTL) instead of a disk read per event/frame.
3. Touch down/up/cancel are ordered and reliable; moves are coalesced per slot (latest wins).
4. Android sends touch from a dedicated thread, outside Compose state; the UI thread only
   enqueues.
5. Frame decode/parse moves off the Android main thread.
6. Legacy `cev.display.touch:` macro path stays for compatibility.

## Implementation map
- `crates/cev-proto/src/wire.rs`: `Frame::Touch` encode/decode + roundtrip test.
- `crates/cev-core/src/lib.rs`: `OwnedFrame::Touch`; `ClientSession` touch queue
  (`Mutex<VecDeque<TouchEvent>>`, coalesce adjacent moves per slot, cap length) + dedicated
  `cev-cli-touch` sender thread (same park/unpark pattern as motion); never queued in
  `pending_actions`; JNI `nativeSendTouch(phase, slot, x, y)`.
- `crates/cevd/src/remote_display.rs`: `touch_raw(phase, slot, x, y)` (no string parsing);
  existing `touch(&str)` delegates to it.
- `crates/cevd/src/server.rs`: `SharedState::authorized_device(&id)` with a cached
  `Registry` (reload at most every ~500 ms or when mtime/len changes); `Frame::Touch` arm in
  `handle_frame` → owner check + `touch_raw`; use the cache in `handle_display_request`,
  stream start, and the video pump.
- `android/.../NativeCore.kt`: `external fun nativeSendTouch(phase, slot, x, y)`; `TouchSender`
  (HandlerThread + coalesced moves).
- `android/.../DisplayScreen.kt`: `sendTouch` → `TouchSender`; `LiveFrame` no longer bumps
  activity per move (down/up only).
- `android/.../MainActivity.kt`: run `DisplayFrames.receive` (and the JSON parse) on
  `Dispatchers.Default`.

## Verification (2026-12-27)
- `cargo test --workspace --quiet`: all suites pass (2 + 6 + 30 passed, 6 ignored).
- `./gradlew :app:compileReleaseKotlin -q`: clean.
- `./scripts/build-all.sh`: BUILD SUCCESSFUL 12:36 → `dist/cevd` 2.8M, `dist/CeV-0.3.0.apk` 2.7M;
  copied to `~/cev-apk/CeV-0.3.0.apk` (12:36, newer than all edited sources at 12:33–12:34).
- APK contains `lib/arm64-v8a/libcev_core.so` exporting
  `Java_com_fev_cev_nativecore_NativeCore_nativeSendTouch` (`nm -D`).
- **Pending:** user restarts `cevd.service` (running PID started 12:15, pre-change binary);
  phone install + on-device latency check when adb device is attached. Host `Frame::Touch`
  path exercised only by unit tests so far, not a live paired client.
