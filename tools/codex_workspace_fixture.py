"""Optional integration check from the project root. Requires Node 24 and Codex on PATH.
A synthetic account and temporary HOME exercise real app-server discovery against localhost.
"""
import http.server, threading, subprocess, tempfile, os, json, base64, time, secrets

class S(http.server.BaseHTTPRequestHandler):

    def do_GET(self):
        if 'accounts/check' in self.path and server.fail:
            self.send_response(503)
            self.end_headers()
            return
        result = {'accounts': [{'id': 'test', 'name': 'Fixture', 'workspace_backend_origin': 'https://chatgpt.com', 'account_routing_override': 'NO_CONSTRAINT'}], 'default_account_id': 'test'} if 'accounts/check' in self.path else {}
        data = json.dumps(result).encode()
        self.send_response(200)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def log_message(self, *args):
        pass
server = http.server.ThreadingHTTPServer(('127.0.0.1', 0), S)
server.fail = True
threading.Thread(target=server.serve_forever, daemon=True).start()

def enc(obj):
    return base64.urlsafe_b64encode(json.dumps(obj).encode()).decode().strip('=')
jwt = enc({'alg': 'none'}) + '.' + enc({'email': 'test@example.invalid', 'sub': 'test', 'exp': int(time.time()) + 3600, 'https://api.openai.com/auth': {'chatgpt_account_id': 'test', 'chatgpt_plan_type': 'plus', 'chatgpt_user_id': 'test'}}) + '.fixture'
from pathlib import Path
import urllib.request, shutil
with tempfile.TemporaryDirectory() as tmp:
    home = Path(tmp)
    tool = home / '.local/bin'
    tool.mkdir(parents=True)
    (tool / 'codex').symlink_to(shutil.which('codex'))
    co = home / '.bothive/engines/codex/.codex'
    co.mkdir(parents=True)
    (co / 'config.toml').write_text(f'chatgpt_base_url="http://127.0.0.1:{server.server_port}/backend-api/"\n')
    data = home / '.bothive-cli'
    data.mkdir()
    (data / 'chatgpt-private.json').write_text(json.dumps(dict(method='pi', grant=dict(access=jwt, accountId='test', expires=int(time.time() * 1000) + 3600000))))
    token = secrets.token_urlsafe(24)
    env = dict(PATH=os.environ['PATH'], HOME=tmp, BRIDGE_TOKEN=token)
    p = subprocess.Popen(['node', 'app/src/main/assets/cli/cli-bridge.js'], env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    try:
        port = p.stdout.readline().decode().strip().split()[-1]

        def check():
            url = 'http://127.0.0.1:' + port + '/v1/bix/check?engine=codex'
            r = urllib.request.build_opener(urllib.request.ProxyHandler({})).open(urllib.request.Request(url, headers={'Authorization': 'Bearer ' + token}), timeout=50)
            t = json.load(r)['tools'][0]
            print(t, flush=True)
            return t
        t = check()
        assert not t['loggedIn'] and t['routingFailed']
        server.fail = False
        assert check()['loggedIn']
    finally:
        p.terminate()
        p.wait(timeout=6)
        server.shutdown()
        server.server_close()
