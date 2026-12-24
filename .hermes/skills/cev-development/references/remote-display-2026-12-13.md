# Remote-display handoff — 2026-12-13

## User goal and decisions
CeV should let a previously paired, explicitly authorized Android device use the home box over Tailscale. Android chooses either (1) create/reconnect an on-demand virtual desktop, persistent on disconnection until explicitly ended, or (2) attach to a real existing desktop session. The host CeV daemon runs under the target user and owns lifecycle; separate SSH login/PAM prompt on Android is not required. Per-device grant/revocation is required. Do not bypass the real session lock; the user enters their own password. Hibernate support means reconnect after the user has resumed the machine; wake is out of scope. Do not start virtual sessions or target virtual output without an explicit request. No `sudo`, service restarts, `adb install`, or git push by agents; user executes elevated operations. Preserve existing user work.

## Plan and verified facts
Approved plan: `/home/fev/GitRepos/CeV/.hermes/plans/2026-12-13_120000-remote-display.md`, committed in `e5b22bf` (`checkpoint: save remote display plan`). It supersedes old assertions in this skill about current HEAD and scope; reread actual state before editing.
- The existing pairing handshake grants a single shared PSK to every paired phone; it cannot identify/revoke a single phone. Do not authorize desktop based on shared PSK or client-supplied identifier. Real credential migration and authenticated per-device identity are not implemented.
- An isolated nested Niri inside headless Weston produced a genuine 1280x800 `grim` PNG on the home box, without SDDM. This was not an OS authentication, Android stream, lock capture, session persistence, or end-to-end proof. Direct Niri over SSH failed TTY/logind setup; nested route avoids that particular backend error. Standalone headless Weston `weston-screenshooter` returned unauthorized despite exit status 0.
- Ryoku qylock is an in-session Wayland lock; SDDM is the separate login greeter. Actual qylock capture, input, hibernate/resume and transition were not tested. Fail closed; never kill or bypass the lock.
- Last observed home box had no connected DRM connectors, no logged-in graphical `fev` session, and Weston greeter repeatedly exited; a reboot did not fix connector status. Do not assume this remains true.
- `fev` user linger enabled. Current `cevd.service` is tied to graphical-session.target, hence inactive at greeter; Fermas gateway is separate and stays running. Do not restart unrelated services.
- Most recent `cargo test --workspace --quiet` observed 20 passing tests (1 + 6 + 13); workspace `cargo fmt --all -- --check` had existing diffs. Tests do not imply the feature works.

## Actual implementation checkpoint
Remote desktop is NOT implemented. At last inspection these uncommitted experimental files existed:
- `crates/cev-proto/src/device_policy.rs`: in-memory default-deny device policy; not wired to authentication.
- `crates/cev-proto/src/crypto.rs`: domain-separated `device_key_id` helper; no paired-device key enrollment or proof protocol.
- `crates/cevd/src/device_store.rs`: experimental persistent permission registry, unused by server; not network authentication.
- `crates/cevd/src/session_manager.rs`: experimental subprocess lifecycle helper, unused by network; killing its direct child is not proven to clean up a compositor process tree.
- `crates/cev-proto/src/lib.rs` and `crates/cevd/src/main.rs` expose/reference these modules. No secure video transport, viewer UI, phone authorization, end-to-end session or APK from this work exists.
The above are partial scaffolding, not secure/deployable. In particular: identity must be cryptographically authenticated; do not treat a registry entry, client-provided ID, legacy shared PSK, or a unit-test pass as security. The session manager's lifecycle and permission persistence need architectural review before use.

## Critical working-tree and execution behavior
There were 15 pre-existing modified Android/skill files before remote-display work, including `MainActivity.kt`, `ConnectSheet.kt`, `TrackpadScreen.kt`, and project-local skill references. Do not overwrite, reset, stage or commit unrelated user changes. Prowl was not on PATH during previous remote inspection. Obtain exact live status before modifying.
The user explicitly requires one continuous autonomous run: do not stop after each small subtask, stub, or test to issue a final progress report. In this harness a final response ends the task even if framed as progress. Continue implementation and available build/test until all tasks are complete or a real external blocker requires the user. Offline phone or missing real desktop prevents corresponding live verification, not implementation. They prohibit subagents unless explicitly requested.

## Locations and access
Home root `/home/fev/GitRepos/CeV`; execution from Oracle VM SSH `fev@archfev` with the dedicated VM identity path `/home/ubuntu/.ssh/id_ed25519_archfev_new` (path only, never disclose key material). An earlier attempt incorrectly used default username ubuntu and old identity. Current state may change; re-verify.

## Security / unresolved architecture
Design an authenticated per-device enrollment and revocation migration compatible with existing clients, authenticated tailnet-only control and encrypted screen transport, explicit session creation/attachment/end, accurate output-to-input mapping, persistence and resume handling, and Android viewer. Review source and dependency licenses; Orbiscreen was used for architectural inspiration only, not GPL code copying. Test lock capture separately; unavailable phone/desktop blocks only live proof. Do not claim complete until actual host/client implementation and evidence exist.
