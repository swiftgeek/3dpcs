#!/usr/bin/env sh
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
SDK=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
[ -n "$SDK" ] || { echo 'Set ANDROID_HOME or ANDROID_SDK_ROOT to your Android SDK.' >&2; exit 1; }
KOTLINC=$(command -v kotlinc || true)
[ -n "$KOTLINC" ] || { echo 'Install a standalone Kotlin compiler and put kotlinc on PATH.' >&2; exit 1; }
PLATFORM=$(find "$SDK/platforms" -maxdepth 1 -type d -name 'android-*' | sort -V | tail -n 1)
TOOLS=$(find "$SDK/build-tools" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n 1)
[ -n "$PLATFORM" ] && [ -n "$TOOLS" ] || { echo 'Android platform and build-tools are required in the local SDK.' >&2; exit 1; }
ANDROID_JAR="$PLATFORM/android.jar"
AAPT2="$TOOLS/aapt2"
D8="$TOOLS/d8"
[ -f "$ANDROID_JAR" ] && [ -x "$AAPT2" ] && [ -f "$D8" ] || { echo 'Incomplete Android SDK installation.' >&2; exit 1; }
OUT="$ROOT/build"
rm -rf "$OUT"
mkdir -p "$OUT/dex" "$OUT/apk"
"$KOTLINC" "$ROOT/app/src/main/java/dev/swiftgeek/3dpcs/MainActivity.kt" -jvm-target 1.8 -classpath "$ANDROID_JAR" -include-runtime -d "$OUT/app.jar"
"$AAPT2" compile --dir "$ROOT/app/src/main/res" -o "$OUT/resources.zip"
"$AAPT2" link -o "$OUT/base.apk" -I "$ANDROID_JAR" --manifest "$ROOT/app/src/main/AndroidManifest.xml" --min-sdk-version 23 --target-sdk-version 28 "$OUT/resources.zip"
"$D8" --lib "$ANDROID_JAR" --min-api 23 --output "$OUT/dex" "$OUT/app.jar"
unzip -q "$OUT/base.apk" -d "$OUT/apk"
cp "$OUT/dex/classes.dex" "$OUT/apk/classes.dex"
(cd "$OUT/apk" && zip -qr "$OUT/3dpcs-unsigned.apk" .)
echo "Built $OUT/3dpcs-unsigned.apk"
