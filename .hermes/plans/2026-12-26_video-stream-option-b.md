# Option B — 60/120 fps hardware video stream for the existing screen — 2026-12-26

## Goal
Physical existing screen (niri + Hyprland Wayland; X11 later) -> Android at 60-120 fps over LAN (primary, 1 GbE, no Tailscale) and Tailscale/Cloudflare (secondary), inside the existing CeV encrypted per-device session, with graceful fallback to the current JPEG path.

## Verified baseline (2026-12-26)
- Display: Acer SA272U HDMI-A-1, 2560x1440@144 Hz (120/100/60 available), single output.
- niri 26.04 live: wlr-screencopy v3 works; shm XRGB8888 2560x1440 copy ~8-19 ms; dmabuf XR24 advertised but zero-copy unproven (not needed).
- Hyprland 0.57.2 not running; binary advertises wlr-screencopy + ext-image-copy-capture; live test TBD.
- NVENC (RTX 3060 Ti, 615.71.09): h264_nvenc / hevc_nvenc OK, av1_nvenc fails. 1440p120 synthetic: H.264 287 fps, HEVC ~405 fps.
- wf-recorder + NVENC on the real screen: 120.0 fps (711/5.93 s), 144.0 fps (854/5.93 s), ~70% one core, ~1.2 GB RSS.
- ffmpeg rawvideo bgr0 -> h264_nvenc + `-bsf:v h264_metadata=aud=insert` -> Annex-B with 1 AUD per AU (verified 60/60).
- LAN: eno1 192.168.1.120/24, 1000 Mbps full duplex; firewalld public allows 49152/tcp + udp.
- Phone: Poco X7 Pro, 1220x2712 120 Hz AMOLED, Dimensity 8400 Ultra, Wi-Fi 6; offline on Tailscale, no USB adb -> on-device MediaCodec unverified. Baseline H.264 (universal hardware decode).

## Architecture
### Wire protocol (`cev-proto/src/wire.rs`)
- New `Frame::VideoChunk` type `0x19`: `seq: u32`, `flags: u8` (bit0 keyframe), `codec: u8` (0 = H.264 Annex-B), `chunk_index: u16`, `chunk_count: u16`, `len: u16`, `payload` (max 60000 bytes). Total <= 60013 < u16::MAX.

### Host (`crates/cevd/src/video_stream.rs`)
- `Streamer`: owns capture thread, encoder thread, sender thread; `stop()` flag + join on drop.
- Capture: persistent Wayland connection (`WAYLAND_DISPLAY`/`XDG_RUNTIME_DIR` of the target view), bind `zwlr_screencopy_manager_v1` v3 + `wl_shm` + first `wl_output`; double-buffered shm XRGB8888 buffers; continuous capture (request next immediately after `ready`), overlay_cursor=1; cap fps by time-skip if output refresh > target.
- Encoder: `ffmpeg` subprocess reading raw `bgr0` on stdin, NVENC H.264 low-latency: `-c:v h264_nvenc -preset p1 -tune ll -rc cbr -b:v <kbps> -maxrate <kbps> -bufsize <kbps/2> -g <fps/2> -bf 0 -zerolatency 1 -bsf:v h264_metadata=aud=insert -f h264 -flush_packets 1`. Writer thread writes raw frames (drop latest when encoder input queue full); reader thread splits stdout on AUD (NAL type 9) into access units, marks keyframe if AU contains NAL 5/7, emits via bounded channel (8).
- Sender: packages each AU into chunks, sends `Frame::VideoChunk` to the owner's TCP tx (AEAD, existing ordering); drops non-keyframes and enters drop-until-keyframe when the owner's TCP backlog exceeds a threshold.
- Control: `cev.display.stream:existing|remote` (owner-authorized, claims existing), `cev.display.stream:stop`; stopped on pause/end/disconnect/inactive/revocation. Status TextSync: `{"kind":"display_stream","active":true,"codec":"h264","width":W,"height":H,"fps":N}` or `{"kind":"display_stream","error":"..."}`.
- Backpressure counter: `TcpClientEntry.queued_bytes: Arc<AtomicUsize>` incremented for video chunks, decremented by the TCP writer after write.
- Scope: Wayland (niri/Hyprland) existing + nested remote niri; X11 keeps JPEG fallback (GetImage -> same encoder later).

