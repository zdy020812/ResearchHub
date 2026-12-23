#!/usr/bin/env bash
set -euo pipefail
TASK_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$TASK_ROOT"
docker compose ps
docker compose exec -T backend sh -c 'curl -fsS "http://127.0.0.1:$SERVER_PORT/actuator/health/readiness"'
echo
docker compose exec -T ai python container_health.py ai
docker compose exec -T worker python container_health.py worker
docker compose exec -T frontend sh -c 'wget -qO /dev/null "http://127.0.0.1:$RH_WEB_PORT/api/auth/csrf"'
echo '后端就绪、AI 鉴权健康、Worker 心跳及前端 API 代理均已通过。'
