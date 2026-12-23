#!/usr/bin/env bash
set -euo pipefail

APP_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
BUILD_TOOLS="${SDK}/build-tools/34.0.0"
PLATFORM_JAR="${SDK}/platforms/android-34/android.jar"
OUT_DIR="${APP_DIR}/build"
KEYSTORE="${HOME}/.android/debug.keystore"
WEB_DIR="${APP_DIR}/../../assistant-studio/web"

npm --prefix "${WEB_DIR}" run build

mkdir -p "${OUT_DIR}/res_compiled" "${OUT_DIR}/gen" "${OUT_DIR}/classes" "${OUT_DIR}/dex"

echo "==> [1/5] Compiling resources with aapt2..."
"${BUILD_TOOLS}/aapt2" compile --dir "${APP_DIR}/res" -o "${OUT_DIR}/res_compiled/resources.zip"

echo "==> [2/5] Linking resources & generating R.java..."
"${BUILD_TOOLS}/aapt2" link \
  -I "${PLATFORM_JAR}" \
  --manifest "${APP_DIR}/AndroidManifest.xml" \
  -A "${WEB_DIR}/dist" \
  --java "${OUT_DIR}/gen" \
  -o "${OUT_DIR}/app-unaligned.apk" \
  "${OUT_DIR}/res_compiled/resources.zip"

echo "==> [3/5] Compiling Java sources..."
JAVA_FILES=("${OUT_DIR}/gen/com/leocham/mywiki/R.java")
while IFS= read -r -d '' f; do
  JAVA_FILES+=("$f")
done < <(find "${APP_DIR}/src" -name "*.java" -print0)

javac --release 11 \
  -classpath "${PLATFORM_JAR}" \
  -d "${OUT_DIR}/classes" \
  "${JAVA_FILES[@]}"

echo "==> [4/5] Converting bytecode to DEX with d8..."
CLASS_FILES=()
while IFS= read -r -d '' f; do
  CLASS_FILES+=("$f")
done < <(find "${OUT_DIR}/classes" -name "*.class" -print0)

"${BUILD_TOOLS}/d8" \
  --lib "${PLATFORM_JAR}" \
  --min-api 26 \
  --output "${OUT_DIR}/dex" \
  "${CLASS_FILES[@]}"

echo "==> [5/5] Packaging, aligning, and signing APK..."
(cd "${OUT_DIR}/dex" && zip -q -u "${OUT_DIR}/app-unaligned.apk" classes.dex)
"${BUILD_TOOLS}/zipalign" -f -p 4 "${OUT_DIR}/app-unaligned.apk" "${OUT_DIR}/mywiki-mobile-aligned.apk"

if [[ ! -f "${KEYSTORE}" ]]; then
  mkdir -p "$(dirname "${KEYSTORE}")"
  keytool -genkeypair -v -keystore "${KEYSTORE}" \
    -storepass android -alias androiddebugkey -keypass android \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1
fi

"${BUILD_TOOLS}/apksigner" sign \
  --ks "${KEYSTORE}" \
  --ks-pass pass:android \
  --key-pass pass:android \
  --ks-key-alias androiddebugkey \
  --out "${OUT_DIR}/mywiki-mobile.apk" \
  "${OUT_DIR}/mywiki-mobile-aligned.apk"

"${BUILD_TOOLS}/apksigner" verify "${OUT_DIR}/mywiki-mobile.apk"
ls -lh "${OUT_DIR}/mywiki-mobile.apk"
echo "[OK] Built signed APK: ${OUT_DIR}/mywiki-mobile.apk"
