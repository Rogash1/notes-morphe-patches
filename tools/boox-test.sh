#!/bin/bash
# Build the bundle, patch Samsung Notes with the default patches + "BOOX native ink" as a side-by-side clone
# (package com.samsung.android.app.notes.boox, app name "Notes BOOX"), and install it on the device in $ADB_SERIAL.
# The regular Notes install is not touched. Usage: tools/boox-test.sh <notes.apk> [extra morphe-cli options...]
cd "$(dirname "$0")/.." || exit 1
APK=$(realpath "$1"); shift
PKG=${PKG:-com.samsung.android.app.notes.boox}
export ANDROID_HOME=${ANDROID_HOME:-$HOME/Android/Sdk} BUILD_TOOLS=${BUILD_TOOLS:-36.0.0} KOTLIN_VERSION=${KOTLIN_VERSION:-2.5.0} \
    KOTLIN_REFLECT_VERSION=${KOTLIN_REFLECT_VERSION:-2.4.21} COROUTINES_VERSION=${COROUTINES_VERSION:-1.11} \
    JAVA21=${JAVA21:-/usr/lib/jvm/java-21-openjdk-amd64/bin/java}
bash tools/build-local.sh >/dev/null || exit 1
[ -f tools/morphe-patches.mpp ] || gh release download -R MorpheApp/morphe-patches -p 'patches-*.mpp' -O tools/morphe-patches.mpp || exit 1
[ -f tools/test.keystore ] || keytool -genkeypair -keystore tools/test.keystore -storetype PKCS12 -alias morphe -keyalg RSA \
    -keysize 2048 -validity 10000 -storepass morphetest -keypass morphetest -dname "CN=Notes patches test" || exit 1
ENABLE=()
for p in "Samsung framework compatibility" "Manifest compatibility" "Crash fixes" "Treat as pen device" \
    "Finger drawing" "Pen button actions" "Backup to folder" "Folder sync" "Samsung account sign-in" \
    "Turn off telemetry" "System file picker" "Note fonts" "Branding" "BOOX native ink"; do ENABLE+=(-e "$p"); done
mkdir -p out
$JAVA21 -Xmx6g -jar tools/morphe-cli.jar patch --exclusive \
    -p build/notes-patches.mpp "${ENABLE[@]}" -O appName="Notes BOOX" "$@" \
    -p tools/morphe-patches.mpp -e "Clone app" -O packageName=$PKG \
    --striplibs=arm64-v8a --keystore=tools/test.keystore --keystore-password=morphetest \
    --keystore-entry-alias=morphe --keystore-entry-password=morphetest \
    -t build/tmp -r out/result.json -o out/notes-boox.apk "$APK" 2>&1 | grep -E "Applied|SEVERE|ERROR|Failed|Saved" || true
rm -rf build/tmp
grep -q '"success" *: *true' out/result.json || { echo "patching failed, see out/result.json"; exit 1; }
adb ${ADB_SERIAL:+-s $ADB_SERIAL} install -r out/notes-boox.apk
