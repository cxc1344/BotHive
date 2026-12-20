#!/usr/bin/env node
// Exercises per-session Codex SQLite isolation and legacy thread recovery with a local fake app-server.
// No provider network, account, or user data is used.
'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { spawn } = require('node:child_process');
const { once } = require('node:events');
const { setTimeout: delay } = require('node:timers/promises');

const HOME = fs.mkdtempSync(path.join(os.tmpdir(), 'bothive-codex-state-'));
const BRIDGE = path.join(__dirname, '../app/src/main/assets/cli/cli-bridge.js');
const TOKEN = 'fixture-only-codex-state-token';
const TRACE = path.join(HOME, 'wire.jsonl');
const BIN = path.join(HOME, '.local', 'bin');
fs.mkdirSync(BIN, { recursive: true });

const fakeCodex = `
const fs = require('node:fs');
const path = require('node:path');
const readline = require('node:readline');
const traceFile = ${JSON.stringify(TRACE)};
const emit = value => process.stdout.write(JSON.stringify(value) + '\\n');
const log = value => fs.appendFileSync(traceFile, JSON.stringify({
  pid: process.pid, home: process.env.HOME || '', sqliteHome: process.env.CODEX_SQLITE_HOME || '',
  args: process.argv.slice(2), ...value
}) + '\\n');
const answer = (id, result) => emit({ id, result });
const fail = (id, message) => emit({ id, error: { code: -32001, message } });
let thread = '';
let turnNo = 0;
log({ type: 'spawn' });
process.on('SIGTERM', () => process.exit(0));
readline.createInterface({ input: process.stdin }).on('line', line => {
  const request = JSON.parse(line);
  if (request.id == null) return;
  const method = request.method;
  if (method === 'initialize') return answer(request.id, {});
  if (method === 'thread/start') {
    thread = 'thread-' + path.basename(process.env.CODEX_SQLITE_HOME || 'shared');
    log({ type: 'thread-start', thread });
    return answer(request.id, { thread: { id: thread }, model: 'fixture-model' });
  }
  if (method === 'thread/resume') {
    log({ type: 'thread-resume', requested: request.params.threadId });
    if (request.params.threadId === 'legacy-thread' && process.env.CODEX_SQLITE_HOME)
      return fail(request.id, 'thread not found in isolated sqlite state');
    thread = request.params.threadId;
    return answer(request.id, { thread: { id: thread }, model: 'fixture-model' });
  }
  if (method === 'account/read') return answer(request.id, { account: { type: 'chatgpt' } });
  if (method === 'skills/list') return answer(request.id, { data: [] });
  if (method === 'turn/start') {
    const id = 'turn-' + (++turnNo);
    const text = request.params.input?.[0]?.text || '';
    log({ type: 'turn', text, thread, model: request.params.model || '', effort: request.params.effort || '' });
    answer(request.id, { turn: { id } });
    setImmediate(() => {
      if (text === 'network-reconnect-fixture') {
        emit({ method: 'error', params: { threadId: thread,
          error: { message: 'Reconnecting... waiting for network' }, willRetry: false } });
        emit({ method: 'turn/completed', params: { threadId: thread, turn: { id, status: 'failed' } } });
        return;
      }
      emit({ method: 'item/completed', params: { threadId: thread, turnId: id,
        item: { id: 'answer-' + id, type: 'agentMessage', text: 'reply:' + text } } });
      emit({ method: 'turn/completed', params: { threadId: thread, turn: { id, status: 'completed' } } });
    });
    return;
  }
  answer(request.id, {});
});
`;
fs.writeFileSync(path.join(BIN, 'codex'), '#!' + process.execPath + '\n' + fakeCodex, { mode: 0o755 });

async function startBridge() {
  const child = spawn(process.execPath, [BRIDGE], {
    env: { HOME, PATH: process.env.PATH, BRIDGE_PORT: '0', BRIDGE_TOKEN: TOKEN, BOTHIVE_NET_PENDING: '1' },
    stdio: ['ignore', 'pipe', 'inherit'],
  });
  const port = await new Promise((resolve, reject) => {
    const timeout = setTimeout(() => reject(new Error('bridge start timed out')), 8000);
    let output = '';
    child.stdout.on('data', chunk => {
      output += chunk;
      const match = /BRIDGE_READY (\d+)/.exec(output);
      if (match) { clearTimeout(timeout); resolve(Number(match[1])); }
    });
    child.once('exit', code => { clearTimeout(timeout); reject(new Error('bridge exited ' + code)); });
  });
  const root = 'http://127.0.0.1:' + port;
  const api = async (route, body, expected = 200) => {
    const response = await fetch(root + route, {
      method: body ? 'POST' : 'GET',
      headers: { Authorization: 'Bearer ' + TOKEN, 'Content-Type': 'application/json' },
      body: body ? JSON.stringify(body) : undefined,
      signal: AbortSignal.timeout(7000),
    });
    const data = await response.json();
    assert.equal(response.status, expected, route + ' ' + JSON.stringify(data));
    return data;
  };
  await api('/v1/net', { global: { url: '' } });
  return {
    child, api,
    async close() {
      if (child.exitCode !== null) return;
      const exited = once(child, 'exit');
      child.kill();
      await Promise.race([exited, delay(3000)]);
    },
  };
}

