# CeV remote display implementation (2026-12-13)

## Built capability
- New PIN pairing issues unique 256-bit credentials stored in mode-0600 devices.json. Existing shared-key clients retain input but do not gain screen access; re-pair for unique identity.
- Updated Android/native client negotiates a fresh connection key using both client and server nonces before encrypted Hello/Welcome; server supports old shared-key input clients.
- Host `cevd devices list|grant|deny|revoke [ID]` edits explicit remote-desktop grants. Display control requires authenticated unique device identity, explicit grant and successful local `tailscale whois --json` peer lookup.
- Android Screen tab selects remote or explicitly configured existing desktop, polls encrypted bounded PNG chunks, displays capture, types remote text/keys and maps image taps to an isolated Wayland virtual pointer. This is low-frame-rate screenshot transport, NOT a high-performance H.264 implementation.
- Remote starts headless Weston + nested Niri + foot without importing global compositor environment. Repeated start attaches the same managed process; disconnect does not end it. Explicit end removes owned compositor processes. Host daemon restart ends the session; persistent recovery across daemon restarts is not implemented.
- Service templates now target default.target instead of graphical-session.target. Actual installed service was not modified/restarted. Linger was already enabled on host.

## Build and evidence
`cargo test --workspace --quiet`: 23 pass, 2 optional live tests skipped. Explicit `cargo test -p cevd -- --ignored --nocapture`: both live tests pass (isolated capture/keyboard/pointer/reattach/end; encrypted TCP over the host's actual Tailscale address including whois, start/frame/end). This is not a separate Android-device test.
Android release assemble, ARM64 JNI build, daemon release build succeeded. APK signature v2, package com.fev.cev and ARM64 JNI packaging verified. No APK installed, no services restarted, no push.
Strict clippy blocked by pre-existing needless_range_loop in cev-proto/src/wire.rs at 172 and 404; broader baseline formatting diffs existed before implementation.

## Activation (user performs)
Review code and artifacts first. Use the matching new daemon and APK; old daemon cannot negotiate the new native client protocol. Update installed binary atomically, then regenerate/re-enable the user service using the existing installer only when user authorizes service changes. Do not silently replace a running binary.
Open a host PIN pairing window using the daemon's pairing command, re-pair Android, obtain device ID through `cevd devices list`, then explicitly `cevd devices grant <id>`. Credential values must never be printed; list prints IDs and grants only. Do not enable arbitrary auto-grants. Ensure existing CeV TCP port 49152 is reachable over Tailscale under firewall/ACL policy; this work does not alter firewall rules.
Existing physical desktop capture requires correct WAYLAND_DISPLAY in daemon's process environment; refuses blind selection. Restarting a process to import environment is user-executed only. Remote mode needs weston, niri, foot, grim, wtype and the local tailscale CLI. Wayland client dependencies are MIT.

## Explicit incomplete acceptance criteria / genuine live blockers
- The physical phone is offline and no logged-in physical graphical session exists at last observation. Phone playback/input and actual existing desktop cannot be validated here. Build success is not live validation.
- qylock/hibernate live lifecycle cannot be validated without that session/user power actions. Existing capture refuses a detected qylock marker rather than bypassing it; this means remote unlock is NOT delivered. No claim of secure unlock/hibernate acceptance.
- High-performance codec transport, detailed display selection, comprehensive input (scroll/drag/right-click), fine-grained multi-session ownership, clean post-resume event invalidation and session persistence across daemon restart remain outstanding. The current implementation is an experimental authenticated viewer/control slice, not completion of the full approved plan.
- Do not claim broad compatibility with all Wayland compositors. Tested isolated nested Niri only; lock capture is compositor policy-dependent.
