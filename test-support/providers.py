"""Isolated protocol fixtures; never contacts external providers."""
import json, socketserver, threading, time, ssl
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
LOCK = threading.Lock()
EVENTS = Path('/tmp/provider-events.jsonl')
def record(kind, data):
    with LOCK, EVENTS.open('a') as out:
        out.write(json.dumps({'kind': kind, 'data': data}) + '\n')
class HTTP(BaseHTTPRequestHandler):
    def do_GET(self):
        body = EVENTS.read_bytes() if EVENTS.exists() else b''
        self.send_response(200); self.end_headers(); self.wfile.write(body)
    def do_POST(self):
        body = self.rfile.read(int(self.headers.get('Content-Length', 0))).decode()
        record('http', {'path': self.path, 'body': body})
        if 'SLOW_FIXTURE' in body: time.sleep(22)
        result = {'id':'audit-completion','object':'chat.completion','created':int(time.time()),'model':'gpt-4o-mini','choices':[{'index':0,'message':{'role':'assistant','content':'Protocol fixture AI response'},'finish_reason':'stop'}],'usage':{'prompt_tokens':1,'completion_tokens':1,'total_tokens':2}}
        if '/chat/completions' in self.path and 'Return ONLY JSON' in body:
            graph={'nodes':[{'id':'fixture','type':'WEBHOOK','config':{},'x':0,'y':0}],'edges':[]}
            result['choices'][0]['message']['content']=json.dumps(graph) if 'INVALID_FIXTURE' not in body else '{"nodes":[],"edges":[]}'
        if self.path == '/oauth/token': result={'access_token':'fixture-oauth-access-token','token_type':'Bearer','expires_in':3600}
        raw=json.dumps(result).encode(); self.send_response(200); self.send_header('Content-Type','application/json'); self.send_header('Content-Length',str(len(raw))); self.end_headers(); self.wfile.write(raw)
class SMTP(socketserver.StreamRequestHandler):
    def handle(self):
        self.wfile.write(b'220 fixture ESMTP\r\n'); message=[]; data=False
        for raw in self.rfile:
            line=raw.decode(errors='replace').rstrip('\r\n')
            if data:
                if line=='.': record('smtp','\n'.join(message)); data=False; self.wfile.write(b'250 queued\r\n')
                else: message.append(line)
            elif line.upper().startswith(('EHLO','HELO')): self.wfile.write(b'250 fixture\r\n')
            elif line.upper()=='DATA': data=True; self.wfile.write(b'354 send data\r\n')
            elif line.upper()=='QUIT': self.wfile.write(b'221 bye\r\n'); break
            else: self.wfile.write(b'250 ok\r\n')
class Server(socketserver.ThreadingTCPServer): allow_reuse_address=True
threading.Thread(target=Server(('0.0.0.0',1025),SMTP).serve_forever,daemon=True).start()
http=ThreadingHTTPServer(('0.0.0.0',8080),HTTP)
cert=Path('/fixtures/certs/cert.pem')
if cert.exists():
    secure=ThreadingHTTPServer(('0.0.0.0',8443),HTTP)
    ctx=ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER); ctx.load_cert_chain(str(cert),'/fixtures/certs/key.pem')
    secure.socket=ctx.wrap_socket(secure.socket,server_side=True)
    threading.Thread(target=secure.serve_forever,daemon=True).start()
http.serve_forever()
