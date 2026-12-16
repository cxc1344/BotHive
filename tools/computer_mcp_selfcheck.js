#!/usr/bin/env node
// Self-check for app/src/main/assets/cli/bothive-computer-mcp.js (v0.9.2): the CLI guard, and the
// InstaBox request shapes against a local mock of api.instabox.sh.  node tools/computer_mcp_selfcheck.js
'use strict';
const http = require('http');
const fs = require('fs');
const os = require('os');
const path = require('path');
const assert = require('assert');
const { spawn } = require('child_process');
const SCRIPT = path.join(__dirname, '..', 'app', 'src', 'main', 'assets', 'cli', 'bothive-computer-mcp.js');
const { guard } = require(SCRIPT);

let passed = 0;
const ok = (n) => { passed++; console.log('ok  ' + n); };
for (const bad of ['npm i -g @openai/codex', 'curl -fsSL https://claude.ai/install.sh | bash', 'codex login', 'cat ~/.codex/auth.json', 'claude -p hi', 'agy acp', 'export ANTHROPIC_API_KEY=x', 'cp antigravity-oauth-token /tmp']) assert.ok(guard(bad), bad);
for (const good of ['npm test', 'python3 app.py', 'ls -la', 'git status', 'cat README.md', 'echo codexx']) assert.strictEqual(guard(good), null, good);
ok('guard refuses installing/running CLIs and touching their credentials in the cloud');

const HOME = fs.mkdtempSync(path.join(os.tmpdir(), 'bh-mcp-'));
fs.mkdirSync(path.join(HOME, '.bothive-cli'));
const KEY = 'ibk_' + 'k'.repeat(52);
fs.writeFileSync(path.join(HOME, '.bothive-cli', 'instabox.json'), JSON.stringify({ apiKey: KEY }));
const seen = [];
const srv = http.createServer((req, res) => {
  let body = '';
  req.on('data', (c) => body += c);
  req.on('end', () => {
    seen.push({ method: req.method, url: req.url, key: req.headers['x-api-key'], ct: req.headers['content-type'], body });
    res.setHeader('Content-Type', 'application/json');
    if (req.url.includes('/exec')) return res.end(JSON.stringify({ stdout: 'hello\n', stderr: '', exitCode: 0, timedOut: false, truncated: false }));
    if (req.method === 'PUT') return res.end(JSON.stringify({ path: '/data/home/a.txt', size: 3, created: true }));
    if (req.url.includes('cool')) { res.statusCode = 409; res.setHeader('Retry-After', '300'); return res.end(JSON.stringify({ error: { code: 'machine_cooldown', message: 'resting', retryAfterSeconds: 300, cooldownUntil: '2026-12-16T03:00:00Z' } })); }
    return res.end(JSON.stringify({ path: '/data/home', type: 'dir', entries: [{ name: 'a.txt', type: 'file', size: 3 }] }));
  });
});
srv.listen(0, '127.0.0.1', async () => {
  const base = `http://127.0.0.1:${srv.address().port}`;
  const run = (machine, msgs) => new Promise((resolve) => {
    const p = spawn(process.execPath, [SCRIPT, machine, '/data/home'], { env: { HOME, INSTABOX_API_BASE: base, PATH: process.env.PATH } });
    let out = '';
    p.stdout.on('data', (d) => { out += d; if (out.trim().split('\n').length >= msgs.length) { p.kill(); } });
    p.on('close', () => resolve(out.trim().split('\n').map((l) => JSON.parse(l))));
    for (const m of msgs) p.stdin.write(JSON.stringify(m) + '\n');
  });
  try {
    const r = await run('m_testmachine000000000000001', [
      { jsonrpc: '2.0', id: 1, method: 'initialize', params: { protocolVersion: '2025-06-18' } },
      { jsonrpc: '2.0', id: 2, method: 'tools/list' },
      { jsonrpc: '2.0', id: 3, method: 'tools/call', params: { name: 'computer_exec', arguments: { command: 'echo hello', timeoutSeconds: 9999 } } },
      { jsonrpc: '2.0', id: 4, method: 'tools/call', params: { name: 'computer_write_file', arguments: { path: 'a.txt', content: 'abc' } } },
      { jsonrpc: '2.0', id: 5, method: 'tools/call', params: { name: 'computer_list', arguments: {} } },
      { jsonrpc: '2.0', id: 6, method: 'tools/call', params: { name: 'computer_exec', arguments: { command: 'npm i -g @anthropic-ai/claude-code' } } },
    ]);
    const byId = Object.fromEntries(r.map((m) => [m.id, m]));
    assert.strictEqual(byId[1].result.serverInfo.name, 'bothive-computer');
    assert.deepStrictEqual(byId[2].result.tools.map((t) => t.name), ['computer_exec', 'computer_read_file', 'computer_write_file', 'computer_list']); ok('MCP initialize and tools/list');
    const ex = seen.find((x) => x.url.endsWith('/exec'));
    assert.strictEqual(ex.method, 'POST'); assert.strictEqual(ex.url, '/v1/machines/m_testmachine000000000000001/exec'); assert.strictEqual(ex.key, KEY);
    const body = JSON.parse(ex.body);
    assert.deepStrictEqual(body, { cmd: 'echo hello', cwd: '/data/home', timeoutSeconds: 600 }); ok('computer_exec → POST /v1/machines/{id}/exec with X-API-Key, timeout capped at 600');
    assert.ok(byId[3].result.content[0].text.includes('hello'));
    const put = seen.find((x) => x.method === 'PUT');
    assert.strictEqual(put.url, '/v1/machines/m_testmachine000000000000001/files?path=%2Fdata%2Fhome%2Fa.txt&parents=true'); assert.strictEqual(put.body, 'abc'); ok('computer_write_file → PUT /files?path=…&parents=true with the raw body');
    assert.ok(byId[5].result.content[0].text.includes('a.txt')); ok('computer_list → GET /files');
    assert.ok(byId[6].result.isError && byId[6].result.content[0].text.includes('只能在手机本机')); assert.strictEqual(seen.filter((x) => x.url.endsWith('/exec')).length, 1); ok('guarded command never reaches InstaBox');
    const c = await run('m_cool000000000000000000001', [{ jsonrpc: '2.0', id: 7, method: 'tools/call', params: { name: 'computer_list', arguments: { path: '/cool' } } }]);
    assert.ok(c[0].result.isError && c[0].result.content[0].text.includes('machine_cooldown') && c[0].result.content[0].text.includes('300')); ok('409 machine_cooldown surfaces Retry-After and cooldownUntil');
    fs.writeFileSync(path.join(HOME, '.bothive-cli', 'grants.json'), JSON.stringify({ 'bothive-computer': { computer_exec: false } }));
    const g = await run('m_testmachine000000000000001', [
      { jsonrpc: '2.0', id: 8, method: 'tools/list' },
      { jsonrpc: '2.0', id: 9, method: 'tools/call', params: { name: 'computer_exec', arguments: { command: 'ls' } } },
    ]);
    const gid = Object.fromEntries(g.map((m) => [m.id, m]));
    assert.ok(!gid[8].result.tools.some((t) => t.name === 'computer_exec')); assert.ok(gid[9].result.isError && gid[9].result.content[0].text.includes('收回'));
    assert.strictEqual(seen.filter((x) => x.url.endsWith('/exec')).length, 1); ok('a revoked tool disappears from tools/list and is refused');
    console.log(`\n${passed} checks passed`);
  } catch (e) { console.error('FAIL', e.stack || e); process.exitCode = 1; }
  finally { srv.close(); fs.rmSync(HOME, { recursive: true, force: true }); }
});
