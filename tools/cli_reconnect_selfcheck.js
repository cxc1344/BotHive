#!/usr/bin/env node
// Exercise the Android chat's actual HTTP endpoints using only temporary loopback fixtures.
'use strict';
const assert = require('node:assert/strict');
const { spawn } = require('node:child_process');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const http = require('node:http');
const { once } = require('node:events');
const { setTimeout: delay } = require('node:timers/promises');

const BRIDGE = path.join(__dirname, '../app/src/main/assets/cli/cli-bridge.js');
const TOKEN = 'fixture-local-bridge-token-only';
const HOME = fs.mkdtempSync(path.join(os.tmpdir(), 'bh-reconnect-'));
const SID = 's_012345abcdef';
const SIBLING = 's_abcdef012345';

async function start() {
  const proc = spawn(process.execPath, [BRIDGE], {
    env: { HOME, PATH: process.env.PATH, BRIDGE_PORT: '0', BRIDGE_TOKEN: TOKEN, BOTHIVE_NET_PENDING: '1' },
    stdio: ['ignore', 'pipe', 'pipe'],
  });
  const port = await new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error('bridge start timed out')), 8000);
    let tail = '';
    proc.stdout.on('data', b => {
      tail += b;
      const m = /BRIDGE_READY (\d+)/.exec(tail);
      if (m) { clearTimeout(timer); resolve(+m[1]); }
    });
    proc.once('exit', code => { clearTimeout(timer); reject(new Error('bridge exited ' + code)); });
  });
  const root = 'http://127.0.0.1:' + port;
  async function api(p, body, expect = 200, signal = AbortSignal.timeout(5000)) {
    const r = await fetch(root + p, { method: body ? 'POST' : 'GET',
      headers: { Authorization: 'Bearer ' + TOKEN, 'Content-Type': 'application/json' },
      body: body && JSON.stringify(body), signal });
    assert.equal(r.status, expect, p);
    return r.json();
  }
  await api('/v1/net', { global: { url: '' } });
  return { root, api, proc, async close() { const done = once(proc, 'exit'); proc.kill(); await done; } };
}

function installFixture() {
  const work = path.join(HOME, 'wk');
  const bin = path.join(HOME, '.local', 'bin');
  const profile = path.join(HOME, '.bothive', 'engines', 'codex', '.codex');
  fs.mkdirSync(work, { recursive: true });
  fs.mkdirSync(bin, { recursive: true });
  fs.mkdirSync(profile, { recursive: true });
  const account = path.join(profile, 'auth.json');
  fs.writeFileSync(account, '{"fixture":"leave untouched"}');
  const fake = [
    'const fs=require("fs"),rl=require("readline");',
    'const emit=x=>process.stdout.write(JSON.stringify(x)+"\\n");',
    'rl.createInterface({input:process.stdin}).on("line", l=>{',
    '  const m=JSON.parse(l);if(!m.id) return;',
    '  const answer=result=>emit({jsonrpc:"2.0",id:m.id,result});',
    '  if(m.method==="initialize") answer({protocolVersion:1,agentCapabilities:{loadSession:false}});',
    '  else if(m.method==="session/new") answer({sessionId:"fixture"});',
    '  else if(m.method==="session/prompt") {',
    '    fs.appendFileSync("handled.txt", m.params.prompt[0].text+"\\n");',
    '    setTimeout(()=>{ emit({jsonrpc:"2.0",method:"session/update",params:{sessionId:"fixture",update:{sessionUpdate:"agent_message_chunk",content:{type:"text",text:"fixture done"}}}});answer({stopReason:"end_turn"});},200);',
    '  } else answer({});',
    '});',
  ].join('\n');
  const exe = path.join(bin, 'fake');
  fs.writeFileSync(exe, '#!' + process.execPath + '\n' + fake, { mode: 0o755 });
  return { account, work, exe };
}

