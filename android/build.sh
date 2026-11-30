#!/bin/bash
# Builds PhoneDrop.apk with the plain Android SDK tools (no Gradle / Android Studio needed).
# Needs: Java 17 and the Android SDK with "platforms;android-35" and "build-tools;35.0.0".
set -euo pipefail
cd "$(dirname "$0")"

SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
BT="$SDK/build-tools/35.0.0"
JAR="$SDK/platforms/android-35/android.jar"
if [ -z "${JAVA_HOME:-}" ]; then
  for j in /opt/homebrew/opt/openjdk@17 /usr/local/opt/openjdk@17; do [ -d "$j" ] && JAVA_HOME="$j"; done
fi
export JAVA_HOME; export PATH="$JAVA_HOME/bin:$PATH"
[ -f "$JAR" ] && [ -x "$BT/aapt2" ] || { echo "Android SDK not found in $SDK"; exit 1; }

# Signing key: kept outside the repo so updates install over the old app.
KS="${PHONEDROP_KEYSTORE:-$HOME/.android/phonedrop.keystore}"
if [ ! -f "$KS" ]; then
  mkdir -p "$(dirname "$KS")"
  keytool -genkeypair -keystore "$KS" -storepass phonedrop -keypass phonedrop -alias phonedrop \
    -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=PhoneDrop" >/dev/null
fi

VERSION_CODE="${VERSION_CODE:-1}"
rm -rf build && mkdir -p build/gen build/classes build/dex

echo "• resources"
"$BT/aapt2" compile --dir res -o build/res.zip
"$BT/aapt2" link -o build/base.apk -I "$JAR" --manifest AndroidManifest.xml \
  --min-sdk-version 29 --target-sdk-version 35 \
  --version-code "$VERSION_CODE" --version-name "1.$VERSION_CODE" \
  --java build/gen build/res.zip

echo "• compile"
javac --release 11 -classpath "$JAR" -nowarn -encoding UTF-8 \
  -d build/classes $(find src build/gen -name '*.java')

echo "• dex"
"$BT/d8" --release --min-api 29 --lib "$JAR" --output build/dex $(find build/classes -name '*.class')

echo "• package & sign"
cp build/base.apk build/unsigned.apk
(cd build/dex && zip -q ../unsigned.apk classes.dex)
"$BT/zipalign" -f -p 4 build/unsigned.apk build/aligned.apk
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:phonedrop --key-pass pass:phonedrop \
  --out PhoneDrop.apk build/aligned.apk
rm -f PhoneDrop.apk.idsig
echo "Built $(pwd)/PhoneDrop.apk ($(du -h PhoneDrop.apk | cut -f1))"
