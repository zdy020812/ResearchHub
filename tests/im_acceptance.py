"""好友与即时通讯隔离验收。使用真实 WebSocket、临时账号及独立 Redis 前缀。"""
import os
from pathlib import Path
import secrets
import shutil
import socket
import subprocess
import tempfile
import time
import sys

import httpx
from m3a_acceptance import ROOT, ENV, PASSWORD, sql, client_redis

SUFFIX = secrets.token_hex(6)
PREFIX = f"researchhub:test:im:{SUFFIX}:"
ACCOUNTS = {role: f"im-{role}-{SUFFIX}@example.org" for role in ("alice", "bob", "admin")}


def free_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def healthy(url):
    for _ in range(150):
        try:
            if httpx.get(url, timeout=1).status_code == 200:
                return
        except httpx.HTTPError:
            pass
        time.sleep(0.2)
    raise RuntimeError(f"服务未启动: {url}")


def main(script="browser-im.cjs"):
    backend_port, front_port = free_port(), free_port()
    backend = f"http://127.0.0.1:{backend_port}"
    frontend = f"http://127.0.0.1:{front_port}"
    java = subprocess.check_output(["/usr/libexec/java_home", "-v", "17"], text=True).strip() + "/bin/java"
    node = str(Path.home() / ".nvm/versions/node/v22.23.2/bin/node")
    processes = []
    with tempfile.TemporaryDirectory(prefix="researchhub-im-") as directory, open(ROOT / ".run/im-acceptance.log", "w") as log:
        temp = Path(directory)
        jar = temp / "backend.jar"
        shutil.copyfile(ROOT / "backend/target/researchhub-backend-0.1.0.jar", jar)
        env = {
            **ENV, "SERVER_PORT": str(backend_port), "REDIS_PREFIX": PREFIX,
            "ALLOWED_ORIGINS": frontend, "RESEARCHHUB_API_TARGET": backend,
            "GPU_DEMO_ENABLED": "false", "GPU_MAINTENANCE_ENABLED": "false",
            "IM_STUN_URL": "", "IM_TURN_URL": "",
            "COMMUNITY_STORAGE_ROOT": str(temp / "community"),
            "AVATAR_STORAGE_ROOT": str(temp / "avatars"),
            "IM_STORAGE_ROOT": str(temp / "images"), "DOCUMENT_STORAGE_ROOT": str(temp / "documents"),
        }
        args = ["--app.mail-bootstrap-enabled=false", "--app.ai-maintenance-enabled=false", "--management.health.mail.enabled=false"]
        try:
            for role, email in ACCOUNTS.items():
                subprocess.run([java, "-jar", str(jar), "--init-admin=" + email, *args],
                               cwd=ROOT / "backend", env={**env, "ADMIN_INIT_PASSWORD": PASSWORD},
                               stdout=log, stderr=log, check=True, timeout=45)
                sql(f"UPDATE app_user SET role={1 if role == 'admin' else 0},nickname='IM {role} {SUFFIX}' WHERE email='{email}'")
            processes.append(subprocess.Popen([java, "-jar", str(jar), *args], cwd=ROOT / "backend", env=env, stdout=log, stderr=log))
            healthy(backend + "/actuator/health")
            processes.append(subprocess.Popen([node, "node_modules/vite/bin/vite.js", "preview", "--host", "127.0.0.1", "--port", str(front_port), "--strictPort"],
                                              cwd=ROOT / "frontend", env=env, stdout=log, stderr=log))
            healthy(frontend + "/login")
            subprocess.run([node, str(ROOT / "tests" / script)],
                           cwd=ROOT, env={**env, "IM_FRONTEND": frontend, "IM_BACKEND": backend,
                                          "IM_PASSWORD": PASSWORD, "IM_SUFFIX": SUFFIX, "IM_TEMP": str(temp),
                                          **{"IM_" + role.upper(): email for role, email in ACCOUNTS.items()}},
                           check=True, timeout=240 if script == "browser-meeting.cjs" else 180)
            print("PASS 好友与即时通讯三阶段隔离验收", flush=True)
        finally:
            for process in reversed(processes):
                if process.poll() is None:
                    process.terminate()
                    process.wait(timeout=20)
            if sql("SHOW TABLES LIKE 'im_voice_call'"):
                sql(f"DELETE vc FROM im_voice_call vc JOIN im_conversation c ON c.id=vc.conversation_id WHERE c.namespace='{PREFIX}'")
            for table in ("im_outbox", "im_conversation", "im_friend", "community_audit", "community_image", "community_projection", "community_visit", "community_checkin", "community_follow", "community_comment", "community_reaction", "community_publication", "community_post"):
                sql(f"DELETE FROM {table} WHERE namespace='{PREFIX}'")
            for email in ACCOUNTS.values():
                uid = sql(f"SELECT id FROM app_user WHERE email='{email}'")
                if uid:
                    for doc in sql(f"SELECT id FROM document WHERE owner_id={int(uid)}").splitlines():
                        doc = int(doc)
                        sql(f"DELETE FROM document_section WHERE document_id={doc}; DELETE FROM document_chunk WHERE document_id={doc}; DELETE FROM vector_cleanup WHERE document_id={doc}; DELETE FROM document_cache_eviction WHERE document_id={doc}; DELETE FROM document_favorite WHERE document_id={doc}; DELETE FROM document_version WHERE document_id={doc}; DELETE FROM document WHERE id={doc}; DELETE FROM audit_log WHERE document_id={doc}")
                    sql(f"DELETE FROM audit_log WHERE actor_id={int(uid)} OR target_user_id={int(uid)}; DELETE FROM app_user WHERE id={int(uid)}")
            client = client_redis()
            keys = list(client.scan_iter(PREFIX + "*"))
            if keys:
                client.delete(*keys)


if __name__ == "__main__":
    if "--recording" in sys.argv[1:]:
        main("browser-recording.cjs")
    else:
        main("browser-meeting.cjs" if "--meeting" in sys.argv[1:] else "browser-im.cjs")
