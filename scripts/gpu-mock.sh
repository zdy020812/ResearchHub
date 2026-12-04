#!/usr/bin/env bash
set -euo pipefail
TASK_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
if [[ -f "$TASK_ROOT/.env" ]]; then set -a; source "$TASK_ROOT/.env"; set +a; fi
exec python3 "$TASK_ROOT/infra/gpu_mock.py" "$@"
