#!/usr/bin/env bash
# Rebuilds the prebuilt Sudachi JNI libraries checked into core/dictionary/src/main/jniLibs/<abi>/libgaku_sudachi.so.
# Normal Gradle builds use the checked-in .so files and never need Rust; run this only after changing native/sudachi-jni.
#
# Needs: rustup targets aarch64-linux-android armv7-linux-androideabi x86_64-linux-android, `cargo install cargo-ndk`,
# and ANDROID_NDK_HOME (defaults to $ANDROID_HOME/ndk/27.2.12479018).
# ABIs: arm64-v8a (both flavors), armeabi-v7a + x86_64 (standard flavor; huawei filters to arm64 in app/build.gradle.kts).
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
export PATH="$HOME/.cargo/bin:$PATH"
export ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-${ANDROID_HOME:-/opt/android-sdk}/ndk/27.2.12479018}"
export RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384 ${RUSTFLAGS:-}"
cd "$ROOT/native/sudachi-jni"
cargo ndk -t arm64-v8a -t armeabi-v7a -t x86_64 -P 28 -o "$ROOT/core/dictionary/src/main/jniLibs" \
  build --release --lib -j "${JOBS:-4}"
ls -lh "$ROOT"/core/dictionary/src/main/jniLibs/*/libgaku_sudachi.so
