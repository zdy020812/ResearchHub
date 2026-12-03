"""M3a 单 Redis 教学版：消费组读任务，Java 鉴权回调写事实，终态提交后 ACK。

不执行输入中的命令，不连接模型，不直接连接 MySQL；PEL 自动回收留待 M3b。
"""
import argparse
import json
import logging
import signal
import socket
import time
import uuid
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen

import redis
from config import environment, validate

LOG = logging.getLogger("researchhub.mock-worker")
TERMINAL = {"SUCCEEDED", "FAILED", "CANCELLED"}


class CallbackError(Exception):
    def __init__(self, status):
        self.status = status


class MockWorker:
    def __init__(self, values):
        self.prefix, self.token, self.base = validate(values)
        self.stream = self.prefix + "stream:ai:tasks"
        self.group = self.prefix + "ai-workers"
        self.consumer = socket.gethostname()[:45] + "-" + uuid.uuid4().hex[:16]
        self.redis = redis.Redis(host=values.get("REDIS_HOST", "127.0.0.1"), port=int(values.get("REDIS_PORT", "6379")),
            password=values.get("REDIS_PASSWORD") or None, db=6, decode_responses=True, protocol=2,
            socket_connect_timeout=3, socket_timeout=5)
        self.stopping = False

    def heartbeat(self):
        self.redis.set(self.prefix + "ai:worker:heartbeat", str(int(time.time())), ex=15)

    def post(self, task_id, action, body):
        payload = json.dumps(body, ensure_ascii=False).encode()
        for attempt in range(3):
            request = Request(self.base + f"/internal/ai/tasks/{task_id}/{action}", data=payload,
                headers={"Content-Type": "application/json", "X-Worker-Token": self.token}, method="POST")
            try:
                with urlopen(request, timeout=10) as response:
                    return json.load(response)
            except HTTPError as error:
                if error.code < 500:
                    raise CallbackError(error.code) from None
            except (URLError, TimeoutError, OSError):
                pass
            if attempt < 2:
                time.sleep(0.3 * (attempt + 1))
        # 只重送同一幂等 HTTP 回调，不重新执行业务任务；失败时不 ACK。
        raise CallbackError(503)

    @staticmethod
    def result(task):
        excerpt = "\n".join("> " + line for line in task["prompt"].splitlines())
        return ("# 模拟任务结果\n\n> 本结果由本地模拟执行服务生成，用于验证任务提交、排队、状态更新与结果保存。\n\n"
            "## 输入摘录\n\n" + excerpt + "\n\n## 演示执行记录\n\n"
            "1. 已领取排队任务并保存运行状态。\n2. 已按设置的演示时长更新进度。\n3. 已生成并持久化这份演示结果。\n\n"
            "模拟执行不产生模型费用。")

    def execute(self, task_id):
        claim = self.post(task_id, "start", {"workerId": self.consumer})
        if not claim["claimed"]:
            return True  # 重复消息或已取消任务不再次执行。
        common = {"workerId": self.consumer, "runVersion": claim["runVersion"]}
        task = claim["input"]
        start, duration = time.monotonic(), task["durationSeconds"]
        while True:
            elapsed = time.monotonic() - start
            self.heartbeat()
            progress = min(95, int(elapsed / duration * 95))
            state = self.post(task_id, "progress", {**common, "progress": progress,
                "step": "PREPARING" if progress < 10 else "SIMULATING" if progress < 85 else "FINALIZING"})
            if state["shouldCancel"]:
                if state["status"] not in TERMINAL:
                    self.post(task_id, "finish", {**common, "status": "CANCELLED", "result": None})
                return True
            if elapsed >= duration:
                break
            time.sleep(min(0.5, duration - elapsed))
        status = "FAILED" if task["scenario"] == "FAIL" else "SUCCEEDED"
        stored = self.post(task_id, "finish", {**common, "status": status,
            "result": self.result(task) if status == "SUCCEEDED" else None})
        return stored["status"] in TERMINAL

    def run(self, once=False):
        self.redis.ping()
        try:
            # 从 0 创建组，启动前已排队的消息也能消费；不裁剪未确认消息。
            self.redis.xgroup_create(self.stream, self.group, id="0", mkstream=True)
        except redis.ResponseError as error:
            if not str(error).startswith("BUSYGROUP"):
                raise
        LOG.info("模拟 Worker 已连接 Redis DB 6，等待任务")
        while not self.stopping:
            self.heartbeat()
            records = self.redis.xreadgroup(self.group, self.consumer, {self.stream: ">"}, count=1, block=1000)
            if not records:
                if once:
                    break
                continue
            for _, entries in records:
                for message_id, fields in entries:
                    task_id = fields.get("taskId", "")
                    if not re_valid_id(task_id):
                        LOG.warning("忽略无效任务消息，保留待处理记录")
                        if once:
                            self.stopping = True
                        continue
                    try:
                        if self.execute(task_id):
                            # 成功/失败/取消均先由 Java 提交 MySQL，再确认消息。
                            self.redis.xack(self.stream, self.group, message_id)
                            LOG.info("任务消息已确认 taskId=%s", task_id)
                    except CallbackError as error:
                        if error.status == 404:
                            # API 事务回滚后的孤立消息没有已受理事实，可安全丢弃。
                            self.redis.xack(self.stream, self.group, message_id)
                        elif error.status in (401, 403):
                            raise ValueError("Worker 服务鉴权失败，请检查本机配置并重启后端") from None
                        else:
                            LOG.warning("任务回调未完成，消息保留在 PEL taskId=%s status=%s", task_id, error.status)
                    if once:
                        self.stopping = True
        self.redis.close()


def re_valid_id(value):
    try:
        return str(uuid.UUID(value)) == value
    except (ValueError, AttributeError):
        return False


def main():
    parser = argparse.ArgumentParser(description="ResearchHub 本地模拟 Worker")
    parser.add_argument("--once", action="store_true", help="最多处理一条新消息后退出")
    args = parser.parse_args()
    worker = MockWorker(environment())
    def stop(_signum, _frame):
        worker.stopping = True
        LOG.info("正在停止，完成当前模拟任务后退出")
    signal.signal(signal.SIGTERM, stop)
    signal.signal(signal.SIGINT, stop)
    try:
        worker.run(args.once)
    except (ValueError, redis.RedisError) as error:
        LOG.error("Worker 无法继续：%s", str(error) if isinstance(error, ValueError) else type(error).__name__)
        return 2
    return 0


if __name__ == "__main__":
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
    raise SystemExit(main())
