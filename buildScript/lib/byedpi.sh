#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
cd "$ROOT"

source "$ROOT/buildScript/init/env_ndk.sh"

SRC_DIR=$(python3 buildScript/sources/fetch.py component byedpi)

PREBUILT=""
for candidate in "$NDK/toolchains/llvm/prebuilt"/*; do
  if [ -d "$candidate/bin" ]; then
    PREBUILT="$candidate/bin"
    break
  fi
done
if [ -z "$PREBUILT" ]; then
  echo "Error: NDK LLVM toolchain not found under $NDK/toolchains/llvm/prebuilt" >&2
  exit 1
fi

OUT_BASE="$ROOT/app/executableSo"
C_FILES=(
  "$SRC_DIR/packets.c"
  "$SRC_DIR/main.c"
  "$SRC_DIR/conev.c"
  "$SRC_DIR/proxy.c"
  "$SRC_DIR/desync.c"
  "$SRC_DIR/mpool.c"
  "$SRC_DIR/extend.c"
)

build_abi() {
  local abi="$1"
  local compiler="$2"
  local extra_ldflags="$3"
  local out_dir="$OUT_BASE/$abi"
  mkdir -p "$out_dir"
  local out_file="$out_dir/libbyedpi.so"
  "$PREBUILT/$compiler" \
    -std=c99 -O2 -fPIE -pie \
    -D_DEFAULT_SOURCE \
    -I"$SRC_DIR" \
    -ffunction-sections -fdata-sections \
    -Wl,--gc-sections -s \
    $extra_ldflags \
    "${C_FILES[@]}" \
    -o "$out_file"
  echo ">> compiled $out_file"
}

build_abi "arm64-v8a" "aarch64-linux-android21-clang" "-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384"
build_abi "armeabi-v7a" "armv7a-linux-androideabi21-clang" ""
build_abi "x86_64" "x86_64-linux-android21-clang" "-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384"
build_abi "x86" "i686-linux-android21-clang" ""

python3 -c '
import pathlib, sys
sys.path.insert(0, "buildScript")
import verify_native_alignment as vna
for abi in ("arm64-v8a", "x86_64"):
    p = pathlib.Path("app/executableSo") / abi / "libbyedpi.so"
    assert vna.verify_elf(p.read_bytes()), f"Expected 64-bit ELF for {p}"
    print(f"Verified 16KB ELF alignment: {p}")
'
