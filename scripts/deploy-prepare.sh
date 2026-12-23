#!/usr/bin/env bash
# 由部署用户执行一次。只准备宿主机目录和本项目 .env 中 UID/GID，不连接数据库。
set -euo pipefail
TASK_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$TASK_ROOT"
if [[ ! -f .env ]]; then
  echo '请先复制 .env.example 到 .env 并填写已有服务的连接资料。'
  exit 1
fi
if [[ "$(id -u)" == "0" ]]; then
  echo '请使用部署项目的普通 Linux 用户运行此脚本，Docker 操作需要时另外使用 sudo。'
  exit 1
fi

python3 - <<'PY'
import base64
import os
import re
import shlex
from pathlib import Path

config = Path(".env")
original = config.read_text()
values = {}
for line in original.splitlines():
    key, sep, raw = line.partition("=")
    if sep and re.fullmatch(r"[A-Za-z_][A-Za-z0-9_]*", key):
        parts = shlex.split(raw, comments=True)
        values[key] = parts[0] if parts else ""

if values.get("MYSQL_DATABASE", "researchhub") != "researchhub":
    raise SystemExit("MYSQL_DATABASE 必须是 researchhub")
if values.get("REDIS_DATABASE", "6") != "6":
    raise SystemExit("REDIS_DATABASE 必须是 6")
prefix = values.get("REDIS_PREFIX", "researchhub:")
if not prefix.startswith("researchhub:") or not prefix.endswith(":"):
    raise SystemExit("REDIS_PREFIX 必须以 researchhub: 开头并且以冒号结尾")
if len(values.get("AI_WORKER_TOKEN", "")) < 32:
    raise SystemExit("AI_WORKER_TOKEN 缺失。迁移时复制原值；新环境可执行 python3 ai-service/config.py")
try:
    master = base64.b64decode(values.get("MODEL_MASTER_KEY", ""), validate=True)
    if len(master) != 32:
        raise ValueError()
except ValueError:
    raise SystemExit("MODEL_MASTER_KEY 必须是已有的 32 字节 Base64 主密钥。迁移时复制原值，不能重新生成。")
for label in ("MYSQL_PASSWORD", "REDIS_PASSWORD"):
    if label not in values or values[label].startswith("replace-with-"):
        raise SystemExit(f"请填写现有服务的 {label}")

data = Path(values.get("RH_DATA_DIR") or ".data").expanduser()
for name in ("documents", "avatars", "community", "im", "models", "qdrant", "parsed"):
    directory = data / name
    directory.mkdir(parents=True, exist_ok=True, mode=0o700)
    if not os.access(directory, os.R_OK | os.W_OK | os.X_OK):
        raise SystemExit(f"数据目录 {directory} 需要部署用户读写权限")

updated = original
for key, value in (("RH_UID", os.getuid()), ("RH_GID", os.getgid())):
    line = f"{key}={value}"
    pattern = rf"^{key}=.*$"
    if re.search(pattern, updated, re.M):
        # 删除重复的 UID/GID 行，仅保留一个部署用户的值。
        updated = re.sub(pattern + r"\n?", "", updated, flags=re.M)
    updated = updated.rstrip() + "\n" + line + "\n"
config.chmod(0o600)
if updated != original:
    config.write_text(updated)
print("目录与容器运行 UID/GID 已准备；已有数据库、Redis、密钥和文件未被修改。")
PY
