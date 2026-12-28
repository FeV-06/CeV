# Screen tab — Option C overlay HUD + text-field zoom — 2026-12-25

## Goal
Landscape Screen tab while a desktop session is live: full-bleed 16:9 desktop, no layout space reserved for controls. Option C (Tap ⇄ Track toggle) with the mouse hold deck removed; useful pills + sticky mods kept; text-field tap auto-zoom above the system keyboard; interact vs local-view toggle.

## User decisions (2026-12-25)
- **Option C** in landscape: TAP mode = clean desktop + direct tap; TRACK mode = whole screen is the trackpad (ocean grid over the desktop).
- **Remove hold deck** (LMB/RMB/MMB/BACK/FWD) in both modes — mouse actions live on the trackpad surface.
- **Keep** bezel pills as a translucent auto-dim tray: compositor (NIRI/HYPR), 1F SCR, COUCH/DESK, SCALE %, LENS, sensitivity tune; IME toggle + live text bar; sticky mods + quick keys (SUPER/CTRL/ALT/SHIFT…).
- **Couch / Lens / Scale = Existing view only** (they act on the host physical seat).
- **TAP mode gestures:** tap = left click; long-press = right click (bonus); pinch → remote zoom (Ctrl+= / Ctrl+-) when INTERACT; 2F drag → remote scroll when INTERACT.
- **VIEW toggle** (off = INTERACT / on = local view): when on, pinch/2F-drag modify the Android view only (local zoom/pan, 1×–4×), taps still click through the transform.
- **Text-field zoom (TAP mode):** daemon detects text-input focus (Wayland im_v2 activate/deactivate) → phone auto-zooms (2.0×, ~220 ms) to the last tap point (cursor lands there because absolute click warps the pointer), opens the live IME bar, frames the field in the area above the keyboard; unzooms when focus/IME closes. Manual pinch/pan (VIEW on) coexists.
- **X11 auto-zoom skipped for now**, marked future work.
- **Portrait**: stacked layout unchanged.

## Cursor-location answer (2026-12-25)
- Hyprland Existing: `hyprctl cursorpos` (used by Lens). X11: QueryPointer (skipped for now).
- Niri 26.04 (Existing + nested Remote): no cursor query API. But every absolute click warps the virtual pointer to the tap point, so the last tap point **is** the cursor location for tap-triggered focus — used as zoom anchor.

## Host (cevd) changes
- `cev.display.rclick:<x>,<y>` — warp + right button at point (Wayland virtual pointer 273, X11 button 3).
- `cev.display.zoom:<steps>` — Ctrl+= / Ctrl+- per step (wtype `-M ctrl -k equal|minus`; xdotool key ctrl+equal|minus), clamped ±6.
- `zwp_input_method_manager_v2` watcher: track active view's Wayland socket (Remote nested Niri socket / Existing Wayland socket; physical fallback), emit `{"kind":"text_focus","active":true|false}` TextSync broadcast only while a Wayland view session is active. Existing desync behavior kept.

## Android changes
- `DisplayFrames`: `textFocus` state + `text_focus` receive.
- `TrackpadScreen`: `overlay` mode (transparent full-screen touch canvas + floating ghost tray/mods/IME bar), `trackActive`, `chromeVisible`, `chromeAlpha`, `chromeTopInset`; `DisplaySink` becomes a class with `viewMode`/`onLocalZoom`/`onLocalPan` hooks and maps pinch → `cev.display.zoom`.
- `DisplayScreen` landscape: full-bleed frame with `graphicsLayer` scale/translate transform (1×–4×, clamped), auto-zoom on `text_focus` (anchor last tap, 2.0×, above IME), tap/long-press/2F gestures, top chips (mode, fps/rtt, TAP/TRACK, VIEW, 1:1, HUD, END, EXIT), auto-dim HUD (0.34 idle → 0.92 awake, 2.5 s), HUD hidden = tiny HUD chip only.
- `MainActivity`: pass `couch`, `compositorLabel`, `isHyprland` into DisplayScreen; attach CouchState on DISPLAY tab too.
- Portrait branch unchanged.

## Verification
- `cargo test --workspace --quiet` — passed (1 + 6 + 25, 5 ignored)
- `./scripts/build-all.sh` — passed; `dist/cevd` + `dist/CeV-0.3.0.apk` (2026-12-25 06:35)
- `./gradlew :app:compileReleaseKotlin` — passed
- Report: no adb install / service restart without user direction.

