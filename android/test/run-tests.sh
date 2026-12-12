#!/usr/bin/env bash
# Run all RekanBridge host unit tests (pure JVM, no device).
# Each test is compiled as its own jar (several main() functions).
set -euo pipefail
cd "$(dirname "$0")/.."
ROOT="$PWD"
SRC="$ROOT/src/com/rekanbridge/app"
TEST="$ROOT/test"
OUT="$ROOT/build/host-tests"
KOTLINC="$HOME/tools/kotlinc/bin/kotlinc"
AJAR="$HOME/android-sdk/platforms/android-34/android.jar"

export JAVA_HOME="$HOME/tools/jdk-17.0.20.1+1"
export PATH="$JAVA_HOME/bin:$PATH"

rm -rf "$OUT"
mkdir -p "$OUT"

run_test() {
  local name="$1"; local maincls="$2"; shift 2
  echo "== $name"
  "$KOTLINC" -cp "$AJAR" -include-runtime -d "$OUT/$name.jar" "$@" "$TEST/$name.kt"
  java -cp "$OUT/$name.jar:$AJAR" "com.rekanbridge.app.$maincls"
}

# Original tests
run_test HkdfTest HkdfTestKt "$SRC/Crypto.kt"
run_test DedupTest DedupTest "$SRC/Dedup.kt"
run_test ShellGuardTest ShellGuardTestKt "$SRC/ShellGuard.kt"
run_test A11yListTest A11yListTestKt "$SRC/A11yList.kt"

# v2 tests
run_test WsFramesTest WsFramesTestKt "$SRC/WsFrames.kt" "$SRC/WsClient.kt"
run_test RefsTest RefsTestKt "$SRC/Refs.kt" "$SRC/V3Logic.kt"
run_test BatchParserTest BatchParserTestKt "$SRC/BatchParser.kt" "$SRC/Dedup.kt"
run_test ReflexTest ReflexTestKt "$SRC/Refs.kt" "$SRC/Reflex.kt" "$SRC/Session.kt" "$SRC/V3Logic.kt"

# v3 tests
run_test V3LogicTest V3LogicTestKt "$SRC/Refs.kt" "$SRC/V3Logic.kt" "$SRC/Cbor.kt" "$SRC/Session.kt" "$SRC/Reflex.kt" "$SRC/Reflex3.kt" "$SRC/ShellGuard.kt"
run_test ProgramParserTest ProgramParserTestKt "$SRC/Refs.kt" "$SRC/V3Logic.kt" "$SRC/BatchParser.kt" "$SRC/ProgramParser.kt"

# v0.3.1 tests
run_test RangeLogicTest RangeLogicTestKt "$SRC/RangeLogic.kt"
run_test WsWriterTest WsWriterTestKt "$SRC/WsFrames.kt" "$SRC/WsClient.kt"

echo "ALL HOST UNIT TESTS PASS"
