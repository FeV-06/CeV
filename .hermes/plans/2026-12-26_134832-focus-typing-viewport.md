# Screen focus and typing viewport implementation plan

**Goal:** Avoid background-tap false activation; automatically frame typing conservatively and restore the exact prior view on keyboard close, confirmed focus loss, or confirmed post-Enter clear.

**Scope and constraints:** Existing and Remote landscape Screen overlay; keep portrait behaviour. The host signal is seat-level, not hit testing. No guessed field bounds, no logged or transmitted field contents. Do not reset dirty work, restart services, install APK on the unauthorized wireless device, or push. A GTK experiment verified surrounding-text changes for one client but a consumed key can hide clear events; other apps may not support them. Default on confirmed clear: restore the view but keep the keyboard open (user did not request it closed).

## 1. Host focus and surrounding-text state
- Inspect `crates/cevd/src/input_watch.rs` and `server.rs` watcher wiring and live protocol semantics. Parse `zwp_input_method_v2` activate/deactivate, surrounding_text, content_type, done as a coherent committed batch. A new activation resets known content state; absent updates are unknown, not empty. Emit only empty/nonempty metadata, no text, and never log it. Do not infer field clear merely because the initial state is empty. Protect privacy for sensitive fields, malformed frames, watcher disconnect/target changes.
- In `crates/cevd/src/server.rs`, broadcast a minimal display text-content event only as necessary; confirm ownership/security scope and existing ordering. Ensure no duplicate/noisy events needed per keystroke and invalidate stale metadata on deactivation.
- Unit-test protocol batching, empty/nonempty transitions, unknown state, malformed strings, deactivate and new focus. Exercise actual isolated nested Wayland GTK test using preexisting scratch probe, where possible.

## 2. Android input / focus policy
- In `DisplayScreen.kt`, remove the optimistic reopen on arbitrary taps. Track recent candidate tap with monotonic time and correlate with a later actual activation; do not treat that as proof of a field hit. Opening manually while focus remains active is permitted, but do not guess an anchor.
- In `StickyModBar.kt` / `TrackpadScreen.kt`, route an Enter notification from all actual live IME entry paths to the Screen viewer without changing normal Trackpad behaviour. Only an unmodified Enter arms post-submit clear; unrelated text edits, new focus, disconnect and timeout disarm it. A confirmed nonempty→empty host update within this interval after Enter restores the viewport; unknown state never counts. Multiline Enter must not unzoom unless confirmed clear. Preserve keyboard on clear.
- In `DisplayFrames.receive`, parse the new privacy-preserving host state, maintain an event serial so repeated updates and ordering are testable; reset on disconnect and focus changes.

## 3. Viewport behaviour
- Save `(scale, panX, panY)` once when beginning a typing viewport; restore exactly that snapshot on exit, including after manual pan/zoom during typing; do not overwrite snapshot on re-anchoring. Avoid restoring on unrelated view changes after a session ends.
- Use actual IME inset and viewport dimensions; clamp scale to a conservative bound derived from available visible height; position recent candidate tap inside visible area, accounting for overlay/insets, clamping to frame. Never default to an arbitrary center for focus without candidate tap. Manual actions cancel in-progress automatic animation, preserve snapshot, and subsequent recomposition must not fight the gesture. Account for rapid focus switches, resize/inset updates, mode/session change and keyboard dismissal. Preserve VIEW/INTERACT semantics.
- Extract minimal pure geometry/state helpers as appropriate, with JUnit cases for valid/recent vs stale taps, no tap, manual zoom snapshot, two focus transitions, new activation resets known text, clear/no clear/multiline, disconnect, very large IME, edge clamping and viewport changes.

## Verification and remaining acceptance (2026-12-26)
- Android `testDebugUnitTest`, `assembleRelease`, and `:app:lintVitalRelease` passed; Rust workspace 36 passed / 6 ignored; sensitive and malformed parser focused test passed. `git diff --check` passed. Built `dist/cevd` and `dist/CeV-0.3.0.apk`; daemon not restarted and wireless device not installed.
- The parser/geometry tests are not end-to-end tests. Actual phone + physical desktop focus/clear, compositor shortcuts, IME animation/gestures, browser URL navigation, and app-specific empty reporting remain unverified. Existing field and caret geometry are not reported, so the tap remains an approximation. Host events are sent only to the authorized display owner; no raw surrounding text is sent.
- Clear keeps keyboard open; apps suppressing updates do not trigger clear-based restoration. Secure field content state is suppressed. Product testing must verify behavior with real browser fields and phone.

## 4. Verify and deliver
- Run `cargo test --workspace --quiet`; focused host parser tests; isolated GTK event probe (no private content output); `cd android && ./gradlew testDebugUnitTest assembleRelease :app:lintVitalRelease --no-daemon`; `git diff --check`. Fix failures.
- Copy verified newer release APK to `dist/CeV-0.3.0.apk`; build release host and Android native libraries if Rust changes via `scripts/build-all.sh` (does not restart daemon). Compare mtimes and checksums. No install unless USB device 38441a54 is connected and authorization is applicable; do not disrupt phone or daemon otherwise. Report exact on-device / host limitations.
- Update `.hermes/plans/2026-12-26_134832-focus-typing-viewport.md` with results and current handoff where useful. Do not report untested end-to-end behaviour as passed.
