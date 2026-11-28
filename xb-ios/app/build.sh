#!/bin/bash
# 在 Mac 上建 iPad 版 XenoBrex（不用 Xcode 專案）。在 xenobrex/ 根目錄或任何地方執行皆可。
#   ./xb-ios/app/build.sh sim     → xb-ios/build/XenoBrex.app（iOS 模擬器，只限 Apple Silicon Mac：iosSimulatorArm64；debug）
#   ./xb-ios/app/build.sh device  → xb-ios/build/XenoBrex.ipa（實機 arm64，release，未簽章：用 Sideloadly／AltStore 以自己的 Apple ID 簽後安裝）
# 定義檔與金鑰不放進 App：使用者在 App 裡匯入自己的 XTune 安裝檔。
set -euo pipefail
cd "$(dirname "$0")/../.."
[ -f ~/tools/rx-toolchain/env.sh ] && source ~/tools/rx-toolchain/env.sh
MODE=${1:-sim}
if [ "$MODE" = device ]; then
  KT=IosArm64; BUILD=Release; SDKNAME=iphoneos; TRIPLE=arm64-apple-ios15.0; PLATFORM=iphoneos
elif [ "$(uname -m)" = x86_64 ]; then
  # Compose Multiplatform 1.12 起不提供 iosX64，Intel Mac 只能建實機版（device）
  echo "Intel Mac 不支援 iOS 模擬器版，請改用 ./xb-ios/app/build.sh device" >&2; exit 1
else
  KT=IosSimulatorArm64; BUILD=Debug; SDKNAME=iphonesimulator; TRIPLE=arm64-apple-ios15.0-simulator; PLATFORM=iphonesimulator
fi
./gradlew --no-daemon -q :xb-app:link${BUILD}Framework$KT :xb-app:versionResource
FW=$(ls -d xb-app/build/bin/*/$(echo $BUILD | tr A-Z a-z)Framework/XenoBrexKit.framework | grep -i "/${KT}/" | head -1)
OUT=xb-ios/build/XenoBrex.app
rm -rf "$OUT"; mkdir -p "$OUT/Frameworks"
cp -R "$FW" "$OUT/Frameworks/"
cp xb-ios/app/Info.plist "$OUT/"
# 版本跟桌面版同一個來源（gradle.properties 的 xb.version）
VERSION=$(sed -n 's/^xb.version=//p' gradle.properties)
/usr/libexec/PlistBuddy -c "Set :CFBundleShortVersionString $VERSION" "$OUT/Info.plist"

# 資源：介面文字、數字字型、版本檔、授權（程式從 bundle 的 resourcePath 讀，見 Platform.ios.kt）
RES=xb-app/src/jvmMain/resources
cp -R "$RES/i18n" "$RES/font" "$RES/licenses" "$OUT/"
cp xb-app/build/generated/xbVersion/xb-version.properties "$OUT/"
for f in LICENSE ../../oss/gpl-3.0.txt; do [ -f "$f" ] && { cp "$f" "$OUT/LICENSE"; break; }; done

# 圖示：asset catalog 編成 Assets.car，並把 actool 產生的 CFBundleIcons 併進 Info.plist
PARTIAL=xb-ios/build/assets-partial.plist
xcrun actool xb-ios/app/Assets.xcassets --compile "$OUT" --platform $PLATFORM --minimum-deployment-target 15.0 \
  --target-device ipad --app-icon AppIcon --output-partial-info-plist "$PARTIAL" \
  --output-format human-readable-text --notices --warnings >/dev/null
/usr/libexec/PlistBuddy -c "Merge $PARTIAL" "$OUT/Info.plist" >/dev/null

SDK=$(xcrun --sdk $SDKNAME --show-sdk-path)
xcrun --sdk $SDKNAME swiftc -parse-as-library -sdk "$SDK" -target "$TRIPLE" $([ $BUILD = Release ] && echo -O) \
  -F "$(dirname "$FW")" -framework XenoBrexKit -Xlinker -rpath -Xlinker @executable_path/Frameworks \
  xb-ios/app/main.swift -o "$OUT/XenoBrex"

if [ "$MODE" = device ]; then
  # 不簽：簽章由安裝工具用使用者自己的 Apple ID 做
  rm -rf xb-ios/build/Payload xb-ios/build/XenoBrex.ipa
  mkdir -p xb-ios/build/Payload && cp -R "$OUT" xb-ios/build/Payload/
  (cd xb-ios/build && zip -qry XenoBrex.ipa Payload && rm -rf Payload)
  echo "BUILT xb-ios/build/XenoBrex.ipa"
else
  codesign --force --sign - "$OUT/Frameworks/XenoBrexKit.framework"
  codesign --force --sign - "$OUT"
  echo "BUILT $OUT"
fi
