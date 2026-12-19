#!/bin/sh
# PadDesk plugin bounded host build (no Gradle, no on-device build).
set -eu

ROOT=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
JAVA_HOME=${JAVA_HOME:-${PAD_TOOLCHAIN:-$HOME/dev-env/toolchain}/jdk-17}
ANDROID_SDK=${ANDROID_SDK:-${PAD_TOOLCHAIN:-$HOME/dev-env/toolchain}/android-sdk}
BT="$ANDROID_SDK/build-tools/34.0.0"
PLATFORM="$ANDROID_SDK/platforms/android-34/android.jar"
KEYSTORE=${PAD_KEYSTORE:-$HOME/.android/debug.keystore}

for p in "$JAVA_HOME/bin/javac" "$BT/aidl" "$BT/aapt2" "$BT/d8" "$BT/zipalign" "$BT/apksigner" "$PLATFORM" "$KEYSTORE"; do
  if [ ! -e "$p" ]; then
    echo "missing toolchain path: $p" >&2
    exit 1
  fi
done

BUILD="$ROOT/build"
rm -rf "$BUILD"
mkdir -p "$BUILD/gen" "$BUILD/classes" "$BUILD/dex" "$BUILD/assets/paddesk"

cp "$ROOT/manifest.json" "$BUILD/assets/paddesk/manifest.json"

echo "[1/6] aidl"
nice -n 10 "$BT/aidl" --lang=java -I"$ROOT/src/main/aidl" -o"$BUILD/gen" \
  "$ROOT/src/main/aidl/com/paddesk/plugin/IPadDeskPluginCallback.aidl" \
  "$ROOT/src/main/aidl/com/paddesk/plugin/IPadDeskPlugin.aidl"

echo "[2/6] aapt2 compile/link"
nice -n 10 "$BT/aapt2" compile --dir "$ROOT/src/main/res" -o "$BUILD/res.zip"
nice -n 10 "$BT/aapt2" link -o "$BUILD/base.apk" -I "$PLATFORM" \
  --manifest "$ROOT/AndroidManifest.xml" \
  --min-sdk-version 24 --target-sdk-version 34 \
  --java "$BUILD/gen" -A "$BUILD/assets" "$BUILD/res.zip"

echo "[3/6] javac"
find "$ROOT/src/main/java" "$BUILD/gen" -name '*.java' | sort > "$BUILD/sources.txt"
nice -n 10 "$JAVA_HOME/bin/javac" -J-Xmx512m --release 8 -encoding UTF-8 -nowarn \
  -classpath "$PLATFORM" -d "$BUILD/classes" @"$BUILD/sources.txt"

echo "[4/6] d8"
"$JAVA_HOME/bin/jar" cf "$BUILD/plugin.jar" -C "$BUILD/classes" .
nice -n 10 "$JAVA_HOME/bin/java" -Xmx768m -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 \
  --release --min-api 24 --lib "$PLATFORM" --output "$BUILD/dex" "$BUILD/plugin.jar"

echo "[5/6] package"
cp "$BUILD/base.apk" "$BUILD/unsigned.apk"
(cd "$BUILD/dex" && zip -q -j "$BUILD/unsigned.apk" classes*.dex)
nice -n 10 "$BT/zipalign" -f -p 4 "$BUILD/unsigned.apk" "$BUILD/aligned.apk"

echo "[6/6] sign"
nice -n 10 "$BT/apksigner" sign --ks "$KEYSTORE" --ks-pass pass:android --key-pass pass:android \
  --ks-key-alias androiddebugkey --out "$BUILD/plugin-debug.apk" "$BUILD/aligned.apk"
"$BT/apksigner" verify "$BUILD/plugin-debug.apk"

echo "built: $BUILD/plugin-debug.apk"
