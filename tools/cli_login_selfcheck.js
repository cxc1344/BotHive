#!/usr/bin/env node
'use strict';
// Entirely offline: bundled Node, fake Codex, synthetic profile files and ephemeral loopback ports.
const assert = require('node:assert/strict');
const { spawn, spawnSync } = require('node:child_process');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const net = require('node:net');
const { once } = require('node:events');
const { setTimeout: sleep } = require('node:timers/promises');

const BRIDGE = path.join(__dirname, '../app/src/main/assets/cli/cli-bridge.js');
const HOME = fs.mkdtempSync(path.join(os.tmpdir(), 'bix-login-check-'));
const TOKEN = 'local-fixture-token-00000';
const spent = [];
const report = n => { spent.push(n); console.log('ok  ' + n); };
const bad = 'http://127.0.0.1:8080/subscribe?filter=synthetic-leak-check#frag';
const env = { HOME, PATH: process.env.PATH, BRIDGE_PORT: '0', BRIDGE_TOKEN: TOKEN };
const fixture = path.join(HOME, '.bothive/engines/codex');
const mode = v => { fs.mkdirSync(fixture, { recursive: true }); fs.writeFileSync(path.join(fixture, 'mode'), v); };
const setMode = v => { mode(v); try { fs.unlinkSync(path.join(fixture, 'auth')); } catch (_) {} };
const bins = path.join(HOME, '.local/bin');
fs.mkdirSync(bins, { recursive: true });
const fake = [
'const fs=require("node:fs");const path=require("node:path");const rl=require("node:readline");',
'const root=process.env.HOME; const file=k=>path.join(root,k);',
'const mode=()=>fs.readFileSync(file("mode"),"utf8"); const saved=()=>fs.existsSync(file("auth"));',
'const write=x=>process.stdout.write(JSON.stringify(x)+"\\n");',
'const finish=(id,success,error)=>write({method:"account/login/completed",params:{loginId:id,success,error}});',
'fs.appendFileSync(file("spawn"),JSON.stringify([process.argv.slice(2),process.env.HTTPS_PROXY||"",process.env.NO_PROXY||""])+"\\n");',
'if (process.argv[2]==="--version") { console.log("codex 0.160.0");process.exit(0); }',
'if (process.argv[2]==="login" && process.argv[3]==="status") { if(saved())process.exit(0); console.error("Not logged in");process.exit(1); }',
'if (process.argv[2]==="login" && process.argv[3]==="--device-auth") {',
'  if(mode()==="stall"){setInterval(()=>{},1000);return;}',
'  process.stdout.write("Open https://auth.openai.com/code");',
'  setTimeout(()=>process.stdout.write("x/device\\nEnter code:\\nABCD-EFGH\\n"),20);',
'  if (mode()==="device-ok") setTimeout(()=>{fs.writeFileSync(file("auth"),"new");process.exit(0)},350);',
'  else setTimeout(()=>process.exit(1),350);',
'} else rl.createInterface({input:process.stdin}).on("line",s=>{',
'  const m=JSON.parse(s);const ans=result=>write({id:m.id,result});',
'  if(m.method) fs.appendFileSync(file("rpc"),m.method+"\\n");',
'  if(m.method==="initialize") {if(mode()==="cancel-init") return setTimeout(()=>ans({}),300); ans({});}',
'  if(m.method==="account/read") ans({account:saved()?{type:"chatgpt",email:"local-fixture@example.invalid"}:null});',
'  if(m.method==="account/login/cancel") ans({status:"canceled"});',
'  if(m.method!=="account/login/start") return;',
'  const id="fixture-"+m.id;',
'  if (mode()==="early") { fs.writeFileSync(file("auth"),"new");finish(id,true); }',
'  const prompt=()=>ans({type:"chatgpt",loginId:id,authUrl:"https://auth.openai.com/oauth/authorize?state=test"});',
'  if(mode()==="cancel-pending") return setTimeout(prompt,350);',
'  prompt();',
'  if (mode()==="exchange") setTimeout(()=>{finish("unrelated-id",true);finish(id,false,{message:"token_exchange_failed https://auth.openai.com/oauth/token?synthetic-credential=secret-value"});},50);',
'  if (mode()==="exit") setTimeout(()=>process.exit(4),130);',
'});'
].join('\n');
fs.writeFileSync(path.join(bins, 'codex'), '#!' + process.execPath + '\n' + fake, { mode: 0o700 });

