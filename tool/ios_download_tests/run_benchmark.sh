#!/bin/sh
set -eu

SCRIPT_DIR=$(unset CDPATH; cd "$(dirname "$0")" && pwd -P)
REPO_ROOT=$(unset CDPATH; cd "$SCRIPT_DIR/../.." && pwd -P)
BENCH_BINARY=$(mktemp "${TMPDIR:-/tmp}/async-wallpaper-ios-bench.XXXXXX")
trap 'rm -f "$BENCH_BINARY"' EXIT HUP INT TERM

MACOS_SDK_PATH=$(xcrun --sdk macosx --show-sdk-path)
xcrun --sdk macosx swiftc -O -sdk "$MACOS_SDK_PATH" \
  -swift-version 5 -o "$BENCH_BINARY" \
  "$REPO_ROOT/ios/async_wallpaper/Sources/async_wallpaper/WallpaperDownloadTransport.swift" \
  "$SCRIPT_DIR/benchmark.swift"
"$BENCH_BINARY"