## Implementation notes (landed 2026-12-25)
- Host: `cev.display.rclick`, `cev.display.zoom`, `text_focus` TextSync (Wayland im_v2 watcher per active view socket).
- Android `DisplayScreen.kt`: `LiveFrame` (graphicsLayer zoom 1×–4× + TAP-mode tap / long-press / 2-finger pinch+pan detector, Compose inverse-transforms pointer coords so clicks stay exact under zoom); `DesktopViewer` landscape = full-bleed frame + `TrackpadScreen(overlay = true, trackActive = !tapMode)` chrome + top HUD chips (mode, fps/rtt, zoom chip, TAP, TRACK, INTERACT/VIEW, HIDE, END, EXIT), auto-dim 0.94 → 0.34 after 2.5 s, HUD hidden = tiny chip; auto-zoom 2.0× / 220 ms anchored at last tap, target y = 45% of area above IME, unzoom on focus/IME close; IME auto-opens once per focus session in TAP mode.
- Portrait: `FramePane` reuses `LiveFrame` at 1× (pinch still remote zoom), stacked Instrument unchanged.
- `MainActivity`: DISPLAY tab attaches `CouchState`; passes `couch`, `compositorLabel`, `isHyprland`.
- Not yet verified on device (no adb install performed).
- Future: X11 cursor query for auto-zoom anchor; host cursor-pos query for Niri if it ever exposes one.

## Follow-up round (2026-12-25, user device feedback)
- **Field-jump re-zoom:** `input_watch.rs` now calls `on_focus(true)` on every Wayland `activate` (a repeated activate without deactivate = focus jumped straight to another text field). Android `DisplayFrames.textFocusSerial` increments on each `text_focus active=true`; the auto-zoom effect is keyed on the serial so it re-anchors at the latest tap even when `textFocus` was already true.
- **IME close zooms out:** `imeOpen = imeVisible && WindowInsets.ime > 0`; `wantAutoZoom = landscape && textFocus && imeOpen`. Closing the live bar or dismissing the system keyboard unzooms; IME inset is sampled from a `SideEffect`-updated ref and the zoom waits for the IME animation to settle instead of restarting per inset frame.
- **Re-tap the same focused field zooms in:** when `textFocus && !autoZoomed && !imeOpen`, a TAP re-opens the live IME (or bumps `imeShowTick` → `SystemImeBridgeBar` `LaunchedEffect(autoFocus, showTick)` re-requests focus + shows keyboard). `optimisticIme` closes the IME again if the host reports focus lost (`text_focus active=false`).
- **TRACK mode removed** from the landscape Screen tab: `tapMode` state, TAP/TRACK chips, `TrackpadScreen.trackActive` overlay canvas + telemetry row all deleted. Screen tab is TAP-only (tap = LMB, long-press = RMB, 2F pinch = remote zoom, 2F drag = remote scroll; INTERACT/VIEW toggle unchanged).
- **LENS removed** from the landscape overlay tray (`CouchTrayPills(showLens = !overlay)`, overlay `LensPreview` deleted). Also hidden in overlay: the compositor NIRI/HYPR pill and `1F SCR` pill, both inert without a trackpad surface.
- **Build/install:** `cargo test --workspace --quiet` passed (1 + 6 + 25, 5 ignored); `:app:compileReleaseKotlin` clean; `./scripts/build-all.sh` → `dist/CeV-0.3.0.apk` + `dist/cevd` at 07:10; `adb -s 38441a54 install -r dist/CeV-0.3.0.apk` succeeded (0.3.0, 07:10:48). Running `cevd` (started 06:50) predates the 07:10 rebuild — restart still required for the host `input_watch` change.
- **Workspace number buttons (landscape full HUD, 2026-12-25 follow-up 2):** `DisplayScreen(workspaces = telemetry.niriSnapshot.workspaces)` renders numbered chips (`WorkspaceChip`, 34dp, focused = Amber, active = AmberSubtle, urgent = Offline border) inside the landscape top HUD row (scrollable left cluster). Existing view: click sends `NativeCore.sendNiriAction(FOCUS_WORKSPACE_INDEX / FOCUS_WORKSPACE_NAME)`. Remote view: host `cev.display.workspaces` (new; queries nested niri `Request::Workspaces`, owner-authorized, replies `{"kind":"display_workspaces",...}`) polled every 1200 ms while remote is live; click sends `cev.display.action:focus-workspace:<idx>` (host `action()` now accepts `name:arg`, `map_named_action` gained `focus-workspace` / `focus-workspace-name`).
- **Build/install (07:33):** `cargo test --workspace --quiet` passed (1 + 6 + 25, 5 ignored); `:app:compileReleaseKotlin` clean; `./scripts/build-all.sh` → `dist/CeV-0.3.0.apk` + `dist/cevd` 07:33; `adb -s 38441a54 install -r` Success (0.3.0, 07:33:42). Running `cevd` (started 07:29) predates the 07:33 rebuild → restart required for the workspace host commands.

