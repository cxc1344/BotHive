#!/usr/bin/env node
// Self-check for app/src/main/assets/cli/bothive-hive-mcp.js (v0.9.2): MCP handshake, tool list, and the
// call shape against a local mock of the bridge's /v1/hive/call.  node tools/hive_mcp_selfcheck.js
// (The full MCP → bridge → app round-trip is covered in tools/cli_bridge_selfcheck.js.)
'use strict';
const http = require('http');
const fs = require('fs');
const os = require('os');
const path = require('path');
const assert = require('assert');
const { spawn } = require('child_process');
const SCRIPT = path.join(__dirname, '..', 'app', 'src', 'main', 'assets', 'cli', 'bothive-hive-mcp.js');

let passed = 0;
const ok = (n) => { passed++; console.log('ok  ' + n); };
const DIR = fs.mkdtempSync(path.join(os.tmpdir(), 'bh-hive-'));
const TOK = 'h'.repeat(48);
const TOKF = path.join(DIR, 's_test.token');
fs.writeFileSync(TOKF, TOK, { mode: 0o600 });
const seen = [];
const srv = http.createServer((req, res) => {
  let body = '';
  req.on('data', (c) => { body += c; });
  req.on('end', () => {
    seen.push({ url: req.url, tok: req.headers['x-hive-token'], auth: req.headers.authorization, body: JSON.parse(body) });
    res.setHeader('Content-Type', 'application/json');
    if (req.headers['x-hive-token'] !== TOK) { res.statusCode = 401; return res.end(JSON.stringify({ error: 'unauthorized' })); }
    const b = JSON.parse(body);
    res.end(JSON.stringify({ text: `ran ${b.tool} for ${b.sessionId}: ${JSON.stringify(b.arguments)}`, isError: b.tool === 'bot_cancel' }));
  });
});
const run = (args, msgs) => new Promise((resolve) => {
  const p = spawn(process.execPath, [SCRIPT, ...args], { env: { PATH: process.env.PATH } });
  let out = '';
  p.stdout.on('data', (d) => { out += d; if (out.trim().split('\n').length >= msgs.length) p.kill(); });
  p.on('close', () => resolve(Object.fromEntries(out.trim().split('\n').map((l) => JSON.parse(l)).map((m) => [m.id, m]))));
  for (const m of msgs) p.stdin.write(JSON.stringify(m) + '\n');
});
srv.listen(0, '127.0.0.1', async () => {
  const port = String(srv.address().port);
  try {
    const r = await run(['s_test', TOKF, port], [
      { jsonrpc: '2.0', id: 1, method: 'initialize', params: { protocolVersion: '2025-06-18' } },
      { jsonrpc: '2.0', id: 2, method: 'tools/list' },
      { jsonrpc: '2.0', id: 3, method: 'tools/call', params: { name: 'bot_list', arguments: {} } },
      { jsonrpc: '2.0', id: 4, method: 'tools/call', params: { name: 'bot_create', arguments: { name: '测试员', engine: 'claude' } } },
      { jsonrpc: '2.0', id: 5, method: 'tools/call', params: { name: 'bot_cancel', arguments: { bot: 'x' } } },
      { jsonrpc: '2.0', id: 6, method: 'tools/call', params: { name: 'shell', arguments: { command: 'id' } } },
    ]);
    assert.strictEqual(r[1].result.serverInfo.name, 'bothive-hive'); assert.strictEqual(r[1].result.protocolVersion, '2025-06-18'); ok('MCP initialize');
    assert.deepStrictEqual(r[2].result.tools.map((t) => t.name), ['bot_list', 'bot_create', 'bot_send', 'bot_status', 'bot_cancel']); ok('tools/list has the five hive tools');
    assert.ok(r[3].result.content[0].text.startsWith('ran bot_list for s_test')); assert.strictEqual(r[3].result.isError, false);
    const c = seen.find((x) => x.body.tool === 'bot_create');
    assert.strictEqual(c.url, '/v1/hive/call'); assert.strictEqual(c.tok, TOK); assert.strictEqual(c.auth, undefined); assert.deepStrictEqual(c.body.arguments, { name: '测试员', engine: 'claude' });
    ok('calls POST /v1/hive/call with the session token header only');
    assert.strictEqual(r[5].result.isError, true); ok('isError is passed through');
    assert.strictEqual(r[6].result.isError, true); assert.ok(seen.every((x) => x.body.tool !== 'shell')); ok('unknown tools never reach the bridge');
    fs.writeFileSync(TOKF, 'wrong'.repeat(10));
    const w = await run(['s_test', TOKF, port], [{ jsonrpc: '2.0', id: 7, method: 'tools/call', params: { name: 'bot_list', arguments: {} } }]);
    assert.strictEqual(w[7].result.isError, true); assert.ok(w[7].result.content[0].text.includes('连接已经失效') || w[7].result.content[0].text.includes('401')); assert.ok(!w[7].result.content[0].text.includes('wrong')); ok('a rejected token is reported without echoing it');
    const n = await run(['s_test', path.join(DIR, 'missing'), port], [{ jsonrpc: '2.0', id: 8, method: 'tools/call', params: { name: 'bot_list', arguments: {} } }]);
    assert.strictEqual(n[8].result.isError, true); ok('missing token file → clear error, no call');
    console.log(`\n${passed} checks passed`);
  } catch (e) {
    console.error('FAIL', e.stack || e);
    process.exitCode = 1;
  } finally {
    srv.close();
    fs.rmSync(DIR, { recursive: true, force: true });
  }
});
