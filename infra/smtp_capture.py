"""本地开发邮件捕获器，Python 3.9+，仅标准库；不转发邮件。"""
import email
import html
import socketserver
import threading
from datetime import datetime
from email.header import decode_header, make_header
from email.policy import default
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from uuid import uuid4

OUT = Path(__file__).resolve().parent / 'captured-mail'
OUT.mkdir(exist_ok=True)

class SMTPHandler(socketserver.StreamRequestHandler):
    def reply(self, text):
        self.wfile.write((text + '\r\n').encode())
        self.wfile.flush()

    def handle(self):
        self.request.settimeout(30)
        self.reply('220 localhost ResearchHub local mail capture')
        while True:
            line = self.rfile.readline(8192)
            if not line:
                return
            command = line.decode(errors='replace').split()[0].upper() if line.strip() else ''
            if command in ('HELO', 'EHLO'):
                self.reply('250 localhost')
            elif command in ('MAIL', 'RCPT', 'RSET', 'NOOP'):
                self.reply('250 OK')
            elif command == 'DATA':
                self.reply('354 End with <CRLF>.<CRLF>')
                data = bytearray()
                while True:
                    part = self.rfile.readline(65536)
                    if part == b'.\r\n':
                        break
                    if not part or len(data) + len(part) > 5 * 1024 * 1024:
                        self.reply('552 Message too large or incomplete')
                        return
                    data.extend(part[1:] if part.startswith(b'..') else part)
                name = datetime.now().strftime('%Y%m%d-%H%M%S-') + uuid4().hex + '.eml'
                (OUT / name).write_bytes(data)
                self.reply('250 Captured locally')
                print('Captured ' + name, flush=True)
            elif command == 'QUIT':
                self.reply('221 Bye')
                return
            else:
                self.reply('502 Command not implemented')

class MailUI(BaseHTTPRequestHandler):
    def do_GET(self):
        cards = []
        for path in sorted(OUT.glob('*.eml'), reverse=True)[:50]:
            message = email.message_from_bytes(path.read_bytes(), policy=default)
            body = message.get_body(preferencelist=('plain',))
            content = body.get_content() if body else ''
            subject = str(make_header(decode_header(str(message.get('Subject', '')))))
            cards.append('<article><h3>' + html.escape(subject) + '</h3><p>收件人：'
                         + html.escape(str(message.get('To', ''))) + '</p><pre>'
                         + html.escape(content) + '</pre></article>')
        page = '<!doctype html><html lang="zh-CN"><meta charset="utf-8"><title>ResearchHub 本地邮件</title><style>body{font:16px system-ui;max-width:850px;margin:40px auto;background:#f5f7fb;color:#1c2b40}article{background:white;padding:20px;margin:16px 0;border-radius:12px}pre{white-space:pre-wrap}</style><h1>ResearchHub 本地邮件</h1><p>仅本机捕获，不会发送到真实邮箱。刷新查看最新邮件。</p>' + ''.join(cards) + '</html>'
        data = page.encode('utf-8')
        self.send_response(200)
        self.send_header('Content-Type', 'text/html; charset=utf-8')
        self.send_header('Content-Length', str(len(data)))
        self.send_header('Cache-Control', 'no-store')
        self.end_headers()
        self.wfile.write(data)

class SMTPServer(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True

if __name__ == '__main__':
    smtp = SMTPServer(('127.0.0.1', 1025), SMTPHandler)
    ui = ThreadingHTTPServer(('127.0.0.1', 8025), MailUI)
    threading.Thread(target=smtp.serve_forever, daemon=True).start()
    print('SMTP 127.0.0.1:1025 / Mail UI http://127.0.0.1:8025', flush=True)
    try:
        ui.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        smtp.shutdown()
        smtp.server_close()
        ui.server_close()
