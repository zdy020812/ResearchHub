import hashlib
import hmac
import json
import os
from pathlib import Path
import sys
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "infra"))
import gpu_agent


class AgentTests(unittest.TestCase):
    @patch("gpu_agent.subprocess.check_output")
    def test_collects_real_fields_and_preserves_unsupported_values(self, command):
        command.return_value = (
            "GPU-abcdef01, 0, NVIDIA GeForce RTX 5090, 32604, 12000, 40, 70, 180.53, 42\n"
            "GPU-abcdef02, 1, NVIDIA A100, 40960, 0, 0, 35, [Not Supported], N/A\n"
        )
        gpus = gpu_agent.collect()
        self.assertIn("power.draw,fan.speed", command.call_args.args[0][1])
        self.assertEqual(gpus[0]["powerW"], 180.53)
        self.assertEqual(gpus[0]["fanPercent"], 42)
        self.assertIsNone(gpus[1]["powerW"])
        self.assertIsNone(gpus[1]["fanPercent"])

    @patch("gpu_agent.urlopen")
    def test_upload_signs_exact_payload(self, open_url):
        open_url.return_value.__enter__.return_value.status = 200
        token = "fixture-token-" + "a" * 32
        gpu_agent.send("http://127.0.0.1:18080", token, "lab-gpu-01", [{"uuid": "GPU-abcdef01"}])
        request = open_url.call_args.args[0]
        headers = {key.lower(): value for key, value in request.header_items()}
        expected = hmac.new(
            token.encode(),
            (headers["x-gpu-sent-at"] + "\n" + headers["x-gpu-nonce"] + "\n").encode() + request.data,
            hashlib.sha256,
        ).hexdigest()
        self.assertEqual(headers["x-gpu-signature"], expected)
        self.assertEqual(json.loads(request.data)["serverId"], "lab-gpu-01")

    @patch.dict(os.environ, {"GPU_AGENT_TOKEN": "fixture-" + "a" * 32, "GPU_REAL_SERVER_ID": "lab-test"}, clear=True)
    @patch("gpu_agent.send")
    @patch("gpu_agent.collect", return_value=[{"uuid": "GPU-abcdef01"}])
    def test_once_defaults_to_local_backend_and_configured_server(self, collect, send):
        with patch.object(sys, "argv", ["gpu_agent", "--once"]):
            self.assertEqual(gpu_agent.main(), 0)
        self.assertEqual(send.call_args.args[0], "http://127.0.0.1:18080")
        self.assertEqual(send.call_args.args[2], "lab-test")


if __name__ == "__main__":
    unittest.main()
