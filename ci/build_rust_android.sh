#!/usr/bin/env bash
# Compila o motor nativo Rust (`native/dash-engine`) para Android (JNI) usando direto o
# toolchain LLVM do Android NDK (sem depender de `cargo-ndk` ou actions externas) e grava os
# `.so` em `core/engine/src/main/jniLibs/<abi>/libdash_engine.so`.
#
# Uso:
#   bash ci/build_rust_android.sh              # compila arm64-v8a, armeabi-v7a e x86_64
#   bash ci/build_rust_android.sh x86_64       # compila apenas uma ABI (ex.: emulador do smoke)
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
CRATE_DIR="$ROOT_DIR/native/dash-engine"
OUT_DIR="$ROOT_DIR/core/engine/src/main/jniLibs"
API_LEVEL=24

if [ "$#" -eq 0 ]; then
  ABIS=(arm64-v8a armeabi-v7a x86_64)
else
  ABIS=("$@")
fi

# Descobre o diretório do Android NDK (já pré-instalado no runner ubuntu-latest).
NDK_DIR="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-${ANDROID_NDK_LATEST_HOME:-}}}"
if [ -z "$NDK_DIR" ] || [ ! -d "$NDK_DIR" ]; then
  for sdk in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}" "/usr/local/lib/android/sdk"; do
    if [ -n "$sdk" ] && [ -d "$sdk/ndk" ]; then
      candidate="$(ls -d "$sdk/ndk/"* 2>/dev/null | sort -V | tail -n 1 || true)"
      if [ -n "$candidate" ] && [ -d "$candidate" ]; then
        NDK_DIR="$candidate"
        break
      fi
    fi
  done
fi

if [ -z "$NDK_DIR" ] || [ ! -d "$NDK_DIR" ]; then
  echo "Android NDK não encontrado (defina ANDROID_NDK_HOME)." >&2
  exit 1
fi

TOOLCHAIN_BIN="$NDK_DIR/toolchains/llvm/prebuilt/linux-x86_64/bin"
if [ ! -d "$TOOLCHAIN_BIN" ]; then
  echo "Toolchain LLVM do NDK não encontrado em: $TOOLCHAIN_BIN" >&2
  exit 1
fi
echo "Usando Android NDK: $NDK_DIR"

TARGETS=()
for abi in "${ABIS[@]}"; do
  case "$abi" in
    arm64-v8a)   TARGETS+=(aarch64-linux-android) ;;
    armeabi-v7a) TARGETS+=(armv7-linux-androideabi) ;;
    x86_64)      TARGETS+=(x86_64-linux-android) ;;
    *) echo "ABI não suportada: $abi" >&2; exit 1 ;;
  esac
done

rustup target add "${TARGETS[@]}"
mkdir -p "$OUT_DIR"

for abi in "${ABIS[@]}"; do
  case "$abi" in
    arm64-v8a)
      target="aarch64-linux-android"
      cc_key="aarch64_linux_android"
      linker_key="CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER"
      clang="$TOOLCHAIN_BIN/aarch64-linux-android${API_LEVEL}-clang"
      ;;
    armeabi-v7a)
      target="armv7-linux-androideabi"
      cc_key="armv7_linux_androideabi"
      linker_key="CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_LINKER"
      clang="$TOOLCHAIN_BIN/armv7a-linux-androideabi${API_LEVEL}-clang"
      ;;
    x86_64)
      target="x86_64-linux-android"
      cc_key="x86_64_linux_android"
      linker_key="CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER"
      clang="$TOOLCHAIN_BIN/x86_64-linux-android${API_LEVEL}-clang"
      ;;
  esac

  if [ ! -x "$clang" ]; then
    echo "Compilador NDK não encontrado: $clang" >&2
    exit 1
  fi

  echo "Compilando dash-engine para $abi ($target)..."
  (
    cd "$CRATE_DIR"
    export PATH="$TOOLCHAIN_BIN:$PATH"
    export "CC_${cc_key}=$clang"
    export "AR_${cc_key}=$TOOLCHAIN_BIN/llvm-ar"
    export "RANLIB_${cc_key}=$TOOLCHAIN_BIN/llvm-ranlib"
    export "${linker_key}=$clang"
    cargo build --release --target "$target" --features jni
  )

  mkdir -p "$OUT_DIR/$abi"
  cp "$CRATE_DIR/target/$target/release/libdash_engine.so" "$OUT_DIR/$abi/libdash_engine.so"
done

ls -lh "$OUT_DIR"/*/libdash_engine.so
