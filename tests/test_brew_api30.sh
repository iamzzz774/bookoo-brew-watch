#!/bin/sh
set -eu

ROOT=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)
SDK=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}
TOOLS="$SDK/build-tools/35.0.0"
API="$SDK/platforms/android-35/android.jar"
if [ -z "${JAVA_HOME:-}" ] && [ -x /usr/libexec/java_home ]; then JAVA_HOME=$(/usr/libexec/java_home -v 17); fi
JAVA_BIN=${JAVA_HOME:+$JAVA_HOME/bin/}
SCRATCH=${BREW_TEST_SCRATCH:-$ROOT/build/test-tmp}
ADB="$SDK/platform-tools/adb"
PACKAGE=coffee.bookoo.brew.watch.localtest
RUNNER=coffee.bookoo.brew.watch.test_brew_api30
SERIAL=${1:-}
case "$SERIAL" in emulator-[0-9]*) ;; *) printf 'Usage: sh tests/test_brew_api30.sh emulator-PORT\n' >&2; exit 2;; esac
[ "$#" -eq 1 ] || exit 2
[ "$("$ADB" -s "$SERIAL" shell getprop ro.kernel.qemu | tr -d '\r')" = 1 ] || exit 2
[ "$("$ADB" -s "$SERIAL" shell getprop ro.build.version.sdk | tr -d '\r')" = 30 ] || exit 2
[ "$("$ADB" -s "$SERIAL" shell getprop sys.boot_completed | tr -d '\r')" = 1 ] || exit 2
if [ -n "$("$ADB" -s "$SERIAL" shell pm path "$PACKAGE")" ]; then
    printf 'Refusing to replace an existing test package.\n' >&2
    exit 2
fi
mkdir -p "$SCRATCH"
WORK=$(mktemp -d "$SCRATCH/brew-api30.XXXXXXXX")
INSTALLED=no
cleanup() {
    if [ "$INSTALLED" = yes ]; then "$ADB" -s "$SERIAL" uninstall "$PACKAGE" >/dev/null || true; fi
    rm -rf "$WORK"
}
trap cleanup EXIT
umask 077
mkdir -p "$WORK/classes" "$WORK/dex"
printf '%s\n' \
    "<manifest xmlns:android=\"http://schemas.android.com/apk/res/android\" package=\"$PACKAGE\">" \
    '  <uses-sdk android:minSdkVersion="30" android:targetSdkVersion="30" />' \
    '  <application android:label="Synthetic brew tests" android:allowBackup="false" />' \
    "  <instrumentation android:name=\"$RUNNER\" android:targetPackage=\"$PACKAGE\" />" \
    '</manifest>' > "$WORK/AndroidManifest.xml"
SRC="$ROOT/src/main/java/coffee/bookoo/brew/watch"
"${JAVA_BIN}javac" --release 8 -encoding UTF-8 -Xlint:all -cp "$API" -d "$WORK/classes" \
    "$SRC/BrewStore.java" "$SRC/BrewSession.java" "$SRC/PourAlerts.java" "$SRC/WatchStock.java" "$SRC/CloudClient.java" "$SRC/EquipmentPresets.java" "$SRC/Telemetry.java" "$SRC/Mt80Selection.java" "$SRC/Mt80Detector.java" "$SRC/Mt80Protocol.java" "$ROOT/tests/test_brew_api30.java"
"${JAVA_BIN}jar" cf "$WORK/test.jar" -C "$WORK/classes" .
"$TOOLS/d8" --lib "$API" --min-api 30 --output "$WORK/dex" "$WORK/test.jar"
"$TOOLS/aapt2" link -I "$API" --manifest "$WORK/AndroidManifest.xml" -o "$WORK/base.apk"
(cd "$WORK/dex" && zip -q -j "$WORK/base.apk" classes.dex)
"$TOOLS/zipalign" -f 4 "$WORK/base.apk" "$WORK/aligned.apk"
"${JAVA_BIN}keytool" -genkeypair -storetype PKCS12 -keystore "$WORK/test.p12" -storepass synthetic-test-only \
    -alias localtest -keyalg RSA -keysize 2048 -validity 1 -dname 'CN=Synthetic Brew Test' >/dev/null 2>&1
"$TOOLS/apksigner" sign --ks "$WORK/test.p12" --ks-key-alias localtest --ks-pass pass:synthetic-test-only \
    --v4-signing-enabled false --out "$WORK/test.apk" "$WORK/aligned.apk"
"$TOOLS/apksigner" verify "$WORK/test.apk"
"$ADB" -s "$SERIAL" install "$WORK/test.apk"
INSTALLED=yes

run() {
    phase=$1
    output=$("$ADB" -s "$SERIAL" shell am instrument -w -e phase "$phase" "$PACKAGE/$RUNNER" | tr -d '\r')
    printf '%s\n' "$output"
    printf '%s\n' "$output" | grep -F "INSTRUMENTATION_RESULT: result=PASS $phase:" >/dev/null
    printf '%s\n' "$output" | grep -Fx 'INSTRUMENTATION_CODE: -1' >/dev/null
}
run suite
run seed
seed_pid=$(printf '%s\n' "$output" | grep '^INSTRUMENTATION_RESULT: pid=')
"$ADB" -s "$SERIAL" shell am force-stop "$PACKAGE"
run recover
recover_pid=$(printf '%s\n' "$output" | grep '^INSTRUMENTATION_RESULT: pid=')
[ "$seed_pid" != "$recover_pid" ]
printf 'Restart verified: distinct Android PIDs.\n'
"$ADB" -s "$SERIAL" uninstall "$PACKAGE"
INSTALLED=no
[ -z "$("$ADB" -s "$SERIAL" shell pm path "$PACKAGE")" ]
