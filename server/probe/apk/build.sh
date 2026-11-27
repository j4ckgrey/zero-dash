#!/bin/sh
# builds probe.apk with plain SDK tools (no Gradle): aapt2 → javac → d8 → zipalign → apksigner (debug key)
set -e
cd "$(dirname "$0")"
SDK=${ANDROID_HOME:-$HOME/Android/Sdk}; BT=$SDK/build-tools/36.0.0; JAR=$SDK/platforms/android-36/android.jar
OUT=${TMPDIR:-/tmp}/zd-probe-apk; rm -rf "$OUT"; mkdir -p "$OUT/classes"
"$BT/aapt2" link -I "$JAR" --manifest AndroidManifest.xml -o "$OUT/base.apk"
javac --release 11 -Xlint:none -cp "$JAR" -d "$OUT/classes" $(find src -name '*.java')
"$BT/d8" --lib "$JAR" --output "$OUT" $(find "$OUT/classes" -name '*.class')
(cd "$OUT" && cp base.apk unsigned.apk && zip -q unsigned.apk classes.dex)
"$BT/zipalign" -f 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
KS=$HOME/.android/debug.keystore
[ -f "$KS" ] || keytool -genkeypair -keystore "$KS" -storepass android -keypass android -alias androiddebugkey \
    -keyalg RSA -validity 10000 -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:android --out probe.apk "$OUT/aligned.apk"
echo "built probe.apk"
