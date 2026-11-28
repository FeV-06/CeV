#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

echo "[1/3] Building desktop daemon (cevd)..."
cargo build -p cevd --release

echo "[2/3] Building Android Rust core (libcev_core.so)..."
"$ROOT/scripts/build-rust-android.sh"

echo "[3/3] Building Android Release APK (R8 minified)..."
cd "$ROOT/android"
./gradlew assembleRelease --no-daemon

VERSION="$(sed -n 's/.*versionName = "\([^"]*\)".*/\1/p' "$ROOT/android/app/build.gradle.kts" | head -n1)"
VERSION="${VERSION:-0.2.0}"

mkdir -p "$ROOT/dist"
cp "$ROOT/android/app/build/outputs/apk/release/app-release.apk" "$ROOT/dist/CeV-${VERSION}.apk"
cp "$ROOT/target/release/cevd" "$ROOT/dist/cevd"

echo "Done:"
ls -lh "$ROOT/dist/cevd" "$ROOT/dist/CeV-${VERSION}.apk"
