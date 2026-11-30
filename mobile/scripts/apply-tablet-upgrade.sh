#!/usr/bin/env bash
# apply-tablet-upgrade.sh
# One-command deployment to Huawei MatePad 11.5"S (serial 39HUN24605G02629):
#   1. Installs MyWiki Android APK v2.1.0-tablet (splash boot screen + native WallpaperManager)
#   2. Syncs updated Vault scripts, frontend dist, and live NASDAQ/SPX/BRK.B K-line wallpapers
#   3. Safely debloats non-essential Huawei user apps (strictly preserving WebView, M-Pencil, SLE, EasyGo, Dock)
#   4. Installs librsvg in Termux so tablet can auto-regenerate PNG K-line wallpapers standalone
#   5. Restarts :8791 Longbridge Bridge + :8790 MyWiki Node server and applies the K-line wallpaper
set -euo pipefail

ADB="${ADB:-$HOME/Library/Android/sdk/platform-tools/adb}"
SERIAL="${1:-39HUN24605G02629}"
VAULT="/Users/leocham/Documents/my-wiki"

if ! "$ADB" -s "$SERIAL" get-state >/dev/null 2>&1; then
  echo "[ERR] MatePad ($SERIAL) 未通过 USB 连接，请先插上数据线并开启 USB 调试。" >&2
  exit 1
fi

echo "==> [1/6] Generating fresh live NASDAQ / S&P 500 / Berkshire K-line wallpapers..."
python3 "$VAULT/mobile/scripts/generate_kline_wallpaper.py" --mode both

echo "==> [2/6] Pushing updated scripts, frontend dist, and wallpapers to tablet..."
for rel in \
  mobile/scripts/termux-mywiki-server.mjs \
  mobile/scripts/lb_bridge_server.py \
  mobile/scripts/generate_kline_wallpaper.py \
  mobile/scripts/termux-setup.sh \
  task/script/fetch_gmail.py \
  task/script/sync_calendars.py \
  task/script/sync_google.py \
  task/script/send_gmail_brief.py \
  task/script/generate_today.py; do
  "$ADB" -s "$SERIAL" push "$VAULT/$rel" "/sdcard/Documents/my-wiki/$rel" >/dev/null
done

"$ADB" -s "$SERIAL" shell "mkdir -p /sdcard/Documents/my-wiki/mobile/cache/wallpapers /sdcard/Documents/my-wiki/assistant-studio/web"
"$ADB" -s "$SERIAL" push "$VAULT/mobile/cache/wallpapers/kline-wallpaper-landscape.png" /sdcard/Documents/my-wiki/mobile/cache/wallpapers/kline-wallpaper-landscape.png >/dev/null
"$ADB" -s "$SERIAL" push "$VAULT/mobile/cache/wallpapers/kline-wallpaper-portrait.png" /sdcard/Documents/my-wiki/mobile/cache/wallpapers/kline-wallpaper-portrait.png >/dev/null
"$ADB" -s "$SERIAL" push "$VAULT/mobile/cache/wallpapers/kline-wallpaper-landscape.svg" /sdcard/Documents/my-wiki/mobile/cache/wallpapers/kline-wallpaper-landscape.svg >/dev/null
"$ADB" -s "$SERIAL" push "$VAULT/mobile/cache/wallpapers/kline-wallpaper-portrait.svg" /sdcard/Documents/my-wiki/mobile/cache/wallpapers/kline-wallpaper-portrait.svg >/dev/null
"$ADB" -s "$SERIAL" push "$VAULT/assistant-studio/web/dist" /sdcard/Documents/my-wiki/assistant-studio/web/ >/dev/null

echo "==> [3/6] Installing MyWiki Android APK v2.1.0-tablet..."
"$ADB" -s "$SERIAL" install -r --no-incremental "$VAULT/mobile/android-app/build/mywiki-mobile.apk"

