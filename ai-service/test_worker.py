import unittest
from unittest.mock import Mock, patch
from config import validate
from worker import MockWorker, CallbackError


class WorkerTest(unittest.TestCase):
    def values(self, **changes):
        return {"AI_WORKER_TOKEN": "test-service-token-with-at-least-32-characters", "REDIS_DATABASE": "6", **changes}

    def test_rejects_wrong_database_remote_callbacks_and_weak_token(self):
        validate(self.values())
        for changes in ({"REDIS_DATABASE":"0"}, {"REDIS_PREFIX":"other:"}, {"AI_BACKEND_URL":"https://example.org"}, {"AI_WORKER_TOKEN":"short"}):
            with self.assertRaises(ValueError): validate(self.values(**changes))

    def test_input_is_only_text_and_never_executed(self):
        with patch("os.system") as system:
            text=MockWorker.result({"prompt":"__import__('os').system('test')\n<script>bad</script>"})
        system.assert_not_called()
        self.assertIn("> __import__",text)
        self.assertIn("模拟",text)

    def worker(self):
        instance=MockWorker.__new__(MockWorker)
        instance.consumer="fixture-worker";instance.prefix="researchhub:test:worker:"
        instance.stream=instance.prefix+"stream:ai:tasks";instance.group=instance.prefix+"ai-workers"
        instance.stopping=False;instance.redis=Mock();instance.heartbeat=Mock()
        return instance

    def test_running_cancellation_finishes_before_return(self):
        worker=self.worker()
        worker.post=Mock(side_effect=[{"claimed":True,"runVersion":1,"input":{"durationSeconds":2,"scenario":"SUCCESS","prompt":"text"}},
            {"shouldCancel":True,"status":"CANCEL_REQUESTED"}, {"status":"CANCELLED"}])
        self.assertTrue(worker.execute("task"))
        self.assertEqual("finish",worker.post.call_args.args[1])
        self.assertEqual("CANCELLED",worker.post.call_args.args[2]["status"])

    def test_failed_callback_is_not_acknowledged(self):
        worker=self.worker();task_id="aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
        worker.redis.xreadgroup.return_value=[(worker.stream,[("1-0",{"taskId":task_id})])]
        worker.execute=Mock(side_effect=CallbackError(503))
        worker.run(once=True)
        worker.redis.xack.assert_not_called()

    def test_committed_or_duplicate_task_is_acknowledged(self):
        worker=self.worker();task_id="aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
        worker.redis.xreadgroup.return_value=[(worker.stream,[("1-0",{"taskId":task_id})])]
        worker.execute=Mock(return_value=True)
        worker.run(once=True)
        worker.redis.xack.assert_called_once_with(worker.stream,worker.group,"1-0")

    def test_invalid_message_is_left_pending_and_once_exits(self):
        worker=self.worker();worker.redis.xreadgroup.return_value=[(worker.stream,[("1-0",{"taskId":"bad-id"})])]
        worker.run(once=True)
        worker.redis.xack.assert_not_called()


if __name__=="__main__": unittest.main()
