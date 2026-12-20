"""M7 报告生成回归测试：使用内存中模拟的模型 SSE 响应，不访问信息服务或外部模型。"""

import json
import threading
import time
import unittest
from unittest.mock import patch

import httpx
from rag_work import execute_work


class ReportWorkTest(unittest.TestCase):
    def test_real_mode_sends_frozen_experiments_and_tracks_provider_usage(self):
        """验证无论文时的真实模型分支仍能生成报告，并经过模型预算回调。"""
        requests = []
        content = (
            "data: "
            + json.dumps(
                {"choices": [{"delta": {"content": "准确率 80% [E1]。"}}]},
                ensure_ascii=False,
            )
            + "\n\ndata: "
            + json.dumps(
                {
                    "choices": [],
                    "usage": {"prompt_tokens": 120, "completion_tokens": 12},
                }
            )
            + "\n\ndata: [DONE]\n\n"
        )

        def serve(request):
            requests.append(json.loads(request.content))
            return httpx.Response(200, text=content)

        class Worker:
            consumer = "fixture"
            deadline = None

            def __init__(self):
                self.calls = []

            def owns(self, *_):
                return True

            def heartbeat(self):
                pass

            def post(self, task_id, action, body):
                self.calls.append((action, body))
                if action == "progress":
                    return {
                        "shouldCancel": False,
                        "status": "RUNNING",
                        "leaseSeconds": 3,
                    }
                return {"ack": True}

        work = {
            "type": "RESEARCH_REPORT",
            "mode": "REAL",
            "question": "整理本周实验",
            "documents": [],
            "experimentSources": [
                {
                    "code": "E1",
                    "id": "fixture",
                    "revision": 2,
                    "experiment": {"metrics": [{"name": "Accuracy", "value": 80}]},
                }
            ],
            "comparison": [],
            "tools": [],
            "chat": {
                "baseUrl": "https://fixture.invalid",
                "apiKey": "fixture-key",
                "provider": "OPENAI_COMPATIBLE",
                "model": "fixture",
                "maxTokens": 512,
            },
        }
        claim = {
            "work": work,
            "runVersion": 1,
            "leaseToken": "fixture",
            "leaseSeconds": 3,
            "lastSeq": 0,
        }
        worker = Worker()
        # 使用现有 OpenAI 兼容 SSE 解析器，只有网络传输由 MockTransport 替换。
        real_client = httpx.Client
        with patch(
            "rag_work.public_url", return_value="https://fixture.invalid"
        ), patch(
            "rag_work.httpx.Client",
            side_effect=lambda **kwargs: real_client(
                transport=httpx.MockTransport(serve), **kwargs
            ),
        ), patch(
            "rag_work.service_call", side_effect=AssertionError("无论文时不应检索")
        ):
            self.assertTrue(
                execute_work(worker, "fixture", claim, None, time.monotonic())
            )
        self.assertEqual(len(requests), 1)
        message = requests[0]["messages"][-1]["content"]
        self.assertIn('"revision": 2', message)
        self.assertIn('"value": 80', message)
        self.assertIn("[E1]", message)
        self.assertNotIn("tools", requests[0])
        self.assertEqual(sum(action == "model-call" for action, _ in worker.calls), 1)
        action, finish = worker.calls[-1]
        self.assertEqual(action, "finish")
        self.assertEqual(finish["status"], "SUCCEEDED")
        self.assertEqual(finish["result"], "准确率 80% [E1]。")
        self.assertEqual(finish["data"]["usage"]["completion_tokens"], 12)
        self.assertEqual(finish["data"]["providedCodes"], [])


if __name__ == "__main__":
    unittest.main()
