#!/usr/bin/env node
// SIWC direct path: health version, models retry, POST no replay, token refresh, abort, no Codex turn.
'use strict';
const assert = require('node:assert/strict');
const fs = require('node:fs');
const http = require('node:http');
const os = require('node:os');
const path = require('node:path');
const { spawn } = require('node:child_process');
const { pathToFileURL } = require('node:url');
const { setTimeout: delay } = require('node:timers/promises');

const NODE = process.versions.node;
const ASSETS = path.join(__dirname, '../app/src/main/assets/cli');

function sse(res, events) {
  res.writeHead(200, { 'Content-Type': 'text/event-stream' });
  for (const ev of events) res.write(`event: ${ev.type}\ndata: ${JSON.stringify(ev)}\n\n`);
  res.end();
}

async function main() {
  assert.equal(NODE.split('.')[0], '24');
  const api = await import(pathToFileURL(path.join(ASSETS, 'bothive-direct-responses.mjs')).href);
  assert.equal(api.directBaseUrl({}), 'https://api.openai.com/v1');
  assert.throws(() => api.directBaseUrl({ BOTHIVE_DIRECT_BASE_URL: 'https://evil.example/v1' }));

  let posts = 0, models = 0, seenAuth = [];
  const server = http.createServer((req, res) => {
    seenAuth.push(req.headers.authorization || '');
    if (req.url === '/v1/models') {
      models++;
      if (models === 1) { res.writeHead(503); res.end('{"error":{"code":"unavailable"}}'); return; }
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ models: [{ slug: 'gpt-direct', display_name: 'GPT Direct', visibility: 'list',
        default_reasoning_level: 'medium', supported_reasoning_levels: [{ effort: 'medium' }, { effort: 'high' }] }] }));
      return;
    }
    if (req.url === '/v1/responses' && req.method === 'POST') {
      posts++;
      let body = '';
      req.on('data', (c) => { body += c; });
      req.on('end', () => {
        const payload = JSON.parse(body);
        assert.equal(payload.store, false);
        assert.equal(payload.stream, true);
        if (posts === 1) { res.writeHead(500); res.end('{"error":{"code":"server"}}'); return; }
        sse(res, [
          { type: 'response.output_text.delta', delta: '你好' },
          { type: 'response.completed', response: { status: 'completed', output: [] } },
        ]);
      });
      return;
    }
    res.writeHead(404); res.end();
  });
  await new Promise((r) => server.listen(0, '127.0.0.1', r));
  const base = 'http://127.0.0.1:' + server.address().port + '/v1';
  let token = 'expired-token';
  const client = api.createDirectClient({
    baseUrl: api.directBaseUrl({ BOTHIVE_DIRECT_BASE_URL: base }),
    getAccessToken: async () => token,
    refreshAccessToken: async () => { token = 'fresh-token'; return token; },
    transport: async (url, init) => {
      const r = await fetch(url, init);
      return { status: r.status, ok: r.ok, headers: r.headers, body: r.body, dispose() { try { const pending = r.body?.cancel?.(); if (pending && typeof pending.catch === 'function') pending.catch(() => {}); } catch (_) {} }, json: () => r.json() };
    },
  });
  const catalog = await client.listModels();
  assert.equal(models, 2);
  assert.equal(catalog[0].id, 'gpt-direct');
  await assert.rejects(() => client.createResponse({ model: 'gpt-direct', input: [], store: false, stream: true }), /HTTP 500/);
  assert.equal(posts, 1, 'POST /v1/responses must not retry a failed turn');

  posts = 0;
  const authServer = server;
  authServer.removeAllListeners('request');
  authServer.on('request', (req, res) => {
    if (req.url === '/v1/responses') {
      posts++;
      if (req.headers.authorization === 'Bearer expired-token') {
        res.writeHead(401, { 'Content-Type': 'application/json' });
        res.end('{"error":{"code":"invalid_token"}}');
        return;
      }
      sse(res, [
        { type: 'response.output_text.delta', delta: 'ok' },
        { type: 'response.completed', response: { status: 'completed', output: [] } },
      ]);
      return;
    }
    res.writeHead(404); res.end();
  });
  token = 'expired-token';
  const retry = api.createDirectClient({
    baseUrl: base,
    getAccessToken: async () => token,
    refreshAccessToken: async () => { token = 'fresh-token'; return token; },
    transport: async (url, init) => {
      const r = await fetch(url, init);
      return { status: r.status, ok: r.ok, headers: r.headers, body: r.body, dispose() { try { const pending = r.body?.cancel?.(); if (pending && typeof pending.catch === 'function') pending.catch(() => {}); } catch (_) {} }, json: () => r.json() };
    },
  });
  const response = await retry.createResponse({ model: 'gpt-direct', input: [], store: false, stream: true });
  let text = '';
  for await (const frame of api.iterateSse(response.body)) if (frame.event?.delta) text += frame.event.delta;
  assert.equal(text, 'ok');
  assert.equal(posts, 2);

  const ac = new AbortController();
  const hang = http.createServer((req, res) => {
    res.writeHead(200, { 'Content-Type': 'text/event-stream' });
    res.write('event: response.output_text.delta\ndata: {"type":"response.output_text.delta","delta":"x"}\n\n');
  });
  await new Promise((r) => hang.listen(0, '127.0.0.1', r));
  const hanging = api.createDirectClient({
    baseUrl: 'http://127.0.0.1:' + hang.address().port + '/v1',
    getAccessToken: async () => 'fresh-token',
    refreshAccessToken: async () => 'fresh-token',
    transport: async (url, init) => {
      const r = await fetch(url, init);
      return { status: r.status, ok: r.ok, headers: r.headers, body: r.body, dispose() { try { const pending = r.body?.cancel?.(); if (pending && typeof pending.catch === 'function') pending.catch(() => {}); } catch (_) {} }, json: () => r.json() };
    },
  });
  const streamed = await hanging.createResponse({ model: 'gpt-direct', input: [], store: false, stream: true }, ac.signal);
  const reading = (async () => { for await (const frame of api.iterateSse(streamed.body)) { void frame; } })();
  await delay(30);
  ac.abort();
  try { streamed.dispose(); } catch (_) {}
  await assert.rejects(reading);
  hang.close();
  server.close();

  const HOME = fs.mkdtempSync(path.join(os.tmpdir(), 'bothive-direct-health-'));
  fs.cpSync(ASSETS, HOME, { recursive: true });
  const child = spawn(process.execPath, [path.join(HOME, 'cli-bridge.js')], {
    env: { HOME, PATH: process.env.PATH, BRIDGE_TOKEN: 'direct-health-token-xx', BRIDGE_PORT: '0' },
    stdio: ['ignore', 'pipe', 'inherit'],
  });
  const port = await new Promise((resolve, reject) => {
    let buf = '';
    const t = setTimeout(() => reject(new Error('bridge timeout')), 6000);
    child.stdout.on('data', (b) => { buf += b; const m = /BRIDGE_READY (\d+)/.exec(buf); if (m) { clearTimeout(t); resolve(+m[1]); } });
    child.once('exit', (code) => { clearTimeout(t); reject(new Error('exit ' + code)); });
  });
  const health = await fetch('http://127.0.0.1:' + port + '/v1/health', { headers: { Authorization: 'Bearer direct-health-token-xx' } }).then((r) => r.json());
  assert.equal(health.version, '0.9.2-hotfix.17-direct');
  const diag = await fetch('http://127.0.0.1:' + port + '/v1/diag', { headers: { Authorization: 'Bearer direct-health-token-xx' } }).then((r) => r.json());
  assert.equal(typeof diag.method, 'string');
  assert.ok(!JSON.stringify(diag).includes('fresh-token'));
  assert.ok(!JSON.stringify(health).match(/sk-|Bearer /));
  child.kill();
  fs.rmSync(HOME, { recursive: true, force: true });
  console.log('direct login retry, abort, health version OK');
}
main().catch((e) => { console.error(e); process.exit(1); });
