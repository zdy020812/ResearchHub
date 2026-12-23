#!/usr/bin/env python3
"""仅备份/恢复 ResearchHub 在 Redis DB 6 的命名空间，保留二进制值和 TTL。"""
import argparse
import base64
import json
import os
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "ai-service"))
from config import environment
import redis


def connection(values):
    if values.get("REDIS_DATABASE", "6") != "6":
        raise ValueError("只允许 Redis DB 6")
    prefix = values.get("REDIS_PREFIX", "researchhub:")
    if not prefix.startswith("researchhub:") or not prefix.endswith(":") or any(c in prefix for c in "*?[]\\"):
        raise ValueError("无效的项目命名空间")
    client = redis.Redis(
        host=values.get("REDIS_HOST", "127.0.0.1"),
        port=int(values.get("REDIS_PORT", "6379")),
        password=values.get("REDIS_PASSWORD") or None,
        db=6,
        socket_connect_timeout=5,
        socket_timeout=20,
    )
    client.ping()
    return client, prefix


def milliseconds(client):
    seconds, microseconds = client.time()
    return seconds * 1000 + microseconds // 1000


def encoded(value):
    return base64.b64encode(value).decode("ascii")


def export_keys(client, prefix, path):
    count = 0
    seen = set()
    # 禁止覆盖旧备份；内容包含 Redis 会话及业务运行状态。
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as file:
            header = {"format": 1, "database": 6, "prefix": prefix,
                      "redisVersion": client.info("server")["redis_version"]}
            file.write(json.dumps(header) + "\n")
            for key in client.scan_iter(match=prefix + "*", count=500):
                if key in seen or not key.startswith(prefix.encode()):
                    continue
                seen.add(key)
                with client.pipeline(transaction=True) as pipe:
                    payload, ttl, clock = pipe.dump(key).pttl(key).time().execute()
                if payload is None or ttl == -2:
                    continue
                now = clock[0] * 1000 + clock[1] // 1000
                file.write(json.dumps({
                    "key": encoded(key), "dump": encoded(payload),
                    "expiresAtMs": None if ttl == -1 else now + ttl,
                }) + "\n")
                count += 1
            file.write(json.dumps({"complete": True, "count": count}) + "\n")
    except BaseException:
        path.unlink(missing_ok=True)
        raise
    return count


def read_backup(path, prefix):
    with path.open(encoding="utf-8") as file:
        header = json.loads(file.readline())
        if (header.get("format"), header.get("database"), header.get("prefix")) != (1, 6, prefix):
            raise ValueError("备份的版本、数据库或命名空间不匹配")
        rows = []
        keys = set()
        for line in file:
            row = json.loads(line)
            if row.get("complete") is True:
                if row.get("count") != len(rows) or file.read().strip():
                    raise ValueError("备份结束记录无效")
                return header, rows
            key = base64.b64decode(row["key"], validate=True)
            data = base64.b64decode(row["dump"], validate=True)
            expires = row["expiresAtMs"]
            if not key.startswith(prefix.encode()) or key in keys or not data:
                raise ValueError("备份包含越界或重复的 Key")
            if expires is not None and (type(expires) is not int or expires < 0):
                raise ValueError("备份有效期无效")
            keys.add(key)
            rows.append((key, data, expires))
    raise ValueError("备份不完整，拒绝恢复")


def restore_keys(client, prefix, rows):
    if next(client.scan_iter(match=prefix + "*", count=100), None) is not None:
        raise ValueError("目标命名空间已有数据，拒绝覆盖或混合；如果是原数据库，请直接复用")
    restored = expired = 0
    for key, data, expires in rows:
        ttl = 0
        if expires is not None:
            ttl = expires - milliseconds(client)
            if ttl <= 0:
                expired += 1
                continue
        # RESTORE 默认拒绝已存在的 Key，不使用 REPLACE。
        client.restore(key, ttl, data)
        restored += 1
    return restored, expired


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=["export", "inspect", "restore"])
    parser.add_argument("file", type=Path)
    args = parser.parse_args()
    values = environment()
    prefix = values.get("REDIS_PREFIX", "researchhub:")
    try:
        if args.action == "inspect":
            header, rows = read_backup(args.file, prefix)
            print(f"完整备份：DB 6，{prefix}，Redis {header['redisVersion']}，{len(rows)} 个 Key")
            return 0
        with connection(values)[0] as client:
            if args.action == "export":
                count = export_keys(client, prefix, args.file)
                print(f"已备份 {count} 个项目 Key；未修改源 Redis")
            else:
                header, rows = read_backup(args.file, prefix)
                print(f"源 Redis {header['redisVersion']}，目标 Redis {client.info('server')['redis_version']}")
                restored, expired = restore_keys(client, prefix, rows)
                print(f"已恢复 {restored} 个 Key，跳过 {expired} 个已过期 Key")
        return 0
    except (ValueError, OSError, KeyError, redis.RedisError) as exc:
        # Redis 原始错误可能含 Key 或凭据，仅在本地显示异常类型。
        detail = str(exc) if isinstance(exc, ValueError) else type(exc).__name__
        print(f"操作中止：{detail}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
