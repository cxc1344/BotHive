#!/usr/bin/env node
// Native Codex process boundary -> actual scoped MCP stdio -> actual bridge -> App review HTTP.
// An offline fake CLI supplies known native wire responses and never connects to a live account.
'use strict';
const assert = require('node:assert/strict');
const fs = require('node:fs'), os = require('node:os'), path = require('node:path');
const { spawn } = require('node:child_process');
const { once } = require('node:events');
const { randomUUID } = require('node:crypto');
const { setTimeout: delay } = require('node:timers/promises');
const HOME = fs.mkdtempSync(path.join(os.tmpdir(), 'bothive-profile-proof-'));
const DATA = path.join(HOME, '.bothive-cli');
const ASSETS = path.join(__dirname, '../app/src/main/assets/cli');
const APP = 'profile-fixture-local-app-token';
const ROOT = 'root-fixture', ROOT_SESSION = 's_123456781234', ROOT_THREAD = 'known-native-thread';
const CHILD = 'child-fixture', CHILD_SESSION = 's_123456781235';
const NAME = '青岫', INSTRUCTIONS = '把阅读材料整理成短摘要，不替别人发送消息。';
const DIRECT = '你自己建一个子 Bot，名字和长期指令由你来定';
const appHeaders = { Authorization: 'Bearer ' + APP, 'Content-Type': 'application/json' };
const good = { name: NAME, instructions: INSTRUCTIONS };
fs.mkdirSync(path.join(DATA, 'sessions'), { recursive: true });
fs.mkdirSync(path.join(HOME, '.local', 'bin'), { recursive: true });
fs.mkdirSync(path.join(HOME, 'existing'), { recursive: true });
fs.copyFileSync(path.join(ASSETS, 'bothive-hive-mcp.js'), path.join(DATA, 'bothive-hive-mcp.js'));
fs.writeFileSync(path.join(DATA, 'grants.json'), JSON.stringify({
  'bothive-hive': { bot_create: true, bix_delegate: true, bix_create_profile: true },
  'bothive-computer': { computer_read_file: false },
}));
fs.writeFileSync(path.join(DATA, 'sessions', ROOT_SESSION + '.json'), JSON.stringify({
  meta: { id: ROOT_SESSION, engine: 'codex', botId: ROOT, bixRoot: true, chatBinding: true, hive: true,
    cwd: path.join(HOME, 'existing'), resumeId: ROOT_THREAD, agentName: 'Bix' },
  seq: 1, log: [{ seq: 1, t: 1, type: 'assistant', text: 'preserved dialogue' }],
}));
fs.writeFileSync(path.join(HOME, '.local', 'bin', 'codex'), '#!' + process.execPath + '\n' +
  [
    "const fs=require('node:fs'),path=require('node:path'),read=require('node:readline'),{spawn}=require('node:child_process');",
    "const trace=o=>fs.appendFileSync(path.join(process.env.HOME,'create-probe.jsonl'),JSON.stringify(o)+'\\n');",
    "const args=process.argv.slice(2);trace({spawn:args});",
    "const sa=args.find(s=>s.startsWith('mcp_servers.bothive-hive.args='));",
    "const mcp=sa?spawn(process.execPath,JSON.parse(sa.slice(sa.indexOf('=')+1)),{stdio:['pipe','pipe','inherit']}):null;",
    "const pending=new Map();let seq=0;let turn=0;let thread='';let current='';",
    "const say=o=>process.stdout.write(JSON.stringify(o)+'\\n');",
    "if(mcp)read.createInterface({input:mcp.stdout}).on('line',line=>{const m=JSON.parse(line);const f=pending.get(m.id);if(f){pending.delete(m.id);f(m.result);}});",
    "const rpc=(method,params)=>{const id=++seq;const promise=new Promise(r=>pending.set(id,r));mcp.stdin.write(JSON.stringify({jsonrpc:'2.0',id,method,params})+'\\n');return{id,promise};};",
    "const ready=mcp?rpc('tools/list',{}).promise.then(x=>trace({scopeTools:x.tools.map(t=>t.name)})):Promise.resolve();",
    "const complete=(id,text,status='completed')=>{if(current!==id)return;current='';say({method:'item/completed',params:{threadId:thread,item:{id:'m-'+id,type:'agentMessage',text}}});say({method:'turn/completed',params:{threadId:thread,turn:{id,status}}});};",
    "process.on('SIGTERM',()=>{if(mcp)mcp.kill();process.exit(0)});",
    "read.createInterface({input:process.stdin}).on('line',async line=>{const x=JSON.parse(line);if(!x.id)return;const ack=r=>say({id:x.id,result:r});",
    "  if(x.method==='model/list')return ack({data:[{id:'fixture-choice',model:'wire-choice',isDefault:true,defaultReasoningEffort:'medium',supportedReasoningEfforts:[{reasoningEffort:'medium'},{reasoningEffort:'high'}]}]});",
    "  if(x.method==='thread/start'||x.method==='thread/resume'){thread=x.params.threadId||'fresh-session-thread';trace({thread});return ack({thread:{id:thread},model:'wire-choice'});}",
    "  if(x.method==='turn/interrupt'){ack({});return complete(current,'stopped','interrupted');}",
    "  if(x.method==='turn/start'){const id='t'+(++turn);current=id;trace({prompt:x.params});ack({turn:{id}});if(mcp){const listed=await rpc('tools/list',{}).promise;trace({scopeTools:listed.tools.map(t=>t.name)});}",
    "    if(!mcp)return complete(id,'no scoped MCP');",
    "    const invoke=rpc('tools/call',{name:'bix_create_profile',arguments:" + JSON.stringify(good) + "});",
    "    if(x.params.input[0].text.includes('取消测试')){setTimeout(()=>{mcp.stdin.write(JSON.stringify({jsonrpc:'2.0',method:'notifications/cancelled',params:{requestId:invoke.id}})+'\\n');complete(id,'tool cancelled','interrupted');},450);return;}",
    "    const answer=await invoke.promise;trace({toolResult:answer});",
    "    if(x.params.input[0].text.includes('保留本轮')){setTimeout(()=>complete(id,JSON.stringify(answer)),800);return;}",
    "    return complete(id,JSON.stringify(answer));",
    "  }",
    "  ack({data:[]});",
    "});",
  ].join('\n'), { mode: 0o755 });
