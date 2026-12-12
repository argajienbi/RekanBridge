#!/usr/bin/env bash
# Build the RekanBridge v0.3.2 release APK from scratch:
# kotlinc (framework Kotlin + manually bundled ML Kit Text Recognition)
# -> d8 -> aapt2 (res + assets + R library) -> zipalign -> apksigner.
# ML Kit: AARs/jars downloaded from Google Maven (dl.google.com) + Maven
# Central, classes.jar goes into d8, arm64-v8a/armeabi-v7a .so files go into lib/,
# model assets go into assets/, ML Kit manifest entries are already merged
# manually into AndroidManifest.xml. Fails hard if any step fails.
set -euo pipefail
cd "$(dirname "$0")"
ROOT="$PWD"

export JAVA_HOME="$HOME/tools/jdk-17.0.20.1+1"
export PATH="$JAVA_HOME/bin:$PATH"
export ANDROID_HOME="$HOME/android-sdk"
export ANDROID_SDK_ROOT="$HOME/android-sdk"

BT="$HOME/android-sdk/build-tools/34.0.0"
AJAR="$HOME/android-sdk/platforms/android-34/android.jar"
KOTLINC="$HOME/tools/kotlinc/bin/kotlinc"
OUT="$ROOT/build"
FINAL="$HOME/workspace/your_files/RekanBridge-v0.3.2.apk"

test -f "$AJAR"
test -x "$KOTLINC"
test -f "$ROOT/keystore.properties"
test -f "$ROOT/rekanbridge-release.jks"

rm -rf "$OUT"
mkdir -p "$OUT/classes" "$OUT/dex" "$OUT/res-compiled" "$OUT/mlkit" "$OUT/assets" "$OUT/rgen" "$OUT/rclasses"

# Download with retries; local DNS is unreliable -> DoH resolution fallback.
fetch() {
  local url="$1" dest="$2"
  if [ -s "$dest" ]; then return 0; fi
  if curl -sL --retry 3 --retry-delay 2 -o "$dest" "$url"; then return 0; fi
  local host
  host=$(echo "$url" | sed -E 's|https?://([^/]+)/.*|\1|')
  local ip
  ip=$(curl -s --max-time 15 "https://dns.google/resolve?name=$host&type=A" | python3 -c 'import sys,json; a=json.load(sys.stdin).get("Answer",[]); print(a[0]["data"] if a else "")' 2>/dev/null || true)
  if [ -n "$ip" ]; then
    curl -sL --retry 3 --resolve "$host:443:$ip" -o "$dest" "$url"
  fi
  test -s "$dest"
}

echo "== Shizuku 13.1.5 dependencies (AARs from Maven Central)"
mkdir -p "$ROOT/libs" "$OUT/shizuku"
for a in api provider aidl; do
  AAR="$ROOT/libs/shizuku-$a-13.1.5.aar"
  fetch "https://repo.maven.apache.org/maven2/dev/rikka/shizuku/$a/13.1.5/$a-13.1.5.aar" "$AAR"
  mkdir -p "$OUT/shizuku/$a"
  (cd "$OUT/shizuku/$a" && unzip -oq "$AAR")
  test -f "$OUT/shizuku/$a/classes.jar"
done
SHIZUKU_JARS="$OUT/shizuku/api/classes.jar:$OUT/shizuku/provider/classes.jar:$OUT/shizuku/aidl/classes.jar"

