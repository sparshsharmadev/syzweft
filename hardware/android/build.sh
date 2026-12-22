#!/usr/bin/env bash
set -euo pipefail

sdk=${ANDROID_SDK_ROOT:-${ANDROID_HOME:?Set ANDROID_HOME or ANDROID_SDK_ROOT}}
tools="$sdk/build-tools/${SYZWEFT_ANDROID_BUILD_TOOLS:-37.0.0}"
platform="$sdk/platforms/android-36/android.jar"
source_dir=$(cd -- "$(dirname -- "$0")" && pwd)
mkdir -p "${1:?Supply a build output directory}"
output=$(cd -- "$1" && pwd)
native=$(realpath -- "${2:?Supply the Android libsyzweft.so}")
# Android ELF e_machine (little endian). Match the packaged ABI to the actual JNI build.
case "$(od -An -tx1 -j18 -N2 "$native" | tr -d '[:space:]')" in
    b700) abi=arm64-v8a ;;
    3e00) abi=x86_64 ;;
    *) echo "Expected an arm64 or x86_64 Android library" >&2; exit 1 ;;
esac
java_bin=""
if [[ -n ${JAVA_HOME:-} ]]; then
    java_bin="$JAVA_HOME/bin/"
    export JAVA_HOME
    export PATH="$JAVA_HOME/bin:$PATH"
fi

mkdir -p "$output/classes" "$output/dex" "$output/apk-files/lib/$abi" "$output/generated"
"$tools/aapt2" compile --dir "$source_dir/res" -o "$output/resources.zip"
mkdir -p "$output/assets"
media_dir="$source_dir/../../ui"
cp "$media_dir"/Inter.ttf "$media_dir"/Inter-OFL.txt "$media_dir"/tokens.css "$media_dir"/media.html "$media_dir"/media.js "$media_dir"/media.css "$media_dir"/media-mobile.js "$output/assets/"
manifest="$source_dir/AndroidManifest.xml"
link_options=()
if [[ ${SYZWEFT_E2E:-0} == 1 ]]; then
    # Isolated E2E test sandbox so preview and release user data remain untouched.
    sed -e 's/android:label="Syzweft"/android:label="Syzweft E2E"/' \
        -e 's/android:name="\./android:name="dev.syzweft.signingtest./g' \
        -e 's/android:targetPackage="dev.syzweft.signingtest"/android:targetPackage="dev.syzweft.e2etest"/' \
        "$manifest" >"$output/AndroidManifest.xml"
    manifest="$output/AndroidManifest.xml"
    link_options+=(--rename-manifest-package dev.syzweft.e2etest)
elif [[ ${SYZWEFT_SIDE_BY_SIDE:-0} == 1 ]]; then
    # Keep the Java/JNI namespace while installing into a separate Android sandbox.
    sed -e 's/android:debuggable="true"/android:debuggable="false"/' \
        -e '/<instrumentation /, /android:targetPackage=/d' \
        -e 's/android:label="Syzweft"/android:label="Syzweft Preview"/' \
        -e 's/android:name="\./android:name="dev.syzweft.signingtest./g' \
        -e 's/android:targetPackage="dev.syzweft.signingtest"/android:targetPackage="dev.syzweft.preview"/' \
        "$manifest" >"$output/AndroidManifest.xml"
    manifest="$output/AndroidManifest.xml"
    link_options+=(--rename-manifest-package dev.syzweft.preview)
fi
"$tools/aapt2" link -A "$output/assets" -I "$platform" --manifest "$manifest" "${link_options[@]}" "$output/resources.zip" \
    --java "$output/generated" --min-sdk-version 31 --target-sdk-version 36 -o "$output/unsigned.apk"
"${java_bin}javac" --release 8 -cp "$platform" -d "$output/classes" "$source_dir"/*.java \
    "$output/generated/dev/syzweft/signingtest/R.java"
"$tools/d8" --min-api 31 --lib "$platform" --output "$output/dex" \
    "$output/classes/dev/syzweft/signingtest/"*.class
zip -q -j "$output/unsigned.apk" "$output/dex/classes.dex"
cp -- "$native" "$output/apk-files/lib/$abi/libsyzweft.so"
(cd -- "$output/apk-files" && zip -q "$output/unsigned.apk" "lib/$abi/libsyzweft.so")
"$tools/zipalign" -f 4 "$output/unsigned.apk" "$output/aligned.apk"

# Keep the local test signing key across installs to preserve Keystore access.
if [[ ! -f "$output/test-apk.jks" ]]; then
    "${java_bin}keytool" -genkeypair -keystore "$output/test-apk.jks" -alias syzweft-test \
        -storetype PKCS12 -storepass android -keypass android \
        -dname "CN=Syzweft Local Test" -keyalg RSA -keysize 2048 -validity 365
fi
"$tools/apksigner" sign --ks "$output/test-apk.jks" --ks-pass pass:android \
    --ks-key-alias syzweft-test --out "$output/syzweft-debug.apk" "$output/aligned.apk"
"$tools/apksigner" verify "$output/syzweft-debug.apk"
printf '%s\n' "$output/syzweft-debug.apk"
