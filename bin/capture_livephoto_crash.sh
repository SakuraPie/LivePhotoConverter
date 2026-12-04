#!/usr/bin/env bash

set -u

PROJECT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
APK="${PROJECT_DIR}/release/LivePhotoConverter-1.6.18-release.apk"
PACKAGE="com.sakura.livephoto"
ACTIVITY="${PACKAGE}/.MainActivity"
EXPECTED_VERSION="1.6.18"
EXPECTED_VERSION_CODE="32"
CAPTURE_SECONDS=240

if ! command -v adb >/dev/null 2>&1; then
  echo "错误：未找到 adb，请先安装 Android platform-tools。"
  exit 1
fi

if [[ ! -f "${APK}" ]]; then
  echo "错误：找不到 ${APK}"
  exit 1
fi

DEVICE_COUNT="$(adb devices | awk 'NR > 1 && $2 == "device" { count++ } END { print count + 0 }')"
if [[ "${DEVICE_COUNT}" -eq 0 ]]; then
  echo "错误：没有已授权的 ADB 设备。"
  adb devices -l
  exit 1
fi

if [[ "${DEVICE_COUNT}" -gt 1 && -z "${ANDROID_SERIAL:-}" ]]; then
  echo "检测到多个设备，请先设置 ANDROID_SERIAL，例如："
  adb devices -l
  echo
  echo "export ANDROID_SERIAL=<设备序列号>"
  exit 1
fi

ADB=(adb)
if [[ -n "${ANDROID_SERIAL:-}" ]]; then
  ADB+=( -s "${ANDROID_SERIAL}" )
fi

STAMP="$(date +%Y%m%d_%H%M%S)"
LOG_FILE="${PROJECT_DIR}/livephoto_crash_${STAMP}.log"

echo "设备：$("${ADB[@]}" shell getprop ro.product.model 2>/dev/null | tr -d '\r')"
echo "Android：$("${ADB[@]}" shell getprop ro.build.version.release 2>/dev/null | tr -d '\r')"
echo "APK：${APK}"

echo
echo "安装最新 Release..."
if ! "${ADB[@]}" install -r "${APK}"; then
  echo
  echo "安装失败。如果提示签名不一致，请先执行："
  echo "  adb uninstall ${PACKAGE}"
  echo "然后重新运行本脚本。"
  exit 1
fi

PACKAGE_DUMP="$("${ADB[@]}" shell dumpsys package "${PACKAGE}" 2>/dev/null)"
INSTALLED_VERSION="$(printf '%s\n' "${PACKAGE_DUMP}" \
  | sed -n 's/.*versionName=\([^ ]*\).*/\1/p' \
  | head -n 1)"
INSTALLED_VERSION_CODE="$(printf '%s\n' "${PACKAGE_DUMP}" \
  | sed -n 's/.*versionCode=\([0-9][0-9]*\).*/\1/p' \
  | head -n 1)"
echo "已安装版本：${INSTALLED_VERSION:-未知} (${INSTALLED_VERSION_CODE:-未知})"

if [[ "${INSTALLED_VERSION}" != "${EXPECTED_VERSION}" ||
      "${INSTALLED_VERSION_CODE}" != "${EXPECTED_VERSION_CODE}" ]]; then
  echo "错误：设备上不是目标版本 ${EXPECTED_VERSION} (${EXPECTED_VERSION_CODE})。"
  echo "请确认安装成功后重新运行，避免继续抓到旧版本日志。"
  exit 1
fi

echo
echo "清空日志并启动 App..."
"${ADB[@]}" logcat -c
"${ADB[@]}" shell am force-stop "${PACKAGE}"
"${ADB[@]}" shell am start -W -n "${ACTIVITY}"

echo
echo '请在手机上点击“扫描全相册”，并等待扫描完成后复现闪退。'
echo "脚本会自动等待应用退出，最多 ${CAPTURE_SECONDS} 秒。"

{
  printf 'APK version: %s (%s)\n' "${EXPECTED_VERSION}" "${EXPECTED_VERSION_CODE}"
  printf 'APK SHA-256: %s\n' "$(shasum -a 256 "${APK}" | awk '{print $1}')"
  printf 'Device: %s, Android %s\n\n' \
    "$("${ADB[@]}" shell getprop ro.product.model 2>/dev/null | tr -d '\r')" \
    "$("${ADB[@]}" shell getprop ro.build.version.release 2>/dev/null | tr -d '\r')"
  "${ADB[@]}" logcat -b main,system,crash -v threadtime
} > "${LOG_FILE}" 2>&1 &
LOGCAT_PID=$!

cleanup_logcat() {
  kill "${LOGCAT_PID}" 2>/dev/null || true
  wait "${LOGCAT_PID}" 2>/dev/null || true
}
trap cleanup_logcat EXIT INT TERM

START_TIME="$(date +%s)"
SAW_APP_PROCESS=false
EXIT_REASON="timeout"
while (( $(date +%s) - START_TIME < CAPTURE_SECONDS )); do
  sleep 1
  APP_PID="$("${ADB[@]}" shell pidof "${PACKAGE}" 2>/dev/null | tr -d '\r')"
  if [[ -n "${APP_PID}" ]]; then
    SAW_APP_PROCESS=true
  fi
  if grep -q "FATAL EXCEPTION" "${LOG_FILE}"; then
    EXIT_REASON="fatal"
    break
  fi
  if [[ "${SAW_APP_PROCESS}" == true && -z "${APP_PID}" ]]; then
    EXIT_REASON="process_died"
    break
  fi
done

sleep 1
cleanup_logcat
trap - EXIT INT TERM

EXIT_INFO_FILE="${LOG_FILE%.log}.exit-info.txt"
"${ADB[@]}" shell dumpsys activity exit-info "${PACKAGE}" \
  > "${EXIT_INFO_FILE}" 2>/dev/null || true

echo
if [[ "${EXIT_REASON}" == "fatal" ]]; then
  echo "检测到崩溃："
  grep -n -A 80 -B 10 "FATAL EXCEPTION" "${LOG_FILE}"
  echo
  echo "请把日志和退出信息提供给我："
  echo "${LOG_FILE}"
  echo "${EXIT_INFO_FILE}"
  exit 2
fi

if [[ "${EXIT_REASON}" == "process_died" ]]; then
  echo "检测到应用进程退出，但没有 Java FATAL EXCEPTION。"
  echo "请把日志和退出信息提供给我："
  echo "${LOG_FILE}"
  echo "${EXIT_INFO_FILE}"
  exit 2
fi

echo "等待超时，应用未退出，本次日志中没有捕获到闪退。"
echo "日志已保存到：${LOG_FILE}"
echo "退出信息：${EXIT_INFO_FILE}"
