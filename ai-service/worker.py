"""M3b mock Worker：服务端租约/CAS、检查点、消费者接管，持久化结果或计划后才 ACK。

只处理模拟任务，不执行输入、不连接 MySQL/外部模型。服务凭据只来自本机配置。
"""
import argparse
import json
import logging
import os
import signal
import socket
import time
import uuid
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen
import redis
from config import environment, validate

LOG=logging.getLogger("researchhub.mock-worker")
TERMINAL={"SUCCEEDED","FAILED","CANCELLED"}
# XPENDING + XACK/XCLAIM 必须一起判断 owner；旧 Worker 不得 ACK 或偷回已接管的消息。
OWNED="""
local p=redis.call('XPENDING',KEYS[1],ARGV[1],ARGV[2],ARGV[2],1)
if #p==0 or p[1][2]~=ARGV[3] then return 0 end
if ARGV[4]=='ACK' then return redis.call('XACK',KEYS[1],ARGV[1],ARGV[2]) end
redis.call('XCLAIM',KEYS[1],ARGV[1],ARGV[3],0,ARGV[2],'JUSTID');return 1
"""
class CallbackError(Exception):
    def __init__(self,status,code=None): self.status=status;self.code=code

class MockWorker:
    def __init__(self,values):
        self.prefix,self.token,self.base=validate(values)
        self.stream=self.prefix+"stream:ai:tasks";self.group=self.prefix+"ai-workers"
        self.consumer=socket.gethostname()[:45]+"-"+uuid.uuid4().hex[:16]
        self.redis=redis.Redis(host=values.get("REDIS_HOST","127.0.0.1"),port=int(values.get("REDIS_PORT","6379")),password=values.get("REDIS_PASSWORD") or None,db=6,decode_responses=True,protocol=2,socket_connect_timeout=3,socket_timeout=5)
        self.owned=self.redis.register_script(OWNED)
        self.stopping=False;self.deadline=None;self.claim_cursor="0-0"
        self.claim_idle_ms=int(values.get("AI_CLAIM_IDLE_MS","20000"));self.last_reclaim=0
        self.test_fault=values.get("AI_TEST_FAULT","")
        if self.test_fault and not (values.get("AI_ENABLE_TEST_FAULTS")=="1" and self.prefix.startswith("researchhub:test:")):
            raise ValueError("故障注入仅允许独立测试命名空间")
    def fault(self,point):
        if self.test_fault==point: os._exit(86)  # 仅验收子进程使用，真实模拟崩溃而非优雅退出。
    def heartbeat(self):
        self.redis.set(self.prefix+"ai:worker:live:"+self.consumer,"2",ex=15)
        self.redis.set(self.prefix+"ai:worker:heartbeat",str(int(time.time())),ex=15)
    def owns(self,message_id,action):
        if message_id is None:return True
        return bool(self.owned(keys=[self.stream],args=[self.group,message_id,self.consumer,action]))
    def protocol(self):
        request=Request(self.base+"/internal/ai/protocol",headers={"X-Worker-Token":self.token})
        try:
            with urlopen(request,timeout=5) as response: data=json.load(response)
            if data.get("protocol")!=4:raise ValueError("请先启动 M4 后端")
            self.claim_idle_ms=max(self.claim_idle_ms,int(data["leaseSeconds"])*1000+1000)
        except HTTPError as error:raise ValueError("Worker 无法连接 M3b 内部协议，请检查后端及本机凭据") from None
    def post(self,task_id,action,body):
        path=f"/internal/ai/tasks/{task_id}/{action}" if task_id else "/internal/ai/messages/dead"
        payload=json.dumps(body,ensure_ascii=False).encode()
        for retry in range(3):
            timeout=3.0
            if self.deadline is not None:
                left=self.deadline-time.monotonic()
                if left<=0:raise CallbackError(503)
                timeout=min(timeout,max(0.1,left))
            request=Request(self.base+path,data=payload,headers={"Content-Type":"application/json","X-Worker-Token":self.token,"X-Worker-Protocol":"4"},method="POST")
            try:
                with urlopen(request,timeout=timeout) as response:return json.load(response)
            except HTTPError as error:
                if error.code<500:
                    try:code=json.loads(error.read(2048)).get("code")
                    except Exception:code=None
                    raise CallbackError(error.code,code) from None
            except (URLError,TimeoutError,OSError):pass
            if retry<2:time.sleep(0.2*(retry+1))
        raise CallbackError(503)
    @staticmethod
    def result(task):
        excerpt="\n".join("> "+line for line in task["prompt"].splitlines())
        return ("# 模拟任务结果\n\n> 本结果由本地模拟执行服务生成，用于验证任务提交、排队、状态更新与结果保存。\n\n"
            "## 输入摘录\n\n"+excerpt+"\n\n## 演示执行记录\n\n"
            "1. 已领取排队任务并获得运行租约。\n2. 已保存进度检查点，支持故障后继续。\n3. 已持久化这份模拟结果。\n\n模拟执行不产生模型费用。")
    def execute(self,task_id,attempt,dispatch,message_id):
        self.deadline=None
        claim_started=time.monotonic()
        claim=self.post(task_id,"start",{"workerId":self.consumer,"attempt":attempt,"dispatchVersion":dispatch})
        if not claim["claimed"]:return claim["ack"]
        self.deadline=claim_started+claim["leaseSeconds"]*0.9
        self.fault("after-start")
        if claim.get("work"):
            from rag_work import execute_work
            return execute_work(self,task_id,claim,message_id,claim_started)
        common={"workerId":self.consumer,"runVersion":claim["runVersion"],"leaseToken":claim["leaseToken"]}
        task=claim["input"];duration=task["durationSeconds"]
        start=time.monotonic()-claim["resumeProgress"]/95*duration
        seq=claim["lastSeq"];emitted={point for point in (10,50,85) if point<=claim["resumeProgress"]}
        while True:
            if time.monotonic()>=self.deadline:return False
            self.heartbeat()
            if not self.owns(message_id,"TOUCH"):return False
            elapsed=time.monotonic()-start;progress=min(95,int(elapsed/duration*95))
            reached=[point for point in (10,50,85) if point<=progress and point not in emitted]
            delta="".join(f"✓ 第 {attempt} 次尝试：模拟进度已达到 {point}%。\n" for point in reached)
            seq+=1
            renew_started=time.monotonic()
            state=self.post(task_id,"progress",{**common,"seq":seq,"progress":progress,"step":"PREPARING" if progress<10 else "SIMULATING" if progress<85 else "FINALIZING","delta":delta})
            emitted.update(reached)
            if state["shouldCancel"]:
                if state["status"]=="CANCEL_REQUESTED":
                    return self.post(task_id,"finish",{**common,"status":"CANCELLED","result":None,"retryable":False})["ack"]
                return state["ack"]
            self.deadline=renew_started+state["leaseSeconds"]*0.9
            transient=task["scenario"]=="RETRY_EXHAUSTION" or task["scenario"]=="FAIL_ONCE" and attempt==1
            if transient and elapsed>=duration*0.55:
                stored=self.post(task_id,"finish",{**common,"status":"FAILED","result":None,"retryable":True})
                self.fault("after-finish");return stored["ack"]
            if elapsed>=duration:break
            time.sleep(min(0.4,duration-elapsed))
        status="FAILED" if task["scenario"]=="FAIL" else "SUCCEEDED"
        stored=self.post(task_id,"finish",{**common,"status":status,"result":self.result(task) if status=="SUCCEEDED" else None,"retryable":False})
        self.fault("after-finish")
        return stored["ack"]
    def ensure_group(self):
        try:self.redis.xgroup_create(self.stream,self.group,id="0",mkstream=True)
        except redis.ResponseError as error:
            if not str(error).startswith("BUSYGROUP"):raise
    def process(self,message_id,fields):
        self.deadline=None
        try:
            task_id=fields.get("taskId","")
            if not re_valid_id(task_id) or not re_valid_id(fields.get("eventId","")):
                raise ValueError()
            attempt=int(fields.get("attempt","0"));dispatch=int(fields.get("dispatchVersion","0"))
            if not 1<=attempt<=10 or not 1<=dispatch<2**63:raise ValueError()
        except (ValueError,TypeError):
            self.post(None,"dead",{"messageId":message_id,"reason":"INVALID_MESSAGE"})
            self.owns(message_id,"ACK");return
        self.fault("after-read")
        try:
            if self.execute(task_id,attempt,dispatch,message_id):self.owns(message_id,"ACK")
        except CallbackError as error:
            if error.status==404:
                self.deadline=None
                self.post(None,"dead",{"messageId":message_id,"reason":"MISSING_TASK"});self.owns(message_id,"ACK")
            elif error.status==409:self.owns(message_id,"ACK")
            elif error.status in (400,401,403):raise ValueError("Worker 协议或服务鉴权失败，请检查后端版本与配置") from None
            else:LOG.warning("回调未持久确认，消息留在 PEL taskId=%s status=%s",task_id,error.status)
        finally:self.deadline=None
    def run(self,once=False):
        # 启动顺序或后端短暂重启不丢任务；错误凭据/版本仍立即报错。
        while not self.stopping:
            try:self.protocol();self.redis.ping();self.ensure_group();break
            except (URLError,redis.RedisError,OSError) as error:
                LOG.warning("等待本机后端/Redis 就绪 reason=%s",type(error).__name__);time.sleep(1)
        if self.stopping:return
        LOG.info("M4 Worker 已连接 Redis DB 6，支持模拟任务、文档索引与 RAG")
        try:
            while not self.stopping:
                try:
                    self.heartbeat();entries=[]
                    if time.monotonic()-self.last_reclaim>=2:
                        self.last_reclaim=time.monotonic()
                        claimed=self.redis.xautoclaim(self.stream,self.group,self.consumer,min_idle_time=self.claim_idle_ms,start_id=self.claim_cursor,count=1)
                        self.claim_cursor=claimed[0];entries=claimed[1]
                    if not entries:
                        records=self.redis.xreadgroup(self.group,self.consumer,{self.stream:">"},count=1,block=1000)
                        entries=records[0][1] if records else []
                    if not entries:
                        if once:break
                        continue
                    for message_id,fields in entries:
                        self.process(message_id,fields)
                        if once:self.stopping=True
                except redis.ResponseError as error:
                    if "NOGROUP" in str(error):self.ensure_group()
                    else:LOG.warning("Redis 操作暂不可用 reason=%s",type(error).__name__);time.sleep(1)
                except (redis.RedisError,CallbackError,OSError) as error:
                    LOG.warning("暂不可用，保留持久状态等待恢复 reason=%s",type(error).__name__);time.sleep(1)
                    if once:break
        finally:self.redis.close()

def re_valid_id(value):
    try:return str(uuid.UUID(value))==value
    except (ValueError,AttributeError,TypeError):return False

def main():
    parser=argparse.ArgumentParser(description="ResearchHub M4 文档与 RAG Worker")
    parser.add_argument("--once",action="store_true",help="最多处理一条消息后退出")
    args=parser.parse_args()
    try:
        worker=MockWorker(environment())
        def stop(_signum,_frame):worker.stopping=True;LOG.info("停止领取新任务，完成当前模拟步骤后退出")
        signal.signal(signal.SIGTERM,stop);signal.signal(signal.SIGINT,stop)
        worker.run(args.once)
    except (ValueError,redis.RedisError,URLError,OSError) as error:
        LOG.error("Worker 无法继续：%s",str(error) if isinstance(error,ValueError) else type(error).__name__);return 2
    return 0
if __name__=="__main__":
    logging.basicConfig(level=logging.INFO,format="%(asctime)s %(levelname)s %(message)s")
    logging.getLogger("httpx").setLevel(logging.WARNING)
    logging.getLogger("httpcore").setLevel(logging.WARNING)
    raise SystemExit(main())
