#!/usr/bin/env bash
# 니어4050 「파크 야디지북」 안드로이드 APK 빌드
#
# 필요한 것: JDK 17(javac, keytool, jarsigner), Android SDK build-tools + platform,
#            python3 (dex 를 APK 에 넣을 때 zipfile 만 사용)
#
#   ANDROID_SDK_ROOT=/path/to/sdk ./build.sh
#
# 결과: android/build/파크-야디지북.apk (서명된 release APK)
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/.." && pwd)"

SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
if [ -z "$SDK" ] || [ ! -d "$SDK" ]; then
  echo "ANDROID_SDK_ROOT(또는 ANDROID_HOME)를 안드로이드 SDK 경로로 지정하세요." >&2
  exit 1
fi

BUILD_TOOLS_VERSION="${BUILD_TOOLS_VERSION:-34.0.0}"
PLATFORM_VERSION="${PLATFORM_VERSION:-android-34}"
VERSION_CODE="${VERSION_CODE:-26}"
VERSION_NAME="${VERSION_NAME:-1.25}"

BT="$SDK/build-tools/$BUILD_TOOLS_VERSION"
ANDROID_JAR="$SDK/platforms/$PLATFORM_VERSION/android.jar"
if [ ! -x "$BT/aapt2" ] || [ ! -f "$ANDROID_JAR" ]; then
  echo "SDK 에 build-tools $BUILD_TOOLS_VERSION / platform $PLATFORM_VERSION 가 필요합니다." >&2
  exit 1
fi

OUT="$HERE/build"
ASSETS="$HERE/assets"
KS_DIR="$HERE/keystore"
KS="$KS_DIR/parkyardage.jks"
KS_PASS="${KS_PASS:-parkyardage}"
KS_ALIAS="${KS_ALIAS:-parkyardage}"
APK_OUT="${APK_OUT:-$OUT/파크-야디지북.apk}"

rm -rf "$OUT"
mkdir -p "$OUT/gen" "$OUT/classes" "$OUT/dex" "$ASSETS"

echo "== 1/7 웹 자산 준비 (저장소 루트 index.html · 아이콘)"
cp "$REPO/index.html" "$ASSETS/index.html"
cp "$REPO/manifest.webmanifest" "$ASSETS/manifest.webmanifest"
cp "$REPO/icon-192.png" "$ASSETS/icon-192.png"
cp "$REPO/icon-512.png" "$ASSETS/icon-512.png"
# 밀양삼문동 최신 데이터(36홀 메모 + 티박스 사진 36장) — 페이지가 fetch 로 읽는다
if [ -f "$REPO/seed_miryang.json" ]; then
  cp "$REPO/seed_miryang.json" "$ASSETS/seed_miryang.json"
else
  echo "seed_miryang.json 이 없습니다: $REPO" >&2
  exit 1
fi
# 대저2구장 A~D 36홀(공략거리·공략법, 2026-12-21) — 페이지가 fetch 로 읽어 없는 폰에만 더한다
if [ -f "$REPO/seed_daejeo2.json" ]; then
  cp "$REPO/seed_daejeo2.json" "$ASSETS/seed_daejeo2.json"
else
  echo "seed_daejeo2.json 이 없습니다: $REPO" >&2
  exit 1
fi
# sw.js 는 넣지 않는다: 앱은 자산을 직접 서빙하므로 서비스워커 캐시가 오히려 옛 화면을 붙잡는다.

echo "== 2/7 리소스 컴파일 (aapt2)"
"$BT/aapt2" compile --dir "$HERE/res" -o "$OUT/res.zip"

echo "== 3/7 리소스 링크 + AndroidManifest (aapt2 link)"
"$BT/aapt2" link \
  -o "$OUT/base.apk" \
  -I "$ANDROID_JAR" \
  --manifest "$HERE/AndroidManifest.xml" \
  -A "$ASSETS" \
  --java "$OUT/gen" \
  --min-sdk-version 24 \
  --target-sdk-version 34 \
  --version-code "$VERSION_CODE" \
  --version-name "$VERSION_NAME" \
  --replace-version \
  --auto-add-overlay \
  "$OUT/res.zip"

echo "== 4/7 자바 컴파일 (javac)"
find "$HERE/src" "$OUT/gen" -name '*.java' > "$OUT/sources.txt"
javac --release 8 -Xlint:-options -encoding UTF-8 \
  -classpath "$ANDROID_JAR" \
  -d "$OUT/classes" \
  @"$OUT/sources.txt"

echo "== 5/7 dex 변환 (d8)"
find "$OUT/classes" -name '*.class' -print0 > "$OUT/classes.txt"
"$BT/d8" --lib "$ANDROID_JAR" --min-api 24 --release \
  --output "$OUT/dex" \
  $(tr '\0' ' ' < "$OUT/classes.txt")

python3 - "$OUT/base.apk" "$OUT/dex/classes.dex" "$OUT/unsigned.apk" <<'PY'
import shutil, sys, zipfile
base, dex, out = sys.argv[1], sys.argv[2], sys.argv[3]
shutil.copyfile(base, out)
with zipfile.ZipFile(out, 'a', zipfile.ZIP_DEFLATED) as z:
    z.write(dex, 'classes.dex')
print('classes.dex 를 APK 에 넣었습니다.')
PY

echo "== 6/7 정렬 (zipalign)"
"$BT/zipalign" -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

echo "== 7/7 서명 (apksigner)"
if [ ! -f "$KS" ]; then
  echo "   서명 키가 없어 새로 만듭니다: $KS"
  echo "   (이 키를 잃으면 앱을 업데이트 설치할 수 없고, 지웠다 다시 깔아야 합니다)"
  mkdir -p "$KS_DIR"
  keytool -genkeypair -v \
    -keystore "$KS" \
    -alias "$KS_ALIAS" \
    -keyalg RSA -keysize 2048 -validity 10950 \
    -storepass "$KS_PASS" -keypass "$KS_PASS" \
    -dname "CN=Near4050, O=Near4050, C=KR" > /dev/null
fi

"$BT/apksigner" sign \
  --ks "$KS" \
  --ks-key-alias "$KS_ALIAS" \
  --ks-pass "pass:$KS_PASS" \
  --key-pass "pass:$KS_PASS" \
  --min-sdk-version 24 \
  --out "$APK_OUT" \
  "$OUT/aligned.apk"

"$BT/apksigner" verify --print-certs "$APK_OUT" | head -8

echo
echo "완료: $APK_OUT"
ls -lh "$APK_OUT"
