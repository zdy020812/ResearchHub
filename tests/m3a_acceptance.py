"""真实 M3a 验收：独立临时后端/Worker、临时用户、DB 6 随机前缀，不发邮件。"""
from concurrent.futures import ThreadPoolExecutor
from http.cookiejar import CookieJar
from pathlib import Path
import json
from datetime import datetime, timezone
import os
import platform
import secrets
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import time
from urllib.error import HTTPError, URLError
from urllib.request import Request, build_opener, HTTPCookieProcessor, urlopen

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "ai-service"))
from config import ROOT, environment
import redis

ENV = environment()
assert ENV.get("MYSQL_DATABASE", "researchhub") == "researchhub"
assert int(ENV.get("REDIS_DATABASE", "6")) == 6
SUFFIX = secrets.token_hex(6)
PREFIX = "researchhub:test:m3a-accept:" + SUFFIX + ":"
TOKEN = secrets.token_urlsafe(40)
PASSWORD = "temporary-m3-acceptance-secret"
EMAILS = [f"m3-accept-{kind}-{SUFFIX}@example.org" for kind in ("owner", "other", "admin")]
RESULT = {"phase": "M3a", "model": "MOCK", "python": platform.python_version(), "platform": platform.platform(), "requestedConcurrency": 100, "quota": 20, "logicalCpus": os.cpu_count(), "workerProcesses": 1, "mockTaskSeconds": 1, "testType": "functional-burst", "startedAt": datetime.now(timezone.utc).isoformat()}


def sql(statement):
    return subprocess.check_output([ENV.get("MYSQL_CLI", "/usr/local/mysql/bin/mysql"), "-h", ENV["MYSQL_HOST"], "-P", ENV["MYSQL_PORT"], "-u", ENV["MYSQL_USERNAME"], "-N", "researchhub", "-e", statement], env={**ENV, "MYSQL_PWD": ENV["MYSQL_PASSWORD"]}, text=True).strip()


def client_redis():
    return redis.Redis(host=ENV["REDIS_HOST"], port=int(ENV["REDIS_PORT"]), password=ENV.get("REDIS_PASSWORD") or None, db=6, decode_responses=True, protocol=2)


class Client:
    def __init__(self, base, email):
        self.base = base
        jar = CookieJar()
        opener = build_opener(HTTPCookieProcessor(jar))
        opener.open(base + "/api/auth/csrf", timeout=10).close()
        csrf = next(c.value for c in jar if c.name == "rh_csrf")
        request = Request(base + "/api/auth/login", data=json.dumps({"email":email,"method":"PASSWORD","password":PASSWORD}).encode(), headers={"Content-Type":"application/json","Origin":"http://127.0.0.1:5174","X-CSRF-Token":csrf}, method="POST")
        with opener.open(request, timeout=10) as response:
            self.user = json.load(response)
        self.cookie = "; ".join(c.name + "=" + c.value for c in jar)
        self.csrf = next(c.value for c in jar if c.name == "rh_csrf")

    def call(self, path, method="GET", body=None, key=None):
        headers={"Content-Type":"application/json","Cookie":self.cookie,"Origin":"http://127.0.0.1:5174","X-CSRF-Token":self.csrf}
        if key is not None: headers["Idempotency-Key"] = key
        request=Request(self.base+path, data=None if body is None else json.dumps(body).encode(), headers=headers, method=method)
        try:
            with urlopen(request,timeout=30) as response: return response.status,json.load(response)
        except HTTPError as error:
            return error.code,json.load(error)

    def submit(self, key=None, **changes):
        return self.call("/api/ai/tasks","POST",{"title":"合成验收任务","prompt":"synthetic local acceptance prompt","scenario":"SUCCESS","durationSeconds":1,**changes},key or secrets.token_hex(16))

    def detail(self, task_id):
        status,body=self.call("/api/ai/tasks/"+task_id)
        assert status==200, ("detail",status)
        return body


def until(callback, timeout=90):
    deadline=time.monotonic()+timeout
    while time.monotonic()<deadline:
        result=callback()
        if result: return result
        time.sleep(0.15)
    raise AssertionError("等待业务状态超时")