echo "==> [4/6] Safely removing remaining non-essential Huawei user bloatware (preserving WebView/M-Pencil/SLE/EasyGo/Dock)..."
# NEVER touch: com.huawei.webview, hiwrite, hwbluetoothpencilmanager, stylus.floatmenu, sle, easygo, ohos.hiwindow, hwdockbar, launcher
BLOAT_PKGS=(
  com.huawei.browser
  com.huawei.himovie
  com.huawei.music
  com.huawei.hwread.dz
  com.huawei.wallet
  com.huawei.health
  com.huawei.tips
  com.huawei.gamebox
  com.huawei.search
  com.huawei.compass
  com.huawei.mirror
  com.huawei.soundrecorder
  com.huawei.scanner
  com.huawei.vassistant
  com.huawei.lives
  com.huawei.parentcontrol
  com.huawei.hifolder
  com.huawei.phoneservice
  com.huawei.mycenter
  com.huawei.android.totemweather
)
for pkg in "${BLOAT_PKGS[@]}"; do
  if "$ADB" -s "$SERIAL" shell "pm list packages -e $pkg" 2>/dev/null | grep -q "$pkg"; then
    "$ADB" -s "$SERIAL" shell "pm uninstall --user 0 $pkg || pm disable-user --user 0 $pkg" 2>/dev/null || true
    echo "  removed/disabled: $pkg"
  fi
done

echo "==> [5/6] Installing librsvg in Termux & restarting :8791/:8790 daemons..."
cat << 'TEOF' > /tmp/tablet_post_upgrade.sh
#!/data/data/com.termux/files/usr/bin/bash
OUT=/sdcard/Download/tablet_post_upgrade.out
{
  export DEBIAN_FRONTEND=noninteractive
  apt-get update -y >/dev/null 2>&1 || true
  apt-get install -y -o Dpkg::Options::="--force-confdef" -o Dpkg::Options::="--force-confold" librsvg 2>&1 | tail -n 6 || true
  which rsvg-convert 2>&1 || command -v rsvg-convert || true
  "$HOME/bin/mywiki-daemon-start"
  sleep 2
  curl -fsS http://127.0.0.1:8790/api/health | head -c 260; echo ""
  curl -fsS http://127.0.0.1:8790/api/invest/health; echo ""
  echo "=== UPGRADE_DONE ==="
} > "$OUT" 2>&1
TEOF
"$ADB" -s "$SERIAL" push /tmp/tablet_post_upgrade.sh /sdcard/Download/tablet_post_upgrade.sh >/dev/null
rm -f /tmp/tablet_post_upgrade.sh
"$ADB" -s "$SERIAL" shell "rm -f /sdcard/Download/tablet_post_upgrade.out"
"$ADB" -s "$SERIAL" shell "am start -n com.termux/.app.TermuxActivity >/dev/null; sleep 1.2; input keyevent 123; input text 'bash%s/sdcard/Download/tablet_post_upgrade.sh'; input keyevent 66"
for i in $(seq 1 60); do
  if "$ADB" -s "$SERIAL" shell "grep -q '=== UPGRADE_DONE ===' /sdcard/Download/tablet_post_upgrade.out 2>/dev/null"; then
    break
  fi
  sleep 1
done
"$ADB" -s "$SERIAL" shell "cat /sdcard/Download/tablet_post_upgrade.out 2>/dev/null || true"
"$ADB" -s "$SERIAL" shell "rm -f /sdcard/Download/tablet_post_upgrade.sh /sdcard/Download/tablet_post_upgrade.out"

echo "==> [6/6] Applying live NASDAQ / S&P 500 / Berkshire K-line wallpaper to Home + Lockscreen..."
"$ADB" -s "$SERIAL" shell "am start -n com.leocham.mywiki/.MainActivity -a com.leocham.mywiki.ACTION_APPLY_KLINE_WALLPAPER --es mode landscape --ez lockscreen true --ez refresh false"
sleep 2
echo "[OK] MatePad upgrade, bloatware cleanup, and live K-line wallpaper complete!"
