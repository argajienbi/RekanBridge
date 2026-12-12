#!/usr/bin/env bash
# RekanBridge CLI wrapper: ./rb <command> ...
# Uses cli/.venv when present, otherwise the system python3.
set -euo pipefail
DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PY="$DIR/cli/.venv/bin/python"
[ -x "$PY" ] || PY="$(command -v python3)"
exec "$PY" "$DIR/cli/rb.py" "$@"