def main():
    (ROOT/".run").mkdir(exist_ok=True)
    temp=Path(tempfile.mkdtemp(prefix="researchhub-m3a-"))
    java_home=subprocess.check_output(["/usr/libexec/java_home","-v","17"],text=True).strip() if Path("/usr/libexec/java_home").exists() else ENV["JAVA_HOME"]
    java=str(Path(java_home)/"bin/java")
    jar=temp/"backend.jar"
    shutil.copyfile(ROOT/"backend/target/researchhub-backend-0.1.0.jar",jar)
    with socket.socket() as reserve:
        reserve.bind(("127.0.0.1",0));port=reserve.getsockname()[1]
    base=f"http://127.0.0.1:{port}"
    test_env={**ENV,"SERVER_PORT":str(port),"REDIS_PREFIX":PREFIX,"AI_WORKER_TOKEN":TOKEN,"AI_BACKEND_URL":base,"AI_DAILY_TASK_LIMIT":"20", "DOCUMENT_STORAGE_ROOT":str((ROOT/"backend"/ENV.get("DOCUMENT_STORAGE_ROOT","../.data/documents")).resolve()), "AVATAR_STORAGE_ROOT":str((ROOT/"backend"/ENV.get("AVATAR_STORAGE_ROOT","../.data/avatars")).resolve())}
    redis_client=client_redis();processes=[];worker=None
    log=open(ROOT/".run/m3a-acceptance.log","w")
    try:
        for email in EMAILS:
            subprocess.run([java,"-jar",str(jar),"--init-admin="+email],cwd=ROOT,env={**test_env,"ADMIN_INIT_PASSWORD":PASSWORD},stdout=log,stderr=log,check=True,timeout=45)
        for email in EMAILS[:2]:sql(f"UPDATE app_user SET role=0 WHERE email='{email}'")
        backend=subprocess.Popen([java,"-jar",str(jar),"--management.health.mail.enabled=false"],cwd=ROOT,env=test_env,stdout=log,stderr=log);processes.append(backend)
        def healthy():
            if backend.poll() is not None:raise AssertionError("临时后端启动失败，见 .run/m3a-acceptance.log")
            try:
                with urlopen(base+"/actuator/health",timeout=2) as response:return json.load(response).get("status")=="UP"
            except (URLError,TimeoutError):return False
        until(healthy,40)
        owner,other,admin=(Client(base,email) for email in EMAILS)
        barrier=threading.Barrier(101)
        keys=[secrets.token_hex(16) for _ in range(100)]
        def compete(index):barrier.wait();return owner.submit(key=keys[index])
        start=time.perf_counter()
        with ThreadPoolExecutor(max_workers=100) as pool:
            futures=[pool.submit(compete,i) for i in range(100)]
            barrier.wait();responses=[future.result(timeout=40) for future in futures]
        RESULT["burstSeconds"]=round(time.perf_counter()-start,3)
        accepted=[(i,body["task"]["id"]) for i,(status,body) in enumerate(responses) if status==202]
        rejected=sum(status==429 for status,_ in responses)
        assert len(accepted)==20 and rejected==80,("burst status counts",[s for s,_ in responses])
        assert sql(f"SELECT COUNT(*) FROM ai_task WHERE user_id={owner.user['id']}")=="20"
        assert sql(f"SELECT COUNT(*) FROM quota_ledger WHERE user_id={owner.user['id']}")=="20"
        assert redis_client.xlen(PREFIX+"stream:ai:tasks")==20
        index,first_id=accepted[0]
        for _ in range(10):
            code,body=owner.submit(key=keys[index]);assert code==200 and body["task"]["id"]==first_id and body["replayed"]
        assert owner.submit(key=keys[index],prompt="changed payload")[0]==409
        quota=owner.call("/api/ai/quota")[1]
        assert quota["remaining"]==0 and quota["used"]==20
        assert redis_client.get(PREFIX+f"ai:quota:{owner.user['id']}:{quota['day']}")=="0"
        assert all(set(fields)=={"taskId","attempt"} for _,fields in redis_client.xrange(PREFIX+"stream:ai:tasks"))
        RESULT.update(accepted=20,rejected=80,persistentTasks=20,ledgerDebits=20,remaining=0,repeatedSameId=True)
        print("PASS: 100 并发 → 20 受理 / 80 额度拒绝；任务/流水/Stream 各 20；重复提交同 ID",flush=True)
        code,body=other.submit(key=keys[index]);assert code==202
        other_id=body["task"]["id"];assert other_id!=first_id
        queued=other.submit()[1]["task"]["id"]
        assert other.call(f"/api/ai/tasks/{queued}/cancel","POST")[1]["status"]=="CANCELLED"
        fail=other.submit(scenario="FAIL")[1]["task"]["id"]
        assert other.call("/api/ai/tasks/"+first_id)[0]==404
        assert admin.call("/api/ai/tasks/"+first_id)[0]==404
        assert owner.call("/api/admin/tasks")[0]==403
        operations=admin.call("/api/admin/tasks")[1]
        assert all(not ({"title","prompt","result"}&set(row)) for row in operations["items"])
        assert owner.call(f"/internal/ai/tasks/{first_id}/start","POST",{"workerId":"forged"})[0]==401
        def launch_worker():
            process=subprocess.Popen([sys.executable,str(ROOT/"ai-service/worker.py")],cwd=ROOT,env=test_env,stdout=log,stderr=log)
            processes.append(process);return process
        worker=launch_worker()
        def all_finished():
            code,page=owner.call("/api/ai/tasks?size=50")
            assert code==200
            return len(page["items"])==20 and all(t["status"]=="SUCCEEDED" for t in page["items"])
        until(all_finished,70)
        until(lambda:other.detail(fail)["task"]["status"]=="FAILED",20)
        assert "模拟任务结果" in owner.detail(first_id)["result"]
        assert other.detail(queued)["task"]["status"]=="CANCELLED"
        assert other.detail(fail)["result"] is None
        running=other.submit(durationSeconds=8)[1]["task"]["id"]
        until(lambda:other.detail(running)["task"]["status"]=="RUNNING",10)
        assert other.call(f"/api/ai/tasks/{running}/cancel","POST")[1]["status"]=="CANCEL_REQUESTED"
        until(lambda:other.detail(running)["task"]["status"]=="CANCELLED",10)
        # 重复队列消息不能再执行或改写终态。
        before=owner.detail(first_id)["result"]
        duplicate_id=redis_client.xadd(PREFIX+"stream:ai:tasks",{"taskId":first_id,"attempt":"1"})
        until(lambda:any(group["last-delivered-id"]==duplicate_id for group in redis_client.xinfo_groups(PREFIX+"stream:ai:tasks")) and redis_client.xpending(PREFIX+"stream:ai:tasks",PREFIX+"ai-workers")["pending"]==0,10)
        assert owner.detail(first_id)["result"]==before
        assert sql(f"SELECT run_version FROM ai_task WHERE id='{first_id}'")=="1"
        worker.terminate();worker.wait(timeout=15)
        queued_after_stop=other.submit()[1]["task"]["id"]
        time.sleep(0.3);assert other.detail(queued_after_stop)["task"]["status"]=="QUEUED"
        worker=launch_worker()
        until(lambda:other.detail(queued_after_stop)["task"]["status"]=="SUCCEEDED",15)
        until(lambda:redis_client.xpending(PREFIX+"stream:ai:tasks",PREFIX+"ai-workers")["pending"]==0,10)
        assert other.call("/api/ai/quota")[1]["used"]==5
        RESULT.update(mockWorker=True,success=True,failure=True,queuedCancellation=True,runningCancellation=True,duplicateMessageSafe=True,
            queuedBeforeRestartCompletes=True,pendingAfterCompletion=0,privateAccessDenied=True,adminMetadataOnly=True,redisVersion=redis_client.info("server")["redis_version"],mysqlVersion=sql("SELECT VERSION()"))
        (ROOT/"docs/M3A_RESULTS.json").write_text(json.dumps(RESULT,ensure_ascii=False,indent=2)+"\n")
        print("PASS: Python Worker 实际执行、结果持久化、模拟失败、排队/运行取消、ACK、重复消息、停机前未领取任务重启后执行、权限隔离",flush=True)
    finally:
        for process in reversed(processes):
            if process.poll() is None:
                process.terminate()
                try:process.wait(timeout=20)
                except subprocess.TimeoutExpired:process.kill();process.wait(timeout=5)
        for email in EMAILS:
            uid=sql(f"SELECT id FROM app_user WHERE email='{email}'")
            if not uid:continue
            assert uid.isdigit()
            sql(f"DELETE FROM audit_log WHERE task_id IN (SELECT id FROM ai_task WHERE user_id={uid}); DELETE FROM quota_ledger WHERE user_id={uid}; DELETE FROM ai_task WHERE user_id={uid}; DELETE FROM ai_quota_day WHERE user_id={uid}; DELETE FROM audit_log WHERE actor_id={uid} OR target_user_id={uid}; DELETE FROM app_user WHERE id={uid}")
        keys=list(redis_client.scan_iter(match=PREFIX+"*"))
        if keys:redis_client.delete(*keys)
        redis_client.close();log.close();shutil.rmtree(temp)


if __name__=="__main__":main()
