#!/bin/sh
# Safe, Gradle-free build for PadDesk.
# Uses the Android SDK build-tools directly with bounded JVM memory.
set -eu

ROOT=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
TMP=${PAD_TMP:-/tmp/paddesk-build}
TOOLCHAIN=${PAD_TOOLCHAIN:-$HOME/dev-env/toolchain}
SDK=${ANDROID_SDK:-$TOOLCHAIN/android-sdk}
BT=$SDK/build-tools/34.0.0
PLATFORM=$SDK/platforms/android-34/android.jar
JDK=${JAVA_HOME:-$TOOLCHAIN/jdk-17}
JAVAC=$JDK/bin/javac
JAR=$JDK/bin/jar
OUT=$ROOT/build-manual
STAGE=$OUT/stage
DEPS=$OUT/deps
GV=$TMP/gv131x
M2=${GRADLE_CACHE:-$HOME/.gradle/caches/modules-2/files-2.1}
SHERPA_AAR=${SHERPA_AAR:-$TMP/wakeword/sherpa-onnx-2.0.4.aar}
SHERPA_MODEL=${SHERPA_MODEL:-$TMP/wakeword/sherpa-onnx-kws-zipformer-wenetspeech-3.3M-2024-01-01-mobile}

rm -rf "$OUT"
mkdir -p "$OUT" "$STAGE/assets" "$STAGE/lib/arm64-v8a" "$DEPS/classes" "$OUT/compiled" "$OUT/gen" "$OUT/classes" "$OUT/dex"

# 1. Extract dependency classes.jar from cached AARs (no network needed)
extract_aar() {
  aar="$1"; name="$2"
  if [ ! -f "$DEPS/$name.jar" ]; then
    mkdir -p "$DEPS/tmp-$name"
    unzip -o -q "$aar" classes.jar -d "$DEPS/tmp-$name"
    mv "$DEPS/tmp-$name/classes.jar" "$DEPS/$name.jar"
    rmdir "$DEPS/tmp-$name"
  fi
}

extract_aar "$M2/androidx.core/core/1.12.0/5aa3088ed93ba8ebaea2b8a83befdfa829339e7a/core-1.12.0.aar" core
extract_aar "$M2/androidx.lifecycle/lifecycle-runtime/2.6.1/f0ef27053faa89b3ec06c4f118cea0a15edde35b/lifecycle-runtime-2.6.1.aar" lifecycle-runtime
extract_aar "$M2/androidx.lifecycle/lifecycle-process/2.6.1/1cda99630dfe13ea65f63d05821187bfe87a5967/lifecycle-process-2.6.1.aar" lifecycle-process
extract_aar "$M2/androidx.lifecycle/lifecycle-viewmodel/2.6.1/fa35bfdbbe0e7df1573e377cbdd15de35176141d/lifecycle-viewmodel-2.6.1.aar" lifecycle-viewmodel
extract_aar "$M2/androidx.lifecycle/lifecycle-viewmodel-savedstate/2.6.1/7cac77a315e1c8235a1f0c7d041c3c5e565f0f4b/lifecycle-viewmodel-savedstate-2.6.1.aar" lifecycle-viewmodel-savedstate
extract_aar "$M2/androidx.lifecycle/lifecycle-livedata-core/2.6.1/23f66885a260f0a2cd6540927ea8795484afd2da/lifecycle-livedata-core-2.6.1.aar" lifecycle-livedata-core
extract_aar "$M2/androidx.interpolator/interpolator/1.0.0/8a01fa254a23b9388571eb6334b03707c7d122d7/interpolator-1.0.0.aar" interpolator
extract_aar "$M2/androidx.versionedparcelable/versionedparcelable/1.1.1/18e18071e7715679e0593c570217edeb5ca48b9e/versionedparcelable-1.1.1.aar" versionedparcelable
extract_aar "$M2/androidx.annotation/annotation-experimental/1.3.0/5087c6f545117dcd474e69e1a93cacec9d7334af/annotation-experimental-1.3.0.aar" annotation-experimental
extract_aar "$M2/androidx.arch.core/core-runtime/2.2.0/39705982680d78556b679ef9d5400d4f17509b0b/core-runtime-2.2.0.aar" core-runtime

extract_res() {
  aar="$1"; name="$2"
  mkdir -p "$OUT/res/$name"
  unzip -o -q "$aar" 'res/*' -d "$OUT/res/$name" || true
}

