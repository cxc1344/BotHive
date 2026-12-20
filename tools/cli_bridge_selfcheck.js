#!/usr/bin/env node
// Self-check for app/src/main/assets/cli/cli-bridge.js (v0.9.2). Runs the bridge with a temporary HOME
// and a fake ACP agent, then drives it over HTTP: sessions, streaming, queue, idempotent send,
// approvals, interrupt, replay after reconnect, sub-agent runs and the live-process cap.
// No real CLI or account is needed:  node tools/cli_bridge_selfcheck.js
'use strict';
const { spawn } = require('child_process');
const fs = require('fs');
const os = require('os');
const path = require('path');
const assert = require('assert');

const BRIDGE = path.join(__dirname, '..', 'app', 'src', 'main', 'assets', 'cli', 'cli-bridge.js');
const HOME = fs.mkdtempSync(path.join(os.tmpdir(), 'bh-selfcheck-'));
const TOKEN = 'selfcheck-token-0123456789';
const FAKE = path.join(HOME, 'fake-acp.js');

fs.writeFileSync(FAKE, String.raw`
const fs=require('fs');const path=require('path');
let buf='';let id=1000;const pend=new Map();let cwd='/tmp';let cancelled=false;let sid='';
const w=o=>process.stdout.write(JSON.stringify(Object.assign({jsonrpc:'2.0'},o))+'\n');
const req=(method,params)=>new Promise(r=>{const i=id++;pend.set(i,r);w({id:i,method,params});});
const upd=(u)=>w({method:'session/update',params:{sessionId:sid,update:u}});
let st={model:'fake-pro',lvl:'low',mode:'default'};
const cfg=()=>[{id:'model',name:'Model',category:'model',type:'select',currentValue:st.model,options:[{value:'fake-pro',name:'Fake Pro'},{value:'fake-flash',name:'Fake Flash'}]},{id:'thought_level',name:'Thinking',category:'thought_level',type:'select',currentValue:st.lvl,options:[{value:'low',name:'Low'},{value:'high',name:'High'}]},{id:'mode',name:'Mode',category:'mode',type:'select',currentValue:st.mode,options:[{value:'default',name:'Default'},{value:'accept_edits',name:'Accept edits'},{value:'plan',name:'Plan'}]}];
process.stdin.on('data',async d=>{buf+=d;let i;while((i=buf.indexOf('\n'))>=0){const l=buf.slice(0,i);buf=buf.slice(i+1);if(!l.trim())continue;const m=JSON.parse(l);
 if(m.id!=null&&!m.method){const r=pend.get(m.id);pend.delete(m.id);r&&r(m.result||m.error);continue;}
 if(m.method==='initialize')w({id:m.id,result:{protocolVersion:1,agentCapabilities:{loadSession:false,sessionCapabilities:{close:{}}},authMethods:[]}});
 else if(m.method==='session/new'){cwd=m.params.cwd;st.mcp=(m.params.mcpServers||[]).map(x=>x.name).join(',');sid='fs'+Math.random().toString(36).slice(2,8);w({id:m.id,result:{sessionId:sid,configOptions:cfg()}});upd({sessionUpdate:'available_commands_update',availableCommands:[{name:'init',description:'make AGENTS.md'}]});}
 else if(m.method==='session/set_config_option'){if(m.params.configId==='model')st.model=m.params.value;if(m.params.configId==='thought_level')st.lvl=m.params.value;if(m.params.configId==='mode')st.mode=m.params.value;w({id:m.id,result:{configOptions:cfg()}});}
 else if(m.method==='session/close')w({id:m.id,result:{}});
 else if(m.method==='session/cancel'){cancelled=true;}
 else if(m.method==='session/prompt'){cancelled=false;const text=m.params.prompt[0].text;
   if(text==='scope check'){
     for(const file of ['out.txt','outside-link']){
       const answer=await req('fs/read_text_file',{sessionId:sid,path:path.join(cwd,file)});
       upd({sessionUpdate:'agent_message_chunk',content:{type:'text',text:answer.content||answer.message}});
     }
   }
   upd({sessionUpdate:'agent_thought_chunk',content:{type:'text',text:'thinking'}});
   for(const ch of ['Hello ','from ','fake ','('+st.model+'/'+st.lvl+'/'+st.mode+(st.mcp?'/mcp:'+st.mcp:'')+') ']){upd({sessionUpdate:'agent_message_chunk',content:{type:'text',text:ch}});await new Promise(r=>setTimeout(r,20));}
   if(text.includes('slow')){for(let k=0;k<200&&!cancelled;k++)await new Promise(r=>setTimeout(r,25));if(cancelled){w({id:m.id,result:{stopReason:'cancelled'}});continue;}}
   if(text.includes('edit')){upd({sessionUpdate:'tool_call',toolCallId:'t1',title:'Write out.txt',kind:'edit',status:'pending'});
     const r=await req('session/request_permission',{sessionId:sid,toolCall:{toolCallId:'t1',title:'Write out.txt',kind:'edit'},options:[{optionId:'ok',name:'Allow',kind:'allow_once'},{optionId:'no',name:'Reject',kind:'reject_once'}]});
     const ok=r&&r.outcome&&r.outcome.optionId==='ok';
     if(ok){await req('fs/write_text_file',{sessionId:sid,path:path.join(cwd,'out.txt'),content:'written by fake'});}
     upd({sessionUpdate:'tool_call_update',toolCallId:'t1',status:ok?'completed':'failed'});
     upd({sessionUpdate:'agent_message_chunk',content:{type:'text',text:ok?'edited.':'not allowed.'}});}
   upd({sessionUpdate:'usage_update',used:1234,size:100000});
   w({id:m.id,result:{stopReason:'end_turn'}});}
 else if(m.id!=null)w({id:m.id,error:{code:-32601,message:'nope'}});
}});`);