async function main() {
  const { account, work, exe } = installFixture();
  let bridge = await start();
  const ev = (suffix = '') => '/v1/sessions/' + SID + '/events' + suffix;
  const snd = '/v1/sessions/' + SID + '/send';
  const msg = { text: 'fixture exactly once', clientMsgId: 'fixed-ack-test', bridgeInstance: '' };
  try {
    await bridge.api('/v1/custom-agents', { id: 'local', label: 'Local fake', command: exe });
    const owner = { engine: 'acp:local', cwd: work, botId: 'green', sessionId: SID };
    assert.equal((await bridge.api('/v1/sessions', owner)).id, SID);
    assert.equal((await bridge.api('/v1/sessions', owner)).id, SID, 'repeating a lost create acknowledgment must not fork');
    await bridge.api('/v1/sessions', {...owner, botId: 'other'}, 409);
    await bridge.api('/v1/sessions', {...owner, engine: 'codex'}, 409);
    assert.equal((await bridge.api('/v1/sessions')).sessions.length, 1);
    await bridge.api('/v1/sessions', {...owner, botId: 'other', sessionId: SIBLING, cwd: path.join(HOME, 'other')});
    const original = await bridge.api(ev('?after=0'));
    assert.equal(original.meta.botId, 'green');
    const cancel = new AbortController();
    const blocked = bridge.api(ev('?after=0&wait=25&mv=' + original.metaVersion), null, 200, cancel.signal);
    await delay(65);
    cancel.abort();
    await assert.rejects(blocked, { name: 'AbortError' });
    assert.equal((await bridge.api(ev('?after=0'))).bridgeInstance, original.bridgeInstance);
    console.log('ok navigation cancels only the poll, same owner survives, repeated create is not a new session');

    // Drop only the HTTP response after the real bridge has received the body. No provider call is mocked here.
    const dropped = http.createServer(async (req, res) => {
      try {
        const chunks = [];
        for await (const c of req) chunks.push(c);
        const accepted = await bridge.api(snd, JSON.parse(Buffer.concat(chunks)));
        assert(accepted.accepted);
        res.destroy();
      } catch (e) { res.writeHead(500); res.end(String(e)); }
    });
    dropped.listen(0, '127.0.0.1'); await once(dropped, 'listening');
    msg.bridgeInstance = original.bridgeInstance;
    try {
      await assert.rejects(fetch('http://127.0.0.1:' + dropped.address().port, {
        method: 'POST', body: JSON.stringify(msg), signal: AbortSignal.timeout(4000),
      }), { name: 'TypeError' });
    } finally { await new Promise(resolve => dropped.close(resolve)); }
    assert((await bridge.api(snd, msg)).duplicate);
    const receipt = () => bridge.api('/v1/sessions/' + SID + '/turn?clientMsgId=' + msg.clientMsgId);
    assert((await receipt()).received);
    for (let i = 0; i < 50 && !(await receipt()).done; i++) await delay(70);
    assert((await receipt()).done, 'fixture needs to complete before testing history from disk');
    assert.equal(fs.readFileSync(path.join(work, 'handled.txt'), 'utf8'), msg.text + '\n');
    const replayed = await bridge.api(ev('?after=0'));
    assert.equal(replayed.events.filter(e => e.type === 'user' && e.clientMsgId === msg.clientMsgId).length, 1);
    assert(at(await bridge.api('/v1/sessions/' + SIBLING + '/events?after=0'), []).length === 0);
    console.log('ok lost HTTP reply then retry has one provider turn; another bot has no copy');

    await bridge.close();
    bridge = await start();
    const restart = await bridge.api(ev('?after=' + (replayed.next + 10)));
    assert(restart.resync);
    assert.notEqual(restart.bridgeInstance, original.bridgeInstance);
    assert.equal(restart.meta.id, SID);
    await bridge.api(snd, { ...msg, clientMsgId: 'stale-epoch', text: 'must not run' }, 409);
    assert((await receipt()).received);
    const after = await bridge.api(ev('?after=0'));
    assert.equal(after.events.filter(e => e.type === 'user').length, 1);
    assert.equal(after.events.some(e => e.type === 'message' && e.text === 'fixture done'), true);
    assert.equal(fs.readFileSync(account, 'utf8'), '{"fixture":"leave untouched"}');
    console.log('ok bridge replacement replays owned history, rejects stale epoch sends, preserves login storage');
  } finally {
    await bridge.close();
    fs.rmSync(HOME, { recursive: true, force: true });
  }
}
const at = (r, dflt) => r.events || dflt;
main().catch(e => { console.error(e.stack); process.exitCode = 1; });
