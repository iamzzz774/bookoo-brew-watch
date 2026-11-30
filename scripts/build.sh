#!/bin/sh
set -eu
ROOT=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)
SDK=${ANDROID_HOME:-$HOME/Library/Android/sdk}
BT="$SDK/build-tools/35.0.0"
API="$SDK/platforms/android-35/android.jar"
JAVA_HOME=${JAVA_HOME:-$(/usr/libexec/java_home -v 17)}
export JAVA_HOME
JAVA="$JAVA_HOME/bin"
mkdir -p "$ROOT/build" "$ROOT/dist"
WORK=$(mktemp -d "$ROOT/build/pack.XXXXXXXX")
trap 'rm -rf "$WORK"' EXIT
mkdir -p "$WORK/gen" "$WORK/classes" "$WORK/dex"
"$BT/aapt2" compile --dir "$ROOT/src/main/res" -o "$WORK/resources.zip"
"$BT/aapt2" link -I "$API" --manifest "$ROOT/src/main/AndroidManifest.xml" --java "$WORK/gen" -o "$WORK/base.apk" "$WORK/resources.zip"
find "$ROOT/src/main/java" "$WORK/gen" -name '*.java' -print > "$WORK/sources.txt"
"$JAVA/javac" --release 8 -encoding UTF-8 -cp "$API" -d "$WORK/classes" @"$WORK/sources.txt"
"$JAVA/jar" cf "$WORK/classes.jar" -C "$WORK/classes" .
"$BT/d8" --lib "$API" --min-api 30 --output "$WORK/dex" "$WORK/classes.jar"
(cd "$WORK/dex" && zip -q -j "$WORK/base.apk" classes*.dex)
"$BT/zipalign" -f -p 4 "$WORK/base.apk" "$WORK/aligned.apk"
KEYDIR="$HOME/.config/bookoo-brew-watch/probe-signing"
umask 077
if [ "${1:-}" = --init-probe-signing ]; then
  mkdir -p "$KEYDIR"
  [ ! -e "$KEYDIR/probe.p12" ] && [ ! -e "$KEYDIR/password" ]
  openssl rand -hex 32 > "$KEYDIR/password"
  "$JAVA/keytool" -genkeypair -storetype PKCS12 -keystore "$KEYDIR/probe.p12" -storepass:file "$KEYDIR/password" -alias bookoo-watch-probe -keyalg RSA -keysize 2048 -validity 10000 -dname 'CN=BOOKOO Brew Watch Probe'
fi
"$BT/apksigner" sign --ks "$KEYDIR/probe.p12" --ks-key-alias bookoo-watch-probe --ks-pass "file:$KEYDIR/password" --v4-signing-enabled false --out "$WORK/probe.apk" "$WORK/aligned.apk"
"$BT/apksigner" verify --verbose --print-certs "$WORK/probe.apk"
"$BT/zipalign" -c -p 4 "$WORK/probe.apk"
BADGING=$("$BT/aapt" dump badging "$WORK/probe.apk")
printf '%s\n' "$BADGING" | awk '/^package:|^sdkVersion:|^launchable-activity:/'
VERSION=$(printf '%s\n' "$BADGING" | awk -F "'" '/^package:/{print $6}')
[ -n "$VERSION" ]
ARTIFACT="$ROOT/dist/bookoo-brew-watch-$VERSION.apk"
mv "$WORK/probe.apk" "$ARTIFACT"
shasum -a 256 "$ARTIFACT"
if [ "${1:-}" = --with-test ]; then
  mkdir -p "$WORK/test-classes" "$WORK/test-dex"
  "$BT/aapt2" link -I "$API" --manifest "$ROOT/tests/instrumentation/AndroidManifest.xml" -o "$WORK/test-base.apk"
  "$JAVA/javac" --release 8 -encoding UTF-8 -cp "$API:$WORK/classes" -d "$WORK/test-classes" "$ROOT/tests/instrumentation/"*.java
  "$JAVA/jar" cf "$WORK/test-classes.jar" -C "$WORK/test-classes" .
  "$BT/d8" --lib "$API" --classpath "$WORK/classes.jar" --min-api 30 --output "$WORK/test-dex" "$WORK/test-classes.jar"
  (cd "$WORK/test-dex" && zip -q -j "$WORK/test-base.apk" classes*.dex)
  "$BT/zipalign" -f -p 4 "$WORK/test-base.apk" "$WORK/test-aligned.apk"
  "$BT/apksigner" sign --ks "$KEYDIR/probe.p12" --ks-key-alias bookoo-watch-probe --ks-pass "file:$KEYDIR/password" --v4-signing-enabled false --out "$ROOT/build/watch-render-test.apk" "$WORK/test-aligned.apk"
  "$BT/apksigner" verify "$ROOT/build/watch-render-test.apk"
fi
