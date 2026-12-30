#!/usr/bin/env bash
# Сборка нативной библиотеки libtinyasr_jni.so для Android из Telegram TinyASR (Apache-2.0).
# Запускается в GitHub Actions (android.yml) перед сборкой APK. Исходники качаются точечно
# через sparse-checkout (~670 КБ, без папки models/), строго по закреплённому коммиту.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
ANDROID_DIR="$(cd "$ROOT/../.." && pwd)"
OUT_BASE="$ANDROID_DIR/app/src/main/jniLibs"
# Вне git-репозитория, чтобы Cargo не подхватывал корневой Cargo.toml Qubite как workspace.
WORK="${RUNNER_TEMP:-/tmp}/qubite-tinyasr-build"
TINYASR_REPO="https://github.com/dkaraush/tinyasr.git"
TINYASR_COMMIT="c2e03f26442ab2e4b9e14c3919a85eede2f86d84"
API=29

ABIS=("$@")
if [ "${#ABIS[@]}" -eq 0 ]; then
  ABIS=(arm64-v8a x86_64)
fi

# Пропустить сборку, если все нужные .so уже лежат в кэше.
missing=0
for abi in "${ABIS[@]}"; do
  if [ ! -s "$OUT_BASE/$abi/libtinyasr_jni.so" ]; then
    missing=1
  fi
done
if [ "$missing" -eq 0 ]; then
  echo "tinyasr: готовые libtinyasr_jni.so найдены для: ${ABIS[*]}"
  exit 0
fi

# Найти Android NDK (на ubuntu-latest стоит в $ANDROID_NDK_LATEST_HOME или $ANDROID_HOME/ndk/*).
NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_LATEST_HOME:-}}"
if [ -z "$NDK" ] && [ -n "${ANDROID_HOME:-}" ] && [ -d "$ANDROID_HOME/ndk" ]; then
  NDK="$(ls -d "$ANDROID_HOME"/ndk/* 2>/dev/null | sort -V | tail -1)"
fi
if [ -z "$NDK" ] || [ ! -d "$NDK" ]; then
  echo "tinyasr: Android NDK не найден (задайте ANDROID_NDK_HOME или ANDROID_HOME)" >&2
  exit 1
fi
TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
if [ ! -d "$TOOLCHAIN" ]; then
  TOOLCHAIN="$(ls -d "$NDK"/toolchains/llvm/prebuilt/*/bin | head -1)"
fi
echo "tinyasr: NDK toolchain = $TOOLCHAIN"

# Скачать только исходный код tinyasr (Cargo.toml, LICENSE, include, src), без 1 ГБ моделей.
SRC="$WORK/src"
if [ ! -d "$SRC/.git" ] || [ "$(git -C "$SRC" rev-parse HEAD 2>/dev/null || true)" != "$TINYASR_COMMIT" ]; then
  rm -rf "$SRC"
  mkdir -p "$WORK"
  git clone --filter=blob:none --no-checkout "$TINYASR_REPO" "$SRC"
  git -C "$SRC" sparse-checkout init --cone
  git -C "$SRC" sparse-checkout set include src
  git -C "$SRC" checkout -q "$TINYASR_COMMIT"
  test "$(git -C "$SRC" rev-parse HEAD)" = "$TINYASR_COMMIT"
fi

# Внутри tinyasr лежит edition = "2024", без внешних зависимостей.
# Выполняем rustup target add в том же каталоге $SRC, что и cargo build, чтобы совпал активный тулчейн.
for abi in "${ABIS[@]}"; do
  case "$abi" in
    arm64-v8a)
      TARGET="aarch64-linux-android"
      CC="$TOOLCHAIN/aarch64-linux-android${API}-clang"
      ;;
    x86_64)
      TARGET="x86_64-linux-android"
      CC="$TOOLCHAIN/x86_64-linux-android${API}-clang"
      ;;
    *)
      echo "tinyasr: неизвестная архитектура $abi" >&2
      exit 1
      ;;
  esac

  echo "tinyasr: собираю libtinyasr.a для $abi ($TARGET)..."
  (
    cd "$SRC"
    rustup show active-toolchain >/dev/null 2>&1 || rustup toolchain install stable
    rustup target add "$TARGET"
    CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$TOOLCHAIN/aarch64-linux-android${API}-clang" \
    CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER="$TOOLCHAIN/x86_64-linux-android${API}-clang" \
    CARGO_TARGET_AARCH64_LINUX_ANDROID_AR="$TOOLCHAIN/llvm-ar" \
    CARGO_TARGET_X86_64_LINUX_ANDROID_AR="$TOOLCHAIN/llvm-ar" \
    cargo build --release --target "$TARGET" --features c-api
  )

  mkdir -p "$OUT_BASE/$abi"
  OUT_SO="$OUT_BASE/$abi/libtinyasr_jni.so"
  echo "tinyasr: линкую $OUT_SO (16 КБ выравнивание для Android 15+)..."
  "$CC" -shared -O2 -fPIC -fvisibility=hidden \
    -I"$SRC/include" \
    -Wl,--gc-sections \
    -Wl,-z,max-page-size=16384 \
    -Wl,--exclude-libs,ALL \
    "$ROOT/tinyasr_jni.c" \
    "$SRC/target/$TARGET/release/libtinyasr.a" \
    -lm -ldl -llog \
    -o "$OUT_SO"
  "$TOOLCHAIN/llvm-strip" --strip-unneeded "$OUT_SO" || true
  ls -lh "$OUT_SO"
done