let port = 0;
async function api(method, p, body) {
  const r = await fetch(`http://127.0.0.1:${port}${p}`, { method, headers: { Authorization: 'Bearer ' + TOKEN, 'Content-Type': 'application/json' }, body: body ? JSON.stringify(body) : undefined });
  const j = await r.json();
  if (!r.ok) throw new Error(`${method} ${p} -> ${r.status} ${j.error}`);
  return j;
}
async function waitFor(sid, pred, after = 0, ms = 15000) {
  const end = Date.now() + ms;
  let seq = after;
  const all = [];
  while (Date.now() < end) {
    const r = await api('GET', `/v1/sessions/${sid}/events?after=${seq}&wait=2&mv=-2`);
    all.push(...r.events);
    seq = r.next;
    const hit = all.find(pred);
    if (hit) return { hit, all, seq };
  }
  throw new Error('timeout waiting; got ' + all.map((e) => e.type).join(','));
}
const turnEnd = (e) => e.type === 'turn_end';

(async () => {
  const bridge = spawn(process.execPath, [BRIDGE], { env: { HOME, BRIDGE_PORT: '0', BRIDGE_TOKEN: TOKEN, BRIDGE_MAX_AGENTS: '2', BRIDGE_DEVICE_WORKSPACE: path.join(HOME, 'w9'), PATH: process.env.PATH }, stdio: ['ignore', 'pipe', 'inherit'] });
  port = await new Promise((res, rej) => {
    bridge.stdout.on('data', (d) => { const m = /BRIDGE_READY (\d+)/.exec(String(d)); if (m) res(parseInt(m[1], 10)); });
    setTimeout(() => rej(new Error('bridge did not start')), 10000);
  });
  let passed = 0;
  const ok = (name) => { passed++; console.log('ok  ' + name); };
  try {
    const un = await fetch(`http://127.0.0.1:${port}/v1/health`);
    assert.strictEqual(un.status, 401); ok('rejects requests without the token');

    const health = await api('GET', '/v1/health');
    assert.strictEqual(health.port, port); ok('health reply identifies the very same listening port');

    // Only local, deterministic fixtures. No provider executable, account or browser is consulted.
    const bin = path.join(HOME, '.local', 'bin');
    const makeTool = (name, source) => fs.writeFileSync(path.join(bin, name), '#!' + process.execPath + '\n' + source, { mode: 0o755 });
    makeTool('agy', "require('fs').writeFileSync(" + JSON.stringify(path.join(HOME, 'ran-provider')) + ", '1')");
    const inventory = await api('GET', '/v1/bix/inventory');
    assert.deepStrictEqual(inventory.tools.map(t => t.id), ['codex', 'claude', 'antigravity']);
    assert.ok(inventory.tools.some(t => t.id === 'antigravity' && t.present));
    assert.ok(inventory.tools.every(t => !t.runnable && !t.loggedIn && t.version === ''));
    assert.ok(!fs.existsSync(path.join(HOME, 'ran-provider')));
    ok('offline inventory does not start installed provider commands or probe accounts');
    makeTool('agy', "if(process.argv[2] === '--version') console.log('agy 1.2.3'); else { console.log('Not logged in'); process.exit(1); }");
    makeTool('claude', "console.log(process.argv[2] === '--version' ? 'Claude 2.1.0' : JSON.stringify({ loggedIn:false }))");
    const agy = await api('GET', '/v1/bix/check?engine=antigravity');
    assert.ok(agy.tools[0].runnable && !agy.tools[0].loggedIn);
    const claude = await api('GET', '/v1/bix/check?engine=claude');
    assert.ok(claude.tools[0].runnable && !claude.tools[0].loggedIn);
    makeTool('agy', "console.log('Not installed 1.2');process.exit(3)");
    const unusableAgy = await api('GET', '/v1/bix/check?engine=antigravity');
    assert.ok(unusableAgy.tools[0].present && !unusableAgy.tools[0].runnable && !unusableAgy.tools[0].loggedIn);
    await assert.rejects(api('GET', '/v1/bix/check?engine=acp:fake'), /未知工具/);
    ok('preflight checks real exit codes and auth, ignores custom commands');

    // Simulate an official-process login without any external call or credential.
    makeTool('agy', "process.stdout.write('Help: https://example.invalid/guide\\nPaste code https://accounts.goo');setTimeout(()=>process.stdout.write('gle.com/test\\n'),20);process.stdin.once('data',()=>process.exit(0))");
    const waiting = async (id, state) => {
      for (let n = 0; n < 90; n++) {
        const result = await api('GET', '/v1/login/' + id);
        if (result.state === state) return result;
        await new Promise(r => setTimeout(r, 30));
      }
      throw new Error('missing login state: ' + state);
    };
    const login = () => api('POST','/v1/login',{engine:'antigravity',method:'browser'});
    const l1 = await login();
    const challenge = await waiting(l1.id, 'waiting');
    assert.ok(challenge.needsCode && challenge.url === 'https://accounts.google.com/test');
    await assert.rejects(api('POST','/v1/login/' + l1.id + '/code',{code:'test\nsecond'}), /一行授权码/);
    await api('POST','/v1/login/' + l1.id + '/cancel');
    const cancelled = await waiting(l1.id, 'cancelled');
    assert.ok(!cancelled.url && !cancelled.userCode && !cancelled.lines.length);
    await assert.rejects(api('POST','/v1/login/' + l1.id + '/code',{code:'test'}), /不接受/);
    ok('cancellation clears login details and blocks late and multiline code delivery');
    const l2 = await login();
    await waiting(l2.id, 'waiting');
    await api('POST', '/v1/login/' + l2.id + '/code', {code:'fixture-code'});
    const accepted = await waiting(l2.id, 'success');
    assert.ok(!JSON.stringify(accepted).includes('fixture-code'));
    ok('a new login works after cancellation, without reflecting submitted codes');

    await api('POST', '/v1/custom-agents', { id: 'fake', label: 'Fake', command: process.execPath, args: [FAKE] });
    const m = await api('GET', '/v1/models?engine=acp:fake&refresh=1');
    assert.strictEqual(m.format, 'acp-session'); assert.strictEqual(m.raw.configOptions[0].id, 'model'); ok('models come from the agent (ACP session options)');

    const s = await api('POST', '/v1/sessions', { engine: 'acp:fake', model: 'fake-flash', effort: 'high', mode: 'default', botId: 'kid', cwd: path.join(HOME, 'w1') });
    const r1 = await api('POST', `/v1/sessions/${s.id}/send`, { clientMsgId: 'c1', text: 'hi' });
    assert.ok(r1.accepted);
    const dup = await api('POST', `/v1/sessions/${s.id}/send`, { clientMsgId: 'c1', text: 'hi' });
    assert.ok(dup.duplicate); ok('send is idempotent by client message id');
    const t1 = await waitFor(s.id, turnEnd);
    const msg = t1.all.find((e) => e.type === 'message');
    assert.ok(msg && msg.text.includes('fake-flash/high/default'), 'model/effort applied: ' + (msg && msg.text)); ok('model and thought level applied through set_config_option');
    assert.ok(t1.all.some((e) => e.type === 'text' && e.transient)); ok('text streams as deltas');

    // Replay: a reconnecting client asking from 0 gets settled events only (deltas folded away).
    const replay = await api('GET', `/v1/sessions/${s.id}/events?after=0`);
    assert.ok(!replay.events.some((e) => e.type === 'text')); assert.ok(replay.events.some((e) => e.type === 'message')); ok('replay returns settled events, deltas are folded');
    assert.strictEqual(replay.meta.context.percent, 1); assert.strictEqual(replay.meta.commands[0].name, 'init'); ok('meta carries context usage and slash commands');

    // Queue: a message sent during a turn waits and runs next.
    await api('POST', `/v1/sessions/${s.id}/send`, { clientMsgId: 'c2', text: 'slow one' });
    const q = await api('POST', `/v1/sessions/${s.id}/send`, { clientMsgId: 'c3', text: 'queued one' });
    assert.ok(q.queued); ok('follow-up during a turn is queued');
    const archive = (op, options = {}) => api('POST', '/v1/bix/lifecycle', { op, botId:'kid', sessionId:s.id, ...options });
    const activity = async bots => (await api('POST', '/v1/bix/activity', {bots})).sessions;
    const busyKid = await activity(['kid']);
    assert.ok(busyKid[0].items.some(t => t.id === 'c2' && t.status === 'running'));
    assert.ok(busyKid[0].items.some(t => t.id === 'c3' && t.status === 'queued'));
    await assert.rejects(archive('release'), /还有任务/);
    ok('queued and running work is shown and cannot be archived');
    await new Promise((r) => setTimeout(r, 300));
    await api('POST', `/v1/sessions/${s.id}/interrupt`, { dropQueue: false });
    const t2 = await waitFor(s.id, (e) => e.type === 'turn_end' && e.status === 'interrupted', t1.seq);
    ok('interrupt ends the running turn');
    const t3 = await waitFor(s.id, (e) => e.type === 'user' && e.clientMsgId === 'c3', t1.seq);
    await waitFor(s.id, turnEnd, t3.seq);
    ok('queued message runs after the interrupted turn');

    // Approval: edit asks; allow writes the file and reports it as changed.
    const s2 = await api('POST', '/v1/sessions', { engine: 'acp:fake', mode: 'default', botId: 'kid2', cwd: path.join(HOME, 'w2') });
    await api('POST', `/v1/sessions/${s2.id}/send`, { clientMsgId: 'e1', text: 'please edit' });
    const ap = await waitFor(s2.id, (e) => e.type === 'approval');
    assert.strictEqual(ap.hit.category, 'edit');
    await assert.rejects(archive('release', {botId:'kid2',sessionId:s2.id}), /还有任务/);
    const approval = await activity(['kid2']);
    assert.ok(approval.length === 1 && approval[0].items[0].status === 'approval');
    ok('child-scoped progress shows an approval without exposing other children');
    await api('POST', `/v1/sessions/${s2.id}/approve`, { requestId: ap.hit.requestId, optionId: 'ok' });
    const done2 = await waitFor(s2.id, turnEnd, ap.seq);
    assert.ok(fs.existsSync(path.join(HOME, 'w2', 'out.txt')));
    const files = done2.all.find((e) => e.type === 'files');
    assert.ok(files && files.changed.some((c) => c.path === 'out.txt' && c.kind === 'added')); ok('approval allow → file written and reported as changed');

    // read_only mode: the bridge rejects the edit without asking.
    await api('POST', `/v1/sessions/${s2.id}/settings`, { mode: 'read_only' });
    const before = (await api('GET', `/v1/sessions/${s2.id}/events?after=0`)).next;
    await api('POST', `/v1/sessions/${s2.id}/send`, { clientMsgId: 'e2', text: 'edit again' });
    const ro = await waitFor(s2.id, turnEnd, before);
    assert.ok(!ro.all.some((e) => e.type === 'approval')); assert.ok(ro.all.some((e) => e.type === 'message' && e.text.includes('not allowed'))); ok('read-only mode rejects writes without a prompt');

    fs.symlinkSync(FAKE,path.join(HOME,'w2','outside-link'));
    await api('POST','/v1/sessions/'+s2.id+'/send',{clientMsgId:'scope',text:'scope check'});
    await waitFor(s2.id,turnEnd,ro.seq);
    const getTurn = async (id,cid) => (await api('GET','/v1/sessions/'+id+'/turn?clientMsgId='+cid)).turn;
    const checked = await getTurn(s2.id,'scope');
    assert.ok(checked.text.includes('written by fake') && checked.text.includes('当前工作区'));
    ok('workspace files readable, external symlink refused');
    // Live cap = 2 here: a third live session puts the least recently used idle one to sleep.
    const s3 = await api('POST', '/v1/sessions', { engine: 'acp:fake', cwd: path.join(HOME, 'w3') });
    await api('POST', `/v1/sessions/${s3.id}/send`, { clientMsgId: 'x1', text: 'hi' });
    await waitFor(s3.id, turnEnd);
    const list = (await api('GET', '/v1/sessions')).sessions;
    assert.ok(list.filter((x) => x.live).length <= 2); assert.ok(list.some((x) => x.state === 'asleep')); ok('live process cap puts the oldest idle session to sleep');
    // A sleeping session wakes on the next message.
    const asleep = list.find((x) => x.state === 'asleep');
    const seq0 = asleep.lastSeq;
    await api('POST', `/v1/sessions/${asleep.id}/send`, { clientMsgId: 'wake1', text: 'hi again' });
    await waitFor(asleep.id, turnEnd, seq0);
    ok('asleep session wakes on send');

    // Sub-agent run: no human watching, so an edit the mode does not cover is rejected; accept_edits allows it.
    const run1 = await api('POST', '/v1/run', { engine: 'acp:fake', prompt: 'edit please', cwd: path.join(HOME, 'w4'), timeoutSec: 60 });
    assert.strictEqual(run1.status, 'completed'); assert.ok(run1.text.includes('not allowed')); ok('sub-agent run rejects unapproved edits');
    const run2 = await api('POST', '/v1/run', { engine: 'acp:fake', prompt: 'edit please', mode: 'accept_edits', cwd: path.join(HOME, 'w5'), timeoutSec: 60 });
    assert.ok(run2.text.includes('edited.')); assert.ok(run2.filesChanged.some((c) => c.path === 'out.txt')); ok('sub-agent run in accept_edits edits and reports files');

    // Agent-to-agent dispatch: the message carries who sent it, and the sender can wait for that turn.
    const s6 = await api('POST', '/v1/sessions', { engine: 'acp:fake', cwd: path.join(HOME, 'w6'), botId: 'b6', agentName: '研究员', instructions: '只用中文回答' });
    const sent = await api('POST', `/v1/sessions/${s6.id}/send`, { clientMsgId: 'from-main-1', text: 'hi from main', from: '主智能体' });
    assert.ok(sent.accepted);
    let turn;
    for (let k = 0; k < 10 && !(turn && turn.done); k++) turn = await api('GET', `/v1/sessions/${s6.id}/turn?clientMsgId=from-main-1&wait=3`);
    assert.ok(turn.done && turn.turn.text.includes('Hello from fake'));
    const ev6 = await api('GET', `/v1/sessions/${s6.id}/events?after=0`);
    assert.strictEqual(ev6.events.find((e) => e.type === 'user').from, '主智能体'); ok('dispatch marks the sender and the sender can wait for the turn result');
    const agentsMd = fs.readFileSync(path.join(HOME, 'w6', 'AGENTS.md'), 'utf8');
    assert.ok(agentsMd.includes('研究员') && agentsMd.includes('只用中文回答') && fs.existsSync(path.join(HOME, 'w6', 'CLAUDE.md')) && fs.existsSync(path.join(HOME, 'w6', 'GEMINI.md'))); ok('standing instructions written to AGENTS.md / CLAUDE.md / GEMINI.md');

    // Cloud computer without a key refuses to start; with a key the agent gets the bothive-computer MCP server.
    fs.mkdirSync(path.join(HOME, '.bothive-cli'), { recursive: true });
    fs.copyFileSync(path.join(__dirname, '..', 'app', 'src', 'main', 'assets', 'cli', 'bothive-computer-mcp.js'), path.join(HOME, '.bothive-cli', 'bothive-computer-mcp.js'));
    const s7 = await api('POST', '/v1/sessions', { engine: 'acp:fake', cwd: path.join(HOME, 'w7'), computer: { kind: 'cloud', machineId: 'm_abcdefghijklmnopqrstuvwxyz' } });
    await api('POST', `/v1/sessions/${s7.id}/send`, { clientMsgId: 'k1', text: 'hi' });
    const noKey = await waitFor(s7.id, turnEnd);
    assert.ok(noKey.hit.error.includes('InstaBox API Key')); ok('cloud computer needs an InstaBox key before it starts');
    await api('POST', '/v1/instabox/key', { apiKey: 'ibk_' + 'x'.repeat(52) });
    const mode = (fs.statSync(path.join(HOME, '.bothive-cli', 'instabox.json')).mode & 0o777).toString(8);
    assert.strictEqual(mode, '600'); ok('InstaBox key file is 0600');
    await api('POST', `/v1/sessions/${s7.id}/send`, { clientMsgId: 'k2', text: 'hi' });
    const withKey = await waitFor(s7.id, (e) => e.type === 'turn_end' && e.status === 'completed', noKey.seq);
    assert.ok(withKey.all.some((e) => e.type === 'message' && e.text.includes('mcp:bothive-computer'))); ok('cloud agent session gets the bothive-computer MCP server');
    assert.ok(fs.readFileSync(path.join(HOME, 'w7', 'AGENTS.md'), 'utf8').includes('computer_exec')); ok('cloud agent instructions say to use computer_* tools');
    await api('POST', `/v1/sessions/${s7.id}/send`, { clientMsgId: 'k3', text: 'edit please' });
    const cloudEdit = await waitFor(s7.id, (e) => e.type === 'turn_end' && e.status === 'completed', withKey.seq);
    assert.ok(cloudEdit.all.some((e) => e.type === 'message' && e.text.includes('not allowed')) && !fs.existsSync(path.join(HOME, 'w7', 'out.txt'))); ok('cloud agent cannot edit local files');

    // Hive: the main agent's session gets the bothive-hive MCP server; its calls reach the app over the bridge.
    fs.copyFileSync(path.join(__dirname, '..', 'app', 'src', 'main', 'assets', 'cli', 'bothive-hive-mcp.js'), path.join(HOME, '.bothive-cli', 'bothive-hive-mcp.js'));
    const s9 = await api('POST', '/v1/sessions', { engine: 'acp:fake', cwd: path.join(HOME, 'wrong-shared-w9'), botId: 'agent', agentName: '主智能体',
      computer: { kind: 'cloud', machineId:'m_fakebox' }, hive: true });
    await api('POST', `/v1/sessions/${s9.id}/send`, { clientMsgId: 'h1', text: 'hi' });
    assert.equal(s9.cwd, path.join(HOME, 'w9'));
    assert.equal(s9.computer.kind, 'local');
    const attempts = await api('POST', '/v1/sessions/' + s9.id + '/settings', {computer:{kind:'cloud',machineId:'m_fakebox'}});
    assert.equal(attempts.computer.kind, 'local');
    ok('device Agent uses its separate configured workspace and cannot be routed to cloud');
    const hv = await waitFor(s9.id, (e) => e.type === 'turn_end' && e.status === 'completed');
    assert.ok(hv.all.some((e) => e.type === 'message' && e.text.includes('mcp:bothive-hive')), 'hive mcp registered'); ok('main agent session gets the bothive-hive MCP server');
    assert.ok(fs.readFileSync(path.join(HOME, 'w9', 'AGENTS.md'), 'utf8').includes('bot_send')); ok('main agent instructions mention the hive tools');
    const tokFile = path.join(HOME, '.bothive-cli', 'hive', s9.id + '.token');
    assert.strictEqual((fs.statSync(tokFile).mode & 0o777).toString(8), '600'); ok('hive token file is 0600');
    const s1meta = (await api('GET', `/v1/sessions/${s9.id}/events?after=999999`)).meta;
    assert.ok(!JSON.stringify(s1meta).includes(fs.readFileSync(tokFile, 'utf8').trim())); ok('hive token is not in session meta');
    const bad = await fetch(`http://127.0.0.1:${port}/v1/hive/call`, { method: 'POST', headers: { 'Content-Type': 'application/json', 'X-Hive-Token': 'x'.repeat(48) }, body: JSON.stringify({ sessionId: s9.id, tool: 'bot_list' }) });
    assert.strictEqual(bad.status, 401);
    const bad2 = await fetch(`http://127.0.0.1:${port}/v1/hive/call`, { method: 'POST', headers: { 'Content-Type': 'application/json', Authorization: 'Bearer ' + TOKEN }, body: JSON.stringify({ sessionId: s9.id, tool: 'bot_list' }) });
    assert.strictEqual(bad2.status, 401); ok('hive call needs the session token (bridge token alone is not enough)');
    const mcpOut = await new Promise((resolve) => {
      const p = spawn(process.execPath, [path.join(HOME, '.bothive-cli', 'bothive-hive-mcp.js'), s9.id, tokFile, String(port)], { env: { HOME, PATH: process.env.PATH } });
      let out = '';
      p.stdout.on('data', (d) => { out += d; if (out.trim().split('\n').length >= 3) p.kill(); });
      p.on('close', () => resolve(out.trim().split('\n').map((l) => JSON.parse(l))));
      for (const m of [{ jsonrpc: '2.0', id: 1, method: 'initialize', params: {} }, { jsonrpc: '2.0', id: 2, method: 'tools/list' }, { jsonrpc: '2.0', id: 3, method: 'tools/call', params: { name: 'bot_send', arguments: { bot: '研究员', message: '查一下' } } }]) p.stdin.write(JSON.stringify(m) + '\n');
      (async () => {
        for (let k = 0; k < 20; k++) {
          const pend = await api('GET', '/v1/hive/pending?wait=2');
          if (pend.calls.length) {
            const c = pend.calls[0];
            assert.strictEqual(c.tool, 'bot_send'); assert.strictEqual(c.botId, 'agent'); assert.strictEqual(c.args.bot, '研究员');
            await api('POST', `/v1/hive/${c.id}/result`, { text: '「研究员」完成了', isError: false });
            return;
          }
        }
      })();
    });
    const byId = Object.fromEntries(mcpOut.map((m) => [m.id, m]));
    assert.strictEqual(byId[1].result.serverInfo.name, 'bothive-hive');
    assert.deepStrictEqual(byId[2].result.tools.map((t) => t.name), ['bot_list', 'bot_create', 'bot_send', 'bot_status', 'bot_cancel']);
    assert.strictEqual(byId[3].result.content[0].text, '「研究员」完成了'); ok('hive tool call round-trips MCP → bridge → app → MCP');

    // Per-engine / per-agent proxy: an engine override applies to that engine only; an agent override wins.
    await api('POST', '/v1/net', { engines: { 'acp:fake': { mode: 'custom', url: 'http://127.0.0.1:9' } }, agents: { b6: { mode: 'none' } } });
    const ne = await api('GET', '/v1/netcheck?engine=acp:fake&probe=0');
    assert.strictEqual(ne.proxyConfigured, false); assert.strictEqual(ne.engines[0].source, 'engine'); assert.strictEqual(ne.engines[0].proxyReachable, false); assert.strictEqual(ne.engines[0].exitIp, '');
    ok('netcheck reports the effective proxy per engine');
    const s10 = await api('POST', '/v1/sessions', { engine: 'acp:fake', cwd: path.join(HOME, 'w10') });
    await api('POST', `/v1/sessions/${s10.id}/send`, { clientMsgId: 'n1', text: 'hi' });
    const off10 = await waitFor(s10.id, turnEnd);
    assert.ok(off10.hit.status === 'failed' && off10.hit.error.includes('保持离线')); ok('kill-switch applies to the engine\'s own proxy');
    const s11 = await api('POST', '/v1/sessions', { engine: 'acp:fake', cwd: path.join(HOME, 'w11'), botId: 'b6' });
    await api('POST', `/v1/sessions/${s11.id}/send`, { clientMsgId: 'n2', text: 'hi' });
    const on11 = await waitFor(s11.id, turnEnd);
    assert.strictEqual(on11.hit.status, 'completed'); ok('an agent override (none) wins over the engine override');
    await api('POST', '/v1/net', { engines: {}, agents: {} });

    const on11meta=(await api('GET','/v1/sessions/'+s11.id+'/events?after=0')).meta.resumeId;
    const route11 = '/v1/sessions/'+s11.id;
    await assert.rejects(api('POST',route11+'/send',{clientMsgId:'retry',text:' '}),/消息为空/);
    await api('POST',route11+'/send',{clientMsgId:'retry',text:'slow'});
    await waitFor(s11.id,e=>e.type==='turn_start',on11.seq);
    await api('POST',route11+'/settings',{instructions:'updated profile'});
    await api('POST',route11+'/send',{clientMsgId:'drop',text:'queued'});
    await api('POST',route11+'/interrupt',{dropQueue:true});
    const interrupted=await waitFor(s11.id,e=>e.type==='turn_end'&&e.clientMsgId==='retry',on11.seq);
    assert.equal((await getTurn(s11.id,'drop')).status,'interrupted');
    assert(interrupted.all.some(e=>e.type==='turn_end'&&e.clientMsgId==='drop'&&e.status==='interrupted'));
    ok('invalid message can be retried and cancelled queue reports interruption');
    await api('POST',route11+'/send',{clientMsgId:'fresh',text:'hi'});
    await waitFor(s11.id,e=>e.type==='turn_end'&&e.clientMsgId==='fresh',interrupted.seq);
    assert.notEqual((await api('GET',route11+'/events?after=0')).meta.resumeId,on11meta);
    ok('changed settings restart the adapter on next turn');
    // Kill-switch: a configured but unreachable proxy keeps engines offline.
    const net = await api('GET', '/v1/netcheck?probe=0');
    assert.strictEqual(net.proxyConfigured, false);
    assert.ok(fs.existsSync(path.join(HOME, '.bothive', 'engines', 'acp_fake'))); ok('each engine runs with its own HOME');
    const hud = await api('GET', '/v1/hud');
    assert.ok(Array.isArray(hud.needsYou) && Array.isArray(hud.working)); ok('HUD endpoint answers');

    const main = await api('POST', '/v1/sessions', {engine:'acp:fake', cwd:path.join(HOME, 'main'), bixRoot:true, botId:'root'});
    await assert.rejects(archive('release', {botId:'root',sessionId:main.id}), /主 Bot/);
    await assert.rejects(archive('release', {botId:'agent'}), /无效/);
    await assert.rejects(archive('release', {sessionId:s2.id}), /归属/);
    await assert.rejects(archive('release', {idleBefore:1}), /最近使用/);
    ok('root, legacy shared session and recent activity are protected');
    const hist = (await activity(['kid']))[0].items;
    assert.ok(hist.some(t => t.id === 'c1' && t.status === 'completed' && t.output.includes('Hello from fake')));
    assert.ok(hist.some(t => t.id === 'c2' && t.status === 'interrupted' && t.ended >= t.at));
    assert.ok((await activity(['kid2']))[0].items.some(t => t.files.includes('out.txt')));
    await archive('release'); assert.strictEqual((await activity(['kid'])).length, 0);
    await assert.rejects(api('POST', '/v1/sessions/'+s.id+'/send', {text:'unexpected'}), /404/);
    assert.ok(!(await api('GET','/v1/sessions')).sessions.some(r => r.id === s.id));
    await assert.rejects(api('POST','/v1/sessions',{botId:'kid',engine:'acp:fake'}),/已释放/);
    ok('archived id is hidden from direct session access and cannot be duplicated');
    await archive('restore');
    assert.deepStrictEqual((await activity(['kid']))[0].items,hist);
    assert.strictEqual((await activity(['kid']))[0].live,false);
    ok('release hides the child, restore returns the same real turns and files without resuming');
    await archive('release'); await archive('expire');
    const disk = sid => path.join(HOME,'.bothive-cli','sessions',sid+'.json');
    assert.ok(!fs.existsSync(disk(s.id)) && fs.existsSync(disk(s2.id)) && fs.existsSync(disk(main.id)));
    ok('expiry removes only the owned session file');


    {
      // Free the fixture's previous protected Agent slot (test cap is 2, Android cap is 4).
      await api('POST','/v1/sessions/'+s9.id+'/sleep');
      const parent = await api('POST', '/v1/sessions', {engine:'acp:fake', cwd:path.join(HOME, 'bix-owner'), bixRoot:true, botId:'bix-owner'});
      const sendFrom = '/v1/sessions/'+parent.id+'/send';
      const manual = (lane, model, effort) => ({lane,model,effort,labelEffort:effort});
      const first = await api('POST',sendFrom,{clientMsgId:'spoken-native',text:'hello slow',botId:'bix-owner',
        selection:manual('dialogue','fake-flash','high')});
      assert.equal(first.accepted,true);
      const before = await waitFor(parent.id,e=>e.type==='turn_start');
      assert.equal((await activity(['bix-owner']))[0].items.some(x=>x.id==='spoken-native'),false);
      const queue = await api('POST',sendFrom,{clientMsgId:'manual-native-task',text:'inspect sample',botId:'bix-owner',
        selection:manual('task','fake-pro','low')});
      assert.equal(queue.queued,true);
      const dup = await api('POST',sendFrom,{clientMsgId:'manual-native-task',text:'different',botId:'bix-owner',
        selection:manual('task','fake-flash','high')});
      assert.equal(dup.duplicate,true);
      assert.equal((await activity(['bix-owner']))[0].items.find(x=>x.id==='manual-native-task').model,'fake-pro');
      await assert.rejects(api('POST',sendFrom,{clientMsgId:'wrong-owner',text:'no',botId:'elsewhere',
        selection:manual('task','fake-pro','low')}),/当前 Bot 会话/);
      await assert.rejects(api('POST','/v1/sessions/'+s9.id+'/send',{clientMsgId:'not-device',text:'no',
        selection:manual('task','fake-pro','low')}),/当前 Bot 会话/);
      const trace = await waitFor(parent.id,e=>e.type==='turn_end'&&e.status==='completed'&&e.seq>before.seq,before.seq);
      assert.ok(trace.all.some(e=>e.type==='message' && e.text.includes('fake-flash/high/default')));
      const next = await waitFor(parent.id,turnEnd,trace.seq);
      assert.ok(next.all.some(e=>e.type==='message' && e.text.includes('fake-pro/low/default')));
      const homeToken = path.join(HOME,'.bothive-cli','hive',parent.id+'.token');
      assert.ok(!fs.existsSync(homeToken),'Bix must not register old delegation tooling');
      const retired = await new Promise((resolve,reject)=>{
        const script=path.join(path.dirname(BRIDGE),'bothive-hive-mcp.js');
        const p=spawn(process.execPath,[script,parent.id,homeToken,String(port),'bix'], {env:{HOME,PATH:process.env.PATH}});
        let buffer='';p.stdout.on('data',d=>{buffer+=d.toString(); if(buffer.trim().split(String.fromCharCode(10)).length>=2){p.kill();resolve(buffer.trim().split(String.fromCharCode(10)).map(x=>JSON.parse(x)));}});
        p.on('error',reject);
        for(const x of [
          {jsonrpc:'2.0',id:1,method:'tools/list'},
          {jsonrpc:'2.0',id:2,method:'tools/call',params:{name:'bix_delegate',arguments:{name:'old',task:'not allowed'}}}
        ])p.stdin.write(JSON.stringify(x)+String.fromCharCode(10));
      });
      assert.deepEqual(retired.find(x=>x.id===1).result.tools,[]);
      assert.equal(retired.find(x=>x.id===2).result.isError,true);
      const noDelegation = await fetch('http://127.0.0.1:'+port+'/v1/hive/call',{method:'POST',headers:{Authorization:'Bearer '+TOKEN,'Content-Type':'application/json'},body:JSON.stringify({sessionId:parent.id,tool:'bix_delegate',arguments:{name:'fake',task:'fake'}})});
      assert.equal(noDelegation.status,401);
      const act = (await activity(['bix-owner']))[0].items;
      assert.equal(act.find(x=>x.id==='manual-native-task').model,'fake-pro');
      assert.equal(act.find(x=>x.id==='manual-native-task').effort,'low');
      assert.equal(act.some(x=>x.id==='spoken-native'),false);
      const rejected = await api('POST',sendFrom,{clientMsgId:'unadvertised',text:'never default',selection:manual('task','unsupported','low')});
      assert.equal(rejected.accepted,true);
      const stopped = await waitFor(parent.id,turnEnd,next.seq);
      assert.equal(stopped.hit.status,'failed');
      assert.ok(!stopped.all.some(e=>e.type==='turn_start'));
      ok('single ACP session pins real dialogue/task models, rejects failed model and owner changes, retired Bix tool denied');
      const pinnedId = 'bix_19a88888-1234-4321-9000-abcdef012345';
      const pinned = await api('POST','/v1/bix/task', {primary:parent.id,botId:'bix-owner',clientMsgId:pinnedId,
        text:'inspect sample only',model:'fake-flash',effort:'high',labelEffort:'high'});
      const pinnedEnd = await waitFor(pinned.sessionId, turnEnd);
      assert.equal(pinnedEnd.hit.status,'completed');
      assert.ok(pinnedEnd.all.some(e=>e.type==='message' && e.text.includes('fake-flash/high/default')));
      const pinnedRow = (await activity(['bix-owner'])).find(r=>r.id===pinned.sessionId).items.find(r=>r.id===pinnedId);
      assert.equal(pinnedRow.model,'fake-flash'); assert.equal(pinnedRow.effort,'high');
      ok('Bix worker really receives the pinned model and advertised reasoning independent of chat');

    }

    // Second bridge with a dead proxy: nothing starts, nothing goes direct.
    const b2 = spawn(process.execPath, [BRIDGE], { env: { HOME, BRIDGE_PORT: '0', BRIDGE_TOKEN: TOKEN, PATH: process.env.PATH, BOTHIVE_PROXY: 'http://127.0.0.1:9', HTTPS_PROXY: 'http://127.0.0.1:9' }, stdio: ['ignore', 'pipe', 'inherit'] });
    const port2 = await new Promise((res) => b2.stdout.on('data', (d) => { const m = /BRIDGE_READY (\d+)/.exec(String(d)); if (m) res(parseInt(m[1], 10)); }));
    const keep = port; port = port2;
    try {
      await api('POST', '/v1/bix/roster', {released:['kid2']});
      assert.strictEqual((await activity(['kid2'])).length, 0);
      await assert.rejects(api('POST', '/v1/bix/roster', {released:['root']}), /仍在使用/);
      await api('POST','/v1/bix/lifecycle',{op:'restore',botId:'kid2'});
      assert.ok((await activity(['kid2']))[0].items.some(t => t.files.includes('out.txt')));
      ok('fresh bridge re-applies released roster before chat, and retains child history');
      const n2 = await api('GET', '/v1/netcheck?probe=0');
      assert.strictEqual(n2.proxyConfigured, true); assert.strictEqual(n2.proxyReachable, false); assert.strictEqual(n2.exitIp, '');
      const s8 = await api('POST', '/v1/sessions', { engine: 'acp:fake', cwd: path.join(HOME, 'w8') });
      await api('POST', `/v1/sessions/${s8.id}/send`, { clientMsgId: 'p1', text: 'hi' });
      const off = await waitFor(s8.id, turnEnd);
      assert.ok(off.hit.status === 'failed' && off.hit.error.includes('保持离线')); ok('proxy set but unreachable → engine stays offline (kill-switch)');
    } finally { port = keep; b2.kill('SIGTERM'); }
    console.log(`\n${passed} checks passed`);
  } catch (e) {
    console.error('FAIL', e.stack || e);
    process.exitCode = 1;
  } finally {
    bridge.kill('SIGTERM');
    setTimeout(() => { try { fs.rmSync(HOME, { recursive: true, force: true }); } catch (_) {} process.exit(); }, 800);
  }
})();
