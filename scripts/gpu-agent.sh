#!/usr/bin/env bash
set -euo pipefail
TASK_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
if [[ "${1:-}" == "--probe" ]]; then
  exec python3 "$TASK_ROOT/infra/gpu_agent.py" "$@"
fi
if [[ -f "$TASK_ROOT/.env" ]]; then
  set -a
  source "$TASK_ROOT/.env"
  set +a
fi
if [[ "${1:-}" == "setup" ]]; then
  python3 - "$TASK_ROOT/.env" <<'PY'
import os
import re
import secrets
import sys
from pathlib import Path

path = Path(sys.argv[1])
if not path.is_file():
    sys.exit("请先复制 .env.example 为 .env 并配置部署环境")
token = os.environ.get("GPU_AGENT_TOKEN", "")
if len(token) < 32 or token == os.environ.get("GPU_MOCK_TOKEN"):
    text = path.read_text()
    line = "GPU_AGENT_TOKEN=" + secrets.token_urlsafe(40)
    if re.search(r"^GPU_AGENT_TOKEN=.*$", text, re.M):
        text = re.sub(r"^GPU_AGENT_TOKEN=.*$", line, text, flags=re.M)
    else:
        text = text.rstrip() + "\n" + line + "\n"
    path.write_text(text)
path.chmod(0o600)
print("真实 GPU 采集凭据已就绪，请启动或重启后端（未输出凭据）")
PY
  exit 0
fi
exec python3 -u "$TASK_ROOT/infra/gpu_agent.py" "$@"
