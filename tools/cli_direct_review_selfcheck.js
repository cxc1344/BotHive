#!/usr/bin/env node
// Review regressions: CRLF SSE, 401 dispose, MCP abort/rollback, tool-call dedupe, 8-round limit.
'use strict';
const assert = require('node:assert/strict');
const fs = require('node:fs');
const http = require('node:http');
const os = require('node:os');
const path = require('node:path');
const { spawn } = require('node:child_process');
const { pathToFileURL } = require('node:url');
const { setTimeout: delay } = require('node:timers/promises');

const ASSETS = path.join(__dirname, '../app/src/main/assets/cli');
const NODE = process.execPath;

function sseCrlf(events) {
  return events.map((ev) => `event: ${ev.type}\r\ndata: ${JSON.stringify(ev)}\r\n\r\n`).join('');
}

async function collect(iter) {
  const out = [];
  for await (const frame of iter) out.push(frame);
  return out;
}

async function unitChecks() {
  const api = await import(pathToFileURL(path.join(ASSETS, 'bothive-direct-responses.mjs')).href);
  process.env.BOTHIVE_DIRECT_BASE_URL = 'http://[::1]:9/v1';
  assert.equal(api.directBaseUrl(), 'http://[::1]:9/v1');
  process.env.BOTHIVE_DIRECT_BASE_URL = 'http://127.0.0.1:9/v1';
  const { workerCaEnv } = require(path.join(ASSETS, 'bothive-http.js'));
  const prevCa = process.env.SSL_CERT_FILE;
  process.env.SSL_CERT_FILE = '/etc/ssl/cert.pem';
  process.env.NODE_EXTRA_CA_CERTS = 'relative.pem';
  assert.deepEqual(workerCaEnv(), { SSL_CERT_FILE: '/etc/ssl/cert.pem' });
  if (prevCa === undefined) delete process.env.SSL_CERT_FILE; else process.env.SSL_CERT_FILE = prevCa;
  delete process.env.NODE_EXTRA_CA_CERTS;
  delete process.env.BOTHIVE_DIRECT_BASE_URL;
  const { loopbackHost } = (() => ({ loopbackHost: (hostname) => ['127.0.0.1', 'localhost', '::1', '[::1]'].includes(String(hostname || '')) || String(hostname || '').replace(/^\[|\]$/g, '') === '::1' }))();
  assert.equal(loopbackHost('[::1]'), true);
  assert.equal(loopbackHost('::1'), true);
  const payload = sseCrlf([
    { type: 'response.output_text.delta', delta: '甲' },
    { type: 'response.completed', response: { status: 'completed', output: [] } },
  ]);
  const bytes = Buffer.from(payload);
  const splitAt = bytes.indexOf('\r\n\r\n') + 1; // split after the first CR of the separator
  async function* chunks() {
    yield bytes.subarray(0, splitAt);
    yield bytes.subarray(splitAt);
  }
  const frames = await collect(api.iterateSse(chunks()));
  assert.equal(frames[0].event.delta, '甲');
  assert.equal(frames[1].type, 'response.completed');

  let disposed = 0;
  let posts = 0;
  const client = api.createDirectClient({
    baseUrl: 'http://127.0.0.1/v1',
    getAccessToken: async () => 'expired-token',
    refreshAccessToken: async () => 'fresh-token',
    transport: async (_url, init) => {
      posts++;
      if (init.headers.Authorization === 'Bearer expired-token') {
        return {
          status: 401, ok: false, headers: new Headers(), body: null,
          dispose() { disposed++; },
          async json() { return { error: { code: 'invalid_token' } }; },
        };
      }
      return {
        status: 200, ok: true, headers: new Headers({ 'content-type': 'text/event-stream' }),
        body: null, dispose() {}, async json() { return {}; },
      };
    },
  });
  const response = await client.createResponse({ model: 'gpt-direct', input: [], store: false, stream: true });
  assert.equal(posts, 2);
  assert.equal(disposed, 1, '401 response must be disposed before the refresh retry');
  assert.equal(response.status, 200);

  let failedDispose = 0;
  const failing = api.createDirectClient({
    baseUrl: 'http://127.0.0.1/v1',
    getAccessToken: async () => 'expired-token',
    refreshAccessToken: async () => { throw new Error('refresh failed'); },
    transport: async () => ({
      status: 401, ok: false, headers: new Headers(), body: null,
      dispose() { failedDispose++; },
      async json() { return { error: { code: 'invalid_token' } }; },
    }),
  });
  await assert.rejects(() => failing.createResponse({ model: 'gpt-direct', input: [], store: false, stream: true }), /refresh failed/);
  assert.equal(failedDispose, 1, '401 response must be disposed when refresh throws');
}