async function main() {
  let child, port, server;
  let logs = '';
  try {
    assert.equal(process.versions.node, '24.24.0', 'run with the packaged Node runtime to reproduce the regression');
    const broken = spawnSync(process.execPath, ['-e', 'process.exit(0)'],
      { env: { ...env, NODE_USE_ENV_PROXY: '1', http_proxy: bad }, encoding: 'utf8', timeout: 6000 });
    assert.equal(broken.status, 1); assert.match(broken.stderr, /InvalidArgumentError: invalid url/);
    report('packaged Node reproduces the pre-execution crash with the old startup environment');
    // Same transport/control boundary as CliNet.launchEnv + CliNet.bridgeCommand. No Android/VPN changes.
    const start = 'unset HTTP_PROXY HTTPS_PROXY ALL_PROXY NO_PROXY http_proxy https_proxy all_proxy no_proxy NODE_OPTIONS NODE_USE_ENV_PROXY; exec "$1" "$2"';
    child = spawn('/bin/sh', ['-lc', start, 'fixture', process.execPath, BRIDGE], {
      env: { ...env, NODE_USE_ENV_PROXY: '1', http_proxy: bad, BOTHIVE_NET_PENDING: "1", BOTHIVE_NO_PROXY: '' },
      stdio: ['ignore', 'pipe', 'pipe'],
    });
    port = await new Promise((resolve, reject) => {
      const t = setTimeout(() => reject(new Error('bridge did not start: ' + logs)), 5000);
      child.stdout.on('data', d => { logs += d; const m = /BRIDGE_READY (\d+)/.exec(logs); if (m) { clearTimeout(t); resolve(+m[1]); } });
      child.stderr.on('data', d => { logs += d; });
      child.once('exit', c => { clearTimeout(t); reject(new Error('bridge exited ' + c)); });
    });
    const api = async (p, b) => {
      const r = await fetch('http://127.0.0.1:' + port + p, {
        method: b ? 'POST' : 'GET',
        headers: { Authorization: 'Bearer ' + TOKEN, 'Content-Type': 'application/json' },
        body: b && JSON.stringify(b), signal: AbortSignal.timeout(7500),
      });
      const data = await r.json();
      if (!r.ok) throw new Error(String(data.error));
      return data;
    };
    const login = method => api('/v1/login', { engine: 'codex', method });
    const state = (l, want) => poll(() => api('/v1/login/' + l.id), x => x.state === want);
    assert.equal((await api('/v1/health')).port, port);
    assert.equal((await api('/v1/bix/inventory')).tools[0].present, true);
    await assert.rejects(login('browser'), /配置.*连接尚未开放/);
    await api('/v1/net', { global: { url: bad, noProxy: '' } });
    await assert.rejects(login('browser'), /不能带路径/);
    assert.match(JSON.stringify(await api('/v1/net')), /无效代理地址/);
    assert.ok(!JSON.stringify(await api('/v1/netcheck?probe=0')).includes('synthetic-leak-check'));
    assert.ok(!fs.existsSync(path.join(fixture, 'spawn')));
    report('invalid persisted config allows local bridge, never starts a network login, redacts the address');

    server = net.createServer(s => s.end());
    server.listen(0, '127.0.0.1');
    await once(server, 'listening');
    const proxy = 'http://127.0.0.1:' + server.address().port;
    await api('/v1/net', { global: { url: proxy, noProxy: 'local-only.invalid' } });
    setMode('early');
    const early = await login('browser');
    assert.equal(early.state, 'success');
    assert.equal(early.url, '');
    assert.ok((await api('/v1/bix/check?engine=codex')).tools[0].loggedIn);
    const work = fs.readFileSync(path.join(fixture, 'spawn'), 'utf8');
    assert.ok(work.includes(proxy) && work.includes('127.0.0.1') && work.includes('local-only.invalid'));
    report('same bridge can recover with a valid proxy and consumes matching pre-reply completion');

    setMode('exchange');
    const exchange = await state(await login('browser'), 'failed');
    assert.equal(exchange.errorKind, 'oauth_exchange');
    assert.ok(!JSON.stringify(exchange).includes('synthetic-credential'));
    assert.equal(exchange.userCode, '');
    report('official token exchange error is actionable, unrelated completion and credentials are not exposed');

    setMode('waiting');
    const old = await login('browser');
    assert.equal((await api('/v1/login?engine=codex')).active.id, old.id);
    await assert.rejects(login('browser'), /已经有一个登录流程/);
    await api('/v1/net', { global: { url: proxy, noProxy: 'changed.invalid' } });
    assert.equal((await state(old, 'failed')).errorKind, 'interrupted');
    setMode('exit');
    assert.equal((await state(await login('browser'), 'failed')).errorKind, 'interrupted');
    report('duplicate starts refused; replacement proxy and control-process exit both settle old attempts');

    setMode('device-ok');
    const device = await login(); assert.equal(device.method, 'device');
    const challenge = await state(device, 'waiting');
    assert.equal(challenge.url, 'https://auth.openai.com/codex/device');
    assert.equal(challenge.userCode, 'ABCD-EFGH');
    assert.equal(challenge.needsCode, false);
    await assert.rejects(api('/v1/login/' + device.id + '/code', { code: 'SYNTHETIC' }), /不接受/);
    const complete = await state(device, 'success');
    assert.equal(complete.userCode, ''); assert.equal(complete.url, ''); assert.ok(work.includes(proxy));
    assert.ok((await api('/v1/bix/check?engine=codex')).tools[0].loggedIn);
    report('official device login parses fragmented URL, never pastes a code, reopens and checks local account');

    const count = () => fs.readFileSync(path.join(fixture, 'spawn'), 'utf8').split('--device-auth').length;
    const before = count();
    await state(await login('device'), 'success');
    assert.equal(count(), before);
    report('existing account verified without launching device auth');
    setMode('stall');
    const stalled = await login('device');
    await sleep(20200);
    assert.equal((await state(stalled, 'failed')).errorKind, 'device_network');
    report('unresponsive device challenge stops at 20 seconds');
    setMode('device-fail');
    const no = await state(await login('device'), 'failed');
    assert.equal(no.errorKind, 'device_failed');
    const changed = await login('device');
    await state(changed, 'waiting');
    await api('/v1/net', { global: { url: proxy, noProxy: 'newer.invalid' } });
    assert.equal((await state(changed, 'failed')).errorKind, 'interrupted');
    const cancel = await login('device');
    await state(cancel, 'waiting');
    await api('/v1/login/' + cancel.id + '/cancel', {});
    const gone = await state(cancel, 'cancelled');
    assert.equal(gone.userCode, ''); assert.equal(gone.url, '');
    report('failed device sign-in stays failed; cancellation clears the challenge');

    setMode('cancel-init');
    await api('/v1/net', { global: { url: proxy, noProxy: 'fresh-control.invalid' } });
    const rpcLog = () => fs.existsSync(path.join(fixture, 'rpc')) ? fs.readFileSync(path.join(fixture, 'rpc'), 'utf8') : '';
    const calls = (entry) => rpcLog().split('\n').filter(x => x === entry).length;
    const initBefore = calls('initialize');
    const startBefore = calls('account/login/start');
    const initial = login('browser');
    await poll(() => calls('initialize'), n => n > initBefore);
    const inProgress = (await api('/v1/login?engine=codex')).active;
    assert.equal(inProgress.state, 'starting');
    await api('/v1/login/' + inProgress.id + '/cancel', {});
    assert.equal((await initial).state, 'cancelled');
    assert.equal(calls('account/login/start'), startBefore);

    setMode('cancel-pending');
    const cancelBefore = calls('account/login/cancel');
    const late = login('browser');
    await poll(() => calls('account/login/start'), n => n > startBefore);
    const lateId = (await api('/v1/login?engine=codex')).active.id;
    await api('/v1/login/' + lateId + '/cancel', {});
    assert.equal((await late).state, 'cancelled');
    assert.equal(calls('account/login/cancel'), cancelBefore + 1);
    report('cancellation during initialize or before the provider returns its ID does not leave an orphan callback');

    assert.ok(!logs.includes('synthetic-leak-check') && !logs.includes('secret-value'));
    console.log(spent.length + ' login/proxy checks passed');
  } finally {
    if (child) { child.kill('SIGTERM'); await Promise.race([once(child, 'exit').catch(() => {}), sleep(300)]); }
    if (server) server.close();
    fs.rmSync(HOME, { recursive: true, force: true });
  }
}
async function poll(fn, match) {
  for (let i = 0; i < 90; i++) {
    const v = await fn();
    if (match(v)) return v;
    await sleep(30);
  }
  throw new Error('fixture state not reached');
}
main().catch(e => { console.error(e); process.exitCode = 1; });