echo "== bundled ML Kit Text Recognition 16.0.0 dependencies (Google Maven + Maven Central)"
# Transitive artifact list from the text-recognition 16.0.0 POM (traced recursively).
MLKIT_ARTIFACTS="
com.google.mlkit:text-recognition:16.0.0:aar
com.google.mlkit:text-recognition-bundled-common:16.0.0:aar
com.google.mlkit:common:18.8.0:aar
com.google.mlkit:vision-common:17.3.0:aar
com.google.mlkit:vision-interfaces:16.2.0:aar
com.google.android.gms:play-services-mlkit-text-recognition:19.0.0:aar
com.google.android.gms:play-services-mlkit-text-recognition-common:19.0.0:aar
com.google.android.gms:play-services-base:18.1.0:aar
com.google.android.gms:play-services-basement:18.1.0:aar
com.google.android.gms:play-services-tasks:18.0.2:aar
com.google.android.odml:image:1.0.0-beta1:aar
com.google.android.datatransport:transport-api:2.2.1:aar
com.google.android.datatransport:transport-backend-cct:2.3.3:aar
com.google.android.datatransport:transport-runtime:2.2.5:aar
com.google.firebase:firebase-components:16.1.0:aar
com.google.firebase:firebase-annotations:16.0.0:jar
com.google.firebase:firebase-encoders:16.1.0:jar
com.google.firebase:firebase-encoders-json:17.1.0:aar
javax.inject:javax.inject:1:jar
androidx.annotation:annotation:1.0.0:jar
androidx.collection:collection:1.0.0:jar
androidx.core:core:1.2.0:aar
androidx.lifecycle:lifecycle-runtime:2.0.0:aar
androidx.lifecycle:lifecycle-common:2.0.0:jar
androidx.lifecycle:lifecycle-livedata:2.0.0:aar
androidx.lifecycle:lifecycle-livedata-core:2.0.0:aar
androidx.lifecycle:lifecycle-viewmodel:2.0.0:aar
androidx.arch.core:core-common:2.0.0:jar
androidx.arch.core:core-runtime:2.0.0:aar
androidx.versionedparcelable:versionedparcelable:1.1.0:aar
androidx.fragment:fragment:1.0.0:aar
androidx.legacy:legacy-support-core-ui:1.0.0:aar
androidx.legacy:legacy-support-core-utils:1.0.0:aar
androidx.documentfile:documentfile:1.0.0:aar
androidx.loader:loader:1.0.0:aar
androidx.localbroadcastmanager:localbroadcastmanager:1.0.0:aar
androidx.print:print:1.0.0:aar
androidx.customview:customview:1.0.0:aar
androidx.viewpager:viewpager:1.0.0:aar
androidx.coordinatorlayout:coordinatorlayout:1.0.0:aar
androidx.drawerlayout:drawerlayout:1.0.0:aar
androidx.slidingpanelayout:slidingpanelayout:1.0.0:aar
androidx.interpolator:interpolator:1.0.0:aar
androidx.swiperefreshlayout:swiperefreshlayout:1.0.0:aar
androidx.asynclayoutinflater:asynclayoutinflater:1.0.0:aar
androidx.cursoradapter:cursoradapter:1.0.0:aar
androidx.exifinterface:exifinterface:1.0.0:aar
"
mkdir -p "$ROOT/libs/mlkit"
MLKIT_JARS=""
MLKIT_PACKAGES=""
for spec in $MLKIT_ARTIFACTS; do
  IFS=: read -r g a v ext <<<"$spec"
  gp=$(echo "$g" | tr '.' '/')
  FILE="$ROOT/libs/mlkit/$a-$v.$ext"
  if [ ! -s "$FILE" ]; then
    if ! fetch "https://dl.google.com/dl/android/maven2/$gp/$a/$v/$a-$v.$ext" "$FILE"; then
      fetch "https://repo.maven.apache.org/maven2/$gp/$a/$v/$a-$v.$ext" "$FILE"
    fi
  fi
  test -s "$FILE"
  if [ "$ext" = "jar" ]; then
    MLKIT_JARS="$MLKIT_JARS:$FILE"
  else
    DIR="$OUT/mlkit/$a-$v"
    mkdir -p "$DIR"
    (cd "$DIR" && unzip -oq "$FILE")
    test -f "$DIR/classes.jar"
    MLKIT_JARS="$MLKIT_JARS:$DIR/classes.jar"
    pkg=$(grep -o 'package="[^"]*"' "$DIR/AndroidManifest.xml" | head -1 | sed 's/package="//;s/"//')
    if [ -n "$pkg" ]; then MLKIT_PACKAGES="$MLKIT_PACKAGES:$pkg"; fi
    if [ -d "$DIR/assets" ]; then cp -r "$DIR/assets/." "$OUT/assets/"; fi
  fi
