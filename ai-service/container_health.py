"""容器健康检查，只读内部健康接口或当前 Worker 心跳。"""
import json
import socket
import sys
from urllib.request import Request, urlopen

from config import environment, validate


def healthy(kind):
    values = environment()
    prefix, token, _ = validate(values)
    if kind == "ai":
        request = Request(
            values.get("AI_SERVICE_URL", "http://127.0.0.1:18100") + "/health",
            headers={"X-Worker-Token": token},
        )
        with urlopen(request, timeout=5) as response:
            return bool(json.load(response).get("ready"))
    if kind == "worker":
        import redis

        client = redis.Redis(
            host=values.get("REDIS_HOST", "127.0.0.1"),
            port=int(values.get("REDIS_PORT", "6379")),
            password=values.get("REDIS_PASSWORD") or None,
            db=6,
            socket_connect_timeout=3,
            socket_timeout=3,
        )
        try:
            pattern = prefix + "ai:worker:live:" + socket.gethostname()[:45] + "-*"
            return next(client.scan_iter(match=pattern, count=100), None) is not None
        finally:
            client.close()
    return False


if __name__ == "__main__":
    try:
        sys.exit(0 if len(sys.argv) == 2 and healthy(sys.argv[1]) else 1)
    except Exception:
        sys.exit(1)
