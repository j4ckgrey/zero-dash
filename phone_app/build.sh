#!/bin/sh
# builds zero_dash.apk with plain SDK tools (no Gradle): aapt2 → javac → d8 → zipalign → apksigner (release key: ~/.zero-keys/zerodash.properties, else keys/; never the debug key, or installed copies could not take the next update)
set -e
cd "$(dirname "$0")"
SDK=${ANDROID_HOME:-$HOME/Android/Sdk}; BT=$SDK/build-tools/36.0.0; JAR=$SDK/platforms/android-36/android.jar
OUT=${TMPDIR:-/tmp}/zero_dash-apk; rm -rf "$OUT"; mkdir -p "$OUT/classes"
"$BT/aapt2" compile --dir res -o "$OUT/res.zip"
"$BT/aapt2" link -I "$JAR" --manifest AndroidManifest.xml -R "$OUT/res.zip" -A assets --auto-add-overlay -o "$OUT/base.apk"   # assets: the Manrope font
javac --release 11 -Xlint:none -cp "$JAR" -d "$OUT/classes" $(find src -name '*.java')
"$BT/d8" --lib "$JAR" --output "$OUT" $(find "$OUT/classes" -name '*.class')
(cd "$OUT" && cp base.apk unsigned.apk && zip -q unsigned.apk classes.dex)
"$BT/zipalign" -f 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
KEYS=$HOME/.zero-keys/zerodash.properties; [ -f "$KEYS" ] || KEYS=keys/zerodash.properties
. "$KEYS"
case "$STORE_FILE" in /*) ;; *) STORE_FILE="$(dirname "$KEYS")/$STORE_FILE" ;; esac
"$BT/apksigner" sign --ks "$STORE_FILE" --ks-key-alias "$KEY_ALIAS" --ks-pass "pass:$STORE_PASSWORD" --out zero_dash.apk "$OUT/aligned.apk"
rm -f zero_dash.apk.idsig
echo "built zero_dash.apk"