const readTrace = () => fs.readFileSync(TRACE, 'utf8').trim().split('\n').filter(Boolean).map(JSON.parse);
const sessionRoute = id => '/v1/sessions/' + id;
async function create(api, id, extra = {}) {
  const result = await api('/v1/sessions', {
    sessionId: id, botId: 'bot-' + id.slice(-4), engine: 'codex',
    cwd: path.join(HOME, 'workspace', id), title: id, ...extra,
  });
  assert.equal(result.id, id);
  return result;
}
async function send(api, sid, clientMsgId, text) {
  const response = await api(sessionRoute(sid) + '/send', { clientMsgId, text });
  assert(response.accepted || response.queued, JSON.stringify(response));
  for (let i = 0; i < 120; i++) {
    const result = await api(sessionRoute(sid) + '/turn?clientMsgId=' + clientMsgId);
    if (result.done) return result.turn;
    await delay(40);
  }
  throw new Error('turn timed out: ' + clientMsgId);
}

async function main() {
  let bridge;
  try {
    const a = 's_012345abcdef';
    const b = 's_abcdef012345';
    const legacy = 's_111111111111';
    bridge = await startBridge();
    await create(bridge.api, a);
    await create(bridge.api, b);

    const first = await send(bridge.api, a, 'a-1', 'first message');
    assert.equal(first.status, 'completed');
    const follow = await send(bridge.api, a, 'a-2', 'follow-up question');
    assert.equal(follow.status, 'completed');
    const sibling = await send(bridge.api, b, 'b-1', 'other agent');
    assert.equal(sibling.status, 'completed');

    let entries = readTrace();
    const starts = entries.filter(row => row.type === 'thread-start');
    assert.equal(starts.length, 2);
    const sqliteA = path.join(HOME, '.bothive', 'engines', 'codex', 'sqlite', a);
    const sqliteB = path.join(HOME, '.bothive', 'engines', 'codex', 'sqlite', b);
    assert.notEqual(sqliteA, sqliteB);
    assert.equal(starts.find(row => row.thread === 'thread-' + a).sqliteHome, sqliteA);
    assert.equal(starts.find(row => row.thread === 'thread-' + b).sqliteHome, sqliteB);
    assert(starts.every(row => row.args.includes('sqlite_home=' + JSON.stringify(row.sqliteHome))));
    assert.equal(fs.statSync(sqliteA).mode & 0o777, 0o700);
    const turnsA = entries.filter(row => row.type === 'turn' && row.sqliteHome === sqliteA);
    assert.deepEqual(turnsA.slice(0, 2).map(row => row.thread), ['thread-' + a, 'thread-' + a]);
    console.log('ok distinct per-session SQLite homes and consecutive messages share one Codex thread');

    await bridge.close();
    bridge = await startBridge();
    const resumed = await send(bridge.api, a, 'a-after-restart', 'continue after bridge restart');
    assert.equal(resumed.status, 'completed');
    entries = readTrace();
    const resumeA = entries.find(row => row.type === 'thread-resume' && row.requested === 'thread-' + a);
    assert(resumeA);
    assert.equal(resumeA.sqliteHome, sqliteA, 'the same persistent session must reuse its SQLite home');
    console.log('ok persisted thread resumes after bridge restart in its original isolated state home');

    await create(bridge.api, legacy, { resumeId: 'legacy-thread' });
    const legacyTurn = await send(bridge.api, legacy, 'legacy-1', 'continue legacy thread');
    assert.equal(legacyTurn.status, 'completed');
    entries = readTrace();
    const legacyAttempts = entries.filter(row => row.type === 'thread-resume' && row.requested === 'legacy-thread');
    assert.equal(legacyAttempts.length, 2, 'resume should try isolated state, then the original shared state');
    assert(legacyAttempts[0].sqliteHome.endsWith(path.join('sqlite', legacy)));
    assert.equal(legacyAttempts[1].sqliteHome, '');
    assert(!legacyAttempts[1].args.some(arg => arg.startsWith('sqlite_home=')));
    console.log('ok legacy thread falls back to the original shared SQLite home when isolated resume misses');

    const broken = await send(bridge.api, a, 'a-reconnect', 'network-reconnect-fixture');
    assert.equal(broken.status, 'failed');
    assert.match(broken.error, /不能区分网络问题与本地状态\/存储 I\/O/);
    const eventLog = await bridge.api(sessionRoute(a) + '/events?after=0&wait=0');
    assert(eventLog.events.some(event => event.type === 'notice' && /不能区分网络问题与本地状态\/存储 I\/O/.test(event.text)));
    console.log('ok reconnect wording explains uncertainty instead of asserting a network root cause');
  } finally {
    if (bridge) await bridge.close();
    fs.rmSync(HOME, { recursive: true, force: true });
  }
}

main().catch(error => { console.error(error.stack || error); process.exitCode = 1; });
