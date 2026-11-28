#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

SDK_DIR="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [[ -z "$SDK_DIR" ]]; then
    for cand in "$HOME/Android/Sdk" "/opt/android-sdk"; do
        if [[ -d "$cand" ]]; then
            SDK_DIR="$cand"
            break
        fi
    done
fi

if [[ -z "${CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER:-}" ]]; then
    NDK_DIR="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
    if [[ -z "$NDK_DIR" && -n "$SDK_DIR" && -d "$SDK_DIR/ndk" ]]; then
        if [[ -d "$SDK_DIR/ndk/27.1.12297006" ]]; then
            NDK_DIR="$SDK_DIR/ndk/27.1.12297006"
        else
            NDK_DIR="$(find "$SDK_DIR/ndk" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n1)"
        fi
    fi
    if [[ -z "$NDK_DIR" || ! -d "$NDK_DIR" ]]; then
        echo "error: Android NDK not found (set ANDROID_HOME or ANDROID_NDK_HOME)" >&2
        exit 1
    fi
    TOOLCHAIN_BIN="$NDK_DIR/toolchains/llvm/prebuilt/linux-x86_64/bin"
    export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$TOOLCHAIN_BIN/aarch64-linux-android26-clang"
    export AR_aarch64_linux_android="$TOOLCHAIN_BIN/llvm-ar"
fi

cargo build -p cev-core --target aarch64-linux-android --release
mkdir -p "$ROOT/android/app/src/main/jniLibs/arm64-v8a"
cp "$ROOT/target/aarch64-linux-android/release/libcev_core.so" \
   "$ROOT/android/app/src/main/jniLibs/arm64-v8a/libcev_core.so"
ls -lh "$ROOT/android/app/src/main/jniLibs/arm64-v8a/libcev_core.so"
