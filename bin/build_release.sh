#!/usr/bin/env bash

set -euo pipefail

PROJECT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "${PROJECT_DIR}"

if [[ -z "${JAVA_HOME:-}" ]]; then
  STUDIO_JAVA="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
  if [[ -d "${STUDIO_JAVA}" ]]; then
    export JAVA_HOME="${STUDIO_JAVA}"
    export PATH="${JAVA_HOME}/bin:${PATH}"
  fi
fi

if [[ ! -x "./gradlew" ]]; then
  echo "错误：找不到可执行的 ./gradlew"
  exit 1
fi

if [[ ! -f "local.properties" ]]; then
  echo "错误：缺少 local.properties"
  exit 1
fi

SDK_DIR="$(sed -n 's/^sdk.dir=//p' local.properties | tail -n 1)"
if [[ -z "${SDK_DIR}" || ! -d "${SDK_DIR}" ]]; then
  echo "错误：local.properties 中的 sdk.dir 无效"
  exit 1
fi

BUILD_TOOLS="$(find "${SDK_DIR}/build-tools" -mindepth 1 -maxdepth 1 -type d | sort | tail -n 1)"
if [[ -z "${BUILD_TOOLS}" ]]; then
  echo "错误：未找到 Android build-tools"
  exit 1
fi

echo "项目：${PROJECT_DIR}"
echo "SDK：${SDK_DIR}"
echo "Build Tools：${BUILD_TOOLS}"
echo

echo "清理旧构建并运行单元测试、构建 Release..."
./gradlew clean :app:testDebugUnitTest :app:assembleRelease \
  --no-daemon \
  --no-configuration-cache \
  --stacktrace

BUILT_APK="${PROJECT_DIR}/app/build/outputs/apk/release/app-release.apk"
if [[ ! -f "${BUILT_APK}" ]]; then
  echo "错误：Gradle 未生成 Release APK"
  exit 1
fi

BADGING="$("${BUILD_TOOLS}/aapt2" dump badging "${BUILT_APK}")"
VERSION_NAME="$(printf '%s\n' "${BADGING}" \
  | sed -n "s/^package:.*versionName='\([^']*\)'.*/\1/p" \
  | head -n 1)"
VERSION_CODE="$(printf '%s\n' "${BADGING}" \
  | sed -n "s/^package:.*versionCode='\([^']*\)'.*/\1/p" \
  | head -n 1)"

if [[ -z "${VERSION_NAME}" || -z "${VERSION_CODE}" ]]; then
  echo "错误：无法读取 APK 版本信息"
  exit 1
fi

RELEASE_DIR="${PROJECT_DIR}/release"
mkdir -p "${RELEASE_DIR}"
OUTPUT_APK="${RELEASE_DIR}/LivePhotoConverter-${VERSION_NAME}-release.apk"
cp -f "${BUILT_APK}" "${OUTPUT_APK}"
if [[ -f "${BUILT_APK}.idsig" ]]; then
  cp -f "${BUILT_APK}.idsig" "${OUTPUT_APK}.idsig"
fi
cp -f "${PROJECT_DIR}/app/build/outputs/mapping/release/mapping.txt" \
  "${RELEASE_DIR}/mapping-${VERSION_NAME}.txt"

"${BUILD_TOOLS}/zipalign" -c -p 4 "${OUTPUT_APK}"
"${BUILD_TOOLS}/apksigner" verify "${OUTPUT_APK}"

if command -v shasum >/dev/null 2>&1; then
  SHA256="$(shasum -a 256 "${OUTPUT_APK}" | awk '{print $1}')"
else
  SHA256="$(sha256sum "${OUTPUT_APK}" | awk '{print $1}')"
fi

echo
echo "Release 构建完成"
echo "版本：${VERSION_NAME} (${VERSION_CODE})"
echo "APK：${OUTPUT_APK}"
echo "SHA-256：${SHA256}"
