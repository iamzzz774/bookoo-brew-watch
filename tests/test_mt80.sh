#!/bin/sh
# Run the MT80 parser, selection and fake-GATT lifecycle tests without devices or dist writes.
set -eu
ROOT=$(CDPATH= cd -- "$(dirname "$0")/.." && pwd)
SDK=${ANDROID_HOME:-$HOME/Library/Android/sdk}
API="$SDK/platforms/android-35/android.jar"
RUNTIME=${MT80_ANDROID_RUNTIME:-$HOME/.m2/repository/org/robolectric/android-all/15-robolectric-12650502/android-all-15-robolectric-12650502.jar}
JDK=${JAVA_HOME:-$(/usr/libexec/java_home -v 17)}
SCRATCH=${BREW_TEST_SCRATCH:-$ROOT/build/test-tmp}
for prereq in "$API" "$RUNTIME"; do
    if [ ! -r "$prereq" ]; then printf 'Missing: %s\n' "$prereq" >&2; exit 1; fi
done
mkdir -p "$SCRATCH"
WORK=$(mktemp -d "$SCRATCH/mt80-watch.XXXXXXXX")
trap 'rm -rf "$WORK"' EXIT
mkdir -p "$WORK/classes" "$WORK/test" "$WORK/dex"
SRC="$ROOT/src/main/java/coffee/bookoo/brew/watch"
"$JDK/bin/javac" --release 8 -Xlint:all -Werror -encoding UTF-8 -cp "$API" -d "$WORK/classes" "$SRC"/Mt80*.java
"$JDK/bin/javac" --release 8 -Xlint:all -Werror -encoding UTF-8 -cp "$API:$WORK/classes" -d "$WORK/test" "$ROOT/tests/Mt80OfflineTest.java"
"$JDK/bin/java" -cp "$RUNTIME:$WORK/classes:$WORK/test" coffee.bookoo.brew.watch.Mt80OfflineTest
"$JDK/bin/jar" cf "$WORK/mt80.jar" -C "$WORK/classes" .
JAVA_HOME="$JDK" "$SDK/build-tools/35.0.0/d8" --lib "$API" --min-api 30 --output "$WORK/dex" "$WORK/mt80.jar"
test -s "$WORK/dex/classes.dex"
printf 'MT80 production classes compiled against Android 35 and dexed for min API 30\n'
