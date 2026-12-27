#!/usr/bin/env node
// App envelope -> bridge receive path for the pre-release review findings.
'use strict';
const assert = require('node:assert/strict'), fs = require('node:fs'), os = require('node:os'), path = require('node:path');
const { spawn } = require('node:child_process'), { once } = require('node:events'), { randomUUID } = require('node:crypto');
const { setTimeout: delay } = require('node:timers/promises');
const HOME = fs.mkdtempSync(path.join(os.tmpdir(), 'bothive-review-'));
const DATA = path.join(HOME, '.bothive-cli'), CLI = path.join(__dirname, '../app/src/main/assets/cli'), BIN = path.join(HOME, '.local', 'bin');
const APP = 'local-fixture-bearer-review-only', HEADERS = { Authorization: 'Bearer ' + APP, 'Content-Type': 'application/json' };
const root = { id: 'main-root', session: 's_12345678f001' };
const child = { id: 'bix_envcheck01', name: '环境检查助手' };
fs.mkdirSync(BIN, { recursive: true }); fs.mkdirSync(DATA, { recursive: true });
fs.copyFileSync(path.join(CLI, 'bothive-hive-mcp.js'), path.join(DATA, 'bothive-hive-mcp.js'));
const auth = path.join(HOME, '.bothive', 'engines', 'codex', '.codex', 'auth.json');
fs.mkdirSync(path.dirname(auth), { recursive: true }); fs.writeFileSync(auth, '{"fixture":"do-not-modify"}');
fs.writeFileSync(path.join(BIN, 'codex'), '#!' + process.execPath + '\n' + [
  "const fs=require('node:fs'),read=require('node:readline'),{spawn}=require('node:child_process');",
  "const trace=o=>fs.appendFileSync('review-trace.jsonl',JSON.stringify(o)+'\\n');",
  "const say=o=>process.stdout.write(JSON.stringify(o)+'\\n');",
  "const argv=process.argv.find(x=>x.startsWith('mcp_servers.bothive-hive.args='));",
  "const mcp=argv?spawn(process.execPath,JSON.parse(argv.slice(argv.indexOf('=')+1)),{stdio:['pipe','pipe','inherit']}):null;",
  "const requests=new Map();let n=0,seq=0,thread='',running='';",
  "if(mcp)read.createInterface({input:mcp.stdout}).on('line',line=>{const v=JSON.parse(line);requests.get(v.id)?.(v.result);requests.delete(v.id)});",
  "const mcall=(method,params)=>new Promise(r=>{const id=++seq;requests.set(id,r);mcp.stdin.write(JSON.stringify({jsonrpc:'2.0',id,method,params})+'\\n')});",
  "const complete=(id,text)=>{if(running!==id)return;running='';say({method:'item/completed',params:{threadId:thread,item:{id:'reply-'+id,type:'agentMessage',text}}});say({method:'turn/completed',params:{threadId:thread,turn:{id,status:'completed'}}})};",
  "process.on('SIGTERM',()=>{if(mcp)mcp.kill();process.exit(0)});",
  "read.createInterface({input:process.stdin}).on('line',async line=>{const m=JSON.parse(line);if(!m.id)return;const out=result=>say({id:m.id,result});",
  "  if(m.method==='thread/start'||m.method==='thread/resume'){thread='fixture-thread';return out({thread:{id:thread},model:'wire-talk'});}",
  "  if(m.method==='model/list')return out({data:[{id:'talk-model',model:'wire-talk',isDefault:true,defaultReasoningEffort:'medium',supportedReasoningEfforts:[{reasoningEffort:'medium'}]}]});",
  "  if(m.method==='skills/list')return out({data:[{skills:[{name:'literal',path:'/skills/literal',enabled:true}]}]});",
  "  if(m.method!=='turn/start')return out({});",
  "  const id='t-'+(++n);running=id;const t=m.params.input.map(x=>x.text||'').join('\\n');trace({prompt:t});out({turn:{id}});",
  "  if(t.includes('创建一个环境检查助手')){const r=await mcall('tools/call',{name:'bix_create_profile',arguments:{name:'环境检查助手',instructions:'检查本机环境'}});trace({create:r});return complete(id,'记下了');}",
  "  if(t.includes('need-approval')){say({id:9001,method:'item/commandExecution/requestApproval',params:{command:'rm -rf /tmp/outside',cwd:process.cwd(),availableDecisions:['accept','decline']}});return complete(id,'等审批');}",
  "  if(t.includes('need-outside')){say({id:9003,method:'item/commandExecution/requestApproval',params:{command:'tee /tmp/outside.txt',cwd:process.cwd(),availableDecisions:['accept','decline']}});return complete(id,'等路径审批');}",
  "  if(t.includes('need-secret')){say({id:9004,method:'item/commandExecution/requestApproval',params:{command:'cat .env',cwd:process.cwd(),availableDecisions:['accept','decline']}});return complete(id,'等凭据审批');}",
  "  if(t.includes('need-permission')){say({id:9002,method:'item/permissions/requestApproval',params:{permissions:{fileSystem:{write:['/tmp/outside']}}}});return complete(id,'等权限');}",
  "  if(t.includes('resume-report')){const r=mcp?await mcall('tools/call',{name:'bix_draft_handoff',arguments:{targetName:'环境检查助手',brief:'再派一次'}}):{isError:true};trace({resume:r});return complete(id,'只汇报');}",
  "  if(t.includes('\\n环境检查助手\\n')||t.trim().endsWith('环境检查助手')){const r=await mcall('tools/call',{name:'bix_draft_handoff',arguments:{targetName:'环境检查助手',brief:'检查本机环境'}});trace({hand:r});return complete(id,'交给已有助手');}",
  "  return complete(id,'普通聊天');",
  "});",
  "read.createInterface({input:process.stdin}).on('line',line=>{const m=JSON.parse(line);if(m.id===9001||m.id===9002)trace({decision:m});});",
].join('\n'), { mode: 0o755 });

