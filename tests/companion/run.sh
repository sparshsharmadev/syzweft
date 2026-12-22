#!/usr/bin/env bash
# Use only with a connected test phone and the matching ARM build.
set -euo pipefail
cd "$(dirname "$0")/../.."
: "${ANDROID_SERIAL:?Select a test phone with ANDROID_SERIAL}"
: "${ANDROID_HOME:?Set ANDROID_HOME to the SDK directory}"
export PATH="$ANDROID_HOME/platform-tools:$PATH"
pkg=dev.syzweft.e2etest
adb get-state
packages=$(adb shell pm list packages --user 0 "$pkg")
if [[ "$packages" == *"package:$pkg"* ]]; then
  echo "Existing test installation found. Refusing to replace it." >&2
  exit 1
fi
test -x target/debug/syzweft-desktop
native=${SYZWEFT_NATIVE:-target/preview-android/libsyzweft.so}
test -f "$native"
mkdir -p target/link-qa/hardware
cp -r hardware/android target/link-qa/hardware/
ln -snf ../../ui target/link-qa/ui
cp tests/companion/SigningTest.java target/link-qa/hardware/android/
SYZWEFT_E2E=1 bash target/link-qa/hardware/android/build.sh target/link-qa/out "$native"
adb install --user 0 --no-incremental target/link-qa/out/syzweft-debug.apk
trap 'adb uninstall --user 0 "$pkg"' EXIT
node tests/companion/link.cjs