extract_res "$M2/androidx.core/core/1.12.0/5aa3088ed93ba8ebaea2b8a83befdfa829339e7a/core-1.12.0.aar" core
extract_res "$M2/androidx.lifecycle/lifecycle-runtime/2.6.1/f0ef27053faa89b3ec06c4f118cea0a15edde35b/lifecycle-runtime-2.6.1.aar" lifecycle-runtime
extract_res "$M2/androidx.lifecycle/lifecycle-process/2.6.1/1cda99630dfe13ea65f63d05821187bfe87a5967/lifecycle-process-2.6.1.aar" lifecycle-process
extract_res "$M2/androidx.lifecycle/lifecycle-viewmodel/2.6.1/fa35bfdbbe0e7df1573e377cbdd15de35176141d/lifecycle-viewmodel-2.6.1.aar" lifecycle-viewmodel
extract_res "$M2/androidx.lifecycle/lifecycle-viewmodel-savedstate/2.6.1/7cac77a315e1c8235a1f0c7d041c3c5e565f0f4b/lifecycle-viewmodel-savedstate-2.6.1.aar" lifecycle-viewmodel-savedstate
extract_res "$M2/androidx.lifecycle/lifecycle-livedata-core/2.6.1/23f66885a260f0a2cd6540927ea8795484afd2da/lifecycle-livedata-core-2.6.1.aar" lifecycle-livedata-core
extract_res "$M2/androidx.arch.core/core-runtime/2.2.0/39705982680d78556b679ef9d5400d4f17509b0b/core-runtime-2.2.0.aar" core-runtime
extract_res "$M2/androidx.annotation/annotation-experimental/1.3.0/5087c6f545117dcd474e69e1a93cacec9d7334af/annotation-experimental-1.3.0.aar" annotation-experimental
mkdir -p "$OUT/res/geckoview"
cp -r "$GV/res" "$OUT/res/geckoview/res"

# GeckoView + exoplayer2
if [ ! -f "$DEPS/geckoview.jar" ]; then
  unzip -o -q "$TMP/gv131.aar" classes.jar -d "$DEPS/tmp-gv"
  mv "$DEPS/tmp-gv/classes.jar" "$DEPS/geckoview.jar"
  rmdir "$DEPS/tmp-gv"
fi
if [ ! -f "$DEPS/sherpa-onnx.jar" ]; then
  if [ ! -f "$SHERPA_AAR" ]; then
    echo "missing sherpa-onnx AAR: $SHERPA_AAR" >&2
    exit 1
  fi
  unzip -o -q "$SHERPA_AAR" classes.jar -d "$DEPS/tmp-sherpa"
  mv "$DEPS/tmp-sherpa/classes.jar" "$DEPS/sherpa-onnx.jar"
  rmdir "$DEPS/tmp-sherpa"
fi
if [ ! -f "$DEPS/geckoview-exoplayer2.jar" ]; then
  unzip -o -q "$TMP/deps/geckoview-exoplayer2.aar" classes.jar -d "$DEPS/tmp-exo"
  mv "$DEPS/tmp-exo/classes.jar" "$DEPS/geckoview-exoplayer2.jar"
  rmdir "$DEPS/tmp-exo"
fi

CP="$PLATFORM:$DEPS/geckoview.jar:$DEPS/geckoview-exoplayer2.jar:$DEPS/sherpa-onnx.jar:$DEPS/core.jar:$DEPS/core-runtime.jar:$DEPS/lifecycle-runtime.jar:$DEPS/lifecycle-process.jar:$DEPS/lifecycle-viewmodel.jar:$DEPS/lifecycle-viewmodel-savedstate.jar:$DEPS/lifecycle-livedata-core.jar:$DEPS/interpolator.jar:$DEPS/versionedparcelable.jar:$DEPS/annotation-experimental.jar"
CP="$CP:$M2/androidx.arch.core/core-common/2.2.0/5e1b8b81dfd5f52c56a8d53b18ca759c19a301f3/core-common-2.2.0.jar"
CP="$CP:$M2/androidx.annotation/annotation-jvm/1.6.0/a7257339a052df0f91433cf9651231bbb802b502/annotation-jvm-1.6.0.jar"
CP="$CP:$M2/androidx.collection/collection/1.1.0/1f27220b47669781457de0d600849a5de0e89909/collection-1.1.0.jar"
CP="$CP:$M2/androidx.lifecycle/lifecycle-common/2.6.1/10f354fdb64868baecd67128560c5a0d6312c495/lifecycle-common-2.6.1.jar"
CP="$CP:$M2/androidx.concurrent/concurrent-futures/1.1.0/50b7fb98350d5f42a4e49704b03278542293ba48/concurrent-futures-1.1.0.jar"
CP="$CP:$M2/org.jetbrains.kotlin/kotlin-stdlib/1.9.10/72812e8a368917ab5c0a5081b56915ffdfec93b7/kotlin-stdlib-1.9.10.jar"
CP="$CP:$TMP/deps/snakeyaml.jar"

