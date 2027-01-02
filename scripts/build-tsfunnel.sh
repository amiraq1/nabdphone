#!/usr/bin/env bash
# Builds the Tailscale helper (funnel-daemon/) as libnabdfunnel.so for Android.
#
#   scripts/build-tsfunnel.sh            # arm64-v8a only (real phones)
#   ABIS="arm64-v8a armeabi-v7a" scripts/build-tsfunnel.sh
#
# Output: app/src/main/jniLibs/<abi>/libnabdfunnel.so  (git-ignored).
# Gradle also builds arm64-v8a itself via the buildFunnelDaemon task (preBuild dependency in
# app/build.gradle.kts, pinned NDK and API 28), and CI runs this script before Gradle. Without
# Go/NDK clang, release builds fail and debug builds fail unless -PallowMissingFunnel=true, in
# which case the app runs in LOCAL_ONLY mode and reports R.string.tunnel_error_binary_missing
# for remote modes.
#
# Requirements: Go (version from funnel-daemon/go.mod), Android NDK (ANDROID_NDK_HOME, or the newest
# one under $ANDROID_HOME/ndk), network access for the first `go mod download`.
# The build is reproducible in the usual Go sense: -trimpath, no build id, pinned go.sum.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
API="${ANDROID_API:-28}"
ABIS="${ABIS:-arm64-v8a}"

command -v go >/dev/null || { echo "error: go is not installed" >&2; exit 1; }

NDK="${ANDROID_NDK_HOME:-}"
if [ -z "$NDK" ]; then
  SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
  [ -n "$SDK" ] && [ -d "$SDK/ndk" ] && NDK="$(ls -d "$SDK"/ndk/* | sort -V | tail -n 1)"
fi
[ -n "$NDK" ] && [ -d "$NDK" ] || { echo "error: set ANDROID_NDK_HOME (Android NDK not found)" >&2; exit 1; }

case "$(uname -s)" in
  Linux*)  HOST=linux-x86_64; EXT="" ;;
  Darwin*) HOST=darwin-x86_64; EXT="" ;;
  MINGW*|MSYS*|CYGWIN*) HOST=windows-x86_64; EXT=".cmd" ;;
  *) echo "error: unsupported host $(uname -s)" >&2; exit 1 ;;
esac
BIN="$NDK/toolchains/llvm/prebuilt/$HOST/bin"

build() { # abi goarch goarm clang-triple
  local abi="$1" goarch="$2" goarm="$3" triple="$4"
  local out="$ROOT/app/src/main/jniLibs/$abi"
  mkdir -p "$out"
  echo "building $abi ..."
  (
    cd "$ROOT/funnel-daemon"
    CGO_ENABLED=1 GOOS=android GOARCH="$goarch" GOARM="$goarm" \
      CC="$BIN/${triple}${API}-clang${EXT}" \
      go build -trimpath -buildvcs=false -ldflags="-s -w -buildid=" -o "$out/libnabdfunnel.so" .
  )
  ls -l "$out/libnabdfunnel.so"
}

for abi in $ABIS; do
  case "$abi" in
    arm64-v8a)   build arm64-v8a arm64 "" aarch64-linux-android ;;
    armeabi-v7a) build armeabi-v7a arm 7 armv7a-linux-androideabi ;;
    *) echo "error: unsupported ABI $abi" >&2; exit 1 ;;
  esac
done
