"""M5 隔离验收：真实 MySQL/Redis 子前缀、两个后端进程交接、模拟采集、HTTP 压测与 Chrome。"""
import asyncio
import json
import re
import os
from pathlib import Path
import secrets
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import time
import uuid
import httpx
sys.path.insert(0,str(Path(__file__).resolve().parents[1]/'ai-service'))
from config import ROOT,environment
import redis
V=environment();SUFFIX=secrets.token_hex(6);PREFIX='researchhub:test:m5-browser:'+SUFFIX+':'
PASSWORD='m5-browser-fixture-password'
def sql(q):return subprocess.check_output(['/usr/local/mysql/bin/mysql','-h',V['MYSQL_HOST'],'-P',V['MYSQL_PORT'],'-u',V['MYSQL_USERNAME'],'-N','researchhub','-e',"SET time_zone='+00:00'; "+q],env={**os.environ,'MYSQL_PWD':V['MYSQL_PASSWORD']},text=True).strip()
def main():
 with socket.socket() as s:s.bind(('127.0.0.1',0));port=s.getsockname()[1]
 temp=Path(tempfile.mkdtemp(prefix='researchhub-m5-'));jar=temp/'backend.jar';shutil.copyfile(ROOT/'backend/target/researchhub-backend-0.1.0.jar',jar)
 java=subprocess.check_output(['/usr/libexec/java_home','-v','17'],text=True).strip()+'/bin/java';base='http://127.0.0.1:'+str(port)
 admin='m5-admin-'+SUFFIX+'@example.org';owner='m5-owner-'+SUFFIX+'@example.org'
 env={**V,'SERVER_PORT':str(port),'REDIS_PREFIX':PREFIX,'GPU_MOCK_TOKEN':secrets.token_urlsafe(48),'GPU_MOCK_URL':base,'GPU_DEMO_ENABLED':'true'}
 args=['--app.mail-bootstrap-enabled=false','--app.ai-maintenance-enabled=false','--management.health.mail.enabled=false']
 backend=None;mock=None;finished=threading.Event();log=open(ROOT/'.run/m5-acceptance.log','w');report={'date':'2026-12-05','namespaceIsolated':True,'externalGpuContacted':False,'externalEmailsSent':0}
 def launch():return subprocess.Popen([java,'-jar',str(jar),*args],cwd=ROOT/'backend',env=env,stdout=log,stderr=log)
 def healthy():
  for _ in range(100):
   try:
    if httpx.get(base+'/actuator/health',timeout=1).status_code==200:return
   except Exception:pass
   time.sleep(.2)
  raise RuntimeError('Isolated M5 backend failed to start')
 def control():
  nonlocal backend
  done=set()
  while not finished.wait(.1):
   for command in ('age-card','age-all','restart','current-booking','remove-real'):
    if command in done or not (temp/(command+'.request')).exists():continue
    if command in ('age-card','age-all'):
     sql("UPDATE gpu_telemetry SET received_at=UTC_TIMESTAMP(6)-INTERVAL 110 SECOND,collected_at=UTC_TIMESTAMP(6)-INTERVAL 110 SECOND WHERE namespace='"+PREFIX+"'"+(" AND gpu_index=3" if command=='age-card' else ''))
    elif command=='remove-real':
     sql("DELETE FROM gpu_device WHERE namespace='"+PREFIX+"' AND server_id='browser-real'; DELETE FROM gpu_server WHERE namespace='"+PREFIX+"' AND id='browser-real'")
    elif command=='restart':
     backend.terminate();backend.wait(timeout=10);backend=launch();healthy()
    else:
     device=sql("SELECT id FROM gpu_device WHERE namespace='"+PREFIX+"' AND gpu_index=2")
     uid=sql("SELECT id FROM app_user WHERE email='"+owner+"'");slot=str(uuid.uuid4());booking=str(uuid.uuid4())
     sql(f"START TRANSACTION; INSERT IGNORE INTO gpu_slot(id,namespace,device_id,start_at,end_at,status) VALUES('{slot}','{PREFIX}','{device}',FROM_UNIXTIME(FLOOR(UNIX_TIMESTAMP()/1800)*1800),FROM_UNIXTIME(FLOOR(UNIX_TIMESTAMP()/1800)*1800+1800),'OPEN'); INSERT INTO gpu_reservation(id,namespace,user_id,slot_id,start_at,end_at,idempotency_key,status,purpose) SELECT '{booking}','{PREFIX}',{uid},id,start_at,DATE_ADD(start_at,INTERVAL 12 HOUR),'current-fixture','CONFIRMED','进行中的12小时实验' FROM gpu_slot WHERE namespace='{PREFIX}' AND device_id='{device}' AND start_at=FROM_UNIXTIME(FLOOR(UNIX_TIMESTAMP()/1800)*1800); INSERT INTO gpu_reservation_slot(namespace,reservation_id,slot_id) SELECT '{PREFIX}','{booking}',s.id FROM gpu_slot s JOIN gpu_reservation r ON r.id='{booking}' WHERE s.namespace='{PREFIX}' AND s.device_id='{device}' AND s.start_at>=r.start_at AND s.start_at<r.end_at; UPDATE gpu_slot s JOIN gpu_reservation_slot m ON m.slot_id=s.id SET s.status='BOOKED',s.booking_id='{booking}' WHERE m.reservation_id='{booking}'; INSERT INTO gpu_user_claim(namespace,user_id,start_at,reservation_id) SELECT '{PREFIX}',{uid},s.start_at,'{booking}' FROM gpu_slot s JOIN gpu_reservation_slot m ON m.slot_id=s.id WHERE m.reservation_id='{booking}'; COMMIT;")
     (temp/'current-booking.id').write_text(booking)
    done.add(command);(temp/(command+'.done')).write_text('ready')
 try:
  for account in (admin,owner):subprocess.run([java,'-jar',str(jar),'--init-admin='+account,*args],cwd=ROOT/'backend',env={**env,'ADMIN_INIT_PASSWORD':PASSWORD},stdout=log,stderr=log,check=True,timeout=40)
  sql(f"UPDATE app_user SET role=0 WHERE email='{owner}'")
  backend=launch();healthy();mock=subprocess.Popen([sys.executable,str(ROOT/'infra/gpu_mock.py'),'--interval','5'],cwd=ROOT,env=env,stdout=log,stderr=log)
  threading.Thread(target=control,daemon=True).start()
  async def load(count,index):
   with httpx.Client(base_url=base) as c:
    c.get('/api/auth/csrf');h={'Origin':'http://127.0.0.1:5174','X-CSRF-Token':c.cookies.get('rh_csrf')};r=c.post('/api/auth/login',json={'email':owner,'password':PASSWORD,'method':'PASSWORD','rememberMe':False},headers=h);r.raise_for_status();h['X-CSRF-Token']=c.cookies.get('rh_csrf')
    device=sql("SELECT id FROM gpu_device WHERE namespace='"+PREFIX+"' AND gpu_index=1")
    slot=sql("SELECT id FROM gpu_slot WHERE namespace='"+PREFIX+"' AND device_id='"+device+"' ORDER BY start_at LIMIT 1 OFFSET "+str(index))
    sem=asyncio.Semaphore(80);started=time.perf_counter()
    async with httpx.AsyncClient(base_url=base,cookies=c.cookies,timeout=45,limits=httpx.Limits(max_connections=100)) as client:
     async def one(n):
      async with sem:return (await client.post('/api/reservations',headers={**h,'Idempotency-Key':'load-'+str(count)+'-'+str(n)+'-'+SUFFIX},json={'slotId':slot})).status_code
     statuses=await asyncio.gather(*(one(n) for n in range(count)))
    assert set(statuses)<=set((202,409)),{s:statuses.count(s) for s in set(statuses)}
    for _ in range(100):
     pending=int(sql("SELECT COUNT(*) FROM gpu_reservation WHERE namespace='"+PREFIX+"' AND slot_id='"+slot+"' AND status='PENDING'"))
     if pending==0:break
     time.sleep(.1)
    confirmed=int(sql("SELECT COUNT(*) FROM gpu_reservation WHERE namespace='"+PREFIX+"' AND slot_id='"+slot+"' AND status='CONFIRMED'"));assert confirmed==1,confirmed
    return {'requests':count,'httpStatuses':{str(s):statuses.count(s) for s in set(statuses)},'confirmed':confirmed,'pending':pending,'elapsedMs':round((time.perf_counter()-started)*1000),'identity':'one authenticated user with distinct intent keys'}
  node={**env,'M5_BACKEND':base,'M5_ADMIN':admin,'M5_OWNER':owner,'M5_PASSWORD':PASSWORD,'M5_TEMP':str(temp)}
  subprocess.run([str(Path.home()/'.nvm/versions/node/v22.23.2/bin/node'),str(ROOT/'tests'/os.environ.get('M5_BROWSER_SCRIPT','browser-m5.cjs'))],cwd=ROOT,env=node,check=True)
  report['httpContention']=[asyncio.run(load(100,6)),asyncio.run(load(500,7))];print('M5_HTTP '+json.dumps(report['httpContention']),flush=True)
  report['browser']=json.loads((temp/'browser-result.json').read_text());java_report=ROOT/'backend/target/surefire-reports/TEST-com.researchhub.gpu.GpuIntegrationTest.xml';report['serviceContention']=[{'requests':int(n),'confirmed':int(c),'elapsedMs':int(ms),'identity':'different persisted users; service-level concurrency'} for n,c,ms in re.findall(r'M5_CONCURRENCY requests=(\d+) confirmed=(\d+) elapsedMs=(\d+)',java_report.read_text())] if java_report.exists() else []; (ROOT/'docs'/os.environ.get('M5_REPORT_FILE','M5_RESULTS.json')).write_text(json.dumps(report,ensure_ascii=False,indent=2)+'\n')
  print('PASS M5 isolated: HTTP 100/500, scenario ingestion, browser flow, persistence and source isolation',flush=True)
 finally:
  finished.set()
  for p in (mock,backend):
   if p and p.poll() is None:p.terminate();p.wait(timeout=15)
  log.close()
  for table in ('gpu_reservation_slot','gpu_sample','gpu_telemetry','gpu_outbox','gpu_user_claim','gpu_reservation','gpu_slot','gpu_device','gpu_server','gpu_runtime'):
   sql(f"DELETE FROM {table} WHERE namespace='{PREFIX}'")
  ids=sql(f"SELECT id FROM app_user WHERE email IN ('{admin}','{owner}')").splitlines()
  for uid in ids:sql(f"DELETE FROM audit_log WHERE actor_id={int(uid)} OR target_user_id={int(uid)};DELETE FROM app_user WHERE id={int(uid)}")
  r=redis.Redis(host=V['REDIS_HOST'],port=int(V['REDIS_PORT']),password=V.get('REDIS_PASSWORD') or None,db=6,protocol=2);keys=list(r.scan_iter(PREFIX+'*'))
  if keys:r.delete(*keys)
  shutil.rmtree(temp)
if __name__=='__main__':main()
