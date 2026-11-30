#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
VAULT_ROOT="$(cd "${SCRIPT_DIR}/../.." && pwd)"
ADB="${ADB_BIN:-$HOME/Library/Android/sdk/platform-tools/adb}"
SERIAL="${ANDROID_SERIAL:-b8454595}"

MYWIKI_APK="${VAULT_ROOT}/mobile/android-app/build/mywiki-mobile.apk"
TERMUX_APK="/tmp/mywiki-mobile-apks/termux-arm64.apk"
SYNCTHING_APK="/tmp/mywiki-mobile-apks/syncthing-fork-arm64.apk"

if [[ ! -f "${MYWIKI_APK}" ]]; then
  "${VAULT_ROOT}/mobile/android-app/build.sh"
fi

echo "==> Installing MyWiki, Termux, and Syncthing-Fork onto ${SERIAL}..."
"${ADB}" -s "${SERIAL}" install -r "${MYWIKI_APK}"
[[ -f "${TERMUX_APK}" ]] && "${ADB}" -s "${SERIAL}" install -r "${TERMUX_APK}"
[[ -f "${SYNCTHING_APK}" ]] && "${ADB}" -s "${SERIAL}" install -r "${SYNCTHING_APK}"

echo "==> Adding battery Doze whitelists..."
for pkg in com.leocham.mywiki com.termux com.github.catfriend1.syncthingfork com.github.kr328.clash; do
  "${ADB}" -s "${SERIAL}" shell dumpsys deviceidle whitelist "+${pkg}" >/dev/null 2>&1 || true
done

echo "==> Starting bridge & launching MyWiki app..."
"${SCRIPT_DIR}/bridge-mac.sh"
"${ADB}" -s "${SERIAL}" shell monkey -p com.leocham.mywiki -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1 || true
echo "[OK] All APKs installed and MyWiki launched!"
