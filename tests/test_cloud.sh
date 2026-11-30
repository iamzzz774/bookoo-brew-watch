#!/bin/sh
set -eu
ROOT=$(CDPATH='' cd -- "$(dirname -- "$0")/.." && pwd)
SDK=${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Library/Android/sdk}}
API_JAR=${ANDROID_API_JAR:-$SDK/platforms/android-35/android.jar}
JVM_JAR=${ANDROID_JVM_JAR:-$HOME/.m2/repository/org/robolectric/android-all/15-robolectric-12650502/android-all-15-robolectric-12650502.jar}
SCRATCH=${BREW_TEST_SCRATCH:-$ROOT/build/test-tmp}
for jar in "$API_JAR" "$JVM_JAR"; do
    if [ ! -r "$jar" ]; then printf 'Required local test jar not found: %s\n' "$jar" >&2; exit 1; fi
done
mkdir -p "$SCRATCH"
WORK=$(mktemp -d "$SCRATCH/bookoo-cloud-test.XXXXXXXX")
trap 'rm -rf "$WORK"' EXIT
SOURCES=$ROOT/src/main/java/coffee/bookoo/brew/watch
javac --release 8 -Xlint:all -cp "$API_JAR" -d "$WORK" \
    "$SOURCES/CloudClient.java" "$SOURCES/CloudSettings.java" "$SOURCES/EquipmentPresets.java" "$SOURCES/WatchStock.java"
javac --release 8 -cp "$WORK:$API_JAR" -d "$WORK" "$ROOT/tests/test_cloud.java" "$SOURCES/WatchNote.java" \
    "$ROOT/tests/test_watch_note.java"
java -cp "$WORK:$JVM_JAR" coffee.bookoo.brew.watch.test_cloud
java -cp "$WORK:$JVM_JAR" coffee.bookoo.brew.watch.WatchNoteTest