async function main() {
  let bridge;
  let port;
  async function start() {
    bridge = spawn(process.execPath, [path.join(ASSETS, 'cli-bridge.js')], {
      env: { HOME, PATH: process.env.PATH, BRIDGE_TOKEN: APP, BOTHIVE_NET_PENDING: '1' },
      stdio: ['ignore', 'pipe', 'inherit'],
    });
    port = await new Promise((resolve,reject) => {
      let text = '';
      const timer = setTimeout(() => reject(new Error('bridge start timeout')),6000);
      bridge.stdout.on('data', data => {
        text += data;
        const m=/BRIDGE_READY (\d+)/.exec(text);
        if (m) { clearTimeout(timer); resolve(Number(m[1])); }
      });
      bridge.once('exit', code => { clearTimeout(timer); reject(new Error('bridge exited '+code)); });
    });
    await api('/v1/net',{global:{url:''}});
  }
  const readTrace = () => fs.readFileSync(path.join(HOME,'.bothive','engines','codex','create-probe.jsonl'),'utf8').trim().split('\n').map(JSON.parse);
  const token = id => fs.readFileSync(path.join(DATA,'hive',id+'.token'),'utf8');
  const raw = async (route, body, headers=appHeaders) => {
    const r=await fetch('http://127.0.0.1:'+port+route,{method:body?'POST':'GET',headers,body:body&&JSON.stringify(body), signal:AbortSignal.timeout(8000)});
    return { code:r.status, json:await r.json() };
  };
  const api = async (route,body,code=200,headers=appHeaders) => {
    const r=await raw(route,body,headers);
    assert.equal(r.code,code,route+' '+JSON.stringify(r.json));
    return r.json;
  };
  const tool = (id,tok,name,args,code=200) => api('/v1/hive/call',{sessionId:id,tool:name,arguments:args},code,{
    'X-Hive-Token':tok,'Content-Type':'application/json',
  });
  const userId = () => 'u_'+randomUUID();
  const base = c => ({ botId:c.botId, sessionId:c.sessionId, humanId:c.humanId });
  const reply = (c,b) => api('/v1/hive/'+c.id+'/result', {
    sourceBotId:c.botId, sessionId:c.sessionId, humanId:c.humanId, ...b,
  });
  const check = (c,over={}) => api('/v1/hive/'+c.id+'/check',{...base(c),...over});
  const profiles = (id=ROOT_SESSION,owner=ROOT,headers=appHeaders,code=200) =>
    api('/v1/hive/profiles?botId='+owner+'&sessionId='+id,null,code,headers);
  const onlyProfile = async (id=ROOT_SESSION,owner=ROOT) => {
    const r=await profiles(id,owner);
    assert.equal(r.calls.length,1,JSON.stringify(r));
    return r.calls[0];
  };
  const until = async (id,cid) => {
    for(let i=0;i<5;i++){
      const r=await api('/v1/sessions/'+id+'/turn?clientMsgId='+cid+'&wait=1');
      if(r.done)return r.turn;
    }
    throw new Error('turn did not end without App approval');
  };
  async function stop() {
    if(bridge && bridge.exitCode===null && bridge.signalCode===null) {
      const exited=once(bridge,'exit');bridge.kill('SIGTERM');await exited;
    }
  }
  try {
    await start();
    const boot = await api('/v1/sessions/'+ROOT_SESSION+'/events');
    let epoch=boot.bridgeInstance;
    assert.equal(boot.events[0].text,'preserved dialogue');
    assert.equal(boot.meta.hive,false);
    assert.deepEqual(await api('/v1/grants'),{
      'bothive-hive':{bot_create:true},'bothive-computer':{computer_read_file:false},
    });
    const send = (text,cid=userId(),over={},id=ROOT_SESSION,code=200) => api('/v1/sessions/'+id+'/send',
      {botId:id===ROOT_SESSION?ROOT:CHILD,engine:'codex',bridgeInstance:epoch,profileIntent:true,...(id===ROOT_SESSION?{roster:[]}:{}),
        selection:{lane:'dialogue',model:'fixture-choice',effort:'high',labelEffort:'high'},text,clientMsgId:cid,...over},code);
    const saved = {ok:true,isError:false,name:NAME,botId:'bix_fixture_saved',text:'fixture durable receipt'};
    const cid = userId();
    assert.equal((await send(DIRECT,cid)).accepted,true);
    // Crucial order: model/tool turn must complete before the App ever checks or approves anything.
    const done=await until(ROOT_SESSION,cid);
    assert.equal(done.status,'completed');
    const staged=JSON.parse(done.text).structuredContent;
    const c=await onlyProfile();
    assert.deepEqual(staged,{draftRecorded:true,needsApproval:true,draftId:c.id,name:NAME,expiresAt:c.expiresAt});
    assert.equal(staged.botId,undefined);
    assert.deepEqual([c.botId,c.sessionId,c.primarySessionId,c.humanId,c.humanRequest,c.hiveScope,c.tool,c.args],
      [ROOT,ROOT_SESSION,ROOT_SESSION,cid,DIRECT,'bix-profile','bix_create_profile',good]);
    assert.equal(c.expiresAt - c.createdAt,30*60*1000);
    assert.deepEqual((await onlyProfile()),c,'pending read does not consume approval');
    assert.deepEqual((await profiles(ROOT_SESSION,CHILD)).calls,[]);
    assert.deepEqual((await api('/v1/hive/pending')).calls,[],'Device poll must not consume Bix drafts');
    const trace=readTrace();
    assert.deepEqual(trace.filter(x=>x.scopeTools).pop().scopeTools,['bix_create_profile','bix_draft_handoff','bix_draft_group']);
    assert.equal(trace.find(x=>x.thread).thread,ROOT_THREAD);
    assert.ok(trace.find(x=>x.spawn).spawn.includes('mcp_servers.bothive-hive.tool_timeout_sec=35'));
    const sent=trace.find(x=>x.prompt).prompt;
    assert.equal(sent.model,'wire-choice');
    assert.equal(sent.effort,'high');
    assert.ok(sent.input[0].text.includes('记下不等于已经建好'));
    assert.equal(fs.statSync(path.join(DATA,'hive',ROOT_SESSION+'.token')).mode & 0o777,0o600);
    const rootTok=token(ROOT_SESSION);
    await profiles(ROOT_SESSION,ROOT,{'X-Hive-Token':rootTok},401);
    await api('/v1/hive/'+c.id+'/result',{ok:true},401,{'X-Hive-Token':rootTok,'Content-Type':'application/json'});
    await tool(ROOT_SESSION,rootTok,'bix_create_profile',good,400);
    await tool(ROOT_SESSION,rootTok,'bix_delegate',good,403);
    await tool(ROOT_SESSION,rootTok,'bot_send',{bot:CHILD,message:'NOT SENT'},403);
    assert.equal((await check(c,{botId:CHILD,commit:true})).pending,false);
    assert.equal((await check(c,{humanId:userId(),commit:true})).pending,false);
    assert.equal((await reply(c,saved)).ok,false,'no App confirm');
    assert.equal((await send(DIRECT+' 改名',cid)).duplicate,true);
    const first=await onlyProfile();
    assert.deepEqual(first,c);
    const extraId=userId();
    await send(DIRECT,extraId);
    assert.equal(JSON.parse((await until(ROOT_SESSION,extraId)).text).isError,true,'one pending draft per session');
    assert.equal((await api('/v1/sessions')).sessions.length,1,'draft cannot auto-start a second CLI or send work');
    console.log('PASS native model turn completes without waiting; exact consent draft persists and remains owner-bound');

    await stop();
    await start();
    epoch=(await api('/v1/sessions/'+ROOT_SESSION+'/events')).bridgeInstance;
    assert.notEqual(epoch,boot.bridgeInstance);
    assert.deepEqual(await onlyProfile(),c,'restart preserves the exact draft, not just its name');
    assert.equal((await api('/v1/sessions/'+ROOT_SESSION+'/events')).meta.state,'asleep');
    assert.equal((await send(DIRECT,cid)).duplicate,true,'restart did not revive prior human intake');
    assert.deepEqual((await check(c,{commit:true})).call,c);
    assert.equal((await check(c,{commit:true})).ok,false,'single App commit lease');
    assert.equal((await reply(c,{...saved,sourceBotId:CHILD})).ok,false);
    assert.equal((await reply(c,{...saved,botId:'agent'})).ok,false);
    assert.equal((await reply(c,saved)).ok,true);
    assert.equal((await reply(c,saved)).ok,false,'settled result cannot be replayed');
    assert.deepEqual((await profiles()).calls,[]);
    assert.equal((await api('/v1/sessions')).sessions.length,1,'app settlement neither spawns a CLI nor invokes parent');
    console.log('PASS exact user-origin draft survives bridge restart and can be approved once with all provider processes asleep');

    const noGrant=[
      ['不创建，先说说',{}],['请创建一个子 Bot 但先别创建',{}],
      ['Please create a child bot, but do not create it yet',{}],['别建',{}],['不要建个子 Bot',{}],['不要创建',{}],
    ];
    for (const [text,over] of noGrant) {
      const id=userId(); await send(text,id,over);
      const r=await until(ROOT_SESSION,id);
      assert.equal(JSON.parse(r.text).isError,true,text);
      assert.deepEqual((await profiles()).calls,[],text);
    }
    for (const text of ['我想要一个检查环境的助手','能不能帮我建个子 Bot','我需要个专门查日志的',
      '创建一个子 Bot 名称：灯塔；系统提示词：请不要创建文件。']) {
      const id=userId(); await send(text,id,{profileIntent:false});
      const r=await until(ROOT_SESSION,id);
      assert.equal(JSON.parse(r.text).isError,false,text+' '+r.text);
      const draft=await onlyProfile();
      assert.equal((await reply(draft,{isError:true,text:'测试不保存'})).ok,true);
    }
    await send(DIRECT,userId(),{from:'其他助手',selection:undefined},ROOT_SESSION,403);
    await send(DIRECT,userId(),{botId:CHILD,selection:undefined},ROOT_SESSION,403);
    await send(DIRECT,'m_agent_request',{selection:undefined},ROOT_SESSION,403);
    await send(DIRECT,userId(),{profileIntent:'true',selection:undefined},ROOT_SESSION,403);
    await send(DIRECT,userId(),{bridgeInstance:'bridge_stale',selection:undefined},ROOT_SESSION,409);
    console.log('PASS negative, other-agent, wrong owner, and stale-bridge input cannot create; colloquial root turns can draft');

    const originals=[
      ['你临时建一个然后让他试试检查环境','创建一个子 Bot',true],
      ['你临时建一个','你临时建一个',false],
      ['创建巡检蜂并对它说：'+'原'.repeat(3500),'创建子 Bot，名称：「巡检蜂」',true],
      ['创建巡检蜂并对它说：Bearer fixture-secret-credential-123','创建子 Bot，名称：「巡检蜂」',false],
    ];
    for(const [rawText,preview,relay] of originals) {
      const id=userId();
      await send(rawText,id);
      await until(ROOT_SESSION,id);
      const current=await onlyProfile();
      assert.equal(current.humanRequest,preview);
      assert.equal(current.relayOriginal,relay?rawText:undefined);
      assert.deepEqual((await check(current)).call,current);
      assert.equal((await reply(current,{isError:true,text:'测试不保存'})).ok,true);
      assert.deepEqual((await profiles()).calls,[]);
    }
    console.log('PASS exact temporary-child wording and full safe relay original survive review; no redacted/partial/credential payload can become a relay');

    await api('/v1/sessions',{sessionId:CHILD_SESSION,botId:CHILD,engine:'codex',cwd:path.join(HOME,'child')});
    const childCid=userId();
    await send('请新建一个子代理 名称你决定 保留本轮',childCid,{botId:CHILD,selection:undefined},CHILD_SESSION);
    let childDraftId;
    for(let i=0;i<80;i++){
      const trace=readTrace();
      const latest=trace.findLast(x=>x.toolResult?.structuredContent?.draftId && x.toolResult.structuredContent.draftId!==c.id);
      const wire=trace.findLast(x=>x.prompt);
      if (wire?.prompt.input[0].text.includes('保留本轮') && latest &&
          latest.toolResult.structuredContent.draftId!==childDraftId) {
        const state=JSON.parse(fs.readFileSync(path.join(DATA,'sessions',CHILD_SESSION+'.json'),'utf8'));
        if(state.profileDraft?.humanId===childCid) {childDraftId=state.profileDraft.id;break;}
      }
      await delay(10);
    }
    assert.ok(childDraftId);
    const childTok=token(CHILD_SESSION);
    assert.deepEqual((await profiles(CHILD_SESSION,CHILD)).calls,[],'own originating turn is still running');
    assert.equal((await check({id:childDraftId,botId:CHILD,sessionId:CHILD_SESSION,humanId:childCid},{commit:true})).ok,false);
    await tool(CHILD_SESSION,rootTok,'bix_create_profile',good,401);
    await tool(ROOT_SESSION,childTok,'bix_create_profile',good,401);
    await api('/v1/sessions/'+CHILD_SESSION+'/interrupt',{dropQueue:false});
    assert.equal((await until(CHILD_SESSION,childCid)).status,'interrupted');
    assert.deepEqual((await profiles(CHILD_SESSION,CHILD)).calls,[]);
    const invalidId=userId();
    await send('你临时建一个然后让他试试检查环境',invalidId,{botId:CHILD,selection:undefined},CHILD_SESSION);
    assert.equal(JSON.parse((await until(CHILD_SESSION,invalidId)).text).isError,true,'implicit root request is not child authority');
    const releasedOrigin=userId();
    await send(DIRECT,releasedOrigin,{botId:CHILD,selection:undefined},CHILD_SESSION);
    await until(CHILD_SESSION,releasedOrigin);
    const releasedDraft=await onlyProfile(CHILD_SESSION,CHILD);
    await api('/v1/bix/lifecycle',{botId:CHILD,sessionId:CHILD_SESSION,op:'release'});
    await api('/v1/bix/lifecycle',{botId:CHILD,sessionId:CHILD_SESSION,op:'restore'});
    assert.deepEqual((await profiles(CHILD_SESSION,CHILD)).calls,[]);
    assert.equal((await check(releasedDraft,{commit:true})).ok,false);
    console.log('PASS child owner isolated; running, cancelled and released/restored draft checks fail closed');

    const ttlId=userId();
    await send(DIRECT,ttlId);await until(ROOT_SESSION,ttlId);
    const ttlDraft=await onlyProfile();
    await stop();
    const rootFile=path.join(DATA,'sessions',ROOT_SESSION+'.json');
    const record=JSON.parse(fs.readFileSync(rootFile,'utf8'));
    record.profileDraft.createdAt-=31*60*1000;
    record.profileDraft.expiresAt-=31*60*1000;
    fs.writeFileSync(rootFile,JSON.stringify(record));
    await start();
    epoch=(await api('/v1/sessions/'+ROOT_SESSION+'/events')).bridgeInstance;
    assert.deepEqual((await profiles()).calls,[]);
    assert.equal((await check(ttlDraft,{commit:true})).ok,false);
    const missingProofId=userId();
    await send(DIRECT,missingProofId);await until(ROOT_SESSION,missingProofId);
    const missingProof=await onlyProfile();
    await stop();
    const unverified=JSON.parse(fs.readFileSync(rootFile,'utf8'));
    delete unverified.log.find(e=>e.type==='user' && e.clientMsgId===missingProofId).profileConsent;
    fs.writeFileSync(rootFile,JSON.stringify(unverified));
    await start();
    epoch=(await api('/v1/sessions/'+ROOT_SESSION+'/events')).bridgeInstance;
    assert.deepEqual((await profiles()).calls,[]);
    assert.equal((await check(missingProof,{commit:true})).ok,false);
    console.log('PASS expiry and a missing exact human consent marker never become restored approval authority');

    const helper=path.join(DATA,'bothive-hive-mcp.js');
    fs.rmSync(helper);
    const plainId=userId();
    await send('普通消息还是要能聊',plainId,{profileIntent:false});
    assert.equal((await until(ROOT_SESSION,plainId)).text,'no scoped MCP');
    const flaggedId=userId();
    await send(DIRECT,flaggedId);
    assert.equal((await until(ROOT_SESSION,flaggedId)).text,'no scoped MCP');
    fs.copyFileSync(path.join(ASSETS,'bothive-hive-mcp.js'),helper);
    const restoredId=userId();
    await send(DIRECT,restoredId);
    await until(ROOT_SESSION,restoredId);
    const restored=await onlyProfile();
    assert.equal(restored.humanId,restoredId);
    await reply(restored,{isError:true,text:'不建立'});
    console.log('PASS missing optional helper does not stop ordinary chat; restoration registers the same native context');
  } finally {
    await stop();
    fs.rmSync(HOME,{recursive:true,force:true});
  }
}
main().catch(e => { console.error(e); process.exitCode = 1; });
