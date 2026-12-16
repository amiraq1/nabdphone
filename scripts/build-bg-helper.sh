#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SDK_DIR="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [[ -z "${SDK_DIR}" ]]; then
  echo "ANDROID_HOME or ANDROID_SDK_ROOT must be set" >&2
  exit 1
fi

PLATFORM_JAR="$(ls -1d "${SDK_DIR}/platforms/android-"* | sort -V | tail -n 1)/android.jar"
D8_BIN="$(ls -1d "${SDK_DIR}/build-tools/"* | sort -V | tail -n 1)/d8"
CLASSES_DIR="${ROOT_DIR}/bg-display-helper/build/classes"
DEX_DIR="${ROOT_DIR}/bg-display-helper/build/dex"
OUT_DEX="${ROOT_DIR}/app/src/main/assets/nabd_bg_display_helper.dex"

rm -rf "${CLASSES_DIR}" "${DEX_DIR}"
mkdir -p "${CLASSES_DIR}" "${DEX_DIR}" "$(dirname "${OUT_DEX}")"

javac -source 17 -target 17 -cp "${PLATFORM_JAR}" -d "${CLASSES_DIR}" \
  "${ROOT_DIR}/bg-display-helper/src/com/amnabd/nabdphone/bgdisplay/helper/BgDisplayHelper.java"

"${D8_BIN}" --min-api 30 --output "${DEX_DIR}" \
  "${CLASSES_DIR}/com/amnabd/nabdphone/bgdisplay/helper/BgDisplayHelper.class"

cp "${DEX_DIR}/classes.dex" "${OUT_DEX}"
sha256sum "${OUT_DEX}"
