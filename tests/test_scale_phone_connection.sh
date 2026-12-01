#!/bin/sh
# Offline host fixture and API30 DEX check. Never packages/signs into build/ or dist/.
set -eu
ROOT=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)
SDK=${ANDROID_HOME:-$HOME/Library/Android/sdk}
API="$SDK/platforms/android-35/android.jar"
BT="$SDK/build-tools/35.0.0"
JAVA_HOME=${JAVA_HOME:-$(/usr/libexec/java_home -v 17)}
export JAVA_HOME
JAVA="$JAVA_HOME/bin"
M2=${M2_REPOSITORY:-$HOME/.m2/repository}
AALL="$M2/org/robolectric/android-all/15-robolectric-12650502/android-all-15-robolectric-12650502.jar"
SDKJAR="$M2/org/robolectric/android-all-instrumented/15-robolectric-12650502-i7/android-all-instrumented-15-robolectric-12650502-i7.jar"
MONITOR="$M2/androidx/test/monitor/1.7.2/monitor-1.7.2.aar"
ESPRESSO="$M2/androidx/test/espresso/espresso-idling-resource/3.6.1/espresso-idling-resource-3.6.1.aar"
for f in "$API" "$AALL" "$SDKJAR" "$MONITOR" "$ESPRESSO" "$M2/org/robolectric/robolectric/4.14.1/robolectric-4.14.1.jar"; do
    [ -f "$f" ] || { printf 'Missing offline verification dependency: %s\n' "$f" >&2; exit 1; }
done
mkdir -p "${BREW_TEST_SCRATCH:-$ROOT/build/test-tmp}"
W=$(mktemp -d "${BREW_TEST_SCRATCH:-$ROOT/build/test-tmp}/bookoo-watch-scale.XXXXXXXX")
trap 'rm -rf "$W"' EXIT
mkdir "$W/src" "$W/classes" "$W/dex" "$W/testclasses"
SOURCE="$ROOT/src/main/java/coffee/bookoo/brew/watch"
for file in ScaleService ScaleRetry Telemetry BrewSession BrewStore PourAlerts Mt80Selection Mt80Detector Mt80Protocol WatchStock CloudClient EquipmentPresets; do cp "$SOURCE/$file.java" "$W/src/"; done
cp "$ROOT/tests/ScalePhoneConnectionTest.java" "$ROOT/tests/ScaleRetryTest.java" "$ROOT/tests/TelemetryTest.java" "$W/"
# Only the scale service's UI endpoints are stand-ins. Do not build unrelated app sources.
printf '%s\n' 'package coffee.bookoo.brew.watch;' 'public final class MainActivity extends android.app.Activity { static boolean sampleWriteFailed; }' > "$W/src/MainActivity.java"
printf '%s\n' 'package coffee.bookoo.brew.watch;' 'final class R { static final class drawable { static final int watch_icon=1; } }' > "$W/src/R.java"
"$JAVA/javac" --release 8 -encoding UTF-8 -cp "$API" -d "$W/classes" "$W/src/"*.java
"$JAVA/jar" cf "$W/classes.jar" -C "$W/classes" .
"$BT/d8" --lib "$API" --min-api 30 --output "$W/dex" "$W/classes.jar"
test -s "$W/dex/classes.dex"
printf '%s\n' 'Isolated scale sources compiled to DEX (min API30; UI endpoints stubbed)'
"$JAVA/javac" --release 8 -encoding UTF-8 -cp "$W/classes" -d "$W/testclasses" "$W/ScaleRetryTest.java" "$W/TelemetryTest.java"
"$JAVA/java" -cp "$W/classes:$W/testclasses" coffee.bookoo.brew.watch.ScaleRetryTest
"$JAVA/java" -cp "$W/classes:$W/testclasses" coffee.bookoo.brew.watch.TelemetryTest
unzip -p "$MONITOR" classes.jar > "$W/monitor.jar"
unzip -p "$ESPRESSO" classes.jar > "$W/espresso.jar"
CP=$(python3 -c 'from pathlib import Path; import sys; print(":".join(str(p) for p in sorted(Path(sys.argv[1]).rglob("*.jar")) if "android-all" not in str(p)))' "$M2")
CP="$W/monitor.jar:$W/espresso.jar:$CP"
"$JAVA/javac" --release 8 -encoding UTF-8 -cp "$W/classes:$AALL:$CP" -d "$W/testclasses" "$W/ScalePhoneConnectionTest.java"
"$JAVA/java" -Djava.io.tmpdir="$W" -Drobolectric.offline=true -Drobolectric.dependency.dir="$(dirname "$SDKJAR")" \
    -cp "$W/classes:$W/testclasses:$API:$CP" org.junit.runner.JUnitCore coffee.bookoo.brew.watch.ScalePhoneConnectionTest
