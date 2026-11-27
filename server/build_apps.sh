#!/bin/sh
# car_link: builds car_link-apps.dex (apps/Apps.java + dash/Dash.java) on top of the scrcpy server classes.
# Dash uses Apps' car-app list, so both live in one dex.
# The scrcpy build script deletes its classes at the end, so run a copy that keeps them.
set -e
cd "$(dirname "$0")"
SDK=${ANDROID_HOME:-$HOME/Android/Sdk}
OUT=${TMPDIR:-/tmp}/car_link-apps-build
rm -rf "$OUT"; mkdir -p "$OUT"
# the copy must sit next to the original: it finds the sources relative to itself
KEEP=scrcpy-src/server/.build_keep_classes.sh
sed 's|^rm -rf "\$GEN_DIR" "\$CLASSES_DIR"$|true|' scrcpy-src/server/build_without_gradle.sh > "$KEEP"
ANDROID_HOME=$SDK ANDROID_PLATFORM=36 ANDROID_BUILD_TOOLS=36.0.0 BUILD_DIR="$OUT/scrcpy" bash "$KEEP" >/dev/null
rm -f "$KEEP"
mkdir -p "$OUT/apps"
# android.jar on the plain classpath (as a bootclasspath it lacks the JDK's lambda support)
javac -encoding UTF-8 --release 11 -Xlint:none -cp "$SDK/platforms/android-36/android.jar:$OUT/scrcpy/classes" \
    -d "$OUT/apps" apps/Apps.java dash/*.java
"$SDK/build-tools/36.0.0/d8" --classpath "$SDK/platforms/android-36/android.jar" --classpath "$OUT/scrcpy/classes" \
    --output "$OUT/apps" $(find "$OUT/apps" -name "*.class")
cp "$OUT/apps/classes.dex" car_link-apps.dex
echo "built car_link-apps.dex"
