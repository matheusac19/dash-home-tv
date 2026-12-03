#!/usr/bin/env bash
# Compila o motor nativo Rust (`native/dash-engine`) para Android (JNI) e grava os `.so`
# em `core/engine/src/main/jniLibs/<abi>/libdash_engine.so`.
#
# Uso:
#   bash ci/build_rust_android.sh              # compila arm64-v8a, armeabi-v7a e x86_64
#   bash ci/build_rust_android.sh x86_64       # compila apenas uma ABI (ex.: emulador do smoke)
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
OUT_DIR="$ROOT_DIR/core/engine/src/main/jniLibs"
if [ "$#" -eq 0 ]; then
  ABIS=(arm64-v8a armeabi-v7a x86_64)
else
  ABIS=("$@")
fi

if [ -z "${ANDROID_NDK_HOME:-}" ]; then
  if [ -n "${ANDROID_NDK_LATEST_HOME:-}" ]; then
    export ANDROID_NDK_HOME="$ANDROID_NDK_LATEST_HOME"
  elif [ -n "${ANDROID_HOME:-}" ] && [ -d "$ANDROID_HOME/ndk" ]; then
    export ANDROID_NDK_HOME="$(ls -d "$ANDROID_HOME/ndk/"* | sort -V | tail -n 1)"
  fi
fi

NDK_ARGS=()
TARGETS=()
for abi in "${ABIS[@]}"; do
  NDK_ARGS+=(-t "$abi")
  case "$abi" in
    arm64-v8a)   TARGETS+=(aarch64-linux-android) ;;
    armeabi-v7a) TARGETS+=(armv7-linux-androideabi) ;;
    x86_64)      TARGETS+=(x86_64-linux-android) ;;
    x86)         TARGETS+=(i686-linux-android) ;;
    *) echo "ABI não suportada: $abi" >&2; exit 1 ;;
  esac
done

rustup target add "${TARGETS[@]}"
mkdir -p "$OUT_DIR"

(
  cd "$ROOT_DIR/native/dash-engine"
  cargo ndk "${NDK_ARGS[@]}" -P 24 -o "$OUT_DIR" build --release --features jni
)

ls -lh "$OUT_DIR"/*/libdash_engine.so
