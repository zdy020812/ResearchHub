"""本机 Worker 配置：只复用 Redis DB 6，不输出凭据。"""
from pathlib import Path
import os
import re
import secrets
import shlex
import sys
from urllib.parse import urlparse

ROOT = Path(__file__).resolve().parents[1]


def environment():
    values = dict(os.environ)
    inherited = set(values)
    env_file = ROOT / ".env"
    if env_file.exists():
        for line in env_file.read_text().splitlines():
            key, sep, raw = line.partition("=")
            if not sep or not re.fullmatch(r"[A-Za-z_][A-Za-z0-9_]*", key):
                continue
            parts = shlex.split(raw, comments=True)
            if key not in inherited: values[key] = parts[0] if parts else ""
    return values


def validate(values):
    if sys.version_info < (3, 11):
        raise ValueError("Worker 需要 Python 3.11 或更高版本")
    if int(values.get("REDIS_DATABASE", "6")) != 6:
        raise ValueError("Worker 只能使用 Redis DB 6")
    prefix = values.get("REDIS_PREFIX", "researchhub:")
    if not prefix.startswith("researchhub:") or not prefix.endswith(":"):
        raise ValueError("Worker Key 前缀必须为 researchhub: 下的命名空间，并以冒号结尾")
    token = values.get("AI_WORKER_TOKEN", "")
    if len(token) < 32 or token.startswith("replace-"):
        raise ValueError("请先执行 ./scripts/worker.sh setup 配置本机服务凭据")
    url = urlparse(values.get("AI_BACKEND_URL", "http://127.0.0.1:18080"))
    if url.scheme not in ("http", "https") or url.hostname not in ("127.0.0.1", "localhost", "::1") or url.username or url.password or url.query or url.fragment or url.path not in ("", "/"):
        raise ValueError("Worker 只允许访问本机业务回调地址")
    return prefix, token, url.geturl().rstrip("/")


def setup():
    env_file = ROOT / ".env"
    if not env_file.exists():
        raise ValueError("请先复制 .env.example 为 .env，并填写已有数据库连接信息")
    text = env_file.read_text()
    existing = None
    for line in text.splitlines():
        if line.startswith("AI_WORKER_TOKEN="):
            parts = shlex.split(line.partition("=")[2], comments=True)
            existing = parts[0] if parts else ""
    if not existing or len(existing) < 32 or existing.startswith("replace-"):
        replacement = "AI_WORKER_TOKEN=" + secrets.token_urlsafe(40)
        if re.search(r"^AI_WORKER_TOKEN=.*$", text, flags=re.M):
            text = re.sub(r"^AI_WORKER_TOKEN=.*$", replacement, text, flags=re.M)
        else:
            text = text.rstrip() + "\n\n# 本机模拟 Worker 独立服务凭据，禁止提交 Git。\n" + replacement + "\n"
        env_file.write_text(text)
    print("本机 Worker 凭据已就绪（未输出凭据）。首次配置后请重启后端。")


if __name__ == "__main__":
    try:
        setup()
    except ValueError as error:
        print(str(error), file=sys.stderr)
        raise SystemExit(2)