async function mcpChecks() {
  const HOME = fs.mkdtempSync(path.join(os.tmpdir(), 'bothive-mcp-review-'));
  process.env.HOME = HOME;
  const { StdioMcp, elfHint, startMcpServers, loopbackHost } = require(path.join(ASSETS, 'cli-bridge.js'));
  assert.equal(loopbackHost('[::1]'), true);
  const hint = elfHint(process.execPath);
  assert.equal(hint.elf, true);
  assert.ok(hint.libc);
  const noisy = path.join(HOME, 'noisy-mcp.js');
  fs.writeFileSync(noisy, `
    process.stderr.write('x'.repeat(200000));
    let buf='';
    process.stdin.on('data', d => {
      buf += d;
      let i;
      while ((i = buf.indexOf('\\n')) >= 0) {
        const line = buf.slice(0, i); buf = buf.slice(i+1);
        if (!line.trim()) continue;
        const m = JSON.parse(line);
        if (m.method === 'initialize') process.stdout.write(JSON.stringify({jsonrpc:'2.0',id:m.id,result:{}})+'\\n');
        else if (m.method === 'tools/list') process.stdout.write(JSON.stringify({jsonrpc:'2.0',id:m.id,result:{tools:[{name:'ping'}]}})+'\\n');
        else if (m.method === 'tools/call') setTimeout(() => process.stdout.write(JSON.stringify({jsonrpc:'2.0',id:m.id,result:{content:[{type:'text',text:'late'}]}})+'\\n'), 400);
      }
    });
  `);
  const mcp = new StdioMcp({ name: 'noisy', command: NODE, args: [noisy] }, { PATH: process.env.PATH });
  await mcp.start();
  assert.equal(mcp.tools[0].name, 'ping');
  const ac = new AbortController();
  const pending = mcp.request('tools/call', { name: 'ping', arguments: {} }, 5000, ac.signal);
  await delay(30);
  ac.abort();
  await assert.rejects(pending, /已取消/);
  assert.equal(mcp.pending.size, 0);
  mcp.stop();

  const dying = new StdioMcp({ name: 'missing', command: path.join(HOME, 'no-such-mcp'), args: [] }, { PATH: process.env.PATH });
  await assert.rejects(() => dying.start());

  const first = new StdioMcp({ name: 'first', command: NODE, args: [noisy] }, { PATH: process.env.PATH });
  await first.start();
  const second = new StdioMcp({ name: 'second', command: path.join(HOME, 'no-such-mcp'), args: [] }, { PATH: process.env.PATH });
  try {
    await second.start();
    assert.fail('second MCP should fail');
  } catch (_) {
    first.stop();
    second.stop();
  }
  assert.equal(first.proc, null);

  const crash = path.join(HOME, 'crash-mcp.js');
  fs.writeFileSync(crash, `process.stdin.on('data',()=>{}); setTimeout(()=>process.exit(0), 30);`);
  const dyingStdin = new StdioMcp({ name: 'crash', command: NODE, args: [crash] }, { PATH: process.env.PATH });
  await dyingStdin.start().catch(() => {});
  await delay(80);
  dyingStdin.notify('notifications/initialized', {});
  dyingStdin.stop();

  await assert.rejects(() => startMcpServers([
    { name: 'first', command: NODE, args: [noisy] },
    { name: 'second', command: path.join(HOME, 'no-such-mcp'), args: [] },
  ], { PATH: process.env.PATH }));
  fs.rmSync(HOME, { recursive: true, force: true });
}

