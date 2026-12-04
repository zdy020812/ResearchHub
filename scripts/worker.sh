#!/usr/bin/env bash
set -euo pipefail
TASK_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
TASK_PYTHON="$TASK_ROOT/ai-service/.venv/bin/python"
cd "$TASK_ROOT"
case "${1:-run}" in
  setup)
    "${PYTHON_BIN:-python3}" -c 'import sys; assert sys.version_info >= (3, 11), "需要 Python 3.11+"'
    "${PYTHON_BIN:-python3}" -m venv ai-service/.venv
    "$TASK_PYTHON" -m pip install -r ai-service/requirements.txt
    exec "$TASK_PYTHON" ai-service/config.py
    ;;
  run)
    [[ -x "$TASK_PYTHON" ]] || { echo '请先运行 ./scripts/worker.sh setup'; exit 1; }
    if [[ $# -gt 0 ]]; then shift; fi
    exec "$TASK_PYTHON" ai-service/worker.py "$@"
    ;;
  test)
    exec "$TASK_PYTHON" -m unittest discover -s ai-service -p 'test_*.py' -v
    ;;
  acceptance)
    exec "$TASK_PYTHON" tests/m3b_acceptance.py
    ;;
  *) echo 'Usage: ./scripts/worker.sh [setup|run [--once]|test|acceptance]'; exit 1 ;;
esac