## Live verification (2026-12-25 07:34–07:41, USB adb 38441a54, cevd restarted 07:34 on the new binary)
- **Blocked:** Existing mode could not be exercised — all host DRM outputs report `disconnected` (monitor off/unplugged), `niri msg outputs` empty, `grim` fails with `no wl_output`, so Existing capture stops immediately. Not a code fault.
- **Remote mode (nested niri on headless weston, socket `niri.wayland-2.<pid>.sock`) verified live:**
  - Landscape fullscreen HUD shows REMOTE badge, fps, workspace chips (1 focused, 2), zoom chip, INTERACT / HIDE / END / EXIT; no TAP/TRACK chips; tray has no LENS and no NIRI/1F SCR pills.
  - Workspace chips: tapping chip `2` switched the nested niri workspace 1 → 2 (`niri msg workspaces` on nested socket confirmed `* 2`); tapping chip `1` switched back; highlight followed focus.
  - Focus auto-zoom: foot's text-input activation produced `text_focus` → live IME opened + 2.0× zoom.
  - Field jump: with foot focused, tapping a `zenity --entry` window focused it and the zoom re-anchored to the new tap point (entry centred at ~45% above the keyboard); tapping back on foot re-anchored again.
  - IME close → zoom out: keyboard toggle hid bar+keyboard and unzoomed to 1× (2.0× chip gone).
  - Re-tap same focused field: tapping the frame re-opened the live IME + keyboard and zoomed 2.0× again.
- **Cleanup:** END ended the remote session (nested niri socket gone), EXIT left fullscreen, orientationMode restored to `P` (1), `accelerometer_rotation=1`, `user_rotation=0`, keyboard dismissed. No AndroidRuntime/cevd errors in logcat/journal.
- **Observation:** foot (and presumably any terminal) keeps a text-input active, so a focused terminal counts as a text field and auto-zooms when the Screen tab is in landscape with the live IME open.

## Follow-up round (2026-12-26, user feedback on 10:33 build — full Existing screen)
- **Islands (landscape fullscreen HUD):** no more single continuous top strip. Left column = `EXISTING/REMOTE + fps/ms` island, below it the workspace-number island (own rounded chip row, `maxWidth*0.42`); right island = zoom chip / INTERACT-VIEW / HIDE / END / EXIT. Couch pills island stays left at `chromeTopInset`; tuning island right. Each island is its own `RoundedCornerShape(9dp)` translucent box so the desktop below the gaps stays clickable.
- **Smaller buttons:** `DeckButton` compact = 28dp height (was 34), `StickyModBar`/`ModChip`/`QuickKeyChip` = 30dp height, 7dp radius, 9.5sp mono; IME toggle 34x30.
- **Live IME owns the chrome:** in the overlay, when `imeVisible` the top HUD islands, couch/tuning islands and the full mod strip are all hidden. Only the IME island remains: `StickyModBar(modsOnly = true)` (IME toggle + SUPER/CTRL/ALT/SHIFT + REL) stacked over `SystemImeBridgeBar`. `modsOnly` drops ESC/TAB/RET/BKSP/arrows and the scroll fade.
- **Live IME show path hardened:** `SystemImeBridgeBar` now has a `showIme()` helper used by the autoFocus LaunchedEffect and every tap path: `focusRequester.requestFocus()` + Compose `keyboardController.show()` + `WindowCompat.getInsetsController(window, view).show(ime())` + `InputMethodManager.showSoftInput` fallback (80 ms post). Compose `show()` alone is dropped while system bars are hidden (fullscreen immersive), which is the reported "live IME not working in full existing screen" mode.
- **Compile fixes for the 10:39 tree:** `TuningPill` local composable moved above `TrayContent` (Kotlin local-function order); `maxWidth` captured as `workspaceIslandMaxWidth` before the nested `Row` (BoxWithConstraintsScope implicit-receiver error).
- **Build (11:38):** `cargo test --workspace --quiet` passed (2 + 6 + 27, 6 ignored); `./scripts/build-all.sh` BUILD SUCCESSFUL → `dist/CeV-0.3.0.apk` 2.7M (versionCode 3 / 0.3.0) + `dist/cevd` 2.8M; `:app:lintVitalRelease` passed; APK copied to `/home/fev/cev-apk/`. Running cevd (11:01) already runs the 10:33 Rust binary; no Rust source changed in this round → no daemon restart needed.
- **Host check (2026-12-26 11:3x):** `wtype -- hello` typed into a focused `zenity --entry` on the live physical niri (`wayland-1`, cevd watcher connected as im_v2) → host input path works in Existing mode. Phone not on adb (USB unplugged, WiFi adb no route) → APK install + on-device IME check still pending.