# 2. Merge manifests (app + GeckoView components)
python3 - "$ROOT/app/src/main/AndroidManifest.xml" "$GV/AndroidManifest.xml" "$OUT/AndroidManifest.xml" <<'PY'
import re, sys
app_path, gv_path, out_path = sys.argv[1:4]
app = open(app_path, encoding='utf-8').read()
gv = open(gv_path, encoding='utf-8').read()

# Extract top-level permissions/features from GeckoView manifest
def extract(tag, text):
    return re.findall(r'<%s\b[^>]*?(?:/>|>.*?</%s>)' % (tag, tag), text, re.S)

perms = extract('uses-permission', gv)
features = extract('uses-feature', gv)
app_services = re.findall(r'<service\b[^>]*?(?:/>|>.*?</service>)', gv, re.S)
# Strip tools: attributes (xmlns:tools is not declared in the merged manifest)
strip_tools = lambda s: re.sub(r'\s+tools:[A-Za-z0-9_:-]+="[^"]*"', '', s)
perms = [strip_tools(p) for p in perms]
features = [strip_tools(p) for p in features]
app_services = [strip_tools(s) for s in app_services]

# Remove app's uses-sdk if present, add package/version/uses-sdk
app = re.sub(r'\s*<uses-sdk\b[^>]*/>', '', app)
app = app.replace('<manifest xmlns:android="http://schemas.android.com/apk/res/android">',
                  '<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.paddesk.app" android:versionCode="24" android:versionName="0.14.0">\n\n    <uses-sdk android:minSdkVersion="24" android:targetSdkVersion="34" />', 1)
# Merge permissions/features before <application
extra = '\n'.join('    ' + p.strip() for p in perms + features)
app = app.replace('<application', extra + '\n\n    <application', 1)
# Add extractNativeLibs and Gecko services
services = '\n'.join('        ' + s.strip() for s in app_services)
app = app.replace('android:usesCleartextTraffic="true">',
                  'android:usesCleartextTraffic="true"\n        android:extractNativeLibs="true">\n\n' + services + '\n', 1)
open(out_path, 'w', encoding='utf-8').write(app)
PY