### Android Rust core (`crates/cev-core/src/lib.rs`)
- Handle `Frame::VideoChunk`: reassemble by seq into a complete AU; push to bounded global video channel (sync_channel 4; drop newest if full).
- JNI `Java_com_fev_cev_nativecore_NativeCore_nativePollVideo(timeoutMs)`: returns `ByteArray?` = `[seq u32][flags u8][codec u8][len u32][AU bytes]` or null on timeout.
- Clear video channel on disconnect.

### Android (`android/app/src/main/java/com/fev/cev/`)
- `NativeCore.kt`: `external fun nativePollVideo(timeoutMs: Int): ByteArray?`.
- `ui/screens/VideoStream.kt`: `object VideoStream` state (`active`, `width`, `height`, `fps`, `status`) + player thread: poll `nativePollVideo(500)`, parse SPS/PPS from first keyframe, configure `MediaCodec` `video/avc` with `Surface` from `TextureView` (csd-0/csd-1), low-latency flags on API 30+, feed AUs, drop until keyframe, drain to surface; release on stop.
- `DisplayScreen.kt`: `LiveFrame` renders `AndroidView(TextureView)` when `VideoStream.active` (same graphicsLayer transform + pointer input), else existing Bitmap Image. On mode start request `cev.display.stream:<mode>`; status `display_stream` received in `DisplayFrames.receive`; on stream error or no status within timeout, fall back to JPEG polling; stop stream on pause/leave/end. Stop JPEG poll while stream active.
- `MainActivity.kt`: route `display_stream` TextSync to `DisplayFrames.receive` (all text_sync already goes to DisplayFrames.receive).

## Verification
- `cargo test --workspace --quiet` (new proto roundtrip + chunk reassembly tests).
- Live host test (ignored test or CLI): start existing Wayland stream, collect frames for 3 s on the host TCP loopback, assert >= 100 fps and keyframes present; ffmpeg-decode captured Annex-B to prove valid H.264.
- `./scripts/build-all.sh` (cevd release + libcev_core.so + release APK) and `:app:compileReleaseKotlin` / `lintVitalRelease`.
- Report: no adb install / service restart / git push without user direction.

## Verification results (2026-12-26 10:33 IST)
- `cargo test --workspace --quiet`: passed (2 + 6 + 27 passed, 6 ignored).
- Live host test `CEV_TEST_DISPLAY=wayland-1 cargo test -p cevd --release live_wayland_stream -- --ignored --nocapture`: `stream 2560x1440@120, 336 AUs (111.8 fps), 6 keyframes, 4399212 bytes, err=None`; captured Annex-B decodes with ffmpeg (`h264`, 2560x1440, exit 0).
- `./scripts/build-all.sh`: BUILD SUCCESSFUL; `dist/cevd` 2.8M, `dist/CeV-0.3.0.apk` 2.7M; APK `libcev_core.so` exports `nativePollVideo`; dex contains `nativePollVideo`, `cev-video`, `display_stream`.
- `./gradlew :app:lintVitalRelease`: BUILD SUCCESSFUL.
- Not verified: phone MediaCodec decode / end-to-end stream — no adb device attached; running `cevd` (PID 156011) is still the 10:18 binary, pre-stream. Requires user-run cevd restart + APK install.

## Constraints
- No adb install, sudo, service restart, or git push.
- Preserve existing dirty work; no unrelated edits.
- H.264 baseline; HEVC optional later. No audio.
