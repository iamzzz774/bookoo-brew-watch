#!/bin/sh
# Offline tests for the native manual-grinder UI, note mapping, and inventory journal.
set -eu
ROOT=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)
SDK=${ANDROID_HOME:-$HOME/Library/Android/sdk}
API="$SDK/platforms/android-35/android.jar"
BT="$SDK/build-tools/35.0.0"
J="${JAVA_HOME:-$(/usr/libexec/java_home -v 17)}/bin"
M2=${M2_REPOSITORY:-$HOME/.m2/repository}
AALL="$M2/org/robolectric/android-all/15-robolectric-12650502/android-all-15-robolectric-12650502.jar"
SDKDIR="$M2/org/robolectric/android-all-instrumented/15-robolectric-12650502-i7"
MONITOR="$M2/androidx/test/monitor/1.7.2/monitor-1.7.2.aar"
ESPRESSO="$M2/androidx/test/espresso/espresso-idling-resource/3.6.1/espresso-idling-resource-3.6.1.aar"
mkdir -p "${BREW_TEST_SCRATCH:-$ROOT/build/test-tmp}"
W=$(mktemp -d "${BREW_TEST_SCRATCH:-$ROOT/build/test-tmp}/bookoo-manual-grind.XXXXXXXX")
trap 'rm -rf "$W"' EXIT
mkdir "$W/classes" "$W/tests" "$W/gen"
"$BT/aapt2" compile --dir "$ROOT/src/main/res" -o "$W/resources.zip"
"$BT/aapt2" link -I "$API" --manifest "$ROOT/src/main/AndroidManifest.xml" --java "$W/gen" -o "$W/assets.apk" "$W/resources.zip"
find "$ROOT/src/main/java" "$W/gen" -name '*.java' -print > "$W/sources.txt"
"$J/javac" --release 8 -encoding UTF-8 -cp "$API" -d "$W/classes" @"$W/sources.txt"
unzip -p "$MONITOR" classes.jar > "$W/monitor.jar"
unzip -p "$ESPRESSO" classes.jar > "$W/espresso.jar"
CP=$(python3 -c 'from pathlib import Path; import sys; print(":".join(str(p) for p in sorted(Path(sys.argv[1]).rglob("*.jar")) if "android-all" not in str(p)))' "$M2")
CP="$W/monitor.jar:$W/espresso.jar:$CP"
"$J/javac" --release 8 -encoding UTF-8 -cp "$W/classes:$AALL:$CP" -d "$W/tests" "$ROOT/tests/ManualGrindTest.java" "$ROOT/tests/WatchStockStoreTest.java"
"$J/java" -Djava.io.tmpdir="$W" -Drobolectric.offline=true -Drobolectric.dependency.dir="$SDKDIR" \
    -cp "$W/classes:$W/tests:$API:$CP" org.junit.runner.JUnitCore coffee.bookoo.brew.watch.ManualGrindTest coffee.bookoo.brew.watch.WatchStockStoreTest