# 3. Compile and link resources + manifest + assets
for d in "$OUT/res"/*/res; do
  name=$(basename "$(dirname "$d")")
  mkdir -p "$OUT/compiled/$name"
  "$BT/aapt2" compile --dir "$d" -o "$OUT/compiled/$name"
done
cp -r "$ROOT/app/src/main/assets/shell" "$STAGE/assets/shell"
cp "$GV/assets/omni.ja" "$STAGE/assets/omni.ja"
cp -r "$GV/jni/arm64-v8a/." "$STAGE/lib/arm64-v8a/"
mkdir -p "$STAGE/sherpa-aar"
unzip -o -q "$SHERPA_AAR" 'jni/arm64-v8a/*.so' -d "$STAGE/sherpa-aar"
cp "$STAGE/sherpa-aar"/jni/arm64-v8a/*.so "$STAGE/lib/arm64-v8a/"
rm -rf "$STAGE/sherpa-aar"
mkdir -p "$STAGE/assets/wakeword"
cp "$SHERPA_MODEL/encoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx" "$STAGE/assets/wakeword/encoder.int8.onnx"
cp "$SHERPA_MODEL/decoder-epoch-12-avg-2-chunk-16-left-64.onnx" "$STAGE/assets/wakeword/decoder.onnx"
cp "$SHERPA_MODEL/joiner-epoch-12-avg-2-chunk-16-left-64.int8.onnx" "$STAGE/assets/wakeword/joiner.int8.onnx"
cp "$SHERPA_MODEL/tokens.txt" "$STAGE/assets/wakeword/tokens.txt"
printf 'x iǎo ài t óng x ué @小爱同学\n' > "$STAGE/assets/wakeword/keywords.txt"

"$BT/aapt2" link \
  -o "$OUT/base.apk" \
  -I "$PLATFORM" \
  --manifest "$OUT/AndroidManifest.xml" \
  --min-sdk-version 24 --target-sdk-version 34 \
  --java "$OUT/gen" \
  --extra-packages "androidx.core:org.mozilla.geckoview:androidx.lifecycle.runtime:androidx.lifecycle.viewmodel" \
  --auto-add-overlay \
  -A "$STAGE/assets" \
  $(find "$OUT/compiled" -name '*.flat' | sort)

# 3b. Compile framework-side AIDL for the plugin ABI
mkdir -p "$OUT/aidl-gen"
nice -n 10 "$BT/aidl" --lang=java -I"$ROOT/tools/sdk/aidl" -o"$OUT/aidl-gen" \
  "$ROOT/tools/sdk/aidl/com/paddesk/plugin/IPadDeskPluginCallback.aidl" \
  "$ROOT/tools/sdk/aidl/com/paddesk/plugin/IPadDeskPlugin.aidl"

# 4. Compile app Java
{ find "$ROOT/app/src/main/java" -name '*.java'; find "$OUT/gen" -name '*.java'; find "$OUT/aidl-gen" -name '*.java'; } > "$OUT/sources.txt"
"$JAVAC" -J-Xmx512m --release 8 -encoding UTF-8 -nowarn \
  -classpath "$CP" -d "$OUT/classes" @"$OUT/sources.txt"

# 5. Dex everything (d8 expects jar/zip/class inputs, not directories)
"$JAR" cf "$OUT/app.jar" -C "$OUT/classes" .
"$BT/d8" -JXmx768m --release --min-api 24 --lib "$PLATFORM" \
  --output "$OUT/dex" \
  "$OUT/app.jar" \
  "$DEPS/geckoview.jar" \
  "$DEPS/geckoview-exoplayer2.jar" \
  "$DEPS/sherpa-onnx.jar" \
  "$DEPS/core.jar" \
  "$DEPS/core-runtime.jar" \
  "$M2/androidx.arch.core/core-common/2.2.0/5e1b8b81dfd5f52c56a8d53b18ca759c19a301f3/core-common-2.2.0.jar" \
  "$DEPS/lifecycle-runtime.jar" \
  "$DEPS/lifecycle-process.jar" \
  "$DEPS/lifecycle-viewmodel.jar" \
  "$DEPS/lifecycle-viewmodel-savedstate.jar" \
  "$DEPS/lifecycle-livedata-core.jar" \
  "$DEPS/interpolator.jar" \
  "$DEPS/versionedparcelable.jar" \
  "$DEPS/annotation-experimental.jar" \
  "$M2/androidx.annotation/annotation-jvm/1.6.0/a7257339a052df0f91433cf9651231bbb802b502/annotation-jvm-1.6.0.jar" \
  "$M2/androidx.collection/collection/1.1.0/1f27220b47669781457de0d600849a5de0e89909/collection-1.1.0.jar" \
  "$M2/androidx.lifecycle/lifecycle-common/2.6.1/10f354fdb64868baecd67128560c5a0d6312c495/lifecycle-common-2.6.1.jar" \
  "$M2/androidx.concurrent/concurrent-futures/1.1.0/50b7fb98350d5f42a4e49704b03278542293ba48/concurrent-futures-1.1.0.jar" \
  "$M2/org.jetbrains.kotlin/kotlin-stdlib/1.9.10/72812e8a368917ab5c0a5081b56915ffdfec93b7/kotlin-stdlib-1.9.10.jar" \
  "$TMP/deps/snakeyaml.jar"

# 6. Package, align, sign
cd "$OUT"
cp base.apk unsigned.apk
(cd "$STAGE" && zip -q -r "$OUT/unsigned.apk" lib)
for f in dex/classes*.dex; do
  zip -q -j unsigned.apk "$f"
done

"$BT/zipalign" -f -p 4 unsigned.apk aligned.apk
"$BT/apksigner" sign \
  --ks "${PAD_KEYSTORE:-$HOME/.android/debug.keystore}" \
  --ks-pass pass:android --key-pass pass:android \
  --ks-key-alias androiddebugkey \
  --out PadDesk-debug.apk aligned.apk
"$BT/apksigner" verify --print-certs PadDesk-debug.apk | head -5
ls -lh PadDesk-debug.apk
