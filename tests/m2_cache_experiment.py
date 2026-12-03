"""真实 MySQL/Redis DB6、两个后端进程，对比元数据缓存；只创建并清理本次随机前缀与文件。"""
import concurrent.futures, http.cookiejar, json, os, platform, shutil, socket, statistics, subprocess, tempfile, time, urllib.request, urllib.error, uuid
from pathlib import Path
ROOT=Path(__file__).resolve().parents[1]
env=os.environ.copy()
for line in (ROOT/'.env').read_text().splitlines():
    if line and not line.startswith('#'):
        key,value=line.split('=',1);env[key]=value.strip().strip("\"' ")
if Path('/usr/libexec/java_home').exists():env['JAVA_HOME']=subprocess.check_output(['/usr/libexec/java_home','-v','17'],text=True).strip()
java=str(Path(env['JAVA_HOME'])/'bin/java');jar=ROOT/'backend/target/researchhub-backend-0.1.0.jar'
run=uuid.uuid4().hex;prefix='researchhub:test:m2bench:'+run+':'
email='m2-bench-'+run+'@example.org';password='benchmark-fixture-secret'
root=Path(tempfile.mkdtemp(prefix='researchhub-m2-bench-'))
(ROOT/'.run').mkdir(exist_ok=True)
shutil.copy2(jar,root/'backend.jar');jar=root/'backend.jar'
env.update(REDIS_PREFIX=prefix,DOCUMENT_STORAGE_ROOT=str(root),MAIL_HOST='127.0.0.1',MAIL_PORT='1025',MAIL_USERNAME='',MAIL_PASSWORD='',MAIL_AUTH='false',MAIL_SSL='false',MAIL_STARTTLS='false',MAIL_FROM='no-reply@researchhub.local',ALLOWED_ORIGINS='http://127.0.0.1:5174')
processes=[];logs=[];doc_ids=[]
mysql=shutil.which('mysql')or'/usr/local/mysql/bin/mysql';redis=shutil.which('redis-cli')or'/opt/homebrew/bin/redis-cli'
def sql(statement):return subprocess.check_output([mysql,'-h',env['MYSQL_HOST'],'-P',env['MYSQL_PORT'],'-u',env['MYSQL_USERNAME'],'-N','researchhub','-e',statement],env=dict(env,MYSQL_PWD=env['MYSQL_PASSWORD']),text=True).strip()
def rcli(*args):return subprocess.check_output([redis,'-h',env['REDIS_HOST'],'-p',env['REDIS_PORT'],'-n','6','--raw',*args],env=dict(env,REDISCLI_AUTH=env['REDIS_PASSWORD']),text=True).strip()
class Client:
    def __init__(self,port):
        self.base=f'http://127.0.0.1:{port}';self.jar=http.cookiejar.CookieJar();self.opener=urllib.request.build_opener(urllib.request.ProxyHandler({}),urllib.request.HTTPCookieProcessor(self.jar));self.request('/api/auth/csrf')
    def request(self,path,body=None,method=None):
        headers={'Content-Type':'application/json','Origin':'http://127.0.0.1:5174'}
        for cookie in self.jar:
            if cookie.name=='rh_csrf':headers['X-CSRF-Token']=cookie.value
        req=urllib.request.Request(self.base+path,data=json.dumps(body).encode()if body is not None else None,headers=headers,method=method)
        try:
            with self.opener.open(req,timeout=20)as r:return r.status,json.loads(r.read())
        except urllib.error.HTTPError as r:return r.code,json.loads(r.read())
    def upload(self):
        boundary='ResearchHub'+uuid.uuid4().hex;metadata={'title':'Cache experiment fixture','authors':'Local test','tags':['cache'],'description':'Generated synthetic Markdown for M2 verification','revision':1}
        data=(f'--{boundary}\r\nContent-Disposition: form-data; name="metadata"\r\nContent-Type: application/json\r\n\r\n'+json.dumps(metadata)+f'\r\n--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="cache.md"\r\nContent-Type: text/markdown\r\n\r\n# Cache experiment\n\nSynthetic fixture only.\n'+f'\r\n--{boundary}--\r\n').encode()
        csrf=next(c.value for c in self.jar if c.name=='rh_csrf')
        req=urllib.request.Request(self.base+'/api/admin/documents',data=data,headers={'Content-Type':'multipart/form-data; boundary='+boundary,'Origin':'http://127.0.0.1:5174','X-CSRF-Token':csrf})
        with self.opener.open(req)as r:return json.loads(r.read())['document']['id']
def wait(port):
    end=time.monotonic()+40
    while time.monotonic()<end:
        try:
            with socket.create_connection(('127.0.0.1',port),.2):return
        except OSError:time.sleep(.2)
    raise RuntimeError('Server did not start')
