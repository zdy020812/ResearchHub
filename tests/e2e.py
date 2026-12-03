"""真实双实例 / MySQL / Redis DB 6 / 本地 SMTP 验收；先运行 smtp_capture.py 并打包后端。"""
import email
import http.cookiejar
import json
import os
from pathlib import Path
import re
import shutil
import socket
import subprocess
import time
import urllib.error
import urllib.request
from uuid import uuid4

ROOT = Path(__file__).resolve().parents[1]
env = os.environ.copy()
for line in (ROOT / '.env').read_text().splitlines():
    if line and not line.startswith('#'):
        key, value = line.split('=', 1)
        env[key] = value.strip().strip("\"' ")
(ROOT / '.run').mkdir(exist_ok=True)
run = uuid4().hex
prefix = 'researchhub:test:e2e:' + run + ':'
env['REDIS_PREFIX'] = prefix
env['ALLOWED_ORIGINS'] = 'http://127.0.0.1:5174'
env['REDIS_DATABASE'] = '6'
# 始终使用本地捕获器，不能读取 .env 后误向真实收件人发送测试邮件。
env.update(MAIL_HOST='127.0.0.1',MAIL_PORT='1025',MAIL_USERNAME='',MAIL_PASSWORD='',MAIL_AUTH='false',MAIL_SSL='false',MAIL_STARTTLS='false',MAIL_FROM='no-reply@researchhub.local')
if Path('/usr/libexec/java_home').exists():
    env['JAVA_HOME'] = subprocess.check_output(['/usr/libexec/java_home', '-v', '17'], text=True).strip()
java = str(Path(env['JAVA_HOME']) / 'bin/java')
jar = ROOT / 'backend/target/researchhub-backend-0.1.0.jar'
mysql = shutil.which('mysql') or '/usr/local/mysql/bin/mysql'
redis = shutil.which('redis-cli') or '/opt/homebrew/bin/redis-cli'
addresses = [f'm1-e2e-admin-{run}@example.org', f'm1-e2e-user-{run}@example.org']
processes, logs, mail_files = [], [], set()

def cli(command):
    return subprocess.check_output(command, env=env, text=True).strip()

def sql(statement):
    sql_env = dict(env, MYSQL_PWD=env['MYSQL_PASSWORD'])
    return subprocess.check_output([mysql, '-h', env['MYSQL_HOST'], '-P', env['MYSQL_PORT'], '-u', env['MYSQL_USERNAME'], '-N', 'researchhub', '-e', statement], env=sql_env, text=True).strip()

def rcli(*arguments):
    renv = dict(env, REDISCLI_AUTH=env['REDIS_PASSWORD'])
    return subprocess.check_output([redis, '-h', env['REDIS_HOST'], '-p', env['REDIS_PORT'], '-n', '6', '--raw', *arguments], env=renv, text=True).strip()

class Client:
    def __init__(self, port):
        self.base = f'http://127.0.0.1:{port}'
        self.jar = http.cookiejar.CookieJar()
        self.opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), urllib.request.HTTPCookieProcessor(self.jar))
        self.request('/api/auth/csrf')

    def request(self, path, body=None, method=None):
        headers = {'Content-Type': 'application/json', 'Origin': 'http://127.0.0.1:5174'}
        for cookie in self.jar:
            if cookie.name == 'rh_csrf': headers['X-CSRF-Token'] = cookie.value
        req = urllib.request.Request(self.base + path, data=json.dumps(body).encode() if body is not None else None, headers=headers, method=method)
        try:
            with self.opener.open(req, timeout=10) as result:
                return result.status, json.loads(result.read())
        except urllib.error.HTTPError as result:
            return result.code, json.loads(result.read())

    def login(self, address):
        assert self.request('/api/auth/code', {'email': address})[0] == 200
        deadline = time.monotonic() + 5
        while time.monotonic() < deadline:
            for path in (ROOT / 'infra/captured-mail').glob('*.eml'):
                msg = email.message_from_bytes(path.read_bytes())
                if msg['To'] == address:
                    mail_files.add(path)
                    code = re.search(r'\b\d{6}\b', msg.get_payload(decode=True).decode()).group()
                    return self.request('/api/auth/login', {'email': address, 'code': code})
            time.sleep(.05)
        raise AssertionError('Local SMTP mail not captured')

