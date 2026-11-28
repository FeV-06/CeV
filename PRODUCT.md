# Product

<!-- impeccable:product-schema 1 -->

## Platform

android

## Users

Arch Linux + Niri desktop power users controlling their workstation from an Android phone across a desk, couch, or presentation setup over Wi-Fi LAN or USB (`adb reverse`).

## Product Purpose

Turn an Android phone into an ultra-low-latency hardware-grade trackpad, full keyboard, gyro air-mouse, media controller, and live Niri compositor deck with sub-millisecond kernel `/dev/uinput` injection and direct `$NIRI_SOCKET` IPC.

## Positioning

Unlike generic VNC/remote-mouse apps that rely on X11 or laggy JSON-over-HTTP polling, CeV pairs a zero-alloc Rust binary protocol (`ChaCha20-Poly1305` AEAD over unbuffered UDP + `TCP_NODELAY`) with native Android unbuffered touch/gyro dispatch and live Niri workspace/window/media telemetry.

## Operating Context

- **Desktop:** Arch Linux running `niri` Wayland compositor, PipeWire (`wpctl`), MPRIS (`playerctl`), and `cevd` systemd user service with auto-ADB forwarding.
- **Mobile:** Android 8+ (`arm64-v8a`) used one-handed in portrait (couch/air-mouse/media), two-handed in landscape (wide trackpad + full keyboard), or in dark rooms (AMOLED stealth mode).

## Capabilities and Constraints

- **Confirmed:** Rust core (`cev-proto`, `cevd`, `cev-core` JNI), Kotlin + Jetpack Compose UI, unbuffered 240Hz+ touch streaming, gyro air-mouse, live keyboard echo + line compose, Niri IPC + output rotation, PipeWire/MPRIS live media strip, AMOLED black mode, Quick Settings tile, systemd user service + auto-ADB.
- **Constraints:** Zero root required on Android or Arch (`input` group `/dev/uinput`); zero stuck keys/buttons on disconnect or pause; minimum 48dp touch targets; landscape-adaptive layouts.

## Product Principles

1. **Zero-latency feel first:** Unbuffered touch/gyro dispatch, single-syscall kernel writes, and instant visual feedback on the phone.
2. **Operate clarity:** Every control names its action; live telemetry (RTT, Hz, active workspace, typed text echo, media state) stays scannable without clutter.
3. **Ergonomic across postures:** Portrait one-handed thumb reach, landscape split workspace, and pure `#000000` AMOLED stealth for dark rooms.