async function bridgeChecks() {
  const HOME = fs.mkdtempSync(path.join(os.tmpdir(), 'bothive-direct-review-'));
  const bin = path.join(HOME, '.local', 'bin');
  fs.mkdirSync(bin, { recursive: true });
  fs.writeFileSync(path.join(bin, 'codex'), '#!' + NODE + '\nconsole.log("codex 0.178.0")\n', { mode: 0o755 });
  fs.mkdirSync(path.join(HOME, '.bothive-cli'), { recursive: true });
  fs.writeFileSync(path.join(HOME, '.bothive-cli', 'chatgpt-private.json'), JSON.stringify({
    method: 'siwc',
    grant: {
      accessToken: 'mock-plan-token', refreshToken: 'mock-refresh', expiresAt: Date.now() + 3600000,
      scopes: ['resource.invoke', 'chatgpt.tokens.use.direct'],
    },
  }), { mode: 0o600 });
  const callLog = path.join(HOME, 'tool-calls.log');
  fs.writeFileSync(path.join(HOME, '.bothive-cli', 'bothive-hive-mcp.js'), `#!/usr/bin/env node
const fs = require('fs');
let buf = '';
process.stdin.on('data', (d) => {
  buf += d;
  let i;
  while ((i = buf.indexOf('\\n')) >= 0) {
    const line = buf.slice(0, i); buf = buf.slice(i + 1);
    if (!line.trim()) continue;
    const m = JSON.parse(line);
    const reply = (result) => process.stdout.write(JSON.stringify({ jsonrpc: '2.0', id: m.id, result }) + '\\n');
    if (m.method === 'initialize') reply({ protocolVersion: '2025-06-18', capabilities: { tools: {} }, serverInfo: { name: 'bothive-hive', version: 'test' } });
    else if (m.method === 'tools/list') reply({ tools: [{ name: 'bix_create_profile', description: 'draft', inputSchema: { type: 'object', properties: {} } }] });
    else if (m.method === 'tools/call') {
      fs.appendFileSync(${JSON.stringify(callLog)}, (m.params && m.params.name || '') + '\\n');
      reply({ content: [{ type: 'text', text: 'draft recorded' }] });
    } else if (m.id != null) reply({});
  }
});
`);

  let mode = 'dedupe';
  let posts = 0;
  let lastPayload = null;
  const mock = http.createServer((req, res) => {
    if (req.url === '/v1/models') {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ models: [{ slug: 'gpt-direct', display_name: 'GPT Direct', visibility: 'list', default_reasoning_level: 'medium', supported_reasoning_levels: [{ effort: 'medium' }] }] }));
      return;
    }
    if (req.url === '/v1/responses' && req.method === 'POST') {
      posts++;
      let body = '';
      req.on('data', (chunk) => { body += chunk; });
      req.on('end', () => {
        lastPayload = JSON.parse(body);
        const call = { type: 'function_call', call_id: 'call-profile', name: 'bix_create_profile', arguments: '{"name":"青岫","instructions":"整理摘要"}' };
        res.writeHead(200, { 'Content-Type': 'text/event-stream' });
        if (mode === 'dedupe' && posts === 1) {
          res.write(`event: response.output_item.done\ndata: ${JSON.stringify({ type: 'response.output_item.done', item: call })}\n\n`);
          res.write(`event: response.completed\ndata: ${JSON.stringify({ type: 'response.completed', response: { status: 'completed', output: [call] } })}\n\n`);
        } else if (mode === 'limit') {
          res.write(`event: response.output_item.done\ndata: ${JSON.stringify({ type: 'response.output_item.done', item: { ...call, call_id: 'call-' + posts } })}\n\n`);
          res.write(`event: response.completed\ndata: ${JSON.stringify({ type: 'response.completed', response: { status: 'completed', output: [] } })}\n\n`);
        } else {
          res.write('event: response.output_text.delta\ndata: {"type":"response.output_text.delta","delta":"done"}\n\n');
          res.write('event: response.completed\ndata: {"type":"response.completed","response":{"status":"completed","output":[]}}\n\n');
        }
        res.end();
      });
      return;
    }
    res.writeHead(404); res.end();
  });
  await new Promise((r) => mock.listen(0, '127.0.0.1', r));
  const child = spawn(NODE, [path.join(ASSETS, 'cli-bridge.js')], {
    env: {
      HOME, PATH: bin + ':' + process.env.PATH, BRIDGE_TOKEN: 'direct-review-token-xx', BRIDGE_PORT: '0',
      BOTHIVE_DIRECT_BASE_URL: 'http://127.0.0.1:' + mock.address().port + '/v1',
    },
    stdio: ['ignore', 'pipe', 'inherit'],
  });
  const port = await new Promise((resolve, reject) => {
    let buf = '';
    const t = setTimeout(() => reject(new Error('bridge timeout')), 6000);
    child.stdout.on('data', (b) => { buf += b; const m = /BRIDGE_READY (\d+)/.exec(buf); if (m) { clearTimeout(t); resolve(+m[1]); } });
    child.once('exit', (code) => { clearTimeout(t); reject(new Error('exit ' + code)); });
  });
  const api = async (p, body) => {
    const r = await fetch('http://127.0.0.1:' + port + p, {
      method: body ? 'POST' : 'GET',
      headers: { Authorization: 'Bearer direct-review-token-xx', 'Content-Type': 'application/json' },
      body: body && JSON.stringify(body),
      signal: AbortSignal.timeout(20000),
    });
    const j = await r.json();
    assert.equal(r.status, 200, p + ' ' + JSON.stringify(j));
    return j;
  };
  await api('/v1/net', { global: { url: '' } });
  const cwd = path.join(HOME, 'work');
  fs.mkdirSync(cwd);
  const session = await api('/v1/sessions', { sessionId: 's_123456781234', botId: 'review', engine: 'codex', cwd, bixRoot: true });
  const epoch = (await api('/v1/sessions/' + session.id + '/events?after=0')).bridgeInstance;
  const createText = '现在创建一个子 Bot';

  posts = 0;
  mode = 'dedupe';
  await api('/v1/sessions/' + session.id + '/send', { botId: 'review', engine: 'codex', bridgeInstance: epoch,
    clientMsgId: 'u_11111111-1111-4111-8111-111111111111', text: createText, profileIntent: true, roster: [] });
  let turn;
  for (let i = 0; i < 80; i++) {
    turn = await api('/v1/sessions/' + session.id + '/turn?clientMsgId=u_11111111-1111-4111-8111-111111111111');
    if (turn.done) break;
    await delay(50);
  }
  assert.equal(turn.turn.status, 'completed', JSON.stringify(turn));
  const events = await api('/v1/sessions/' + session.id + '/events?after=0');
  const calls = fs.existsSync(callLog) ? fs.readFileSync(callLog, 'utf8').trim().split('\n').filter(Boolean) : [];
  assert.equal(calls.length, 1, JSON.stringify({ calls, events: events.events }));
  assert.equal(posts, 2);

  posts = 0;
  mode = 'limit';
  await api('/v1/sessions/' + session.id + '/send', { botId: 'review', engine: 'codex', bridgeInstance: epoch,
    clientMsgId: 'u_22222222-2222-4222-8222-222222222222', text: createText, profileIntent: true, roster: [] });
  for (let i = 0; i < 120; i++) {
    turn = await api('/v1/sessions/' + session.id + '/turn?clientMsgId=u_22222222-2222-4222-8222-222222222222');
    if (turn.done) break;
    await delay(50);
  }
  assert.equal(turn.turn.status, 'failed', JSON.stringify(turn));
  assert.match(String(turn.turn.error || ''), /工具调用轮次上限/);
  assert.equal(posts, 8);
  const afterLimit = fs.readFileSync(callLog, 'utf8').trim().split('\n').filter(Boolean);
  assert.equal(afterLimit.length, 8, 'limit turn executes 7 tool calls after the first turn already executed 1');

  mode = 'chat';
  const developer = () => JSON.stringify(lastPayload && lastPayload.input || []);
  await api('/v1/sessions/' + session.id + '/send', { botId: 'review', engine: 'codex', bridgeInstance: epoch,
    clientMsgId: 'u_33333333-3333-4333-8333-333333333333', text: '直连先看名单', roster: [{ id: 'bix_envcheck01', name: '环境检查助手', role: '检查本机环境' }] });
  for (let i = 0; i < 80; i++) {
    turn = await api('/v1/sessions/' + session.id + '/turn?clientMsgId=u_33333333-3333-4333-8333-333333333333');
    if (turn.done) break;
    await delay(50);
  }
  assert.match(developer(), /环境检查助手/);
  await api('/v1/sessions/' + session.id + '/send', { botId: 'review', engine: 'codex', bridgeInstance: epoch,
    clientMsgId: 'u_44444444-4444-4444-8444-444444444444', text: '直连改名了吗', roster: [{ id: 'bix_envcheck01', name: '环境巡检', role: '检查本机环境' }] });
  for (let i = 0; i < 80; i++) {
    turn = await api('/v1/sessions/' + session.id + '/turn?clientMsgId=u_44444444-4444-4444-8444-444444444444');
    if (turn.done) break;
    await delay(50);
  }
  assert.match(developer(), /环境巡检/);
  assert.doesNotMatch(developer(), /环境检查助手/);
  await api('/v1/sessions/' + session.id + '/send', { botId: 'review', engine: 'codex', bridgeInstance: epoch,
    clientMsgId: 'u_55555555-5555-4555-8555-555555555555', text: '直连删掉了吗', roster: [] });
  for (let i = 0; i < 80; i++) {
    turn = await api('/v1/sessions/' + session.id + '/turn?clientMsgId=u_55555555-5555-4555-8555-555555555555');
    if (turn.done) break;
    await delay(50);
  }
  assert.match(developer(), /这一轮名单是空的/);
  assert.doesNotMatch(developer(), /环境巡检/);
  child.kill();
  mock.close();
  fs.rmSync(HOME, { recursive: true, force: true });
}

async function main() {
  assert.equal(process.versions.node.split('.')[0], '24');
  await unitChecks();
  await mcpChecks();
  await bridgeChecks();
  console.log('direct review regressions OK');
}
main().catch((e) => { console.error(e); process.exit(1); });