def bench(client,id,requests=120,concurrency=12):
    cookie='; '.join(c.name+'='+c.value for c in client.jar)
    def one(_):
        started=time.perf_counter();request=urllib.request.Request(client.base+f'/api/documents/{id}',headers={'Cookie':cookie})
        try:
            with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(request,timeout=10)as r:status=r.status;r.read()
        except urllib.error.HTTPError as e:status=e.code
        return (time.perf_counter()-started)*1000,status
    before=client.request('/api/admin/cache/documents')[1];start=time.perf_counter()
    with concurrent.futures.ThreadPoolExecutor(max_workers=concurrency)as pool:results=list(pool.map(one,range(requests)))
    elapsed=time.perf_counter()-start;after=client.request('/api/admin/cache/documents')[1];latency=sorted(x[0]for x in results)
    return {'requests':requests,'concurrency':concurrency,'duration_seconds':round(elapsed,3),'qps':round(requests/elapsed,2),'p50_ms':round(latency[int(requests*.50)-1],2),'p95_ms':round(latency[int(requests*.95)-1],2),'p99_ms':round(latency[int(requests*.99)-1],2),'errors':sum(status!=200 for _,status in results),'metadata_queries':after['metadataQueries']-before['metadataQueries'],'permission_queries':after['accessQueries']-before['accessQueries'],'cache_hits':after['hits']-before['hits']}
try:
    subprocess.run([java,'-jar',str(jar),'--spring.main.web-application-type=none','--init-admin='+email],env=dict(env,ADMIN_INIT_PASSWORD=password),stdout=subprocess.DEVNULL,check=True,timeout=45)
    for port,enabled in [(18081,'true'),(18082,'false')]:
        with socket.socket()as check:check.bind(('127.0.0.1',port))
        log=open(ROOT/f'.run/m2-cache-{port}.log','w');logs.append(log)
        process=subprocess.Popen([java,'-jar',str(jar),f'--server.port={port}'],env=dict(env,DOCUMENT_CACHE_ENABLED=enabled),stdout=log,stderr=subprocess.STDOUT);processes.append(process);wait(port)
    cached,uncached=Client(18081),Client(18082)
    for client in [cached,uncached]:assert client.request('/api/auth/login',{'email':email,'method':'PASSWORD','password':password})[0]==200
    id=cached.upload();doc_ids.append(id)
    # 各实例预热 10 次；再记录固定数量请求，不把本地短实验当作生产压测。
    for client in [cached,uncached]:
        for _ in range(10):assert client.request(f'/api/documents/{id}')[0]==200
    result={'date':'2026-12-03','environment':platform.platform(),'cpu_count':os.cpu_count(),'memory_bytes':int(subprocess.check_output(['sysctl','-n','hw.memsize'],text=True)) if platform.system()=='Darwin' else None,'mysql':sql('SELECT VERSION()'),'redis':next(line for line in rcli('INFO','server').splitlines()if line.startswith('redis_version:')),'jvm':'JDK17 / Spring Boot3.5.13','dataset':'1 generated Markdown document; warmup 10 requests per instance; no external model','without_cache':bench(uncached,id),'with_cache':bench(cached,id)}
    assert result['without_cache']['metadata_queries']==120
    assert result['with_cache']['metadata_queries']==0
    rcli('DEL',prefix+f'cache:doc:{id}:v:1');result['cold_concurrent_rebuild']=bench(cached,id,100,20)
    assert result['cold_concurrent_rebuild']['metadata_queries']==1
    assert all(result[name]['errors']==0 for name in ['without_cache','with_cache','cold_concurrent_rebuild'])
    (ROOT/'docs/M2_CACHE_RESULTS.json').write_text(json.dumps(result,ensure_ascii=False,indent=2)+'\n')
    print(json.dumps(result,ensure_ascii=False,indent=2));print('PASS: cache on/off measurements and 100 concurrent cold requests rebuild once')
finally:
    for process in processes:
        process.terminate()
        try:process.wait(timeout=10)
        except subprocess.TimeoutExpired:process.kill();process.wait()
    for log in logs:log.close()
    for id in doc_ids:
        sql(f'DELETE FROM document_cache_eviction WHERE document_id={id};DELETE FROM document_favorite WHERE document_id={id};DELETE FROM document_version WHERE document_id={id};DELETE FROM document WHERE id={id};DELETE FROM audit_log WHERE document_id={id}')
    uid=sql("SELECT id FROM app_user WHERE email='"+email+"'")
    if uid:sql(f'DELETE FROM audit_log WHERE actor_id={int(uid)} OR target_user_id={int(uid)};DELETE FROM app_user WHERE id={int(uid)}')
    for key in rcli('--scan','--pattern',prefix+'*').splitlines():
        if key:rcli('DEL',key)
    shutil.rmtree(root)
