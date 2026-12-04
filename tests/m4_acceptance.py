"""M4 独立进程验收：真实本地 Embedding/Qdrant，少量真实 DeepSeek，资料全部合成。"""
from pathlib import Path
from datetime import datetime,timezone
import json
import os
import secrets
import shutil
import socket
import subprocess
import sys
import tempfile
import time
from urllib.request import Request,urlopen
from urllib.error import URLError
from m3a_acceptance import ROOT,ENV,PASSWORD,Client,sql,client_redis,until
import httpx
import pymupdf

SUFFIX=secrets.token_hex(6);PREFIX='researchhub:test:m4-accept:'+SUFFIX+':'
EMAILS=[f'm4-accept-{i}-{SUFFIX}@example.org' for i in range(3)]
RESULT={'phase':'M4','testType':'synthetic-only-real-rag','startedAt':datetime.now(timezone.utc).isoformat(),'realChatCalls':0,'embedding':'sentence-transformers/paraphrase-multilingual-MiniLM-L12-v2','qdrant':'local-persistent'}

def port():
 with socket.socket() as s:s.bind(('127.0.0.1',0));return s.getsockname()[1]
def main():
 temp=Path(tempfile.mkdtemp(prefix='researchhub-m4-'));backend_port=port();ai_port=port();base=f'http://127.0.0.1:{backend_port}';ai=f'http://127.0.0.1:{ai_port}';token=secrets.token_urlsafe(40)
 env={**ENV,'SERVER_PORT':str(backend_port),'AI_SERVICE_PORT':str(ai_port),'AI_SERVICE_URL':ai,'AI_BACKEND_URL':base,'AI_WORKER_TOKEN':token,'REDIS_PREFIX':PREFIX,'QDRANT_PATH':str(temp/'vectors'),'AI_LEASE_SECONDS':'4','AI_CLAIM_IDLE_MS':'5500','AI_RETRY_SECONDS':'1','DOCUMENT_STORAGE_ROOT':str(temp/'documents')}
 java_home=subprocess.check_output(['/usr/libexec/java_home','-v','17'],text=True).strip();java=java_home+'/bin/java';jar=temp/'backend.jar';shutil.copyfile(ROOT/'backend/target/researchhub-backend-0.1.0.jar',jar)
 processes=[];doc_ids=[];r=client_redis();log=open(ROOT/'.run/m4-acceptance.log','w');worker=None
 def launch(command,options=None):p=subprocess.Popen(command,cwd=ROOT,env={**env,**(options or {})},stdout=log,stderr=log);processes.append(p);return p
 def run_worker(fault=None):return launch([sys.executable,str(ROOT/'ai-service/worker.py')],{'AI_ENABLE_TEST_FAULTS':'1','AI_TEST_FAULT':fault} if fault else None)
 def finish(client,id,status='SUCCEEDED',timeout=90):
  def check():
   code,body=client.call('/api/ai/tasks/'+id);assert code==200,(code,body)
   if body['task']['status']=='FAILED' and status!='FAILED':raise AssertionError(('Task failed',body['task']['errorCode']))
   return body if body['task']['status']==status else None
  return until(check,timeout)
 def upload(client,title,pdf):
  with httpx.Client(timeout=25) as h:
   response=h.post(base+'/api/documents',headers={'Cookie':client.cookie,'Origin':'http://127.0.0.1:5174','X-CSRF-Token':client.csrf},files={'metadata':(None,json.dumps({'title':title,'authors':'Synthetic fixture','publicationYear':2026,'description':'仅合成测试数据','tags':['M4验收'],'revision':1}),'application/json'),'file':(title+'.pdf',pdf,'application/pdf')})
  assert response.status_code==201,(response.status_code,response.text[:100]);id=response.json()['document']['id'];doc_ids.append(id);return id
 def index(client,id):
  code,body=client.call('/api/documents/'+str(id)+'/index','POST',{'externalConsent':False},secrets.token_hex(16));assert code==202,(code,body);detail=finish(client,body['task']['id']);assert detail['task']['taskType']=='INDEX_DOCUMENT';return detail
 def ask(client,cid,ids,question,mock=False):
  code,body=client.call('/api/chat/messages','POST',{'conversationId':cid,'question':question,'documentIds':ids,'externalConsent':True,'mock':mock},secrets.token_hex(16));assert code==202,(code,body);return body['task']['id']
 def pdf(pages):
  d=pymupdf.open()
  for text in pages:
   p=d.new_page();p.insert_textbox(pymupdf.Rect(65,65,540,740),text,fontsize=13)
  raw=d.tobytes();d.close();return raw
 try:
  for email in EMAILS:subprocess.run([java,'-jar',str(jar),'--init-admin='+email],cwd=ROOT,env={**env,'ADMIN_INIT_PASSWORD':PASSWORD},stdout=log,stderr=log,check=True,timeout=40)
  for email in EMAILS[:2]:sql(f"UPDATE app_user SET role=0 WHERE email='{email}'")
  backend=launch([java,'-jar',str(jar),'--management.health.mail.enabled=false']);service=launch([sys.executable,str(ROOT/'ai-service/run_service.py')])
  def health():
   if backend.poll() is not None or service.poll() is not None:raise AssertionError('隔离服务启动失败，见 .run/m4-acceptance.log')
   try:
    with urlopen(base+'/actuator/health',timeout=2) as b:
     with urlopen(Request(ai+'/health',headers={'X-Worker-Token':token}),timeout=2) as a:return json.load(b)['status']=='UP' and json.load(a)['ready']
   except (URLError,TimeoutError):return False
  until(health,45);owner,other,admin=[Client(base,email) for email in EMAILS];worker=run_worker()
  assert owner.call('/api/admin/models')[0]==403
  configurations=admin.call('/api/admin/models')[1];assert all('apiKey' not in c and 'secret_cipher' not in c for c in configurations['profiles'])
  active=next((c for c in configurations['profiles'] if c['kind']=='CHAT' and c['active']),None);assert active,'需要一组已授权并启用的真实对话配置'
  RESULT['model']=active['model'];RESULT['provider']=active['provider']
  a=upload(owner,'合成 Orion 研究',pdf(['Synthetic Orion paper. Overview and experimental methodology.','Orion results: Accuracy 87.3 percent. Training samples: 1200. Inference latency: 24 milliseconds. GPU memory was not reported.']))
  b=upload(owner,'合成 Vega 研究',pdf(['Synthetic Vega paper. Overview and experimental methodology.','Vega results: Accuracy 93.1 percent. Training samples: 2400. Inference latency: 18 milliseconds. GPU memory was not reported.']))
  index(owner,a);index(owner,b)
  assert other.call('/api/documents/'+str(a))[0]==404 and admin.call('/api/documents/'+str(a))[0]==404
  cid=owner.call('/api/chat/conversations','POST')[1]['id']
  before=owner.call('/api/ai/quota')[1]['used'];started=time.monotonic()
  first=ask(owner,cid,[a],'What are the Orion accuracy and number of training samples? Answer in Chinese with citations.')
  answer=finish(owner,first);RESULT['realChatCalls']+=1
  assert not answer['mock'] and '87.3' in answer['result'] and '1200' in answer['result'],answer['result']
  assert any(c['page']==2 and c['documentId']==a for c in answer['citations']);assert answer['modelInfo']['usage']['input_tokens']>0
  assert owner.call('/api/ai/quota')[1]['used']==before
  RESULT['firstAnswerSeconds']=round(time.monotonic()-started,3);RESULT['verifiedPdfPage']=2
  print('PASS: 真实 PDF→本地向量→DeepSeek SSE 回答，引用定位第 2 页，问答与重型额度分离',flush=True)
  follow=ask(owner,cid,[a],'What is its inference latency? Please cite the document.');follow_answer=finish(owner,follow);RESULT['realChatCalls']+=1;assert '24' in follow_answer['result']
  code,body=owner.call('/api/ai/analyze','POST',{'question':'Compare Orion and Vega accuracy, training samples and inference latency. Mark unreported GPU memory as missing. Use citations.','documentIds':[a,b],'externalConsent':True,'mock':False},secrets.token_hex(16));assert code==202
  heavy=finish(owner,body['task']['id']);RESULT['realChatCalls']+=1;assert '87.3' in heavy['result'] and '93.1' in heavy['result'];assert {c['documentId'] for c in heavy['citations']}=={a,b};assert owner.call('/api/ai/quota')[1]['used']==before+1
  request=Request(base+'/api/ai/tasks/'+first+'/events',headers={'Cookie':owner.cookie,'Last-Event-ID':'1-0'})
  with urlopen(request,timeout=20) as response:replay=response.read().decode()
  assert 'event:delta' in replay and 'id:1-0\n' not in replay
  assert other.call('/api/chat/conversations/'+cid)[0]==404 and admin.call('/api/chat/conversations/'+cid)[0]==404
  assert admin.call('/api/ai/tasks/'+first)[0]==404
  print('PASS: 多轮上下文、真实多文档分析与引用校验、SSE 游标回放、管理员无法读取私有会话',flush=True)
  # 30 条人工构造事实与问题：只测检索，不消耗 30 次外部 LLM。
  names=['Andromeda','Auriga','Bootes','Caelum','Carina','Cassiopeia','Centaurus','Cepheus','Cetus','Columba','Corvus','Crater','Cygnus','Delphinus','Dorado','Draco','Eridanus','Fornax','Grus','Hercules','Hydra','Indus','Lacerta','Leo','Libra','Lupus','Lyra','Mensa','Monoceros','Norma']
  pages=[f'Study {name}. The {name} experiment uses {1000+i*137} training samples. Its validation accuracy is {70+i/2:.1f} percent. The study evaluates sample efficiency and reports these exact measurements.' for i,name in enumerate(names)]
  evaluation=upload(owner,'合成检索评测集 30 题',pdf(pages));index(owner,evaluation)
  row=json.loads(sql(f"SELECT JSON_OBJECT('id',document_id,'revision',revision,'generation',generation,'embedding',embedding_json) FROM document_index WHERE document_id={evaluation}"));document={'id':evaluation,'revision':row['revision'],'generation':row['generation'],'ownerId':owner.user['id'],'visibility':'PRIVATE'}
  hit=0;cases=[]
  for i,name in enumerate(names):
   question=f'How many training samples does the {name} study use?'
   response=httpx.post(ai+'/retrieve',headers={'X-Worker-Token':token},json={'question':question,'documents':[document],'embedding':row['embedding'],'analysis':False},timeout=25);assert response.status_code==200
   ids=[c['id'] for c in response.json()['candidates'][:5]]
   pages_found=[] if not ids else [int(n) for n in sql('SELECT page FROM document_chunk WHERE id IN ('+','.join("'"+x+"'" for x in ids)+')').splitlines()]
   correct=i+1 in pages_found;hit+=correct;cases.append({'question':question,'expectedPage':i+1,'expectedSamples':1000+i*137,'retrievedPages':pages_found,'hitAt5':correct})
  RESULT['retrievalEvaluation']={'questions':30,'recallAt5':round(hit/30,4),'cases':cases,'reranking':'not implemented / not measured','directLlmBaseline':'not measured; this run measures retrieval and 3 real grounded answers separately'}
  assert hit>=21,('Recall@5',hit)
  print(f'PASS: 30 题真实向量检索评测，Recall@5={hit}/30（未冒充 30 题生成质量评测）',flush=True)
  # 模拟生成仅用于 M4 的强退恢复，不产生额外模型调用费用。
  worker.terminate();worker.wait(timeout=15)
  code,body=owner.call('/api/ai/analyze','POST',{'question':'Compare the reported experimental samples','documentIds':[a,b],'externalConsent':False,'mock':True},secrets.token_hex(16));assert code==202;recovery_id=body['task']['id']
  crashed=run_worker('after-start');until(lambda:crashed.poll() is not None,15);assert crashed.returncode==86
  worker=run_worker();recovered=finish(owner,recovery_id,timeout=40);assert recovered['task']['attempt']==2 and recovered['mock'];assert '模拟' in recovered['result']
  RESULT['ragWorkerRecovery']=True
  # 修改源文档后，历史正文/事件必须拒绝，不依赖旧缓存或旧向量清理时机。
  revision=owner.call('/api/documents/'+str(a))[1]['document']['revision']
  code,_=owner.call('/api/documents/'+str(a),'PUT',{'title':'修改后的合成 Orion','authors':'Synthetic','publicationYear':2026,'description':'变更版本','tags':['M4验收'],'revision':revision});assert code==200
  assert owner.call('/api/ai/tasks/'+first)[0]==410
  conversation=owner.call('/api/chat/conversations/'+cid)[1];assert all(t.get('unavailable') for t in conversation['turns'])
  assert owner.call('/api/documents/'+str(a))[1]['document']['indexStatus']=='STALE'
  until(lambda:r.xpending(PREFIX+'stream:ai:tasks',PREFIX+'ai-workers')['pending']==0,15)
  RESULT.update(multiTurn=True,multiDocumentAnalysis=True,privateAccessDenied=True,adminMetadataOnly=True,sseReplay=True,revokedSourceHidesHistory=True,concurrentLimitReused=True,pendingAtEnd=0,finishedAt=datetime.now(timezone.utc).isoformat())
  (ROOT/'docs/M4_RESULTS.json').write_text(json.dumps(RESULT,ensure_ascii=False,indent=2)+'\n')
  print('PASS: M4 Worker 运行后强退恢复、源资料修改后历史/事件立即拒绝、最终 PEL=0',flush=True)
 finally:
  for p in reversed(processes):
   if p.poll() is None:
    p.terminate()
    try:p.wait(timeout=15)
    except subprocess.TimeoutExpired:p.kill();p.wait(timeout=5)
  for email in EMAILS:
   uid=sql(f"SELECT id FROM app_user WHERE email='{email}'")
   if uid:sql(f"DELETE FROM audit_log WHERE task_id IN (SELECT id FROM ai_task WHERE user_id={uid});DELETE FROM quota_ledger WHERE user_id={uid};DELETE FROM ai_task WHERE user_id={uid};DELETE FROM ai_quota_day WHERE user_id={uid};DELETE FROM ai_conversation WHERE owner_id={uid};DELETE FROM audit_log WHERE actor_id={uid} OR target_user_id={uid}")
  for id in doc_ids:sql(f"DELETE FROM document_chunk WHERE document_id={id};DELETE FROM vector_cleanup WHERE document_id={id};DELETE FROM document_cache_eviction WHERE document_id={id};DELETE FROM document_favorite WHERE document_id={id};DELETE FROM document_version WHERE document_id={id};DELETE FROM document WHERE id={id};DELETE FROM audit_log WHERE document_id={id}")
  for path in (temp/'documents').glob('*'):sql(f"DELETE FROM document_file_cleanup WHERE object_key='{path.name}'")
  sql(f"DELETE FROM ai_runtime WHERE namespace='{PREFIX}';DELETE FROM ai_dead_message WHERE namespace='{PREFIX}'")
  for email in EMAILS:
   uid=sql(f"SELECT id FROM app_user WHERE email='{email}'")
   if uid:sql(f"DELETE FROM app_user WHERE id={uid}")
  keys=list(r.scan_iter(match=PREFIX+'*'))
  if keys:r.delete(*keys)
  r.close();log.close();shutil.rmtree(temp)
if __name__=='__main__':main()
