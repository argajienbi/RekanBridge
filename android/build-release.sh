#!/usr/bin/env bash
# Build the RekanBridge v0.1.1 release APK from scratch:
# aidl -> javac (stub) -> kotlinc (Kotlin + Shizuku jars) -> d8 -> aapt2 -> zipalign -> apksigner.
# Fails hard (set -euo pipefail) if any step fails.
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
FINAL="$HOME/workspace/your_files/RekanBridge-v0.1.1.apk"
SHIZUKU_JARS="$ROOT/libs/x-api/classes.jar:$ROOT/libs/x-aidl/classes.jar:$ROOT/libs/x-provider/classes.jar"

test -f "$AJAR"
test -x "$KOTLINC"
test -f "$ROOT/keystore.properties"
test -f "$ROOT/rekanbridge-release.jks"
for j in x-api x-aidl x-provider; do test -f "$ROOT/libs/$j/classes.jar"; done

rm -rf "$OUT"
mkdir -p "$OUT/classes" "$OUT/dex" "$OUT/res-compiled" "$OUT/aidl-gen" "$OUT/aidl-classes"

echo "== aidl (stub IPrivileged) + javac"
"$BT/aidl" -I "$ROOT/aidl" -o "$OUT/aidl-gen" "$ROOT/aidl/com/rekanbridge/app/IPrivileged.aidl"
test -f "$OUT/aidl-gen/com/rekanbridge/app/IPrivileged.java"
javac -cp "$AJAR" -d "$OUT/aidl-classes" "$OUT/aidl-gen/com/rekanbridge/app/IPrivileged.java"
(cd "$OUT/aidl-classes" && jar cf "$OUT/aidl.jar" .)
test -f "$OUT/aidl.jar"

echo "== kotlinc (all Kotlin sources, runtime included)"
find src -name '*.kt' > "$OUT/kotlin-sources.txt"
cat "$OUT/kotlin-sources.txt"
"$KOTLINC" \
  -cp "$AJAR:$SHIZUKU_JARS:$OUT/aidl.jar" \
  -jvm-target 1.8 \
  -include-runtime \
  -d "$OUT/app.jar" \
  @"$OUT/kotlin-sources.txt"
test -f "$OUT/app.jar"

echo "== d8"
"$BT/d8" --lib "$AJAR" --min-api 26 --output "$OUT/dex" \
  "$OUT/app.jar" "$OUT/aidl.jar" \
  "$ROOT/libs/x-api/classes.jar" "$ROOT/libs/x-aidl/classes.jar" "$ROOT/libs/x-provider/classes.jar"
test -f "$OUT/dex/classes.dex"

echo "== dex class list (audit)"
"$BT/dexdump" "$OUT/dex/classes.dex" 2>/dev/null | grep "Class descriptor" | grep -o "L[^']*;" | sort -u > "$OUT/dex-classes.txt"
wc -l < "$OUT/dex-classes.txt"
for cls in MainActivity BridgeAccessibilityService BridgeService ConfirmActivity BridgeApp PrivilegedService ShizukuBridge DedupCache DedupPolicy; do
  grep -q "Lcom/rekanbridge/app/$cls;" "$OUT/dex-classes.txt" || {
    echo "ENTRY CLASS MISSING FROM DEX: $cls"; exit 1; }
done
for cls in "Lrikka/shizuku/ShizukuProvider;" "Lrikka/shizuku/Shizuku;" "Lcom/rekanbridge/app/IPrivileged;"; do
  grep -q "$cls" "$OUT/dex-classes.txt" || {
    echo "DEPENDENCY CLASS MISSING FROM DEX: $cls"; exit 1; }
done
echo "entry + dependency classes: all present"

echo "== aapt2 compile + link"
"$BT/aapt2" compile --dir res -o "$OUT/res-compiled"
"$BT/aapt2" link \
  -I "$AJAR" \
  --manifest AndroidManifest.xml \
  --min-sdk-version 26 \
  --target-sdk-version 34 \
  --version-code 2 \
  --version-name 0.1.1 \
  -o "$OUT/rekanbridge-unsigned.apk" \
  "$OUT/res-compiled"/*.flat

echo "== insert classes.dex"
cp "$OUT/dex/classes.dex" "$OUT/classes.dex"
(cd "$OUT" && zip -q rekanbridge-unsigned.apk classes.dex)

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
  --out "$OUT/RekanBridge-v0.1.1.apk" \
  "$OUT/rekanbridge-aligned.apk"

echo "== verification"
"$BT/apksigner" verify --verbose --print-certs "$OUT/RekanBridge-v0.1.1.apk" | tee "$OUT/apksigner-verify.txt" | sed -n '1,12p'
"$BT/aapt2" dump badging "$OUT/RekanBridge-v0.1.1.apk" | sed -n '1,10p'
unzip -l "$OUT/RekanBridge-v0.1.1.apk"
if unzip -l "$OUT/RekanBridge-v0.1.1.apk" | grep -q '\.so'; then
  echo "UNEXPECTED .so FILE IN APK"; exit 1
fi
echo "no .so (pure Kotlin + Shizuku Java jars): OK"

mkdir -p "$(dirname "$FINAL")"
cp "$OUT/RekanBridge-v0.1.1.apk" "$FINAL"
ls -l "$FINAL"
sha256sum "$FINAL"
echo "BUILD DONE: $FINAL"
