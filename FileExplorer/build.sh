#!/bin/bash
# Builds the APK without Gradle: aapt2 + javac + dx + apksigner.
# ANDROID_JAR must point at a framework jar containing resources.arsc (API 33+), e.g. Robolectric android-all-14.
set -euo pipefail
cd "$(dirname "$0")"
ANDROID_JAR=${ANDROID_JAR:?set ANDROID_JAR}
OUT=build
rm -rf $OUT && mkdir -p $OUT/gen $OUT/classes $OUT/res
aapt2 compile --dir res -o $OUT/res/res.zip
aapt2 link -I "$ANDROID_JAR" --manifest AndroidManifest.xml -o $OUT/unsigned.apk \
  --java $OUT/gen --min-sdk-version 26 --target-sdk-version 33 --version-code 1 --version-name 1.0 \
  --auto-add-overlay $OUT/res/res.zip
javac -nowarn -encoding UTF-8 --release 8 -cp "$ANDROID_JAR" -d $OUT/classes $(find src $OUT/gen -name '*.java')
dalvik-exchange --dex --min-sdk-version=26 --output=$OUT/classes.dex $OUT/classes
cp $OUT/unsigned.apk $OUT/with-dex.apk
(cd $OUT && zip -q -j with-dex.apk classes.dex)
zipalign -f -p 4 $OUT/with-dex.apk $OUT/aligned.apk
KS=${KEYSTORE:-$HOME/.fileexplorer-release.jks}
if [ ! -f "$KS" ]; then
  keytool -genkeypair -keystore "$KS" -storepass fileexplorer -keypass fileexplorer -alias fe \
    -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=File Explorer, O=Personal, C=IL" >/dev/null 2>&1
fi
apksigner sign --ks "$KS" --ks-pass pass:fileexplorer --key-pass pass:fileexplorer --ks-key-alias fe \
  --v1-signing-enabled true --v2-signing-enabled true --out $OUT/FileExplorer.apk $OUT/aligned.apk
apksigner verify $OUT/FileExplorer.apk && echo "OK: $OUT/FileExplorer.apk"
