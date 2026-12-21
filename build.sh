#!/usr/bin/env bash
set -euo pipefail

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
BUILD_TOOLS=$(ls -d "$SDK/build-tools/"* | sort -V | tail -n 1)
PLATFORM=$(ls -d "$SDK/platforms/android-"* | sort -V | tail -n 1)
ANDROID_JAR="$PLATFORM/android.jar"

OUT="build_out"
rm -rf "$OUT"
mkdir -p "$OUT/compiled_res" "$OUT/gen" "$OUT/classes" "$OUT/dex" "$OUT/libs"

echo "==> Fetching libxposed API (compile-only)..."
if [ ! -f "$OUT/libs/api-102.jar" ]; then
  if curl -fsSL "https://repo1.maven.org/maven2/io/github/libxposed/api/102.0.0/api-102.0.0.aar" -o "$OUT/libs/api.aar" \
    || curl -fsSL "https://repo1.maven.org/maven2/io/github/libxposed/api/100.0.0/api-100.0.0.aar" -o "$OUT/libs/api.aar"; then
    unzip -p "$OUT/libs/api.aar" classes.jar > "$OUT/libs/api-102.jar"
    rm -f "$OUT/libs/api.aar"
    echo "Extracted classes.jar to $OUT/libs/api-102.jar"
  elif curl -fsSL "https://jitpack.io/com/github/libxposed/api/102/api-102.aar" -o "$OUT/libs/api.aar"; then
    unzip -p "$OUT/libs/api.aar" classes.jar > "$OUT/libs/api-102.jar"
    rm -f "$OUT/libs/api.aar"
    echo "Extracted JitPack classes.jar to $OUT/libs/api-102.jar"
  elif [ -f "libs/api-102.jar" ]; then
    cp "libs/api-102.jar" "$OUT/libs/api-102.jar"
  else
    echo "ERROR: Could not fetch libxposed API!"
    exit 1
  fi
fi

echo "==> Compiling resources (aapt2)..."
"$BUILD_TOOLS/aapt2" compile --dir res -o "$OUT/compiled_res.zip"

echo "==> Linking resources & generating R.java..."
"$BUILD_TOOLS/aapt2" link \
  -o "$OUT/unaligned.apk" \
  -I "$ANDROID_JAR" \
  --manifest AndroidManifest.xml \
  --java "$OUT/gen" \
  --auto-add-overlay \
  "$OUT/compiled_res.zip"

echo "==> Compiling Java sources..."
CLASSPATH="$ANDROID_JAR"
[ -f "$OUT/libs/api-102.jar" ] && CLASSPATH="$CLASSPATH:$OUT/libs/api-102.jar"

find "$OUT/gen" -name "*.java" > "$OUT/sources.txt"
ls Main.java TurnipModule.java >> "$OUT/sources.txt"

javac \
  -source 11 -target 11 \
  -cp "$CLASSPATH" \
  -d "$OUT/classes" \
  @"$OUT/sources.txt"

echo "==> Dexing classes (excluding compile-only libxposed API)..."
"$BUILD_TOOLS/d8" \
  --lib "$ANDROID_JAR" \
  --output "$OUT/dex" \
  $(find "$OUT/classes" -name "*.class")

echo "==> Packaging classes.dex and META-INF/xposed/..."
cp "$OUT/dex/classes.dex" "$OUT/classes.dex"
(cd "$OUT" && zip -u unaligned.apk classes.dex)
zip -ru "$OUT/unaligned.apk" META-INF/

echo "==> Aligning APK..."
"$BUILD_TOOLS/zipalign" -f -p 4 "$OUT/unaligned.apk" "$OUT/aligned.apk"

echo "==> Signing APK..."
KEYSTORE="$OUT/debug.keystore"
if [ ! -f "$KEYSTORE" ]; then
  keytool -genkeypair -v \
    -keystore "$KEYSTORE" \
    -storepass android -alias androiddebugkey -keypass android \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Android Debug,O=Android,C=US"
fi

"$BUILD_TOOLS/apksigner" sign \
  --ks "$KEYSTORE" \
  --ks-pass pass:android \
  --key-pass pass:android \
  --out "$OUT/RenderSwitch-debug.apk" \
  "$OUT/aligned.apk"

echo "==> Done: $OUT/RenderSwitch-debug.apk"
