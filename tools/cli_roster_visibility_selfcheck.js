#!/usr/bin/env node
// Screenshot regression: a created child must stay visible, and the same name must dispatch instead of recreate.
'use strict';
const assert = require('node:assert/strict'), fs = require('node:fs'), os = require('node:os'), path = require('node:path');
const { spawn } = require('node:child_process'), { once } = require('node:events'), { randomUUID } = require('node:crypto');
const { setTimeout: delay } = require('node:timers/promises');
const HOME = fs.mkdtempSync(path.join(os.tmpdir(), 'bothive-roster-'));
const DATA = path.join(HOME, '.bothive-cli'), CLI = path.join(__dirname, '../app/src/main/assets/cli'), BIN = path.join(HOME, '.local', 'bin');
const APP = 'local-fixture-bearer-roster-only', HEADERS = { Authorization: 'Bearer ' + APP, 'Content-Type': 'application/json' };
const root = { id: 'main-root', session: 's_12345678e001' };
const child = { id: 'bix_envcheck01', name: '环境检查助手' };
fs.mkdirSync(BIN, { recursive: true }); fs.mkdirSync(DATA, { recursive: true });
fs.copyFileSync(path.join(CLI, 'bothive-hive-mcp.js'), path.join(DATA, 'bothive-hive-mcp.js'));
const auth = path.join(HOME, '.bothive', 'engines', 'codex', '.codex', 'auth.json');
fs.mkdirSync(path.dirname(auth), { recursive: true }); fs.writeFileSync(auth, '{"fixture":"do-not-modify"}');
fs.writeFileSync(path.join(BIN, 'codex'), '#!' + process.execPath + '\n' + [
  "const fs=require('node:fs'),read=require('node:readline'),{spawn}=require('node:child_process');",
  "const trace=o=>fs.appendFileSync('roster-trace.jsonl',JSON.stringify(o)+'\\n');",
  "const say=o=>process.stdout.write(JSON.stringify(o)+'\\n');",
  "const argv=process.argv.find(x=>x.startsWith('mcp_servers.bothive-hive.args='));",
  "const mcp=argv?spawn(process.execPath,JSON.parse(argv.slice(argv.indexOf('=')+1)),{stdio:['pipe','pipe','inherit']}):null;",
  "const requests=new Map();let n=0,seq=0,thread='',running='';",
  "if(mcp)read.createInterface({input:mcp.stdout}).on('line',line=>{const v=JSON.parse(line);requests.get(v.id)?.(v.result);requests.delete(v.id)});",
  "const mcall=(method,params)=>new Promise(r=>{const id=++seq;requests.set(id,r);mcp.stdin.write(JSON.stringify({jsonrpc:'2.0',id,method,params})+'\\n')});",
  "const complete=(id,text)=>{if(running!==id)return;running='';say({method:'item/completed',params:{threadId:thread,item:{id:'reply-'+id,type:'agentMessage',text}}});say({method:'turn/completed',params:{threadId:thread,turn:{id,status:'completed'}}})};",
  "process.on('SIGTERM',()=>{if(mcp)mcp.kill();process.exit(0)});",
  "read.createInterface({input:process.stdin}).on('line',async line=>{const m=JSON.parse(line);if(!m.id)return;const out=result=>say({id:m.id,result});",
  "  if(m.method==='thread/start'||m.method==='thread/resume'){thread=m.params.threadId||'fixture-thread';return out({thread:{id:thread},model:'wire-talk'});}",
  "  if(m.method==='model/list')return out({data:[{id:'talk-model',model:'wire-talk',isDefault:true,defaultReasoningEffort:'medium',supportedReasoningEfforts:[{reasoningEffort:'medium'}]}]});",
  "  if(m.method==='skills/list')return out({data:[{skills:[{name:'literal',path:'/not-a-skill',enabled:true}]}]});",
  "  if(m.method!=='turn/start')return out({});",
  "  const id='t-'+(++n);running=id;const t=m.params.input[0].text;trace({prompt:t});out({turn:{id}});",
  "  if(mcp){const listed=await mcall('tools/list',{});trace({tools:listed.tools.map(x=>x.name),schema:listed.tools.find(x=>x.name==='bix_draft_group')});}",
  "  if(t.includes('给我弄个检查环境的助手')){const r=await mcall('tools/call',{name:'bix_create_profile',arguments:{name:'环境检查助手',instructions:'检查本机环境'}});trace({create:r});return complete(id,'先记下这位助手');}",
  "  if(t.includes('环境检查助手')&&t.includes('当前助手')){const again=await mcall('tools/call',{name:'bix_create_profile',arguments:{name:'环境检查助手',instructions:'再做一个'}});const hand=await mcall('tools/call',{name:'bix_draft_handoff',arguments:{targetName:'环境检查助手',brief:'检查本机环境'}});trace({again,hand});return complete(id,'交给已有的环境检查助手');}",
  "  return complete(id,'普通聊天');",
  "});",
].join('\n'), { mode: 0o755 });