def wait(port):
    deadline = time.monotonic() + 40
    while time.monotonic() < deadline:
        try:
            with socket.create_connection(('127.0.0.1', port), timeout=.2): return
        except OSError: time.sleep(.2)
    raise AssertionError(f'Backend did not start on {port}')

try:
    # 管理员只通过显式初始化命令创建；连续执行两次验证幂等。
    command = [java, '-jar', str(jar), '--spring.main.web-application-type=none', '--init-admin=' + addresses[0]]
    for _ in range(2): subprocess.run(command, env=env, stdout=subprocess.DEVNULL, check=True)
    for port in [18081, 18082]:
        with socket.socket() as check:
            check.bind(('127.0.0.1', port))
        log = open(ROOT / f'.run/e2e-{port}.log', 'w')
        logs.append(log)
        process = subprocess.Popen([java, '-jar', str(jar), f'--server.port={port}'], env=env, stdout=log, stderr=subprocess.STDOUT)
        processes.append(process)
        wait(port)
    admin = Client(18081)
    assert admin.login(addresses[0])[1]['role'] == 'ADMIN'
    admin.base = 'http://127.0.0.1:18082'
    assert admin.request('/api/admin/users')[0] == 200
    user = Client(18081)
    status, body = user.login(addresses[1])
    assert status == 200 and body['role'] == 'USER'
    uid = body['id']
    user.base = 'http://127.0.0.1:18082'
    assert user.request('/api/me')[0] == 200
    assert user.request('/api/admin/users')[0] == 403
    assert admin.request(f'/api/admin/users/{uid}/status', {'enabled': False}, 'PATCH')[0] == 200
    user.base = 'http://127.0.0.1:18081'
    assert user.request('/api/me')[0] == 401
    assert admin.request(f'/api/admin/users/{uid}/status', {'enabled': True}, 'PATCH')[0] == 200
    assert user.request('/api/me')[0] == 401
    assert admin.request('/api/auth/logout', {}, 'POST')[0] == 200
    admin.base = 'http://127.0.0.1:18081'
    assert admin.request('/api/me')[0] == 401
    key = prefix + 'isolation'
    assert rcli('SET', key, 'ok', 'EX', '30') == 'OK'
    assert rcli('GET', key) == 'ok'
    renv = dict(env, REDISCLI_AUTH=env['REDIS_PASSWORD'])
    assert not subprocess.check_output([redis, '-h', env['REDIS_HOST'], '-p', env['REDIS_PORT'], '-n', '0', '--raw', 'GET', key], env=renv, text=True).strip()
    assert sql("SELECT COUNT(*) FROM flyway_schema_history WHERE success=1 AND version IN ('1','2','3')") == '3'
    print('PASS: admin init idempotency; real SMTP; USER/ADMIN; dual-instance sessions; disable/enable revocation; logout; Flyway; Redis DB6/DB0 isolation')
finally:
    for process in processes:
        process.terminate()
        try: process.wait(timeout=10)
        except subprocess.TimeoutExpired: process.kill(); process.wait()
    for log in logs: log.close()
    for key in rcli('--scan', '--pattern', prefix + '*').splitlines():
        if key: rcli('DEL', key)
    for address in addresses:
        ids = sql("SELECT id FROM app_user WHERE email='" + address + "'").splitlines()
        for uid in ids:
            sql(f'DELETE FROM audit_log WHERE actor_id={int(uid)} OR target_user_id={int(uid)}; DELETE FROM app_user WHERE id={int(uid)}')
    for path in mail_files: path.unlink(missing_ok=True)
