#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
VAULT_ROOT="$(cd "${SCRIPT_DIR}/../.." && pwd)"
ADB="${ADB_BIN:-$HOME/Library/Android/sdk/platform-tools/adb}"
SERIAL="${ANDROID_SERIAL:-b8454595}"
PROXY_PORT="${MYWIKI_PROXY_PORT:-8791}"
STUDIO_PORT="${MYWIKI_PORT:-8790}"

echo "==> [MyWiki Mobile Bridge] Vault: ${VAULT_ROOT}"

# 1. Verify MyWiki Studio is running on Mac
if curl -fsS "http://127.0.0.1:${STUDIO_PORT}/api/health" >/dev/null 2>&1; then
  echo "[OK] MyWiki Studio online at http://127.0.0.1:${STUDIO_PORT}"
else
  echo "[INFO] Starting MyWiki Studio..."
  nohup "${VAULT_ROOT}/assistant-studio/scripts/start.sh" >/tmp/mywiki-studio.log 2>&1 &
  sleep 2
fi

# 2. Set up USB adb reverse tunnels if Xiaomi 14 is connected
if [[ -x "${ADB}" ]] && "${ADB}" devices | grep -q "^${SERIAL}[[:space:]]\+device"; then
  "${ADB}" -s "${SERIAL}" reverse "tcp:${STUDIO_PORT}" "tcp:${STUDIO_PORT}"
  "${ADB}" -s "${SERIAL}" reverse tcp:8787 tcp:8787
  "${ADB}" -s "${SERIAL}" reverse tcp:22000 tcp:22000
  echo "[OK] USB adb reverse ready on ${SERIAL}: 8790 (MyWiki), 8787 (Northstar), 22000 (Syncthing)"
else
  echo "[WARN] Device ${SERIAL} not connected via USB; skipping adb reverse."
fi

# 3. Start LAN / Bluetooth PAN proxy (0.0.0.0:8791 -> 127.0.0.1:8790)
if lsof -iTCP:"${PROXY_PORT}" -sTCP:LISTEN -P -n >/dev/null 2>&1; then
  echo "[OK] LAN/Bluetooth proxy already listening on :${PROXY_PORT}"
else
  nohup node "${SCRIPT_DIR}/lan-proxy.mjs" >/tmp/mywiki-lan-proxy.log 2>&1 &
  sleep 1
  cat /tmp/mywiki-lan-proxy.log || true
fi

# 4. Print reachable IPs (Wi-Fi + Bluetooth PAN)
echo "==> Reachable Mac addresses for Xiaomi 14:"
ifconfig | awk '/^[a-z0-9]+:/{iface=$1} /inet / && !/127\.0\.0\.1/{print "  " iface " http://" $2 ":'"${PROXY_PORT}"'"}'
