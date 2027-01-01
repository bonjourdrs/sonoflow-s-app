#!/usr/bin/env bash
# 耳机控制（1MORE SonoFlow S / OPPO Enco Air4 Pro / realme Buds Air 5 Pro）独立 App 构建脚本（aapt2 + javac + d8 + zipalign + apksigner，无 Gradle / 无第三方依赖）
set -euo pipefail
cd "$(dirname "$0")"
die() { echo "ERROR: $*" >&2; exit 1; }

JDK="${JDK17:-${JAVA_HOME:-}}"
SDK="${ANDROID_SDK:-${ANDROID_HOME:-}}"
[ -n "$JDK" ] || die "请设置 JDK17 或 JAVA_HOME 指向 JDK 17"
[ -n "$SDK" ] || die "请设置 ANDROID_SDK 或 ANDROID_HOME 指向 Android SDK"
ANDROID_PLATFORM="${ANDROID_PLATFORM:-android-33}"
BUILD_TOOLS_VERSION="${BUILD_TOOLS_VERSION:-33.0.2}"
AJAR="$SDK/platforms/$ANDROID_PLATFORM/android.jar"
BT="$SDK/build-tools/$BUILD_TOOLS_VERSION"
[ -x "$JDK/bin/javac" ] || die "JDK 无效：$JDK"
[ -f "$AJAR" ] || die "缺少 Android 平台：$AJAR"
[ -x "$BT/aapt2" ] || die "缺少 build-tools：$BT"

VERSION="1.6.0"
OUT_NAME="HeadsetControl-v${VERSION}.apk"
KEYSTORE="${SONO_KEYSTORE:-sonoflow.keystore}"
KEY_ALIAS="${SONO_KEY_ALIAS:-sonoflow}"
export SONO_KEYSTORE_PASS="${SONO_KEYSTORE_PASS:-sonoflow-s-app}"
KEY_PASS="$SONO_KEYSTORE_PASS"

rm -rf build
mkdir -p build/classes build/dex build/gen build/assets-stage

echo "[1/6] 复制资源与前端资产"
cp -a assets/. build/assets-stage/

echo "[2/6] aapt2 compile/link"
"$BT/aapt2" compile --dir res -o build/res.zip
"$BT/aapt2" link -o build/app-unsigned.apk -I "$AJAR" --manifest AndroidManifest.xml \
  --min-sdk-version 26 --target-sdk-version 33 --java build/gen -A build/assets-stage build/res.zip

echo "[3/6] javac"
"$JDK/bin/javac" -encoding UTF-8 -source 8 -target 8 -Xlint:deprecation -classpath "$AJAR" \
  -d build/classes $(find src build/gen -name '*.java')

echo "[4/6] d8 + 打包"
"$BT/d8" --lib "$AJAR" --min-api 26 --output build/dex $(find build/classes -name '*.class')
cp build/app-unsigned.apk build/app-withdex.apk
zip -q -j build/app-withdex.apk build/dex/classes.dex
"$BT/zipalign" -f -p 4 build/app-withdex.apk build/app-aligned.apk

echo "[5/6] 签名"
if [ ! -f "$KEYSTORE" ]; then
  "$JDK/bin/keytool" -genkeypair -keystore "$KEYSTORE" -alias "$KEY_ALIAS" -keyalg RSA -keysize 2048 \
    -validity 36500 -storepass "$KEY_PASS" -keypass "$KEY_PASS" \
    -dname "CN=SonoFlow S, OU=Personal, O=Personal, C=CN" >/dev/null 2>&1 \
    || die "生成 keystore 失败"
fi
"$BT/apksigner" sign --ks "$KEYSTORE" --ks-pass "env:SONO_KEYSTORE_PASS" --key-pass "env:SONO_KEYSTORE_PASS" \
  --ks-key-alias "$KEY_ALIAS" --out build/app-signed.apk build/app-aligned.apk
cp build/app-signed.apk "$OUT_NAME"

echo "[6/6] 自检"
"$BT/apksigner" verify "$OUT_NAME"
BADGING="$("$BT/aapt2" dump badging "$OUT_NAME")"
echo "$BADGING" | grep -q "package: name='com.doubao.sonoflow.app'" || die "包名不正确"
echo "$BADGING" | grep -q "application-label:'耳机控制'" || die "应用名不正确"
if echo "$BADGING" | grep -q "android.permission.INTERNET"; then die "不应申请 INTERNET 权限"; fi
echo "$BADGING" | grep -q "android.permission.BLUETOOTH_CONNECT" || die "缺少 BLUETOOTH_CONNECT"
echo "$BADGING" | grep -q "android.permission.BLUETOOTH_SCAN" || die "缺少 BLUETOOTH_SCAN"
unzip -Z1 "$OUT_NAME" | grep -q '^assets/public/index.html$' || die "缺少前端首页"
unzip -Z1 "$OUT_NAME" | grep -q '^assets/public/img/headphones.png$' || die "缺少 1MORE 产品图"
unzip -Z1 "$OUT_NAME" | grep -q '^assets/public/img/enco_air4_pro.png$' || die "缺少 OPPO 产品图"
unzip -Z1 "$OUT_NAME" | grep -q '^assets/public/img/realme_buds_air5_pro.png$' || die "缺少 realme 产品图"
SHA256="$(sha256sum "$OUT_NAME" | awk '{print $1}')"
SIZE="$(stat -c%s "$OUT_NAME")"
echo "OK: $(pwd)/$OUT_NAME  (${SIZE} bytes, sha256 ${SHA256})"
