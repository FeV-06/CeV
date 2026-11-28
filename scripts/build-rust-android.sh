#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"
cargo build -p cev-core --target aarch64-linux-android --release
mkdir -p "$ROOT/android/app/src/main/jniLibs/arm64-v8a"
cp "$ROOT/target/aarch64-linux-android/release/libcev_core.so" \
   "$ROOT/android/app/src/main/jniLibs/arm64-v8a/libcev_core.so"
ls -lh "$ROOT/android/app/src/main/jniLibs/arm64-v8a/libcev_core.so"
