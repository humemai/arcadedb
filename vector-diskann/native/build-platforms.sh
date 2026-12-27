#!/usr/bin/env bash
# build-platforms.sh <resource dir> [platform ...]: the library for every platform, or for those named, where the jar keeps them.
# Needs cargo with the targets below, and uv, which brings the Zig linker (one linker for all of them, and an old C library to link with).
#
# x86-64 picks its distance code when it runs. ARM code is picked when it is compiled, so ARM Linux has two libraries: one for every
# processor, and `-simd` for those with the dot product instructions (`BundledLibrary` asks the system which one it is).
# Every Apple processor has them.
set -euo pipefail
out="${1:?resource directory}"; shift
mkdir -p "$out"; out="$(cd "$out" && pwd)"
cd "$(dirname "$0")"
target="${CARGO_TARGET_DIR:-$PWD/target}"
SIMD='-C target-feature=+neon,+dotprod,+fhm'
# without it the musl targets link the C library in, and cannot make a shared library
SHARED='-C target-feature=-crt-static'

build() { # PLATFORM TARGET GLIBC RUSTFLAGS FILE
    local platform="$1" triple="$2" glibc="$3" flags="$4" file="$5"
    [ ${#wanted[@]} -eq 0 ] || [[ " ${wanted[*]} " == *" $platform "* ]] || return 0
    # a folder each: cargo builds everything anew when only the flags differ
    CARGO_TARGET_DIR="$target/$platform" RUSTFLAGS="$flags -C strip=symbols" \
        uvx --from 'cargo-zigbuild==0.25.1' --with 'ziglang==0.17.1' cargo-zigbuild zigbuild --release --locked --target "$triple$glibc"
    mkdir -p "$out/$platform"
    cp "$target/$platform/$triple/release/$file" "$out/$platform/$file"
    echo "$platform: $(stat -c %s "$out/$platform/$file") bytes"
}

wanted=("$@")
so=libarcadedb_diskann.so
build linux-x86_64            x86_64-unknown-linux-gnu   .2.28 ""             $so
build linux-x86_64-musl       x86_64-unknown-linux-musl  ""    "$SHARED"      $so
build linux-aarch64           aarch64-unknown-linux-gnu  .2.28 ""             $so
build linux-aarch64-simd      aarch64-unknown-linux-gnu  .2.28 "$SIMD"        $so
build linux-aarch64-musl      aarch64-unknown-linux-musl ""    "$SHARED"      $so
build linux-aarch64-musl-simd aarch64-unknown-linux-musl ""    "$SHARED $SIMD" $so
build macos-aarch64           aarch64-apple-darwin       ""    ""             libarcadedb_diskann.dylib
build windows-x86_64          x86_64-pc-windows-gnu      ""    ""             arcadedb_diskann.dll