done
MLKIT_JARS=${MLKIT_JARS#:}
MLKIT_PACKAGES=${MLKIT_PACKAGES#:}
echo "ML Kit jars: $(echo "$MLKIT_JARS" | tr ':' '\n' | wc -l), R packages: $(echo "$MLKIT_PACKAGES" | tr ':' '\n' | wc -l)"
test -f "$OUT/assets/mlkit-google-ocr-models/taser_tflite_gocrlatin_mbv2_scriptid_aksara_layout_gcn_mobile_engine.binarypb"

echo "== aidl IPrivileged"
mkdir -p "$OUT/aidl-gen" "$OUT/aidl-classes"
"$BT/aidl" -I"$ROOT/aidl" -o"$OUT/aidl-gen" "$ROOT/aidl/com/rekanbridge/app/IPrivileged.aidl"
test -f "$OUT/aidl-gen/com/rekanbridge/app/IPrivileged.java"
"$JAVA_HOME/bin/javac" -encoding UTF-8 -cp "$AJAR" -d "$OUT/aidl-classes" "$OUT/aidl-gen/com/rekanbridge/app/IPrivileged.java"
test -f "$OUT/aidl-classes/com/rekanbridge/app/IPrivileged.class"
(cd "$OUT/aidl-classes" && zip -qr "$OUT/aidl.jar" .)
test -f "$OUT/aidl.jar"

echo "== kotlinc (Kotlin sources + AIDL Java, runtime included)"
find src -name '*.kt' > "$OUT/kotlin-sources.txt"
find "$OUT/aidl-gen" -name '*.java' >> "$OUT/kotlin-sources.txt"
cat "$OUT/kotlin-sources.txt"
"$KOTLINC" \
  -cp "$AJAR:$SHIZUKU_JARS:$MLKIT_JARS" \
  -jvm-target 1.8 \
  -include-runtime \
  -d "$OUT/app.jar" \
  @"$OUT/kotlin-sources.txt"
test -f "$OUT/app.jar"

echo "== aapt2 compile (app res + ML Kit library res)"
"$BT/aapt2" compile --dir res -o "$OUT/res-compiled"
for d in "$OUT"/mlkit/*/; do
  if [ -d "$d/res" ]; then
    name=$(basename "$d")
    mkdir -p "$OUT/res-compiled-$name"
    "$BT/aapt2" compile --dir "$d/res" -o "$OUT/res-compiled-$name"
  fi
done

echo "== aapt2 link (manually merged manifest + ML Kit assets + R library)"
FLATS=$(find "$OUT" -path "$OUT/res-compiled*" -name '*.flat' | sort)
"$BT/aapt2" link \
  -I "$AJAR" \
  --manifest AndroidManifest.xml \
  --min-sdk-version 26 \
  --target-sdk-version 34 \
  --version-code 7 \
  --version-name 0.3.2 \
  -A "$OUT/assets" \
  --java "$OUT/rgen" \
  --extra-packages "$MLKIT_PACKAGES" \
  -o "$OUT/rekanbridge-unsigned.apk" \
  $FLATS
test -f "$OUT/rekanbridge-unsigned.apk"
find "$OUT/rgen" -name 'R.java' | head -5

echo "== compile library R.java"
find "$OUT/rgen" -name 'R.java' > "$OUT/r-sources.txt"
"$JAVA_HOME/bin/javac" -encoding UTF-8 -cp "$AJAR" -d "$OUT/rclasses" @"$OUT/r-sources.txt"
(cd "$OUT/rclasses" && zip -qr "$OUT/r.jar" .)
test -f "$OUT/r.jar"

echo "== d8 (app + Shizuku + ML Kit + R)"
D8_INPUTS="$OUT/app.jar $OUT/aidl.jar $OUT/r.jar $OUT/shizuku/api/classes.jar $OUT/shizuku/provider/classes.jar $OUT/shizuku/aidl/classes.jar $(echo "$MLKIT_JARS" | tr ':' ' ')"
"$BT/d8" --lib "$AJAR" --min-api 26 --output "$OUT/dex" $D8_INPUTS
test -f "$OUT/dex/classes.dex"
ls -l "$OUT/dex"

echo "== dex class list (audit)"
> "$OUT/dex-classes.txt"
for dex in "$OUT"/dex/classes*.dex; do
  "$BT/dexdump" "$dex" 2>/dev/null | grep "Class descriptor" | grep -o "L[^']*;" >> "$OUT/dex-classes.txt" || true
done
sort -u "$OUT/dex-classes.txt" -o "$OUT/dex-classes.txt"
wc -l < "$OUT/dex-classes.txt"
for cls in MainActivity BridgeAccessibilityService BridgeService ConfirmActivity BridgeApp PrivilegedService ShizukuBridge A11yKeeper ShellGuard A11yList WsFrames WsClient WsConnection WsFrameReader RefEngine RefLogic BatchEngine BatchParser BatchControl Reflex TransportState DedupCache SidLogic ScreenFp GuardEval LoopDetector TextVerify ActionsTable SnapShape SkillLogic ShortcutRegistry BinderRecipes TemplateMatch Cbor CborEnvelope ProgramParser GuardedRunner Reflex3 PerceptionCache JsonMaps ShortcutEngine BinderEngine SkillStore ProgramEngine SkillEngine StepRunner OcrEngine RangeLogic; do
  grep -q "Lcom/rekanbridge/app/$cls;" "$OUT/dex-classes.txt" || {
    echo "ENTRY CLASS MISSING FROM DEX: $cls"; exit 1; }
done
echo "v2+v3 entry classes: all present"
for cls in "Lcom/rekanbridge/app/IPrivileged\$Stub;" "Lrikka/shizuku/ShizukuProvider;" "Lrikka/shizuku/Shizuku;" \
  "Lcom/google/mlkit/vision/text/TextRecognition;" \
  "Lcom/google/mlkit/vision/text/latin/TextRecognizerOptions;" \
  "Lcom/google/mlkit/common/internal/MlKitComponentDiscoveryService;" \
  "Lcom/google/mlkit/common/internal/MlKitInitProvider;" \
  "Lcom/google/mlkit/vision/common/InputImage;"; do
  grep -qF "$cls" "$OUT/dex-classes.txt" || { echo "SHIZUKU/MLKIT CLASS MISSING FROM DEX: $cls"; exit 1; }
done
echo "Shizuku/AIDL/ML Kit classes: all present"

echo "== insert dex + ML Kit .so files (arm64-v8a + armeabi-v7a only)"
mkdir -p "$OUT/lib/arm64-v8a" "$OUT/lib/armeabi-v7a"
cp "$OUT/mlkit/text-recognition-bundled-common-16.0.0/jni/arm64-v8a/libmlkit_google_ocr_pipeline.so" "$OUT/lib/arm64-v8a/"
cp "$OUT/mlkit/text-recognition-bundled-common-16.0.0/jni/armeabi-v7a/libmlkit_google_ocr_pipeline.so" "$OUT/lib/armeabi-v7a/"
for so in "$OUT"/lib/*/*.so; do
  echo "-- $so"
  readelf -d "$so" 2>/dev/null | grep NEEDED || true
done
# dex must sit at the APK root named classes*.dex
mkdir -p "$OUT/apkroot"
cp "$OUT"/dex/classes*.dex "$OUT/apkroot/"
cp -r "$OUT/lib" "$OUT/apkroot/"
(cd "$OUT/apkroot" && zip -qr "$OUT/rekanbridge-unsigned.apk" classes*.dex lib)

echo "== zipalign + apksigner"
"$BT/zipalign" -f -p 4 "$OUT/rekanbridge-unsigned.apk" "$OUT/rekanbridge-aligned.apk"
"$BT/zipalign" -c -v 4 "$OUT/rekanbridge-aligned.apk" > "$OUT/zipalign-check.txt"
# shellcheck disable=SC1091
source "$ROOT/keystore.properties"
"$BT/apksigner" sign \
  --ks "$ROOT/$storeFile" \
  --ks-key-alias "$keyAlias" \
  --ks-pass "pass:$storePassword" \
  --key-pass "pass:$keyPassword" \
  --out "$OUT/RekanBridge-v0.3.2.apk" \
  "$OUT/rekanbridge-aligned.apk"

echo "== verification"
"$BT/apksigner" verify --verbose --print-certs "$OUT/RekanBridge-v0.3.2.apk" | tee "$OUT/apksigner-verify.txt" | sed -n '1,12p'
"$BT/aapt2" dump badging "$OUT/RekanBridge-v0.3.2.apk" | sed -n '1,10p'
unzip -l "$OUT/RekanBridge-v0.3.2.apk" > "$OUT/apk-listing.txt"
grep -E '\.so|classes.*\.dex|mlkit-google-ocr-models' "$OUT/apk-listing.txt" | head -30
grep -q 'lib/arm64-v8a/libmlkit_google_ocr_pipeline.so' "$OUT/apk-listing.txt" || { echo "arm64 .so MISSING"; exit 1; }
grep -q 'lib/armeabi-v7a/libmlkit_google_ocr_pipeline.so' "$OUT/apk-listing.txt" || { echo "armeabi-v7a .so MISSING"; exit 1; }
if grep -q 'lib/x86' "$OUT/apk-listing.txt"; then
  echo "UNEXPECTED x86 .so IN APK"; exit 1
fi
grep -q 'assets/mlkit-google-ocr-models/' "$OUT/apk-listing.txt" || { echo "ML Kit model assets MISSING"; exit 1; }
SIZE=$(stat -c %s "$OUT/RekanBridge-v0.3.2.apk")
echo "APK size: $SIZE bytes"
if [ "$SIZE" -gt 41943040 ]; then echo "APK EXCEEDS 40MB"; exit 1; fi

mkdir -p "$(dirname "$FINAL")"
cp "$OUT/RekanBridge-v0.3.2.apk" "$FINAL"
ls -l "$FINAL"
sha256sum "$FINAL"
echo "BUILD DONE: $FINAL"
