#!/usr/bin/env bash
set -euo pipefail
TASK_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
# NVM 用户在新 shell 中先加载 nvm，再选择 .nvmrc 锁定的版本。
if [[ -f "$HOME/.nvm/nvm.sh" ]]; then
  source "$HOME/.nvm/nvm.sh"
  cd "$TASK_ROOT"
  nvm use --silent
fi
cd "$TASK_ROOT/frontend"
if [[ $# -eq 0 ]]; then set -- run dev; fi
exec npm "$@"
