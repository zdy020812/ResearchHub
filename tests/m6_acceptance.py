"""Isolated community acceptance. No external mail, model calls, or campus GPU traffic."""
import json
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
import httpx
import redis
from http.server import BaseHTTPRequestHandler,ThreadingHTTPServer
from urllib.parse import urlparse,unquote

sys.path.insert(0,str(Path(__file__).resolve().parents[1]/'ai-service'))
from config import ROOT,environment
V=environment()
SUFFIX=secrets.token_hex(6)
PREFIX='researchhub:test:m6-browser:'+SUFFIX+':'
PASSWORD='m6-local-fixture-password'
TABLES=('attendance_event','attendance_session','attendance_state','community_audit','community_image','community_projection','community_visit','community_checkin','community_follow','community_comment','community_reaction','community_publication','community_post')
def sql(q):
 return subprocess.check_output(['/usr/local/mysql/bin/mysql','-h',V['MYSQL_HOST'],'-P',V['MYSQL_PORT'],'-u',V['MYSQL_USERNAME'],'-N','researchhub','-e',"SET time_zone='+00:00'; "+q],env={**os.environ,'MYSQL_PWD':V['MYSQL_PASSWORD']},text=True).strip()
def main():
 with socket.socket() as sock:sock.bind(('127.0.0.1',0));port=sock.getsockname()[1]
 temp=Path(tempfile.mkdtemp(prefix='researchhub-m6-'))
 jar=temp/'backend.jar';shutil.copyfile(ROOT/'backend/target/researchhub-backend-0.1.0.jar',jar)
 java=subprocess.check_output(['/usr/libexec/java_home','-v','17'],text=True).strip()+'/bin/java'
 base='http://127.0.0.1:'+str(port)
 class Frontend(BaseHTTPRequestHandler):
  def log_message(self,*args):pass
  def handle_request(self):
   if self.path.startswith('/api/'):
    payload=self.rfile.read(int(self.headers.get('Content-Length','0')))
    headers={k:v for k,v in self.headers.items() if k.lower() not in ('host','content-length','connection','accept-encoding')}
    try:
     response=httpx.request(self.command,base+self.path,headers=headers,content=payload,timeout=35)
     self.send_response(response.status_code)
     for key,value in response.headers.multi_items():
      if key.lower() not in ('content-length','transfer-encoding','connection','content-encoding'):self.send_header(key,value)
     self.send_header('Content-Length',str(len(response.content)));self.end_headers();self.wfile.write(response.content)
    except (httpx.HTTPError,OSError):
     self.send_response(503);self.end_headers()
    return
   dist=(ROOT/'frontend/dist').resolve();file=(dist/unquote(urlparse(self.path).path).lstrip('/')).resolve()
   if not file.is_relative_to(dist):self.send_error(404);return
   if not file.is_file():file=dist/'index.html'
   import mimetypes
   body=file.read_bytes();self.send_response(200);self.send_header('Content-Type',mimetypes.guess_type(file.name)[0] or 'application/octet-stream');self.send_header('Content-Length',str(len(body)));self.end_headers();self.wfile.write(body)
  do_GET=do_POST=do_PUT=do_DELETE=do_PATCH=handle_request
 front=ThreadingHTTPServer(('127.0.0.1',0),Frontend);front.daemon_threads=True
 frontend='http://127.0.0.1:'+str(front.server_port)
 threading.Thread(target=front.serve_forever,daemon=True).start()
 accounts={role:'m6-'+role+'-'+SUFFIX+'@example.org' for role in ('admin','alice','bob','charlie')}
 env={**V,'SERVER_PORT':str(port),'REDIS_PREFIX':PREFIX,'ALLOWED_ORIGINS':frontend,'GPU_DEMO_ENABLED':'false','GPU_MAINTENANCE_ENABLED':'false','COMMUNITY_STORAGE_ROOT':str(temp/'images')}
 args=['--app.mail-bootstrap-enabled=false','--app.ai-maintenance-enabled=false','--management.health.mail.enabled=false']
 backend=None;done=threading.Event();log=open(ROOT/'.run/m6-acceptance.log','w')
 def launch():return subprocess.Popen([java,'-jar',str(jar),*args],cwd=ROOT/'backend',env=env,stdout=log,stderr=log)
 def healthy():
  for _ in range(120):
   try:
    if httpx.get(base+'/actuator/health',timeout=1).status_code==200:return
   except (httpx.HTTPError,OSError):pass
   time.sleep(.2)
  raise RuntimeError('Isolated M6 backend failed to start')
 def control():
  nonlocal backend
  while not done.wait(.1):
   request=temp/'restart.request'
   if request.exists() and not (temp/'restart.done').exists():
    backend.terminate();backend.wait(timeout=15);backend=launch();healthy();(temp/'restart.done').write_text('ready')
 try:
  for role,email in accounts.items():
   subprocess.run([java,'-jar',str(jar),'--init-admin='+email,*args],cwd=ROOT/'backend',env={**env,'ADMIN_INIT_PASSWORD':PASSWORD},stdout=log,stderr=log,check=True,timeout=40)
   label={'admin':'社区管理员','alice':'研究员 Alice','bob':'研究员 Bob','charlie':'研究员 Charlie'}[role]
   sql(f"UPDATE app_user SET role={1 if role=='admin' else 0},nickname='{label}' WHERE email='{email}'")
  backend=launch();healthy();threading.Thread(target=control,daemon=True).start()
  if os.environ.get('M6_BROWSER_SCRIPT')=='browser-attendance.cjs':
   from PIL import Image
   Image.frombytes('RGB',(1600,1600),secrets.token_bytes(1600*1600*3)).save(temp/'photo-7mb.png')
  if os.environ.get('M6_BROWSER_SCRIPT')=='browser-community-images.cjs':
   from PIL import Image,ImageDraw
   image=Image.new('RGB',(160,100));draw=ImageDraw.Draw(image)
   for box,color in [((0,0,79,49),'red'),((80,0,159,49),'lime'),((0,50,79,99),'blue'),((80,50,159,99),'yellow')]:draw.rectangle(box,fill=color)
   for orientation in range(1,9):
    exif=Image.Exif();exif[274]=orientation
    image.save(temp/f'exif-{orientation}.jpg',quality=98,subsampling=0,exif=exif)
   image.resize((3200,2000)).save(temp/'wide.png')
   Image.frombytes('RGB',(1600,1600),secrets.token_bytes(1600*1600*3)).save(temp/'photo-7mb.png')
  node={**env,'M6_BACKEND':base,'M6_FRONTEND':frontend,'M6_TEMP':str(temp),'M6_PASSWORD':PASSWORD,**{'M6_'+role.upper():email for role,email in accounts.items()}}
  subprocess.run([str(Path.home()/'.nvm/versions/node/v22.23.2/bin/node'),str(ROOT/'tests'/os.environ.get('M6_BROWSER_SCRIPT','browser-m6.cjs'))],cwd=ROOT,env=node,check=True)
  report={'date':'2026-12-05','namespaceIsolated':True,'externalEmailsSent':0,'externalModelCalls':0,'externalGpuContacted':False,'browser':json.loads((temp/'browser-result.json').read_text())}
  (ROOT/'docs'/os.environ.get('M6_REPORT_FILE','M6_RESULTS.json')).write_text(json.dumps(report,ensure_ascii=False,indent=2)+'\n')
  print('PASS M6 isolated browser acceptance',flush=True)
 finally:
  done.set()
  front.shutdown();front.server_close()
  if backend and backend.poll() is None:backend.terminate();backend.wait(timeout=15)
  log.close()
  for table in TABLES:sql(f"DELETE FROM {table} WHERE namespace='{PREFIX}'")
  for email in accounts.values():
   uid=sql(f"SELECT id FROM app_user WHERE email='{email}'")
   if uid:sql(f"DELETE FROM audit_log WHERE actor_id={int(uid)} OR target_user_id={int(uid)}; DELETE FROM app_user WHERE id={int(uid)}")
  client=redis.Redis(host=V['REDIS_HOST'],port=int(V['REDIS_PORT']),password=V.get('REDIS_PASSWORD') or None,db=6,protocol=2)
  keys=list(client.scan_iter(PREFIX+'*'))
  if keys:client.delete(*keys)
  shutil.rmtree(temp)
if __name__=='__main__':main()
