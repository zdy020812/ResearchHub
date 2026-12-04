#!/usr/bin/env bash
set -euo pipefail
TASK_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$TASK_ROOT"
case "${1:-run}" in
 setup)
  ./scripts/worker.sh setup
  ai-service/.venv/bin/python - <<'PY'
from pathlib import Path
import secrets,base64,re
p=Path('.env');text=p.read_text()
if not any(line.startswith('MODEL_MASTER_KEY=') and line.split('=',1)[1].strip() for line in text.splitlines()):
 line='MODEL_MASTER_KEY='+base64.b64encode(secrets.token_bytes(32)).decode()
 text=re.sub(r'^MODEL_MASTER_KEY=.*$',line,text,flags=re.M) if re.search(r'^MODEL_MASTER_KEY=',text,flags=re.M) else text+'\n'+line+'\n'
 p.write_text(text);p.chmod(0o600)
print('AI 环境与加密主密钥已就绪（未输出凭据）。请保留主密钥备份。')
PY
  ;;
 run) exec ai-service/.venv/bin/python ai-service/run_service.py ;;
 acceptance) exec ai-service/.venv/bin/python tests/m4_acceptance.py ;;
 test) exec ai-service/.venv/bin/python -m unittest discover -s ai-service -p 'test_*.py' -v ;;
 *) echo 'Usage: ./scripts/ai.sh [setup|run|test|acceptance]';exit 1 ;;
esac
