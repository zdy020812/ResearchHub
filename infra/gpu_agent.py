#!/usr/bin/env python3
"""只读采集一台服务器的 NVIDIA GPU 指标；标准库，无需 root 或 CUDA Python 包。"""
import argparse
import csv
import hashlib
import hmac
import io
import json
import os
import secrets
import subprocess
import sys
import time
from datetime import datetime, timezone
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen

FIELDS = "uuid,index,name,memory.total,memory.used,utilization.gpu,temperature.gpu"


def collect():
    output = subprocess.check_output(
        ["nvidia-smi", "--query-gpu=" + FIELDS, "--format=csv,noheader,nounits"],
        text=True, timeout=12,
    )
    gpus = []
    for row in csv.reader(io.StringIO(output)):
        if not row:
            continue
        if len(row) != 7:
            raise ValueError("nvidia-smi 返回字段数量不符")
        uuid, index, model, total, used, util, temp = (item.strip() for item in row)
        gpus.append({
            "uuid": uuid, "index": int(index), "model": model,
            "memoryTotalMiB": int(total), "memoryUsedMiB": int(used),
            "utilizationPercent": int(util),
            "temperatureC": None if temp in ("N/A", "[Not Supported]") else int(temp),
        })
    if not gpus:
        raise ValueError("nvidia-smi 没有返回 GPU")
    return gpus


def send(url, token, server_id, gpus):
    payload = json.dumps({"serverId": server_id,
                          "collectedAt": datetime.now(timezone.utc).isoformat(),
                          "gpus": gpus}, separators=(",", ":")).encode()
    sent = str(int(time.time()))
    nonce = secrets.token_urlsafe(24)
    signature = hmac.new(token.encode(), sent.encode() + b"\n" + nonce.encode() + b"\n" + payload,
                         hashlib.sha256).hexdigest()
    request = Request(url.rstrip("/") + "/internal/gpu/telemetry", data=payload, method="POST",
                      headers={"Content-Type": "application/json", "X-GPU-Sent-At": sent,
                               "X-GPU-Nonce": nonce, "X-GPU-Signature": signature})
    with urlopen(request, timeout=10) as response:
        if response.status != 200:
            raise RuntimeError("上报状态异常")


def main():
    parser = argparse.ArgumentParser(description="ResearchHub GPU 只读采集器")
    parser.add_argument("--once", action="store_true", help="采集并上报一次后退出")
    parser.add_argument("--probe", action="store_true", help="只读取本机 GPU 并输出摘要，不联网")
    parser.add_argument("--interval", type=int, default=30, help="轮询秒数，至少 15")
    args = parser.parse_args()
    if args.probe:
        try:
            for gpu in collect():
                print(f"GPU {gpu['index']}: {gpu['model']} · {gpu['uuid']} · {gpu['memoryUsedMiB']}/{gpu['memoryTotalMiB']} MiB · {gpu['utilizationPercent']}% · {gpu['temperatureC']}°C")
            return 0
        except (subprocess.CalledProcessError, subprocess.TimeoutExpired, ValueError, OSError) as error:
            print(f"采集失败：{type(error).__name__}", file=sys.stderr)
            return 1
    url = os.environ.get("RESEARCHHUB_URL", "").rstrip("/")
    token = os.environ.get("GPU_AGENT_TOKEN", "")
    server_id = os.environ.get("GPU_SERVER_ID", "lab-gpu-01")
    if not url.startswith("https://") and not url.startswith("http://127.0.0.1:"):
        parser.error("RESEARCHHUB_URL 必须是可从服务器访问的 HTTPS 地址")
    if len(token) < 32 or not server_id.replace("_", "").replace("-", "").isalnum():
        parser.error("请配置至少 32 字符的 GPU_AGENT_TOKEN 与合法 GPU_SERVER_ID")
    if args.interval < 15:
        parser.error("--interval 不得小于 15 秒")
    while True:
        try:
            gpus = collect()
            send(url, token, server_id, gpus)
            print(f"{datetime.now().astimezone().isoformat(timespec='seconds')} 已上报 {len(gpus)} 张 GPU", flush=True)
        except (subprocess.CalledProcessError, subprocess.TimeoutExpired, ValueError, HTTPError, URLError, OSError, RuntimeError) as error:
            print(f"采集/上报失败：{type(error).__name__}" + (f" HTTP {error.code}" if isinstance(error, HTTPError) else ""), file=sys.stderr, flush=True)
            if args.once:
                return 1
        if args.once:
            return 0
        time.sleep(args.interval)


if __name__ == "__main__":
    sys.exit(main())
