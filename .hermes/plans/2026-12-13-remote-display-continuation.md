# CeV continuation checkpoint — 2026-12-13

Implemented in working tree, not installed: unique pairing credentials, explicit device grant/deny/revoke, fresh connection keys, authenticated encrypted display requests, Tailscale whois peer check, nested Weston/Niri/foot lifecycle, PNG viewer and remote text/tap/scroll/right-click. Existing-desktop capture now discovers only logind Wayland user sessions with matching UID, Remote=no, and process session environment. It refuses ambiguity and does not silently select nested output. qylock markers cause capture refusal; remote unlock is NOT delivered.

Added on-demand BOOTTIME/MONOTONIC resume-epoch detection. Old TCP/UDP requests and outgoing broadcasts are invalidated when a suspend gap is detected; Android drops offline display actions rather than replaying them. This is implemented but actual hibernation has not been exercised. Registry writes use advisory locking to avoid enrollment/CLI overwrite, private file checks, atomic replacement and fsync; no credentials in Debug/list output. Server serializes encryption/enqueue to preserve TCP replay ordering.

Latest evidence: cargo test --workspace: 24 passed, 2 optional integration tests skipped; explicit ignored run: both pass (real nested capture/keyboard/pointer/reattach/end, authenticated encrypted roundtrip on host Tailscale address). Those sockets are on the same host, not proof of phone-to-host reachability. Host release and Android ARM64 release build succeed; APK signature verifies. git diff --check passes. Strict clippy has baseline warnings. Pre-existing Android modifications preserved, no service restart, no APK installation, no push.

Artifacts:
/home/fev/GitRepos/CeV/target/release/cevd
SHA256 d3ea2a28898cdcc174843ee23ab2b7147c2156b2104b8ac853599f85bb7ce000
/home/fev/GitRepos/CeV/android/app/build/outputs/apk/release/app-release.apk
SHA256 777a6730a7cb86774d86d7500faf1c113f7098f2bf3adca4ba41edc25268e77a

Remaining full-plan acceptance: real existing-desktop and qylock capture/unlock require a logged-in session; only SDDM exists at last read, physical phone offline. Real hibernate test requires user power operation. These block live proof, not coding; no claim of remote unlock. Snapshot stream is ~1 fps PNG, not high-performance codec stream. Fine-grained session ownership, drag controls, compositor-specific lock support, remote-session restart recovery are not complete. Do not mark full plan completed or recommend deployment as finished production access.
