#!/usr/bin/env bash
# Manual build without Gradle: aapt2 -> javac -> d8 -> zipalign -> apksigner.
# Requires the local toolchain under ./toolchain (JDK 17, Android SDK
# platform 35 + build-tools 35, Xposed API 82 jar).
set -euo pipefail
cd "$(dirname "$0")"

TC="$PWD/toolchain"
export JAVA_HOME="$(ls -d "$TC"/jdk-17* | head -1)"
export PATH="$JAVA_HOME/bin:$PATH"
BT="$TC/sdk/build-tools/35.0.0"
ANDROID_JAR="$TC/sdk/platforms/android-35/android.jar"
XPOSED_JAR="$TC/xposed-api-82.jar"
OUT="$PWD/build"
rm -rf "$OUT"
mkdir -p "$OUT/res" "$OUT/classes" "$OUT/dex"

# 1. Resources + manifest -> unsigned APK skeleton with resources.arsc
"$BT/aapt2" compile --dir app/src/main/res -o "$OUT/res/res.zip"
"$BT/aapt2" link -o "$OUT/app-unsigned.apk" \
  -I "$ANDROID_JAR" \
  --manifest app/src/main/AndroidManifest.xml \
  -A app/src/main/assets \
  --min-sdk-version 29 --target-sdk-version 35 \
  --version-code 16 --version-name 2.5 \
  "$OUT/res/res.zip"

# 2. Java sources (Xposed API is compile-only; provided by LSPosed at runtime)
find app/src/main/java -name '*.java' > "$OUT/sources.txt"
javac -encoding UTF-8 -source 8 -target 8 -nowarn \
  -bootclasspath "$ANDROID_JAR" -cp "$XPOSED_JAR" \
  -d "$OUT/classes" @"$OUT/sources.txt"

# 3. Dex
"$BT/d8" --lib "$ANDROID_JAR" --min-api 29 \
  --output "$OUT/dex" $(find "$OUT/classes" -name '*.class')

# 4. Add classes.dex to the APK, align, sign
cd "$OUT/dex" && zip -q "$OUT/app-unsigned.apk" classes.dex && cd "$OLDPWD"
"$BT/zipalign" -f 4 "$OUT/app-unsigned.apk" "$OUT/app-aligned.apk"

KEYSTORE="$PWD/toolchain/signing.keystore"
if [ ! -f "$KEYSTORE" ]; then
  keytool -genkeypair -keystore "$KEYSTORE" -alias powerkeymuse \
    -keyalg RSA -keysize 2048 -validity 3650 \
    -storepass android -keypass android \
    -dname "CN=PowerKeyMuse, O=jhl, C=CN" >/dev/null 2>&1
fi
"$BT/apksigner" sign --ks "$KEYSTORE" --ks-pass pass:android \
  --key-pass pass:android --out "$OUT/hyperMUSE-2.5.apk" "$OUT/app-aligned.apk"
"$BT/apksigner" verify --verbose "$OUT/hyperMUSE-2.5.apk" | head -5
ls -la "$OUT/hyperMUSE-2.5.apk"
sha256sum "$OUT/hyperMUSE-2.5.apk"
