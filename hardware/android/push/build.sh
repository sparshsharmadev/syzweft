#!/usr/bin/env bash
# Package the existing arm64 JNI library with Android push delivery.
set -euo pipefail
root=$(cd "$(dirname "$0")"/../../.. && pwd)
src=$root/hardware/android
out=${1:?Output directory}
mkdir -p "$out"
out=$(cd "$out" && pwd)
main=$out/src/main
mkdir -p "$main/java" "$main/assets" "$main/jniLibs/arm64-v8a"
cp "$src"/push/*.gradle "$out/"
cp "${SYZWEFT_FIREBASE_CONFIG:?Supply Android Firebase client config}" "$out/google-services.json"
cp "$src"/*.java "$src"/push/*.java "$main/java/"
cp "$root"/ui/{Inter.ttf,Inter-OFL.txt,tokens.css,media.html,media.js,media.css,media-mobile.js} "$main/assets/"
cp "${2:?Supply arm64 JNI library}" "$main/jniLibs/arm64-v8a/libsyzweft.so"
cp -r "$src/res" "$main/"
sed -e 's/package="dev.syzweft.signingtest" //' \
    -e 's/android:debuggable="true" //' \
    -e '/<instrumentation /, /android:targetPackage=/d' \
    -e 's/android:label="Syzweft"/android:label="Syzweft Preview"/' \
    -e '/<application /, /android:allowBackup=/ { /android:allowBackup=/a\
        <service android:name=".PushService" android:exported="false"><intent-filter><action android:name="com.google.firebase.MESSAGING_EVENT" /></intent-filter></service>
}' "$src/AndroidManifest.xml" >"$main/AndroidManifest.xml"
"${GRADLE:-gradle}" --no-daemon --max-workers=2 -p "$out" -Dorg.gradle.jvmargs=-Xmx1024m assembleRelease
tools="$ANDROID_HOME/build-tools/${SYZWEFT_ANDROID_BUILD_TOOLS:-37.0.0}"
"$tools/apksigner" sign --ks "${SYZWEFT_PREVIEW_KEY:?Supply the existing preview test keystore}" \
  --ks-pass pass:android --ks-key-alias syzweft-test --key-pass pass:android \
  --out "$out/syzweft-debug.apk" "$out/build/outputs/apk/release/"*-unsigned.apk
"$tools/apksigner" verify "$out/syzweft-debug.apk"
