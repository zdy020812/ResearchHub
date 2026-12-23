"""使用本机 Nginx 和合成 HTTP 后端验证生产 HTTP/TLS 模板，不连接真实服务。"""
import json
import os
from pathlib import Path
import shutil
import socket
import ssl
import subprocess
import tempfile
import threading
import time
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.error import HTTPError
from urllib.request import Request, urlopen

ROOT = Path(__file__).resolve().parents[1]


def free_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


@unittest.skipUnless(shutil.which("nginx") and shutil.which("openssl"), "需要 nginx 和 openssl")
class ProxyTest(unittest.TestCase):
    def test_http_tls_and_proxy_headers(self):
        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                data = json.dumps({
                    "path": self.path,
                    "host": self.headers.get("Host"),
                    "ip": self.headers.get("X-Forwarded-For"),
                    "proto": self.headers.get("X-Forwarded-Proto"),
                    "upgrade": self.headers.get("Upgrade"),
                }).encode()
                self.send_response(200)
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            def log_message(self, *_):
                pass

        backend = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        threading.Thread(target=backend.serve_forever, daemon=True).start()
        try:
            with tempfile.TemporaryDirectory(prefix="researchhub-proxy-test-") as directory:
                temp = Path(directory)
                web, tls = free_port(), free_port()
                (temp / "html").mkdir()
                (temp / "html/index.html").write_text("fixture SPA")
                subprocess.run([
                    "openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
                    "-keyout", str(temp / "privkey.pem"), "-out", str(temp / "fullchain.pem"),
                    "-days", "1", "-subj", "/CN=localhost",
                ], check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                front = (ROOT / "frontend/nginx.host.conf.template").read_text()
                front = front.replace("${RH_WEB_PORT}", str(web)).replace(
                    "${RH_BACKEND_PORT}", str(backend.server_port)
                ).replace("/usr/share/nginx/html", str(temp / "html"))
                edge = (ROOT / "infra/nginx/https.conf.template").read_text()
                edge = edge.replace("${RH_WEB_PORT}", str(web)).replace(
                    "${RH_HTTPS_BIND}", "127.0.0.1"
                ).replace("${RH_HTTPS_PORT}", str(tls)).replace("/etc/nginx/tls", str(temp))
                # 两个独立的 nginx 容器分别载入配置；测试用同一 nginx 测试进程模拟两层。
                edge = edge.replace("connection_upgrade", "edge_connection_upgrade")
                config = temp / "nginx.conf"
                config.write_text(
                    f"pid {temp}/nginx.pid;\nerror_log {temp}/error.log;\nevents {{}}\nhttp {{\n"
                    f"access_log off;\nclient_body_temp_path {temp}/body;\n"
                    f"proxy_temp_path {temp}/proxy;\nfastcgi_temp_path {temp}/fastcgi;\n"
                    f"uwsgi_temp_path {temp}/uwsgi;\nscgi_temp_path {temp}/scgi;\n"
                    + front + "\n" + edge + "\n}"
                )
                nginx = shutil.which("nginx")
                subprocess.run([nginx, "-t", "-p", str(temp), "-c", str(config)], check=True)
                process = subprocess.Popen([nginx, "-p", str(temp), "-c", str(config), "-g", "daemon off;"])
                try:
                    for _ in range(50):
                        try:
                            with urlopen(f"http://127.0.0.1:{web}/healthz", timeout=1) as response:
                                if response.status == 200:
                                    break
                        except OSError:
                            time.sleep(.1)
                    context = ssl._create_unverified_context()  # 仅验证本地自签名测试证书
                    base = f"https://127.0.0.1:{tls}"
                    with urlopen(base + "/resources", context=context) as response:
                        self.assertEqual(response.read(), b"fixture SPA")
                    request = Request(base + "/api/auth/csrf", headers={
                        "X-Forwarded-For": "198.51.100.99", "X-Forwarded-Proto": "http",
                        "Upgrade": "websocket",
                    })
                    with urlopen(request, context=context) as response:
                        result = json.load(response)
                    self.assertEqual(result["path"], "/api/auth/csrf")
                    self.assertEqual(result["ip"], "127.0.0.1")
                    self.assertEqual(result["proto"], "https")
                    self.assertEqual(result["upgrade"], "websocket")
                    for path in ("/internal/gpu/telemetry", "/actuator/health"):
                        with self.assertRaises(HTTPError) as error:
                            urlopen(base + path, context=context)
                        self.assertEqual(error.exception.code, 404)
                finally:
                    process.terminate()
                    process.wait(timeout=10)
        finally:
            backend.shutdown()
            backend.server_close()


if __name__ == "__main__":
    unittest.main()
