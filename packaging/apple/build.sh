#!/bin/bash
set -eu
app=stage/Syzweft.app
mkdir -p "$app" artifacts
icon=hardware/android/res/drawable-nodpi/syzweft_notification.png
if [[ "$PLATFORM" == iOS ]]; then
  root=$app
  resources=$app
  label=iOS-Simulator-arm64
  sdk=iphonesimulator
  arch=arm64-apple-ios17.0-simulator
  if [[ "$TARGET" == aarch64-apple-ios ]]; then
    label=iOS-device-unsigned
    sdk=iphoneos
    arch=arm64-apple-ios17.0
  fi
  xcrun --sdk "$sdk" swiftc -parse-as-library -swift-version 5 -target "$arch" -sdk "$(xcrun --sdk "$sdk" --show-sdk-path)" packaging/apple/Syzweft.swift native/libsyzweft.a -framework SystemConfiguration -framework Security -framework CoreFoundation -framework Network -lc++ -lz -liconv -lresolv -o "$app/Syzweft"
  sips -z 120 120 "$icon" --out "$app/Icon@2x.png"
  sips -z 180 180 "$icon" --out "$app/Icon@3x.png"
else
  label=macOS-arm64
  root=$app/Contents
  resources=$root/Resources
  mkdir -p "$root/MacOS" "$resources" stage/Icon.iconset
  cp native/syzweft-desktop "$root/MacOS/"
  chmod +x "$root/MacOS/syzweft-desktop"
  swiftc -parse-as-library -swift-version 5 -target arm64-apple-macosx14.0 packaging/apple/Syzweft.swift -o "$root/MacOS/Syzweft"
  for size in 16 32 128 256 512; do
    sips -z "$size" "$size" "$icon" --out "stage/Icon.iconset/icon_${size}x${size}.png"
    sips -z "$((size*2))" "$((size*2))" "$icon" --out "stage/Icon.iconset/icon_${size}x${size}@2x.png"
  done
  iconutil -c icns stage/Icon.iconset -o "$resources/Icon.icns"
fi
cp LICENSE ui/Inter-OFL.txt "$resources/"
python3 packaging/apple/plist.py "$root" "$PLATFORM" "$label"
plutil -lint "$root/Info.plist"
codesign --force --deep --sign - "$app"
codesign --verify --deep --strict "$app"
ditto -c -k --keepParent "$app" "artifacts/Syzweft-0.39-Preview-$label.zip"
