#!/usr/bin/env bash
# Build libamz_core.so for every Android ABI and place it where Gradle expects it.
#
# Requirements: rustup with the Android targets, an Android NDK, and cargo-ndk.
#   rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
#   cargo install cargo-ndk --locked
#   export ANDROID_NDK_HOME=/path/to/ndk
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

if [[ -z "${ANDROID_NDK_HOME:-}" ]]; then
  echo "ANDROID_NDK_HOME is not set" >&2
  exit 1
fi

cd rust/amz-core
cargo ndk --platform 26 \
  -t arm64-v8a -t armeabi-v7a -t x86_64 \
  -o ../../app/src/main/jniLibs \
  build --release

cd "$ROOT"
find app/src/main/jniLibs -name 'libamz_core.so' -print | sort
