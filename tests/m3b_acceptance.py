"""M3b 真实进程故障验收。仅独立 researchhub:test: 前缀和随机临时用户，无真实模型。"""
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from pathlib import Path
import json
import os
import secrets
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import time
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen
# 复用 M3a 的只读环境加载、SQL 客户端与 Cookie 登录助手，不运行其历史验收 main。
from m3a_acceptance import ENV, ROOT, PASSWORD, Client, sql, client_redis, until

SUFFIX=secrets.token_hex(6)
PREFIX='researchhub:test:m3b-accept:'+SUFFIX+':'
EMAILS=[f'm3b-accept-{i}-{SUFFIX}@example.org' for i in range(8)]
TOKEN=secrets.token_urlsafe(40)
RESULT={'phase':'M3b','model':'MOCK','testType':'functional-reliability','startedAt':datetime.now(timezone.utc).isoformat(),'globalLimit':4,'userLimit':2,'workerProcesses':8,'taskSeconds':1,'redisDatabase':6}

def main():
    assert ENV.get('MYSQL_DATABASE','researchhub')=='researchhub' and int(ENV.get('REDIS_DATABASE','6'))==6
    temp=Path(tempfile.mkdtemp(prefix='researchhub-m3b-'))
    java_home=subprocess.check_output(['/usr/libexec/java_home','-v','17'],text=True).strip()
    java=str(Path(java_home)/'bin/java');jar=temp/'backend.jar'
    shutil.copyfile(ROOT/'backend/target/researchhub-backend-0.1.0.jar',jar)
    with socket.socket() as sock:sock.bind(('127.0.0.1',0));port=sock.getsockname()[1]
    base=f'http://127.0.0.1:{port}'
    env={**ENV,'SERVER_PORT':str(port),'REDIS_PREFIX':PREFIX,'AI_WORKER_TOKEN':TOKEN,'AI_BACKEND_URL':base,
         'AI_LEASE_SECONDS':'4','AI_RETRY_SECONDS':'1','AI_SLOT_WAIT_SECONDS':'1','AI_CLAIM_IDLE_MS':'5500',
         'AI_GLOBAL_CONCURRENCY':'4','AI_USER_CONCURRENCY':'2','AI_DAILY_TASK_LIMIT':'20'}
    processes=[];workers=[];triggers=[];r=client_redis()
    log=open(ROOT/'.run/m3b-acceptance.log','w')
    def worker(fault=None):
        opts={} if not fault else {'AI_ENABLE_TEST_FAULTS':'1','AI_TEST_FAULT':fault}
        process=subprocess.Popen([sys.executable,str(ROOT/'ai-service/worker.py')],cwd=ROOT,env={**env,**opts},stdout=log,stderr=log)
        processes.append(process);return process
    def stop_workers():
        for p in workers:
            if p.poll() is None:p.terminate();p.wait(timeout=12)
        workers.clear()
    def pending():return r.xpending(PREFIX+'stream:ai:tasks',PREFIX+'ai-workers')['pending']
    def detail_done(client,id,status='SUCCEEDED',timeout=35):
        return until(lambda:(body if (body:=client.detail(id))['task']['status']==status else None),timeout)
    def submit(client,**changes):
        status,body=client.submit(**changes);assert status==202,('submit',status,body);return body['task']['id']
    def trigger(name,statement):
        key='rh_m3b_'+name+'_'+SUFFIX;sql('DELIMITER //\nCREATE TRIGGER '+key+' '+statement+'\n//\nDELIMITER ;');triggers.append(key);return key
    def drop(key):sql('DROP TRIGGER IF EXISTS '+key);triggers.remove(key)
    try:
        subprocess.run([java,'-jar',str(jar),'--init-admin='+EMAILS[-1]],cwd=ROOT,env={**env,'ADMIN_INIT_PASSWORD':PASSWORD},stdout=log,stderr=log,check=True,timeout=45)
        # 使用同一测试密码哈希创建普通用户，既不依赖邮箱验证码，也不泄露密码哈希。
        for email in EMAILS[:-1]:
            sql(f"INSERT INTO app_user(email,nickname,role,status,password_hash,auth_version) SELECT '{email}','',0,1,password_hash,0 FROM app_user WHERE email='{EMAILS[-1]}'")
        backend=subprocess.Popen([java,'-jar',str(jar),'--management.health.mail.enabled=false'],cwd=ROOT,env=env,stdout=log,stderr=log);processes.append(backend)
        def healthy():
            if backend.poll() is not None:raise AssertionError('临时后端启动失败，见 .run/m3b-acceptance.log')
            try:
                with urlopen(base+'/actuator/health',timeout=2) as response:return json.load(response).get('status')=='UP'
            except (URLError,TimeoutError):return False
        until(healthy,40)
        clients=[Client(base,email) for email in EMAILS];owner=clients[0];fault_client=clients[6];admin=clients[7]
        barrier=threading.Barrier(101)
        def compete(i):barrier.wait();return owner.submit(key=f'burst-{i:03}')
        started=time.monotonic()
        with ThreadPoolExecutor(max_workers=100) as pool:
            futures=[pool.submit(compete,i) for i in range(100)];barrier.wait();responses=[f.result(timeout=60) for f in futures]
        accepted=[body['task']['id'] for status,body in responses if status==202]
        assert len(accepted)==20 and sum(status==429 for status,_ in responses)==80, [s for s,_ in responses]
        uid=owner.user['id']
        assert sql(f'SELECT COUNT(*) FROM ai_task WHERE user_id={uid}')=='100'
        assert sql(f'SELECT COUNT(*) FROM quota_ledger WHERE user_id={uid}')=='20'
        until(lambda:r.xlen(PREFIX+'stream:ai:tasks')==20,15)
        assert all(set(fields)=={'taskId','attempt','dispatchVersion','eventId'} for _,fields in r.xrange(PREFIX+'stream:ai:tasks'))
        assert owner.call('/api/ai/quota')[1]['remaining']==0
        RESULT.update(burstAccepted=20,burstRejected=80,durableIntents=100,quotaLedger=20,burstSeconds=round(time.monotonic()-started,3))
        for id in accepted:owner.call('/api/ai/tasks/'+id+'/cancel','POST')
        print('PASS: 100 并发→20 受理/80 拒绝；100 个持久意图、20 次计费、仅 Outbox 投递',flush=True)
        # 新的五个用户各 20 项，8 个 Worker 竞争全局 4 / 每用户 2 的运行租约。
        run_ids=[]
        for client in clients[1:6]:
            for i in range(20):run_ids.append(submit(client,key=f'run-{i:04}'))
        workers.extend(worker() for _ in range(8));maximum=0;user_max=0;started=time.monotonic()
        ids_sql=','.join("'"+id+"'" for id in run_ids)
        def sample():
            nonlocal maximum,user_max
            counts=sql(f"SELECT user_id,COUNT(*) FROM ai_task WHERE id IN ({ids_sql}) AND status IN ('RUNNING','CANCEL_REQUESTED') AND lease_until>UTC_TIMESTAMP(6) GROUP BY user_id")
            values=[int(line.split('\t')[1]) for line in counts.splitlines() if line]
            maximum=max(maximum,sum(values));user_max=max(user_max,max(values,default=0))
            assert sum(values)<=4 and all(n<=2 for n in values),('concurrency',values)
            return sql(f"SELECT COUNT(*) FROM ai_task WHERE id IN ({ids_sql}) AND status='SUCCEEDED'")=='100'
        until(sample,180)
        until(lambda:pending()==0,15)
        assert sql(f'SELECT COUNT(*) FROM quota_ledger WHERE task_id IN ({ids_sql})')=='100'
        assert sql(f'SELECT COUNT(*) FROM ai_task_attempt WHERE task_id IN ({ids_sql})')=='100'
        RESULT.update(completedMockTasks=100,maxObservedGlobal=maximum,maxObservedUser=user_max,parallelRunSeconds=round(time.monotonic()-started,3))
        print(f'PASS: 8 Worker / 100 项完成，观测全局最大 {maximum}、单用户最大 {user_max}，尝试与计费各 100',flush=True)
        stop_workers()
        # 真实进程在三个危险窗口 os._exit(86)，新进程接管 PEL 或数据库持久重试。
        for fault in ['after-read','after-start','after-finish']:
            id=submit(fault_client,durationSeconds=1);crashed=worker(fault)
            until(lambda:crashed.poll() is not None,15);assert crashed.returncode==86,crashed.returncode
            recovery=worker();workers.append(recovery)
            detail_done(fault_client,id,timeout=35);until(lambda:pending()==0,20)
            attempts=int(sql(f"SELECT COUNT(*) FROM ai_task_attempt WHERE task_id='{id}'"))
            assert attempts==(2 if fault=='after-start' else 1),(fault,attempts)
            assert sql(f"SELECT COUNT(*) FROM quota_ledger WHERE task_id='{id}'")=='1'
            RESULT[fault]={'recovered':True,'attempts':attempts,'pending':0}
            stop_workers();print('PASS: Worker '+fault+' 进程强退后恢复，结果已落库再 ACK',flush=True)
        uid=fault_client.user['id']
        # Redis 预扣成功后，持久化流水故障：返回 503 保留 CREATED，而不是丢任务或再扣一次。
        t=trigger('debit',f"BEFORE INSERT ON quota_ledger FOR EACH ROW BEGIN IF NEW.user_id={uid} THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='m3b test debit failure'; END IF; END")
        code,_=fault_client.submit(key='debit-fault');assert code==503
        id=sql(f"SELECT id FROM ai_task WHERE user_id={uid} AND idempotency_key='debit-fault'")
        assert sql(f"SELECT status FROM ai_task WHERE id='{id}'")=='CREATED'
        assert r.get(PREFIX+'ai:reserve:'+id)==id
        drop(t);until(lambda:sql(f"SELECT admitted FROM ai_task WHERE id='{id}'")=='1',15)
        assert fault_client.submit(key='debit-fault')[1]['task']['id']==id
        assert sql(f"SELECT COUNT(*) FROM quota_ledger WHERE task_id='{id}'")=='1'
        fault_client.call('/api/ai/tasks/'+id+'/cancel','POST')
        # XADD 后标记 SENT 失败，重发同一 Outbox 只存在一条有效消息。
        t=trigger('sent',f"BEFORE UPDATE ON ai_outbox FOR EACH ROW BEGIN IF OLD.namespace='{PREFIX}' AND OLD.kind='TASK' AND NEW.status='SENT' THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='m3b test sent failure'; END IF; END")
        id=submit(fault_client)
        until(lambda:any(fields['taskId']==id for _,fields in r.xrange(PREFIX+'stream:ai:tasks')),10)
        drop(t);until(lambda:sql(f"SELECT COUNT(*) FROM ai_outbox WHERE task_id='{id}' AND kind='TASK' AND status='PENDING'")=='0',15)
        assert sum(fields['taskId']==id for _,fields in r.xrange(PREFIX+'stream:ai:tasks'))==1
        # 删除测试命名空间的 AI 状态模拟 Redis 丢失；绝不重启或清空共享 Redis。
        before=fault_client.call('/api/ai/quota')[1]['used']
        keys=[key for key in r.scan_iter(match=PREFIX+'*') if key.startswith(PREFIX+'ai:') or key.startswith(PREFIX+'stream:ai:')]
        if keys:r.delete(*keys)
        quota=fault_client.call('/api/ai/quota')[1]
        assert quota['used']==before and quota['remaining']==20-before
        workers.append(worker());terminal=detail_done(fault_client,id,timeout=25)
        assert '模拟任务结果' in terminal['result']
        RESULT.update(redisStateLossReconciled=True,createdAfterDebitRecovered=True,outboxAfterPublishDeduplicated=True)
        print('PASS: Redis 预扣/SQL 失败补偿、发布后崩溃去重、丢失 AI Key 后按持久事实恢复',flush=True)
        # 可重试和永久失败、人工幂等重试、显式取消。
        retry=submit(fault_client,scenario='FAIL_ONCE');detail_done(fault_client,retry,timeout=25)
        assert fault_client.detail(retry)['task']['attempt']==2
        exhausted=submit(fault_client,scenario='RETRY_EXHAUSTION');body=detail_done(fault_client,exhausted,'FAILED',40)
        assert body['task']['attempt']==3
        fail=submit(fault_client,scenario='FAIL');body=detail_done(fault_client,fail,'FAILED')
        version=body['task']['runVersion']
        for _ in range(2):assert fault_client.call('/api/ai/tasks/'+fail+'/retry','POST',{'runVersion':version})[0]==200
        body=detail_done(fault_client,fail,'FAILED',25);assert body['task']['attempt']==2
        cancel=submit(fault_client,durationSeconds=15)
        until(lambda:fault_client.detail(cancel)['task']['status']=='RUNNING',15)
        assert fault_client.call('/api/ai/tasks/'+cancel+'/cancel','POST')[1]['status']=='CANCEL_REQUESTED'
        detail_done(fault_client,cancel,'CANCELLED',15)
        # 终态 SSE 回放；大量事件后的 gap/reset 在 Java 集成测试验证。
        request=Request(base+'/api/ai/tasks/'+retry+'/events',headers={'Cookie':fault_client.cookie,'Last-Event-ID':'1-0'})
        with urlopen(request,timeout=20) as response:replay=response.read().decode()
        assert 'event:delta' in replay and 'id:1-0\n' not in replay
        assert owner.call('/api/ai/tasks/'+retry)[0]==404 and admin.call('/api/ai/tasks/'+retry)[0]==404
        ops=admin.call('/api/admin/tasks?size=50')[1]
        assert all(not ({'prompt','result','output','title'}&set(row)) for row in ops['items'])
        used=fault_client.call('/api/ai/quota')[1]['used']
        assert admin.call('/api/admin/users/'+str(uid)+'/quota','PATCH',{'dailyLimit':0,'concurrencyLimit':1})[0]==200
        quota=fault_client.call('/api/ai/quota')[1];assert quota['used']==used and quota['remaining']==0
        assert fault_client.submit()[0]==429
        until(lambda:pending()==0,20)
        RESULT.update(automaticRetry=True,manualRetryIdempotent=True,retryExhaustionAt=3,cancellation=True,sseResume=True,privateAccessDenied=True,adminMetadataOnly=True,quotaAdjustmentAudited=True,pendingAtEnd=0,redisVersion=r.info('server')['redis_version'],mysqlVersion=sql('SELECT VERSION()'),finishedAt=datetime.now(timezone.utc).isoformat())
        (ROOT/'docs/M3B_RESULTS.json').write_text(json.dumps(RESULT,ensure_ascii=False,indent=2)+'\n')
        print('PASS: 有界重试/同任务重试不再计费、取消、SSE 回放、私有隔离和管理员配额调整',flush=True)
    finally:
        for key in triggers:sql('DROP TRIGGER IF EXISTS '+key)
        for process in reversed(processes):
            if process.poll() is None:
                process.terminate()
                try:process.wait(timeout=15)
                except subprocess.TimeoutExpired:process.kill();process.wait(timeout=5)
        for email in EMAILS:
            uid=sql(f"SELECT id FROM app_user WHERE email='{email}'")
            if uid:
                assert uid.isdigit()
                sql(f"DELETE FROM audit_log WHERE task_id IN (SELECT id FROM ai_task WHERE user_id={uid}); DELETE FROM quota_ledger WHERE user_id={uid}; DELETE FROM ai_task WHERE user_id={uid}; DELETE FROM ai_quota_day WHERE user_id={uid}; DELETE FROM audit_log WHERE actor_id={uid} OR target_user_id={uid}; DELETE FROM app_user WHERE id={uid}")
        sql(f"DELETE FROM ai_runtime WHERE namespace='{PREFIX}'; DELETE FROM ai_dead_message WHERE namespace='{PREFIX}'")
        keys=list(r.scan_iter(match=PREFIX+'*'))
        if keys:r.delete(*keys)
        r.close();log.close();shutil.rmtree(temp)

if __name__=='__main__':main()