async function main() {
  const bridge = spawn(process.execPath, [path.join(CLI, 'cli-bridge.js')], {
    env: { HOME, PATH: process.env.PATH, BRIDGE_TOKEN: APP, BOTHIVE_NET_PENDING: '1' }, stdio: ['ignore', 'pipe', 'inherit'],
  });
  const port = await new Promise((resolve, reject) => {
    let output = ''; const timeout = setTimeout(() => reject(new Error('bridge not ready')), 5500);
    bridge.stdout.on('data', (d) => { output += d; const m = /BRIDGE_READY (\d+)/.exec(output); if (m) { clearTimeout(timeout); resolve(+m[1]); } });
    bridge.once('exit', (code) => { clearTimeout(timeout); reject(new Error('bridge stopped ' + code)); });
  });
  const api = async (route, body, code = 200) => {
    const req = await fetch('http://127.0.0.1:' + port + route, { method: body ? 'POST' : 'GET', headers: HEADERS, body: body && JSON.stringify(body), signal: AbortSignal.timeout(8500) });
    const v = await req.json(); assert.equal(req.status, code, route + ': ' + JSON.stringify(v)); return v;
  };
  const until = async (f, n = 80) => { for (let i = 0; i < n; i++) { const v = await f(); if (v) return v; await delay(30); } throw new Error('condition timed out'); };
  const trace = () => {
    const f = path.join(HOME, root.id, 'roster-trace.jsonl');
    return fs.existsSync(f) ? fs.readFileSync(f, 'utf8').trim().split('\n').filter(Boolean).map(JSON.parse) : [];
  };
  let restarted = null;
  try {
    await api('/v1/net', { global: { url: '' } });
    await api('/v1/sessions', { sessionId: root.session, botId: root.id, bixRoot: true, engine: 'codex', cwd: path.join(HOME, root.id), agentName: 'Bix',
      instructions: '你是 Bix，住在 BotHive 隔离工作区的助手。先理解目标，再动手。遇到发送、删除、付费等操作先请对方确认；不要假设能操作手机。' });
    const epoch = (await api('/v1/sessions/' + root.session + '/events')).bridgeInstance;
    const userId = () => 'u_' + randomUUID();
    const send = (text, roster, extra = {}) => api('/v1/sessions/' + root.session + '/send', {
      text, clientMsgId: userId(), botId: root.id, engine: 'codex', bridgeInstance: epoch, roster, ...extra,
    });
    await send('给我弄个检查环境的助手', []);
    const created = await until(() => trace().find((x) => x.create));
    assert.equal(created.create.isError, false, JSON.stringify(created.create));
    const tools = trace().filter((x) => x.tools).pop();
    assert.deepEqual(tools.tools, ['bix_create_profile', 'bix_draft_handoff', 'bix_draft_group']);
    assert.equal(tools.schema.inputSchema.properties.members.items.type, 'object');
    const draft = await until(async () => (await api('/v1/hive/profiles?botId=' + root.id + '&sessionId=' + root.session)).calls[0]);
    assert.equal(draft.args.name, '环境检查助手');
    await api('/v1/sessions/' + root.session + '/roster', { roster: [{ id: child.id, name: child.name, role: '检查本机环境' }] });
    const spoken = '就用你刚刚创建的那个环境检查助手';
    await send(spoken, [{ id: child.id, name: child.name, role: '检查本机环境' }]);
    const seen = await until(() => trace().find((x) => x.hand));
    assert.equal(seen.again.isError, true, JSON.stringify(seen.again));
    const saved = JSON.parse(fs.readFileSync(path.join(DATA, 'sessions', root.session + '.json'), 'utf8'));
    assert.equal(saved.roster?.[0]?.name, '环境检查助手', JSON.stringify(saved.roster));
    assert.match(String(seen.again.content?.[0]?.text || ''), /已经有/, JSON.stringify(seen.again));
    assert.equal(seen.hand.isError, false, JSON.stringify(seen.hand));
    const prompt = trace().filter((x) => x.prompt && x.prompt.includes(spoken)).pop().prompt;
    assert.match(prompt, /环境检查助手/);
    assert.doesNotMatch(prompt, /现在还没有其他助手/);
    const skill = '/literal keep going';
    await send(skill, [{ id: child.id, name: child.name, role: '检查本机环境' }]);
    await until(async () => (await api('/v1/sessions/' + root.session + '/turn?clientMsgId=' + (await api('/v1/sessions/' + root.session + '/events')).events.filter((e) => e.type === 'user').pop().clientMsgId)).done);

    await send('名单里现在有谁', [{ id: child.id, name: child.name, role: '检查本机环境' }]);
    await until(() => trace().some((x) => x.prompt && x.prompt.includes('名单里现在有谁') && x.prompt.includes('环境检查助手')));

    await send('改名之后呢', [{ id: child.id, name: '环境巡检', role: '检查本机环境' }]);
    await until(() => trace().some((x) => x.prompt && x.prompt.includes('改名之后呢') && x.prompt.includes('环境巡检')));
    assert.doesNotMatch(trace().filter((x) => x.prompt && x.prompt.includes('改名之后呢')).pop().prompt, /环境检查助手/);

    await send('还有谁在', []);
    await until(() => trace().some((x) => x.prompt && x.prompt.includes('还有谁在')));
    assert.match(trace().filter((x) => x.prompt && x.prompt.includes('还有谁在')).pop().prompt, /这一轮名单是空的/);
    assert.doesNotMatch(trace().filter((x) => x.prompt && x.prompt.includes('还有谁在')).pop().prompt, /环境巡检/);

    await api('/v1/sessions/' + root.session + '/send', {
      text: '缺名单', clientMsgId: userId(), botId: root.id, engine: 'codex', bridgeInstance: epoch,
    }, 400);

    if (bridge.exitCode === null) { const exited = once(bridge, 'exit'); bridge.kill(); await exited; }
    const stale = JSON.parse(fs.readFileSync(path.join(DATA, 'sessions', root.session + '.json'), 'utf8'));
    stale.roster = [{ id: child.id, name: '过期助手', role: '旧名单' }];
    fs.writeFileSync(path.join(DATA, 'sessions', root.session + '.json'), JSON.stringify(stale));
    restarted = spawn(process.execPath, [path.join(CLI, 'cli-bridge.js')], {
      env: { HOME, PATH: process.env.PATH, BRIDGE_TOKEN: APP, BOTHIVE_NET_PENDING: '1' }, stdio: ['ignore', 'pipe', 'inherit'],
    });
    const port2 = await new Promise((resolve, reject) => {
      let output = ''; const timeout = setTimeout(() => reject(new Error('bridge not ready')), 5500);
      restarted.stdout.on('data', (d) => { output += d; const m = /BRIDGE_READY (\d+)/.exec(output); if (m) { clearTimeout(timeout); resolve(+m[1]); } });
      restarted.once('exit', (code) => { clearTimeout(timeout); reject(new Error('bridge stopped ' + code)); });
    });
    const api2 = async (route, body, code = 200) => {
      const req = await fetch('http://127.0.0.1:' + port2 + route, { method: body ? 'POST' : 'GET', headers: HEADERS, body: body && JSON.stringify(body), signal: AbortSignal.timeout(8500) });
      const v = await req.json(); assert.equal(req.status, code, route + ': ' + JSON.stringify(v)); return v;
    };
    await api2('/v1/net', { global: { url: '' } });
    const epoch2 = (await api2('/v1/sessions/' + root.session + '/events')).bridgeInstance;
    await api2('/v1/sessions/' + root.session + '/send', {
      text: '升级后的旧会话', clientMsgId: userId(), botId: root.id, engine: 'codex', bridgeInstance: epoch2,
      roster: [{ id: child.id, name: '环境检查助手', role: '检查本机环境' }],
    });
    await until(() => trace().some((x) => x.prompt && x.prompt.includes('升级后的旧会话') && x.prompt.includes('环境检查助手')));
    assert.doesNotMatch(trace().filter((x) => x.prompt && x.prompt.includes('升级后的旧会话')).pop().prompt, /过期助手/);
    if (restarted.exitCode === null) { const exited = once(restarted, 'exit'); restarted.kill(); await exited; }
    console.log('PASS created child stays on the roster, add/rename/delete refresh each turn, and old sessions do not reuse cache');
  } finally {
    if (bridge.exitCode === null) { const exited = once(bridge, 'exit'); bridge.kill(); await exited; }
    if (restarted && restarted.exitCode === null) { const exited = once(restarted, 'exit'); restarted.kill(); await exited; }
    fs.rmSync(HOME, { recursive: true, force: true });
  }
}
main().catch((e) => { console.error(e); process.exitCode = 1; });