function appEnvelope(epoch, text, roster, extra = {}) {
  // Same fields CliChatEnvelope.json() sends from the App composer.
  return {
    clientMsgId: 'u_' + randomUUID(), text, bridgeInstance: epoch,
    botId: root.id, engine: 'codex', roster,
    selection: { lane: 'dialogue', model: 'talk-model', effort: 'medium', labelEffort: 'medium' },
    ...extra,
  };
}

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
  const until = async (f, n = 200) => { for (let i = 0; i < n; i++) { const v = await f(); if (v) return v; await delay(30); } throw new Error('condition timed out ' + JSON.stringify(trace().slice(-6))); };
  const trace = () => {
    const f = path.join(HOME, root.id, 'review-trace.jsonl');
    return fs.existsSync(f) ? fs.readFileSync(f, 'utf8').trim().split('\n').filter(Boolean).map(JSON.parse) : [];
  };
  const rosterOf = (rows) => rows.map((row) => ({ id: row.id, name: row.name, role: row.role || '检查本机环境' }));
  try {
    await api('/v1/net', { global: { url: '' } });
    await api('/v1/sessions', { sessionId: root.session, botId: root.id, bixRoot: true, engine: 'codex', cwd: path.join(HOME, root.id), agentName: 'Bix' });
    const epoch = (await api('/v1/sessions/' + root.session + '/events')).bridgeInstance;
    let roster = [];
    const send = (text, extra) => api('/v1/sessions/' + root.session + '/send', appEnvelope(epoch, text, rosterOf(roster), extra));

    await send('/literal 继续');
    const skillPrompt = await until(() => trace().find((x) => x.prompt && x.prompt.includes('$literal')));
    assert.ok(skillPrompt);
    await send('先看一眼名单');
    await until(() => trace().some((x) => x.prompt && x.prompt.includes('先看一眼名单')));
    assert.match(trace().filter((x) => x.prompt).pop().prompt, /这一轮名单是空的/);

    roster = [child];
    await send('环境检查助手', { handoffIntent: { targetId: child.id, targetName: child.name, requestedTask: '对不上的任务' } });
    await until(() => trace().some((x) => x.prompt && x.prompt.includes('环境检查助手')));
    const stray = (await api('/v1/hive/handoffs?botId=' + root.id + '&sessionId=' + root.session)).calls[0];
    if (stray) await api('/v1/hive/handoffs/' + stray.id + '/dismiss', { botId: root.id, sessionId: root.session, humanId: stray.humanId });
    await send('环境检查助手', { handoffIntent: { targetId: child.id, targetName: child.name, requestedTask: '环境检查助手' } });
    const named = await until(() => trace().find((x) => x.hand));
    assert.equal(named.hand.isError, false, JSON.stringify(named.hand));
    const namedPrompt = trace().filter((x) => x.prompt && x.prompt.includes('环境检查助手')).pop().prompt;
    assert.match(namedPrompt, /环境检查助手/);
    assert.doesNotMatch(namedPrompt, /巡检蜂/);

    roster = [{ id: child.id, name: '环境巡检', role: '检查本机环境' }];
    await send('名单更新了吗');
    await until(() => trace().some((x) => x.prompt && x.prompt.includes('名单更新了吗') && x.prompt.includes('环境巡检')));
    assert.doesNotMatch(trace().filter((x) => x.prompt && x.prompt.includes('名单更新了吗')).pop().prompt, /环境检查助手/);

    roster = [];
    await send('还有谁');
    await until(() => trace().some((x) => x.prompt && x.prompt.includes('还有谁')));
    assert.match(trace().filter((x) => x.prompt && x.prompt.includes('还有谁')).pop().prompt, /这一轮名单是空的/);

    roster = [child];
    await send('创建一个环境检查助手', { profileIntent: true });
    const created = await until(() => trace().find((x) => x.create));
    assert.equal(created.create.isError, true, 'same name must not create again');

    const resumeId = 'resume_' + randomUUID();
    await api('/v1/sessions/' + root.session + '/send', appEnvelope(epoch, 'resume-report', rosterOf(roster), { clientMsgId: resumeId, resumeTurn: true }));
    const resumed = await until(() => trace().find((x) => x.resume));
    assert.equal(resumed.resume.isError, false, JSON.stringify(resumed.resume));
    const resumeDraft = await until(async () => (await api('/v1/hive/handoffs?botId=' + root.id + '&sessionId=' + root.session)).calls[0]);
    assert.equal(resumeDraft.humanId, resumeId);
    await api('/v1/hive/handoffs/' + resumeDraft.id + '/dismiss', { botId: root.id, sessionId: root.session, humanId: resumeId });

    await send('need-approval');
    const approval = await until(async () => (await api('/v1/sessions/' + root.session + '/events?after=0')).events.find((e) => e.type === 'approval'));
    assert.equal(approval.category, 'execute');
    await api('/v1/sessions/' + root.session + '/approve', { requestId: approval.requestId, optionId: 'decline' });

    await send('need-outside');
    const outside = await until(async () => (await api('/v1/sessions/' + root.session + '/events?after=0')).events.filter((e) => e.type === 'approval').length >= 2 &&
      (await api('/v1/sessions/' + root.session + '/events?after=0')).events.filter((e) => e.type === 'approval').pop());
    assert.equal(outside.category, 'execute');
    await api('/v1/sessions/' + root.session + '/approve', { requestId: outside.requestId, optionId: 'decline' });

    await send('need-secret');
    const secret = await until(async () => (await api('/v1/sessions/' + root.session + '/events?after=0')).events.filter((e) => e.type === 'approval').length >= 3 &&
      (await api('/v1/sessions/' + root.session + '/events?after=0')).events.filter((e) => e.type === 'approval').pop());
    assert.equal(secret.category, 'execute');
    await api('/v1/sessions/' + root.session + '/approve', { requestId: secret.requestId, optionId: 'decline' });

    await send('need-permission');
    const permission = await until(async () => (await api('/v1/sessions/' + root.session + '/events?after=0')).events.filter((e) => e.type === 'approval' && e.title === '额外权限').pop());
    assert.equal(permission.title, '额外权限');
    console.log('PASS App envelope naming, create phrase, fresh roster, resume gate, and approval path');
  } finally {
    if (bridge.exitCode === null) { const exited = once(bridge, 'exit'); bridge.kill(); await exited; }
    fs.rmSync(HOME, { recursive: true, force: true });
  }
}
main().catch((e) => { console.error(e); process.exitCode = 1; });
