# Screen tab input delay — mobile-aware stream + latency instrumentation (2026-12-27)

## Diagnosis (live evidence, 13:45–13:48 IST)
- Phone connected over Tailscale mobile IPv6 (Jio), relay `bom`; `tailscale ping` 86–163 ms, jittery.
- Host streams H.264 at 120 fps / 12 Mbps with a 1.5 MB TCP backlog limit (~1 s at 12 Mbps) and
  `drop_until_keyframe` (waits up to `gop = fps/2` = 0.5 s at 120 fps).
- Touch and video share one TCP socket; video saturates the phone's radio, so touch queues behind it.
- JPEG fallback polls every 100 ms on any failure (catastrophic on mobile).
- No timing instrumentation to split phone→host hop from host inject from render.

## Decisions (Option B + C timestamps, user-approved)
1. Adaptive stream profile chosen by the phone's active network: `high` (wifi/ethernet: 120 fps,
   12 Mbps), `balanced` (unknown: 60 fps, 5 Mbps), `low` (cellular/metered: 30 fps, 2.5 Mbps).
   Sent as `cev.display.stream:<mode>[:<profile>]`; reply carries `profile` + `bitrate`.
2. Latest-wins video: backlog limit scales with bitrate (~150 ms of video), shorter GOP
   (`fps/4`, ≤0.25 s recovery), and the pump drains the AU channel and resumes from the newest
   keyframe instead of sending stale frames.
3. Instrumentation: host measures touch receive→uinput inject (EMA µs) and exposes
   `cev.display.stats` (inject µs, queued bytes, stream active/bitrate/fps); phone polls it every
   1 s while a session is live and shows `inj X ms` next to fps/RTT in the HUD.
4. Phone stops hammering JPEG fallback on slow links: poll interval follows the profile
   (100 / 250 / 500 ms) and backs off to 1 s when the stream reported an error.

## Implementation map
- `crates/cevd/src/video_stream.rs`: `spawn_encoder` gop `(fps/4).max(1)`; `VideoStream.bitrate_kbps`.
- `crates/cevd/src/server.rs`:
  - `stream_profile(mode_arg)` → `(fps, bitrate_kbps, name)`; parse `mode[:profile]`.
  - `VideoStreamSession.bitrate_kbps`; pump backlog limit = `bitrate*1000/8*150/1000` bytes (min 64 KB);
    drain `try_recv` inside the lock and resume from the newest keyframe when frames are queued.
  - `SharedState.touch_inject_us: AtomicU64`; `handle_touch` times receive→inject and stores EMA.
  - `cev.display.stats` handler: JSON `{kind:"display_stats", inject_us, queued_bytes, active, fps, bitrate}`.
  - init `touch_inject_us` in all 5 `SharedState` constructors.
- `android/.../DisplayScreen.kt`:
  - `networkProfile(context)`: inspect `ConnectivityManager.allNetworks` capabilities (ignore VPN)
    → wifi/ethernet `high`, cellular `low`, else `balanced`.
  - stream request uses profile; `DisplayFrames.profile`/`bitrate` from reply.
  - JPEG fallback loop interval by profile + 1 s backoff on `streamError`.
  - `DisplayFrames.statsTick` polling (`cev.display.stats` every 1 s while live); `injectMs` shown
    in the left HUD island.

## Verification (2026-12-27 13:54)
- `cargo test --workspace --quiet`: passed (2 + 6 + 37; cevd 31 passed, 6 ignored; new
  `stream_profiles_scale_with_link`).
- `./gradlew :app:compileReleaseKotlin -q`: clean (after adding `LocalContext` import).
- `./scripts/build-all.sh`: BUILD SUCCESSFUL → `dist/cevd` 2,856,264 B, `dist/CeV-0.3.0.apk`
  2,800,692 B; copied to `~/cev-apk/CeV-0.3.0.apk` (13:55, newer than sources 13:52–13:53).
- https://cev.fev06.xyz/CeV-0.3.0.apk → HTTP 200, 2,800,692 bytes.
- **Pending:** running `cevd` (PID 205090, started 13:18) is the pre-change binary → user
  restarts it; no adb device, so phone install + on-device latency check remain unverified.
  `tailscale ping` to the phone at 13:45 was 86–163 ms over relay `bom` (mobile data).
