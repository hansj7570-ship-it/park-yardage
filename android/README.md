# 파크 야디지북 — 안드로이드 설치 파일(.apk)

저장소 루트의 웹앱(`index.html`)을 그대로 안에 담아, 인터넷 없이도 열리는 안드로이드 앱으로 감싼 것입니다.
플레이스토어를 거치지 않고 APK 파일을 폰에 직접 설치해 씁니다.

- 앱 이름: **파크 야디지북**
- 버전: 1.5 (versionCode 6) — 1.0~1.4 로 설치한 앱 위에 그대로 덮어 설치됩니다
- 패키지: `com.near4050.parkyardage`
- 최소 안드로이드: 7.0(API 24) / 대상: 14(API 34)

## 구조

```
android/
  AndroidManifest.xml                    앱 이름·아이콘·권한·MainActivity
  src/com/near4050/parkyardage/MainActivity.java
  res/                                   아이콘(mipmap), 색·테마
  tools/make_icons.py                    루트 icon-512.png → 런처 아이콘 생성
  build.sh                               APK 빌드 (aapt2 → javac → d8 → zipalign → apksigner)
  assets/                                빌드할 때 루트 index.html·아이콘을 복사 (커밋 안 함)
  keystore/                              서명 키 (커밋 안 함)
```

## 앱이 하는 일

- 앱에 들어 있는 `index.html` 을 WebView 로 띄운다. 자산은
  `https://appassets.androidplatform.net/index.html` 로 서빙한다
  (`file://` 대신 https 출처를 써야 `localStorage` 가 안정적으로 남는다).
- 사진 넣기·JSON 불러오기: `WebChromeClient.onShowFileChooser` 로 폰의 파일 선택기를 연다.
- 야디지 PNG 저장·JSON 백업 내보내기: 페이지가 `blob:` 링크를 누르는 순간을 가로채
  base64 로 바꿔 `AndroidBridge.saveFile()` 로 넘기고, 안드로이드가 **다운로드 폴더**에
  실제 파일로 저장한다("다운로드 폴더에 저장했어요 · 파일명" 안내가 뜬다).
- 화면이 저절로 꺼지지 않게(구장에서 사용) 화면 켜짐을 유지한다.
- 상단 **화면** 단추로 전체 크기(75~120%)와 도면 세로 비율(작게/보통/크게)을 바꾸고
  **화면 맞춤**으로 한 화면에 들어오게 맞춘다. 값은 앱 안에 저장된다.
- 1.5 부터 구장 관리(⚙) 패널이 #ydRoot 안에 들어가 화면 맨 아래에 「구장 관리 닫기」가
  글자로 드러나던 문제가 없어졌다(여분의 </div> 하나 제거).
- 1.4 부터 한 홀에 **사진1 · 사진2 · 사진3** 세 장을 넣고, 사진을 넣었을 때만
  도면 아래 `‹ 도면 · 사진1 · 사진2 · 사진3 ›` 줄이 생겨 좌우로 넘기며 본다
  (사진이 없으면 넘기지 않고 도면 그대로, 그리기·글자·홀컵을 만질 때는 넘기지 않는다).
  사진1은 예전에 저장한 사진 기록을 그대로 쓰고, 자리마다 필기·글자가 따로 저장된다.
  스코어표 기본 동반자 이름은 `동반자1`~`동반자4` 이다.
- 1.3 부터 구장을 추가·수정할 때 코스 수(1~4) 대신 **A·B·C·D 코스를 골라** 켜고 끈다
  (C·D만 있는 구장도 만들 수 있고, 이미 있는 코스의 야디지·그림·글자는 그대로 남는다).
  스코어표 「설정」 시트에는 구장명·동반자 이름을 한 번에 지우는 지우개가 붙었다.
- 1.2 부터 툴바의 **스코어표** 단추로 「파크골프 스코어표」가 같은 앱 안에서 열린다
  (한 페이지 안의 두 화면, iframe 아님). 스코어표 위 「← 야디지」로 돌아오고,
  안드로이드 뒤로가기도 앱을 닫지 않고 야디지북으로 돌아온다.
  스코어표 PNG 저장은 같은 saveFile 길로 다운로드 폴더에 들어가고,
  키패드 진동은 `AndroidBridge.haptic()`(VIBRATE)으로 울린다.
- 기기 설정의 글씨 크기(글꼴 확대)를 따라가지 않도록 WebView 글자 배율을 100% 로 고정하고,
  `useWideViewPort`·`loadWithOverviewMode` 로 화면 폭에 맞춰 띄운다.

## 빌드

JDK 17, Android SDK(build-tools 34.0.0 + platform android-34), python3 가 필요합니다.

```bash
ANDROID_SDK_ROOT=~/Android/Sdk ./build.sh
# 결과: android/build/파크-야디지북.apk
```

빌드 전에 저장소 루트의 `index.html` 을 고쳤다면 그대로 다시 빌드하면 됩니다
(빌드할 때마다 루트 파일을 복사합니다).

## 서명 키

`android/keystore/parkyardage.jks` (비밀번호 `parkyardage`, alias `parkyardage`).
처음 빌드할 때 없으면 `build.sh` 가 새로 만듭니다.

**이 키를 잃으면 같은 앱으로 업데이트 설치할 수 없습니다.** 새 키로 만든 APK 는
기존 앱을 지우고 다시 설치해야 하며, 그러면 앱 안에 저장한 야디지 기록도 함께 사라집니다.
그래서 키는 저장소에 올리지 않고 `.gitignore` 로 막아 두었습니다. 키를 옮겨 보관할 때는
`keystore/` 폴더를 통째로 복사하세요.

## GitHub Actions 로 자동 빌드하려면

이 저장소의 GitHub 연결에는 `workflows` 권한이 없어 `.github/workflows/` 파일을 푸시할 수
없습니다. 권한을 추가한 뒤 아래 워크플로를 `.github/workflows/build-apk.yml` 로 넣으면
푸시할 때마다 APK 아티팩트가 만들어집니다(별도 파일로 함께 전달).

## 기존 홈 화면 앱(PWA)의 기록 옮기기

APK 앱은 저장 공간이 새것이라, 크롬에 설치해 쓰던 야디지북의 기록은 자동으로 넘어오지 않습니다.

1. 기존 PWA 에서 **구장 파일로 저장**(JSON 백업)으로 내보낸다.
2. 그 파일을 폰으로 옮긴다(카카오톡 나에게 보내기·드라이브 등).
3. APK 앱에서 **불러오기**로 그 JSON 을 고른다.
