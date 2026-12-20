"""M7 隔离验收：使用合成文档、独立向量库和后台 Worker，禁止发外部模型请求。"""

from datetime import datetime, timezone
from pathlib import Path
import json
import secrets
import shutil
import subprocess
import sys
import tempfile
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import unquote, urlparse
from urllib.request import urlopen, Request
from urllib.error import URLError
import mimetypes
import httpx

from m3a_acceptance import ROOT, ENV, PASSWORD, Client, sql, client_redis, until
from m4_acceptance import port

SUFFIX = secrets.token_hex(6)
PREFIX = "researchhub:test:m7:" + SUFFIX + ":"
EMAILS = [f"m7-{role}-{SUFFIX}@example.org" for role in ("owner", "other", "admin")]


def metric(name, value, unit="%", axis="FINAL", step=None, direction="HIGHER"):
    return dict(
        name=name, value=value, unit=unit, axis=axis, step=step, direction=direction
    )


def main():
    temp = Path(tempfile.mkdtemp(prefix="researchhub-m7-"))
    backend_port, ai_port = port(), port()
    base, ai = f"http://127.0.0.1:{backend_port}", f"http://127.0.0.1:{ai_port}"
    token = secrets.token_urlsafe(40)
    java = (
        subprocess.check_output(
            ["/usr/libexec/java_home", "-v", "17"], text=True
        ).strip()
        + "/bin/java"
    )
    jar = temp / "backend.jar"
    shutil.copyfile(ROOT / "backend/target/researchhub-backend-0.1.0.jar", jar)

    # 代理生产构建，浏览器与隔离后端使用同源 Cookie；保留正常的权限和 CSRF 校验。
    class Frontend(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def handle_request(self):
            if self.path.startswith("/api/"):
                headers = {
                    k: v
                    for k, v in self.headers.items()
                    if k.lower()
                    not in ("host", "content-length", "connection", "accept-encoding")
                }
                try:
                    response = httpx.request(
                        self.command,
                        base + self.path,
                        headers=headers,
                        content=self.rfile.read(
                            int(self.headers.get("Content-Length", "0"))
                        ),
                        timeout=40,
                    )
                    self.send_response(response.status_code)
                    for k, v in response.headers.multi_items():
                        if k.lower() not in (
                            "content-length",
                            "transfer-encoding",
                            "connection",
                            "content-encoding",
                        ):
                            self.send_header(k, v)
                    self.send_header("Content-Length", str(len(response.content)))
                    self.end_headers()
                    self.wfile.write(response.content)
                except (httpx.HTTPError, OSError):
                    self.send_error(503)
                return
            dist = (ROOT / "frontend/dist").resolve()
            file = (dist / unquote(urlparse(self.path).path).lstrip("/")).resolve()
            if not file.is_relative_to(dist):
                self.send_error(404)
                return
            if not file.is_file():
                file = dist / "index.html"
            body = file.read_bytes()
            self.send_response(200)
            self.send_header(
                "Content-Type",
                mimetypes.guess_type(file.name)[0] or "application/octet-stream",
            )
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        do_GET = do_POST = do_PUT = do_DELETE = do_PATCH = handle_request

    front = ThreadingHTTPServer(("127.0.0.1", 0), Frontend)
    front.daemon_threads = True
    frontend = f"http://127.0.0.1:{front.server_port}"
    threading.Thread(target=front.serve_forever, daemon=True).start()
    env = {
        **ENV,
        "SERVER_PORT": str(backend_port),
        "AI_SERVICE_PORT": str(ai_port),
        "AI_SERVICE_URL": ai,
        "AI_BACKEND_URL": base,
        "AI_WORKER_TOKEN": token,
        "REDIS_PREFIX": PREFIX,
        "QDRANT_PATH": str(temp / "vectors"),
        "DOCUMENT_STORAGE_ROOT": str(temp / "documents"),
        "ALLOWED_ORIGINS": f"http://127.0.0.1:5174,{frontend}",
        "GPU_DEMO_ENABLED": "true",
        "MAIL_BOOTSTRAP_ENABLED": "false",
    }
    args = [
        "--app.mail-bootstrap-enabled=false",
        "--management.health.mail.enabled=false",
    ]
    processes, doc_ids = [], []
    redis = client_redis()
    log = open(ROOT / ".run/m7-acceptance.log", "w")
    results = {}

    def launch(command):
        p = subprocess.Popen(
            command, cwd=ROOT / "backend", env=env, stdout=log, stderr=log
        )
        processes.append(p)
        return p

    def call(client, path, method="GET", body=None, status=200, key=None):
        code, data = client.call(path, method, body, key)
        assert code == status, (method, path, code, data)
        return data

    def finish(owner, task_id):
        def check():
            detail = call(owner, "/api/ai/tasks/" + task_id)
            task = detail["task"]
            assert task["status"] not in ("FAILED", "CANCELLED"), task
            return detail if task["status"] == "SUCCEEDED" else None

        return until(check, 120)

    try:
        for email in EMAILS:
            subprocess.run(
                [java, "-jar", str(jar), "--init-admin=" + email, *args],
                cwd=ROOT / "backend",
                env={**env, "ADMIN_INIT_PASSWORD": PASSWORD},
                stdout=log,
                stderr=log,
                check=True,
                timeout=45,
            )
        for email in EMAILS[:2]:
            sql(f"UPDATE app_user SET role=0 WHERE email='{email}'")
        backend = launch([java, "-jar", str(jar), *args])
        service = launch([sys.executable, str(ROOT / "ai-service/run_service.py")])

        def healthy():
            assert backend.poll() is None and service.poll() is None, "隔离服务启动失败"
            try:
                with urlopen(base + "/actuator/health", timeout=2) as b, urlopen(
                    Request(ai + "/health", headers={"X-Worker-Token": token}),
                    timeout=2,
                ) as a:
                    return json.load(b)["status"] == "UP" and json.load(a)["ready"]
            except (URLError, TimeoutError):
                return False

        until(healthy, 60)
        launch([sys.executable, str(ROOT / "ai-service/worker.py")])
        owner, other, admin = [Client(base, email) for email in EMAILS]
        draft = {
            "title": "M7 合成基线",
            "dataset": "DemoBench",
            "datasetVersion": "v1",
            "model": "baseline",
            "protocol": "test split, exact match",
            "config": {"lr": 0.0001, "batchSize": 16},
            "seed": "42",
            "codeVersion": "abc123",
            "objective": "复现准确率基线",
            "status": "COMPLETED",
            "metrics": [
                metric("Accuracy", 80),
                metric("Zero", 0),
                metric("Missing", 10),
                metric("Loss", 0.9, "", "EPOCH", 1, "LOWER"),
            ],
        }
        key = secrets.token_hex(16)
        normalized = call(owner, "/api/experiments/preview", "POST", draft)
        assert normalized["config"]["batchSize"] == 16
        assert call(owner, "/api/experiments") == []
        a = call(owner, "/api/experiments", "POST", draft, key=key)
        assert a == call(owner, "/api/experiments", "POST", draft, key=key)
        aid = a["id"]
        path = "/api/experiments/" + aid
        call(
            owner,
            "/api/experiments",
            "POST",
            {**draft, "title": "修改"},
            status=409,
            key=key,
        )
        for client in (other, admin):
            call(client, path, status=404)
        incoming = {
            "revision": 1,
            "metrics": [metric("Loss", 0.55, "", "EPOCH", 2, "LOWER")],
        }
        assert len(call(owner, path + "/metrics/preview", "POST", incoming)) == 5
        assert call(owner, path)["revision"] == 1
        assert call(owner, path + "/metrics", "POST", incoming)["revision"] == 2
        assert (
            call(owner, path + "/metrics", "POST", {**incoming, "revision": 2})[
                "revision"
            ]
            == 2
        )
        call(
            owner,
            path + "/metrics",
            "POST",
            {
                "revision": 2,
                "metrics": [
                    metric("Loss", 0.2, "", "EPOCH", 2, "LOWER"),
                    metric("New", 1),
                ],
            },
            status=400,
        )
        assert (
            call(owner, path)["revision"] == 2
            and len(call(owner, path)["experiment"]["metrics"]) == 5
        )
        call(owner, path, "PUT", {"revision": 1, "experiment": draft}, status=409)
        assert call(owner, path + "?revision=1")["experiment"] == a["experiment"]
        b = call(
            owner,
            "/api/experiments",
            "POST",
            {
                **draft,
                "title": "M7 合成改进",
                "model": "candidate",
                "metrics": [
                    metric("Accuracy", 88),
                    metric("Zero", 2),
                    metric("Loss", 0.5, "", "EPOCH", 2, "LOWER"),
                ],
            },
            key=secrets.token_hex(16),
        )
        comparison = call(
            owner, "/api/experiments/compare", "POST", {"ids": [aid, b["id"]]}
        )
        rows = {row["name"]: row for row in comparison["rows"]}
        assert (
            rows["Accuracy"]["delta"] == 8 and rows["Accuracy"]["relativePercent"] == 10
        )
        assert rows["Zero"]["delta"] == 2 and rows["Zero"]["relativePercent"] is None
        assert (
            not rows["Missing"]["comparable"] and rows["Missing"]["candidate"] is None
        )
        c = call(
            owner,
            "/api/experiments",
            "POST",
            {**draft, "title": "M7 不同口径", "datasetVersion": "v2"},
            key=secrets.token_hex(16),
        )
        assert all(
            not r["comparable"]
            for r in call(
                owner, "/api/experiments/compare", "POST", {"ids": [aid, c["id"]]}
            )["rows"]
        )
        results["experimentRevisionImportComparisonPrivacy"] = True
        print("PASS 实验创建、预览、版本、原子导入、缺失值与数据集口径隔离", flush=True)

        # 文献证据通过真正的 Markdown 解析、Embedding、检索与 Java 引用绑定获得。
        metadata = {
            "title": "M7 合成论文",
            "authors": "Synthetic fixture",
            "publicationYear": 2026,
            "description": "合成",
            "tags": [],
            "revision": 1,
        }
        with httpx.Client(timeout=25) as h:
            response = h.post(
                base + "/api/documents",
                headers={
                    "Cookie": owner.cookie,
                    "Origin": "http://127.0.0.1:5174",
                    "X-CSRF-Token": owner.csrf,
                },
                files={
                    "metadata": (None, json.dumps(metadata), "application/json"),
                    "file": (
                        "m7.md",
                        b"# Method\n\nDemoBench accuracy is 88 percent on the test split. The evaluation uses exact match.\n",
                        "text/markdown",
                    ),
                },
            )
        assert response.status_code == 201, response.text
        doc = response.json()["document"]["id"]
        doc_ids.append(doc)
        index_status, index = owner.call(
            f"/api/documents/{doc}/index",
            "POST",
            {"externalConsent": False},
            secrets.token_hex(16),
        )
        assert index_status == 202, index
        finish(owner, index["task"]["id"])
        payload = {
            "title": "M7 合成实验报告",
            "kind": "COMPARISON",
            "from": "2026-12-14",
            "to": "2026-12-20",
            "requirements": "Compare DemoBench accuracy",
            "documentIds": [doc],
            "experimentIds": [aid, b["id"]],
            "useGpu": True,
            "template": True,
            "externalConsent": False,
        }
        call(
            owner,
            "/api/reports",
            "POST",
            {**payload, "template": False},
            status=400,
            key=secrets.token_hex(16),
        )
        code, submitted = owner.call(
            "/api/reports", "POST", payload, secrets.token_hex(16)
        )
        assert code in (200, 202), (code, submitted)
        rid = submitted["task"]["id"]
        report_path = "/api/reports/" + rid
        finish(owner, rid)
        report = call(owner, report_path)
        assert (
            report["mode"] == "TEMPLATE"
            and "[E1]" in report["body"]
            and "8 个百分点" in report["body"]
        ), report
        assert report["citations"] and "[C1]" in report["body"], report
        assert len(report["gpuSnapshot"]) == 5 and all(
            g["source"] == "MOCK" for g in report["gpuSnapshot"]
        )
        for identity in (other, admin):
            call(identity, report_path, status=404)
            call(identity, "/api/ai/tasks/" + rid, status=404)
        call(owner, report_path + "/export", status=400)
        call(
            owner,
            report_path,
            "PUT",
            {"revision": report["revision"], "body": "[E99]"},
            status=400,
        )
        edited = call(
            owner,
            report_path,
            "PUT",
            {
                "revision": report["revision"],
                "body": report["body"] + "\n\n人工核对补充。",
            },
        )
        reviewed = call(
            owner, report_path + "/review", "POST", {"revision": edited["revision"]}
        )
        assert reviewed["reviewed"]
        export = call(owner, report_path + "/export")["markdown"]
        assert "人工核对补充" in export and "来源清单" in export and aid in export
        changed = call(
            owner,
            path,
            "PUT",
            {
                "revision": 2,
                "experiment": {**call(owner, path)["experiment"], "notes": "新修订"},
            },
        )
        assert changed["revision"] == 3 and call(owner, report_path)[
            "changedExperiments"
        ] == ["E1"]
        results["templateReportDocumentEvidenceGpuReviewExport"] = True
        print(
            "PASS 实际本地文献检索、5卡模拟观测、报告 Work、引用、审核、导出与旧实验修订",
            flush=True,
        )

        # 在真实生产构建上通过用户界面校验创建入口、曲线、对比及报告审核结果。
        browser_env = {
            **env,
            "M7_FRONTEND": frontend,
            "M7_EMAIL": EMAILS[0],
            "M7_PASSWORD": PASSWORD,
            "M7_RESULT": str(temp / "browser.json"),
        }
        subprocess.run(
            [
                str(Path.home() / ".nvm/versions/node/v22.23.2/bin/node"),
                str(ROOT / "tests/browser-m7.cjs"),
            ],
            cwd=ROOT,
            env=browser_env,
            check=True,
            timeout=90,
        )
        results["browser"] = json.loads((temp / "browser.json").read_text())
        # 独立的周报选择实验即可生成，验证无文档输入路径以及来源撤回的两个入口。
        weekly = {
            **payload,
            "title": "M7 无论文周报",
            "kind": "WEEKLY",
            "documentIds": [],
            "experimentIds": [aid],
            "useGpu": False,
        }
        status, submitted_weekly = owner.call(
            "/api/reports", "POST", weekly, secrets.token_hex(16)
        )
        assert status in (200, 202), submitted_weekly
        weekly_id = submitted_weekly["task"]["id"]
        weekly_path = "/api/reports/" + weekly_id
        finish(owner, weekly_id)
        weekly_detail = call(owner, weekly_path)
        assert (
            "组会周报" in weekly_detail["body"]
            and "[E1]" in weekly_detail["body"]
            and not weekly_detail["citations"]
        )
        # 论文元数据修改产生新修订，应立即撤销旧报告正文及导出权限。
        doc_revision = call(owner, f"/api/documents/{doc}")["document"]["revision"]
        call(
            owner,
            f"/api/documents/{doc}",
            "PUT",
            {**metadata, "title": "M7 合成论文新版本", "revision": doc_revision},
        )
        call(owner, report_path, status=410)
        call(owner, report_path + "/export", status=410)
        call(owner, "/api/ai/tasks/" + rid, status=410)
        results["documentRevisionRevokesReport"] = True
        results["weeklyWithoutDocuments"] = True
        call(owner, path + "?revision=3", "DELETE")
        call(owner, weekly_path, status=410)
        call(owner, weekly_path + "/export", status=410)
        call(owner, "/api/ai/tasks/" + weekly_id, status=410)
        results["deletedSourceRevokesReport"] = True
        (ROOT / "docs/M7_RESULTS.json").write_text(
            json.dumps(
                {
                    "phase": "M7",
                    "date": datetime.now(timezone.utc).isoformat(),
                    "externalModelCalls": 0,
                    "results": results,
                },
                ensure_ascii=False,
                indent=2,
            )
            + "\n"
        )
        print("PASS M7 隔离验收", flush=True)
    finally:
        front.shutdown()
        front.server_close()
        for p in reversed(processes):
            if p.poll() is None:
                p.terminate()
                try:
                    p.wait(timeout=15)
                except subprocess.TimeoutExpired:
                    p.kill()
                    p.wait(timeout=5)
        sql(
            f"DELETE FROM research_report WHERE namespace='{PREFIX}'; DELETE r FROM research_experiment_revision r JOIN research_experiment e ON e.id=r.experiment_id WHERE e.namespace='{PREFIX}'; DELETE FROM research_experiment WHERE namespace='{PREFIX}'"
        )
        for email in EMAILS:
            uid = sql(f"SELECT id FROM app_user WHERE email='{email}'")
            if uid:
                sql(
                    f"DELETE FROM audit_log WHERE task_id IN (SELECT id FROM ai_task WHERE user_id={uid}); DELETE FROM quota_ledger WHERE user_id={uid}; DELETE FROM ai_task WHERE user_id={uid}; DELETE FROM ai_quota_day WHERE user_id={uid}; DELETE FROM audit_log WHERE actor_id={uid} OR target_user_id={uid}"
                )
        for doc in doc_ids:
            sql(
                f"DELETE FROM document_section WHERE document_id={doc}; DELETE FROM document_chunk WHERE document_id={doc}; DELETE FROM vector_cleanup WHERE document_id={doc}; DELETE FROM document_cache_eviction WHERE document_id={doc}; DELETE FROM document_favorite WHERE document_id={doc}; DELETE FROM document_version WHERE document_id={doc}; DELETE FROM document WHERE id={doc}; DELETE FROM audit_log WHERE document_id={doc}"
            )
        for table in (
            "gpu_reservation_slot",
            "gpu_user_claim",
            "gpu_reservation",
            "gpu_outbox",
            "gpu_sample",
            "gpu_telemetry",
            "gpu_slot",
            "gpu_device",
            "gpu_server",
            "gpu_runtime",
            "ai_runtime",
            "ai_dead_message",
        ):
            sql(f"DELETE FROM {table} WHERE namespace='{PREFIX}'")
        for email in EMAILS:
            sql(f"DELETE FROM app_user WHERE email='{email}'")
        keys = list(redis.scan_iter(match=PREFIX + "*"))
        if keys:
            redis.delete(*keys)
        redis.close()
        log.close()
        shutil.rmtree(temp)


if __name__ == "__main__":
    main()
