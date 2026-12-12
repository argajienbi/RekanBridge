#!/usr/bin/env bash
# Local WS integration test: Python server mimics the §1 contract <-> Kotlin WS client (host JVM).
set -euo pipefail
cd "$(dirname "$0")/.."
ROOT="$PWD"
SRC="$ROOT/src/com/rekanbridge/app"
TEST="$ROOT/test"
OUT="$ROOT/build/host-tests"
KOTLINC="$HOME/tools/kotlinc/bin/kotlinc"

export JAVA_HOME="$HOME/tools/jdk-17.0.20.1+1"
export PATH="$JAVA_HOME/bin:$PATH"

mkdir -p "$OUT"
"$KOTLINC" -include-runtime -d "$OUT/WsClientHostTest.jar" \
  "$SRC/WsFrames.kt" "$SRC/WsClient.kt" "$SRC/Cbor.kt" "$TEST/WsClientHostTest.kt"

python3 "$TEST/ws_local_server.py" > "$OUT/ws-server.log" 2>&1 &
SERVER_PID=$!
trap 'kill $SERVER_PID 2>/dev/null || true' EXIT
sleep 1

# preferIPv4Stack: the host JVM on this VM picks an IPv6 socket for 127.0.0.1 and
# the connection gets intercepted by the gateway; force IPv4 so local loopback stays local.
java -Djava.net.preferIPv4Stack=true -jar "$OUT/WsClientHostTest.jar"
wait $SERVER_PID
echo "--- server log ---"
cat "$OUT/ws-server.log"
echo "LOCAL WS INTEGRATION TEST PASS"
