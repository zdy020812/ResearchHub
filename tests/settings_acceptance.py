"""系统配置端到端验收：独立后端/Redis 子前缀/仅本机 SMTP，不向外发送邮件。"""
import base64
import email
from email.policy import default
import json
import os
from pathlib import Path
import secrets
import shutil
import socket
import socketserver
import subprocess
import sys
import tempfile
import threading
import time
import httpx
sys.path.insert(0,str(Path(__file__).resolve().parents[1]/'ai-service'))
from config import ROOT,environment
import redis

VALUES=environment();SUFFIX=secrets.token_hex(6);PREFIX='researchhub:test:settings:'+SUFFIX+':'
PASSWORD='settings-browser-fixture-password'
def port():
 with socket.socket() as s:s.bind(('127.0.0.1',0));return s.getsockname()[1]
def sql(query):return subprocess.check_output(['/usr/local/mysql/bin/mysql','-h',VALUES['MYSQL_HOST'],'-P',VALUES['MYSQL_PORT'],'-u',VALUES['MYSQL_USERNAME'],'-N','researchhub','-e',query],env={**VALUES,'MYSQL_PWD':VALUES['MYSQL_PASSWORD']},text=True).strip()
def main():
 temp=Path(tempfile.mkdtemp(prefix='researchhub-settings-'));capture=temp/'capture.json';capture.write_text('[]');messages=[];guard=threading.Lock();backend_port=port();admin=f'settings-admin-{SUFFIX}@example.org';member=f'settings-member-{SUFFIX}@example.org'
 class Handler(socketserver.StreamRequestHandler):
  def reply(self,text):self.wfile.write((text+'\r\n').encode());self.wfile.flush()
  def handle(self):
   self.request.settimeout(20);self.reply('220 localhost fixture SMTP');username='';envelope=''
   while True:
    line=self.rfile.readline(8192)
    if not line:return
    parts=line.decode(errors='replace').strip().split(' ',1);cmd=parts[0].upper();arg=parts[1] if len(parts)>1 else ''
    if cmd=='EHLO':self.reply('250-localhost');self.reply('250-AUTH LOGIN PLAIN');self.reply('250 SIZE 100000')
    elif cmd=='HELO':self.reply('250 localhost')
    elif cmd=='AUTH':
     mechanism=arg.split(' ',1)
     if mechanism[0].upper()=='PLAIN':
      if len(mechanism)==1:self.reply('334 ');payload=self.rfile.readline().strip()
      else:payload=mechanism[1].encode()
      _,user,secret=base64.b64decode(payload).split(b'\0',2);username=user.decode();password=secret.decode()
     else:
      if len(mechanism)>1:username=base64.b64decode(mechanism[1]).decode()
      else:self.reply('334 VXNlcm5hbWU6');username=base64.b64decode(self.rfile.readline().strip()).decode()
      self.reply('334 UGFzc3dvcmQ6');password=base64.b64decode(self.rfile.readline().strip()).decode()
     self.reply('235 Authentication successful' if password in ('fixture-good-a','fixture-good-b') else '535 Authentication failed')
    elif cmd=='MAIL':envelope=arg;self.reply('250 OK')
    elif cmd in ('RCPT','RSET','NOOP'):self.reply('250 OK')
    elif cmd=='DATA':
     self.reply('354 End data');raw=bytearray()
     while True:
      part=self.rfile.readline(65536)
      if part==b'.\r\n':break
      if not part:return
      raw.extend(part[1:] if part.startswith(b'..') else part)
     msg=email.message_from_bytes(bytes(raw),policy=default)
     with guard:
      messages.append({'from':str(msg['From']),'to':str(msg['To']),'text':msg.get_content(),'username':username,'envelope':envelope});tmp=capture.with_suffix('.tmp');tmp.write_text(json.dumps(messages,ensure_ascii=False));tmp.replace(capture)
     self.reply('250 Captured only on localhost')
    elif cmd=='QUIT':self.reply('221 Bye');return
    else:self.reply('502 Unsupported')
 class Server(socketserver.ThreadingTCPServer):allow_reuse_address=True;daemon_threads=True
 smtp=Server(('127.0.0.1',0),Handler);threading.Thread(target=smtp.serve_forever,daemon=True).start();jar=temp/'backend.jar';shutil.copyfile(ROOT/'backend/target/researchhub-backend-0.1.0.jar',jar)
 java=subprocess.check_output(['/usr/libexec/java_home','-v','17'],text=True).strip()+'/bin/java';env={**VALUES,'SERVER_PORT':str(backend_port),'REDIS_PREFIX':PREFIX,'MAIL_HOST':'127.0.0.1','MAIL_PORT':str(smtp.server_address[1]),'MAIL_USERNAME':'','MAIL_PASSWORD':'','MAIL_AUTH':'false','MAIL_SSL':'false','MAIL_STARTTLS':'false','MAIL_FROM':'legacy-fixture@example.org'}
 args=['--app.mail-bootstrap-enabled=false','--app.mail-test-local=true','--app.ai-maintenance-enabled=false','--management.health.mail.enabled=false','--app.gpu-demo-enabled=false','--app.gpu-maintenance-enabled=false'];backend=None;finished=threading.Event();log=open(ROOT/'.run/settings-acceptance.log','w');base='http://127.0.0.1:'+str(backend_port)
 def launch():return subprocess.Popen([java,'-jar',str(jar),*args],cwd=ROOT,env=env,stdout=log,stderr=log)
 def healthy():
  for _ in range(100):
   try:
    if httpx.get(base+'/actuator/health',timeout=1).status_code==200:return
   except Exception:pass
   time.sleep(.2)
  raise RuntimeError('Isolated settings backend did not start')
 def control():
  nonlocal backend
  while not finished.wait(.2):
   if (temp/'restart.request').exists() and not (temp/'restart.done').exists():
    backend.terminate();backend.wait(timeout=10);backend=launch();healthy();(temp/'restart.done').write_text('ready')
 try:
  for account in [admin,member]:subprocess.run([java,'-jar',str(jar),'--init-admin='+account,*args],cwd=ROOT,env={**env,'ADMIN_INIT_PASSWORD':PASSWORD},stdout=log,stderr=log,check=True,timeout=40)
  sql(f"UPDATE app_user SET role=0 WHERE email='{member}'");backend=launch();healthy();threading.Thread(target=control,daemon=True).start()
  node={**env,'SETTINGS_TEST_BACKEND':base,'SETTINGS_TEST_ADMIN':admin,'SETTINGS_TEST_MEMBER':member,'SETTINGS_TEST_PASSWORD':PASSWORD,'SETTINGS_TEST_TEMP':str(temp),'SETTINGS_TEST_SMTP_PORT':str(smtp.server_address[1]),'SETTINGS_TEST_SUFFIX':SUFFIX}
  node_bin=str(Path.home()/'.nvm/versions/node')
  versions=sorted(Path(node_bin).glob('*/bin/node'));node_executable=shutil.which('node') or str(versions[-1]);result=subprocess.run([node_executable,str(ROOT/'tests/browser-settings.cjs')],cwd=ROOT,env=node,check=True)
  report={'date':'2026-12-04','testType':'isolated backend + actual SMTP on localhost + Chrome','externalMessagesSent':0,'capturedMessages':len(messages),'senders':[m['from'] for m in messages],'verified':['System settings models/mail tabs and legacy route redirect','Admin-only and CSRF','NetEase preset save, encrypted/no read-back, blank secret edit','Authenticated SMTP test sends no email','Active sender switch changes real verification message From','Verification code completes new account registration','Failed authentication leaves active sender unchanged','Backend restart preserves active sender','Disable blocks verification without fallback','390px layout and existing models view']}
  (ROOT/'docs/SETTINGS_RESULTS.json').write_text(json.dumps(report,ensure_ascii=False,indent=2)+'\n');print('PASS: isolated settings, real local SMTP, registration, switching, failure, restart and mobile flow; no external email.',flush=True)
 finally:
  finished.set()
  if backend and backend.poll() is None:backend.terminate();backend.wait(timeout=15)
  smtp.shutdown();smtp.server_close();log.close()
  sql(f"DELETE FROM mail_selection WHERE namespace='{PREFIX}'; DELETE FROM mail_profile WHERE namespace='{PREFIX}'")
  ids=sql(f"SELECT id FROM app_user WHERE email LIKE '%{SUFFIX}@example.org'").splitlines()
  for uid in ids:sql(f"DELETE FROM audit_log WHERE actor_id={int(uid)} OR target_user_id={int(uid)};DELETE FROM app_user WHERE id={int(uid)}")
  r=redis.Redis(host=VALUES['REDIS_HOST'],port=int(VALUES['REDIS_PORT']),password=VALUES.get('REDIS_PASSWORD') or None,db=6,protocol=2);keys=list(r.scan_iter(PREFIX+'*'));r.delete(*keys) if keys else None;shutil.rmtree(temp)
if __name__=='__main__':main()
