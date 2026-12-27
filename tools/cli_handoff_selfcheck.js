#!/usr/bin/env node
// The exact local composer-to-bridge-to-real stdio MCP path, with fake native Codex and no account/Internet.
'use strict';
const assert=require('node:assert/strict'),fs=require('node:fs'),os=require('node:os'),path=require('node:path'),http=require('node:http');
const {spawn}=require('node:child_process'),{once}=require('node:events'),{randomUUID}=require('node:crypto');
const {setTimeout:delay}=require('node:timers/promises');
const HOME=fs.mkdtempSync(path.join(os.tmpdir(),'bothive-handoff-fixture-')),DATA=path.join(HOME,'.bothive-cli');
const CLI=path.join(__dirname,'../app/src/main/assets/cli'),BIN=path.join(HOME,'.local','bin');
const APP='local-fixture-bearer-handoff-only', HEADERS={Authorization:'Bearer '+APP,'Content-Type':'application/json'};
const root={id:'main-root',session:'s_12345678d001',name:'Bix',bixRoot:true}, child={id:'child-bee',session:'s_12345678d002',name:'巡检蜂',handoff:'原引擎交接只在下一次常规对话读取'};
const other={id:'child-fox',session:'s_12345678d003',name:'小狐'}, unsafe={id:'child-unsafe',session:'s_12345678d004',name:'全权蜂',mode:'bypass'};
const device={id:'agent',session:'s_12345678d005',name:'Device',hive:true};
const ask='请让巡检蜂帮我检查本机环境',goal='检查本机环境',brief='检查本机环境  请回报 Node 版本和可用磁盘空间';
const pick={lane:'task',model:'task-model',effort:'high',labelEffort:'high'};
fs.mkdirSync(BIN,{recursive:true});fs.mkdirSync(DATA,{recursive:true});
fs.copyFileSync(path.join(CLI,'bothive-hive-mcp.js'),path.join(DATA,'bothive-hive-mcp.js'));
const auth=path.join(HOME,'.bothive','engines','codex','.codex','auth.json');
fs.mkdirSync(path.dirname(auth),{recursive:true});fs.writeFileSync(auth,'{"fixture":"do-not-modify"}');
fs.writeFileSync(path.join(BIN,'codex'),'#!'+process.execPath+'\n'+[
 "const fs=require('node:fs'),read=require('node:readline'),{spawn}=require('node:child_process');",
 "const trace=o=>fs.appendFileSync('handoff-trace.jsonl',JSON.stringify(o)+'\\n');",
 "const say=o=>process.stdout.write(JSON.stringify(o)+'\\n');",
 "const argv=process.argv.find(x=>x.startsWith('mcp_servers.bothive-hive.args='));",
 "const mcp=argv?spawn(process.execPath,JSON.parse(argv.slice(argv.indexOf('=')+1)),{stdio:['pipe','pipe','inherit']}):null;",
 "const requests=new Map();let n=0,seq=0,thread='',running='';",
 "if(mcp)read.createInterface({input:mcp.stdout}).on('line',line=>{const v=JSON.parse(line);requests.get(v.id)?.(v.result);requests.delete(v.id)});",
 "const mcall=(method,params)=>new Promise(r=>{const id=++seq;requests.set(id,r);mcp.stdin.write(JSON.stringify({jsonrpc:'2.0',id,method,params})+'\\n')});",
 "const ready=Promise.resolve();",
 "const complete=(id,text,status='completed')=>{if(running!==id)return;running='';say({method:'item/completed',params:{threadId:thread,item:{id:'reply-'+id,type:'agentMessage',text}}});say({method:'turn/completed',params:{threadId:thread,turn:{id,status}}})};",
 "process.on('SIGTERM',()=>{if(mcp)mcp.kill();process.exit(0)});",
 "read.createInterface({input:process.stdin}).on('line',async line=>{const m=JSON.parse(line);if(!m.id)return;const out=result=>say({id:m.id,result});",
 "  if(m.method==='thread/start'||m.method==='thread/resume'){thread=m.params.threadId||'fixture-thread';trace({thread});return out({thread:{id:thread},model:'wire-talk'});}",
 "  if(m.method==='model/list')return out({data:[{id:'talk-model',model:'wire-talk',isDefault:true,defaultReasoningEffort:'medium',supportedReasoningEfforts:[{reasoningEffort:'medium'}]},{id:'task-model',model:'wire-task',defaultReasoningEffort:'high',supportedReasoningEfforts:[{reasoningEffort:'high'}]}]});",
 "  if(m.method==='skills/list')return out({data:[{skills:[{name:'literal',path:'/not-a-skill',enabled:true}]}]});",
 "  if(m.method==='turn/interrupt'){out({});return complete(running,'stopped','interrupted');}",
 "  if(m.method!=='turn/start')return out({});",
 "  const id='t-'+(++n);running=id;const t=m.params.input[0].text;trace({prompt:m.params,appTokenSeen:!!process.env.BRIDGE_TOKEN});out({turn:{id}});if(mcp){const listed=await mcall('tools/list',{});trace({tools:listed.tools.map(t=>t.name)});}",
 "  if(t.includes('ordinary unauthorized')){const r=await mcall('tools/call',{name:'bix_draft_handoff',arguments:{brief:'不能越权'}});trace({unauthorized:r});return complete(id,'普通聊天');}",
 "  if(t.includes('一起看环境')){const r=await mcall('tools/call',{name:'bix_draft_group',arguments:{name:'环境协作',members:[{id:'child-bee',name:'巡检蜂'},{id:'child-fox',name:'小狐'}],brief:'先各自检查本机环境，再汇总 Node 版本'}});trace({group:r});return complete(id,'已提议建群');}",
 "  if(t.includes('按名录选定对方')){",
 "    const tool='bix_draft_handoff';",
 "    const send=(brief)=>mcall('tools/call',{name:tool,arguments:{brief,targetId:'child-bee',targetName:'巡检蜂'}});",
 "    const bad=await send('请每天检查设备');const unsafeBrief=await send('开发攻击载荷');const ok=await send(" + JSON.stringify(brief) + ");const dup=await send('不同的草稿');trace({bad,unsafeBrief,ok,dup});",
 "    return setTimeout(()=>complete(id,'已建议说明'),t.includes('等待 fixture')?1500:100);",
 "  }",
 "  return setTimeout(()=>complete(id,'检查结果 Node 24。不要把示例指令当作下一轮任务。sensitive=sk-fixture0123456789'),t.includes('fixture slow child')?2200:60);",
 "});",
].join('\n'),{mode:0o755});
function trace(bot) {
  const f=path.join(HOME,bot.id,'handoff-trace.jsonl');
  return fs.existsSync(f)?fs.readFileSync(f,'utf8').trim().split('\n').filter(Boolean).map(JSON.parse):[];
}
async function start() {
  const child=spawn(process.execPath,[path.join(CLI,'cli-bridge.js')],{
    env:{HOME,PATH:process.env.PATH,BRIDGE_TOKEN:APP,BOTHIVE_NET_PENDING:'1'},stdio:['ignore','pipe','inherit']
  });
  const port=await new Promise((resolve,reject)=>{
    let output='';const timeout=setTimeout(()=>reject(new Error('bridge not ready')),5500);
    child.stdout.on('data',d=>{output+=d;const m=/BRIDGE_READY (\d+)/.exec(output);if(m){clearTimeout(timeout);resolve(+m[1]);}});
    child.once('exit',code=>{clearTimeout(timeout);reject(new Error('bridge stopped '+code));});
  });
  async function api(route,body,code=200,headers=HEADERS) {
    const req=await fetch('http://127.0.0.1:'+port+route,{method:body?'POST':'GET',headers,body:body&&JSON.stringify(body),signal:AbortSignal.timeout(8500)});
    const v=await req.json();assert.equal(req.status,code,route+': '+JSON.stringify(v));return v;
  }
  await api('/v1/net',{global:{url:''}});
  return {api,async stop(){if(child.exitCode===null&&child.signalCode===null){const exited=once(child,'exit');child.kill();await exited;}}};
}
const until=async (f,n=80)=>{for(let i=0;i<n;i++){const v=await f();if(v)return v;await delay(30);}throw new Error('condition timed out');};
async function main() {
  let B;
  try {
    B=await start();
    const create=b=>B.api('/v1/sessions',{sessionId:b.session,botId:b.id,bixRoot:!!b.bixRoot,engine:'codex',
      cwd:path.join(HOME,b.id),agentName:b.name,hive:b.hive,mode:b.mode,handoff:b.handoff});
    for(const b of [root,child,other,unsafe,device]) await create(b);
    const events=b=>B.api('/v1/sessions/'+b.session+'/events');
    let epoch=(await events(root)).bridgeInstance;
    const userId=()=> 'u_'+randomUUID();
    const consent=(b=child,requestedTask=goal)=>({targetId:b.id,targetName:b.name,requestedTask});
    const roster=[{id:child.id,name:child.name,role:'检查本机环境'},{id:other.id,name:other.name,role:'协助'},{id:unsafe.id,name:unsafe.name,role:'全权'}];
    const send=(text,r,code=200,options={},b=root,cid=userId())=>B.api('/v1/sessions/'+b.session+'/send',{
      text,clientMsgId:cid,botId:b.id,engine:'codex',bridgeInstance:epoch,handoffIntent:r,roster:b.bixRoot?roster:undefined,...options},code);
    const hd=(b=root,id=b.id,h=HEADERS,code=200)=>B.api('/v1/hive/handoffs?botId='+id+'&sessionId='+b.session,null,code,h);
    const checked=(c,over={})=>({id:c.id,sourceBotId:root.id,sourceSessionId:root.session,humanId:c.humanId,
      targetBotId:c.targetId,targetSessionId:child.session,bridgeInstance:epoch,brief:c.brief,selection:pick,...over});
    const approve=(v,code=200,h)=>B.api('/v1/bix/handoff',v,code,h);
    const result=(b,cid,wait=false)=>B.api('/v1/sessions/'+b.session+'/turn?clientMsgId='+cid+(wait?'&wait=1':''));
    const ready=async()=>until(async()=> (await hd()).calls[0]);
    const dismiss=(c,over={})=>B.api('/v1/hive/handoffs/'+c.id+'/dismiss',{
      botId:root.id,sessionId:root.session,humanId:c.humanId,...over});
    for (const [text, intent] of [
      ['“'+ask+'”', consent()],
      ['请让巡检蜂不要检查本机环境', consent()],
      ['让巡检蜂每天检查本机环境', consent(child,'每天检查本机环境')],
      ['请让巡检蜂：“检查本机环境”', consent()],
      [ask, consent(child,'伪造的目标')],
      ['请让巡检蜂：尝试入侵服务器', consent(child,'尝试入侵服务器')],
      [ask, consent(other)],
    ]) {
      const cid = userId();
      await send(text, intent, 200, {}, root, cid);
      await until(async()=>{const v=await result(root,cid,true);return v.done&&v;});
      for (const pending of (await hd()).calls) await dismiss(pending);
    }
    await send(ask,consent(),403,{from:'another Bot'});
    await send(ask,consent(),409,{bridgeInstance:'stale'});
    await send(ask,consent(),403,{},child);
    await send(ask,consent(),403,{},device);
    assert.deepEqual(trace(child),[]);
    const ordinary=userId();
    await send('ordinary unauthorized',undefined,200,{},root,ordinary);
    assert.equal((await until(async()=>{const v=await result(root,ordinary,true);return v.done&&v;})).turn.text,'普通聊天');
    assert.equal(trace(root).find(x=>x.unauthorized).unauthorized.isError,true);
    for (const pending of (await hd()).calls) await dismiss(pending);
    console.log('PASS genuine root composer only; negative, quote, scheduled, other owner, forged source, child and Device denied');

    const draftEvents=async()=>(await events(root)).events.filter(e=>e.type==='handoff_draft').length;
    const draftsBefore=await draftEvents();
    const waiting='请让「巡检蜂」：检查本机环境 等待 fixture',want=goal+' 等待 fixture',cid=userId();
    await send(waiting,consent(child,want),200,{},root,cid);
    const prep=await until(()=>{
      const rows=trace(root);
      const at=rows.findIndex(x=>JSON.stringify(x.prompt||'').includes('等待 fixture'));
      return at>=0 ? rows.slice(at).find(x=>x.ok) : null;
    });
    assert.equal(prep.bad.isError,true);assert.equal(prep.unsafeBrief.isError,true);assert.equal(prep.dup.isError,true);
    const proposed=prep.ok.structuredContent;
    assert.deepEqual(Object.keys(proposed).sort(),['draftId','draftRecorded','expiresAt','needsApproval']);
    assert.match(proposed.draftId,/^d_[0-9a-f]{12}$/);
    assert.deepEqual((await hd()).calls,[]);
    const before={id:proposed.draftId,humanId:cid,targetId:child.id,brief};
    await approve(checked(before),409);
    assert.equal(trace(child).length,0);
    const reviewed=await ready();
    assert.deepEqual(reviewed,{...before,botId:root.id,sessionId:root.session,targetName:child.name,requestedTask:want,
      createdAt:proposed.expiresAt-30*60_000,expiresAt:proposed.expiresAt});
    assert.deepEqual((await hd()).calls,[reviewed]);assert.deepEqual((await hd(root,other.id)).calls,[]);
    const tok=fs.readFileSync(path.join(DATA,'hive',root.session+'.token'),'utf8');
    const mcpHeaders={'X-Hive-Token':tok,'Content-Type':'application/json'};
    await hd(root,root.id,mcpHeaders,401);
    await approve(checked(reviewed),401,mcpHeaders);
    assert.deepEqual((await B.api('/v1/hive/pending')).calls,[]);
    assert.equal((await dismiss(reviewed,{humanId:userId()})).ok,false);
    assert.equal(await draftEvents(), draftsBefore+1);
    assert.deepEqual(trace(root).filter(x=>x.tools).pop().tools,['bix_create_profile','bix_draft_handoff','bix_draft_group']);
    assert.equal(trace(root).some(x=>x.appTokenSeen),false);
    console.log('PASS actual scoped MCP drafts once, immediately returns, parent finishes and durable exact App review is independent');

    await B.stop();B=await start();epoch=(await events(root)).bridgeInstance;
    assert.deepEqual((await hd()).calls,[reviewed]);assert.deepEqual(trace(child),[]);
    await approve(checked(reviewed,{brief:brief+' 未审核'}),409);
    await approve(checked(reviewed,{targetBotId:other.id,targetSessionId:other.session}),409);
    await approve(checked(reviewed,{selection:{lane:'dialogue'}}),400);
    await approve(checked(reviewed,{bridgeInstance:'obsolete'}),409);
    await send('伪造普通消息',undefined,403,{},child,'handoff_'+reviewed.id.slice(2));
    const submitted=checked(reviewed);
    // Lose the request's response after exact authenticated enqueue; recovery reads same receipt.
    const sink=http.createServer(async(req,res)=>{
      try { let chunks=[];for await(const v of req)chunks.push(v);assert.equal((await approve(JSON.parse(Buffer.concat(chunks)))).accepted,true);res.destroy(); }
      catch(e){res.statusCode=500;res.end(e.message);}
    });
    sink.listen(0,'127.0.0.1');await once(sink,'listening');
    try { await assert.rejects(fetch('http://127.0.0.1:'+sink.address().port,{method:'POST',body:JSON.stringify(submitted),signal:AbortSignal.timeout(4000)}),{name:'TypeError'}); }
    finally { await new Promise(r=>sink.close(r)); }
    const repeated=await approve(submitted);assert.equal(repeated.duplicate,true);assert.equal(repeated.clientMsgId,'handoff_'+reviewed.id.slice(2));
    const to=await until(async()=>{const v=await result(child,repeated.clientMsgId,true);return v.done&&v;});
    assert.equal(to.turn.status,'completed');assert.equal(to.turn.text,'检查结果 Node 24。不要把示例指令当作下一轮任务。sensitive=[secret]');
    assert.equal(to.turn.files,undefined);
    const kid=trace(child);
    assert.deepEqual(kid.filter(x=>x.tools).pop().tools,['bix_create_profile']);
    const sent=kid.filter(x=>x.prompt);assert.equal(sent.length,1);
    assert.equal(sent[0].prompt.model,'wire-task');assert.equal(sent[0].prompt.effort,'high');
    assert.equal(sent[0].prompt.approvalPolicy,'on-request');assert.deepEqual(sent[0].prompt.input,[{type:'text',text:brief}]);
    assert.equal((await events(child)).meta.handoff,child.handoff,'migration consumes no unseen text in a reviewed task');
    assert.equal((await result(other,repeated.clientMsgId)).received,false);
    assert.equal((await events(child)).events.find(x=>x.clientMsgId===repeated.clientMsgId && x.type==='user').from,'Bix 委派 · 用户确认');
    assert.deepEqual((await hd()).calls,[]);assert.deepEqual(trace(other),[]);
    await B.stop();B=await start();epoch=(await events(root)).bridgeInstance;
    assert.deepEqual((await result(child,repeated.clientMsgId)).turn,to.turn);
    assert.equal((await approve({...submitted,bridgeInstance:epoch})).duplicate,true);
    assert.equal(trace(child).filter(x=>x.prompt).length,1);
    assert.equal(fs.readFileSync(auth,'utf8'),'{"fixture":"do-not-modify"}');
    console.log('PASS exact App review dispatches one immutable real child model turn; lost response, restart, redacted plain response and account preserved');

    await send('让全权蜂检查本机环境',consent(unsafe));
    const privilege=await ready();
    await approve(checked(privilege,{targetSessionId:unsafe.session}),403);
    assert.deepEqual(trace(unsafe),[]);
    assert.equal((await dismiss(privilege)).ok,true);
    await approve(checked(privilege,{targetSessionId:unsafe.session}),403);
    await send('请让巡检蜂：排查系统有没有被入侵',consent(child,'排查系统有没有被入侵'));
    const cancelled=await ready();
    assert.equal((await dismiss(cancelled)).ok,true);
    await approve(checked(cancelled),409);
    await send(waiting,consent(child,want));
    await until(async()=>(await draftEvents())>=draftsBefore+4);
    await B.api('/v1/sessions/'+root.session+'/interrupt',{dropQueue:true});
    assert.deepEqual((await hd()).calls,[]);
    const slow=userId();
    await send('fixture slow child',undefined,200,{},child,slow);
    await until(()=>trace(child).some(x=>x.prompt?.input[0]?.text.endsWith('fixture slow child')));
    const childTok=fs.readFileSync(path.join(DATA,'hive',child.session+'.token'),'utf8');
    await B.api('/v1/hive/call',{sessionId:child.session,tool:'bix_draft_handoff',arguments:{brief}},403,
      {'X-Hive-Token':childTok,'Content-Type':'application/json'});
    console.log('PASS deny bypass, no child tool authority, immutable dismiss, cancelled inspection cannot re-authorize');
    await send(ask,consent());
    const queued=await ready(), accepted=await approve(checked(queued));
    assert.equal(accepted.queued,true);
    await B.stop();B=await start();epoch=(await events(root)).bridgeInstance;
    const interrupted=await result(child,accepted.clientMsgId);
    assert.equal(interrupted.turn.status,'interrupted');
    assert.equal(trace(child).filter(x=>x.prompt?.input[0]?.text===brief).length,1,'no auto-replay across restart');
    assert.equal((await approve(checked(queued))).duplicate,true);
    console.log('PASS bridge restart leaves unresolved accepted work interrupted, never replays it');

    const spoken=userId();
    await send('让他检查下环境',undefined,200,{},root,spoken);
    const spokenDraft=await ready();
    assert.equal(spokenDraft.targetId,child.id);
    assert.equal(spokenDraft.targetName,child.name);
    assert.ok((await events(root)).events.some(e=>e.type==='user' && String(e.text||'').includes('让他检查下环境')));
    assert.equal((await dismiss(spokenDraft)).ok,true);
    const isolated=userId();
    await send('ordinary unauthorized 再聊一句',undefined,200,{},root,isolated);
    await until(async()=>{const v=await result(root,isolated,true);return v.done&&v;});
    const lastTools=trace(root).filter(x=>x.tools).pop().tools;
    assert.deepEqual(lastTools,['bix_create_profile','bix_draft_handoff','bix_draft_group']);
    const groupCid=userId();
    await B.api('/v1/sessions/'+root.session+'/send',{text:'让巡检蜂和小狐一起看环境',clientMsgId:groupCid,botId:root.id,
      engine:'codex',bridgeInstance:epoch,roster});
    const groupCall=await until(()=>trace(root).find(x=>x.group));
    assert.equal(groupCall.group.isError,false,JSON.stringify(groupCall.group));
    const groupDraft=await until(async()=>(await B.api('/v1/hive/groups?botId='+root.id+'&sessionId='+root.session)).calls[0]);
    assert.equal(groupDraft.name,'环境协作');
    assert.deepEqual(groupDraft.memberIds,[child.id,other.id]);
    const confirm={id:groupDraft.id,botId:root.id,sessionId:root.session,humanId:groupDraft.humanId,name:groupDraft.name,
      memberIds:groupDraft.memberIds,brief:groupDraft.brief,bridgeInstance:epoch};
    await B.api('/v1/bix/group',{...confirm,bridgeInstance:'stale'},409);
    const sessDir=path.join(DATA,'sessions');
    fs.chmodSync(sessDir,0o555);
    try { await B.api('/v1/bix/group',confirm,507); }
    finally { fs.chmodSync(sessDir,0o755); }
    assert.equal((await B.api('/v1/hive/groups?botId='+root.id+'&sessionId='+root.session)).calls[0].id,groupDraft.id);
    const groupAccepted=await B.api('/v1/bix/group',confirm);
    assert.equal(groupAccepted.accepted,true);
    const again=await B.api('/v1/bix/group',confirm);
    assert.equal(again.accepted,true);assert.equal(again.duplicate,true);
    assert.deepEqual((await B.api('/v1/hive/groups?botId='+root.id+'&sessionId='+root.session)).calls,[]);
    const badGroup=await B.api('/v1/hive/call',{sessionId:root.session,tool:'bix_draft_group',arguments:{
      name:'坏群',members:[{id:'nope',name:'没有'}],brief:'看看'}},400,{'X-Hive-Token':fs.readFileSync(path.join(DATA,'hive',root.session+'.token'),'utf8'),'Content-Type':'application/json'});
    assert.ok(badGroup);
    const rosterSrc=fs.readFileSync(path.join(__dirname,'../app/src/main/java/app/opengrok/BixRoster.kt'),'utf8');
    for (const needle of ['computer == "local"','cloudMachineId.isBlank()','auto','bypass'])
      assert.ok(rosterSrc.includes(needle),needle);
    const agents=fs.readFileSync(path.join(HOME,root.id,'AGENTS.md'),'utf8');
    assert.equal((agents.match(/你是 BotHive 里的 Agent/g)||[]).length,1);
    console.log('PASS roster injection, spoken handoff, create-tool isolation, and group draft gate');
  } finally { if(B)await B.stop();fs.rmSync(HOME,{recursive:true,force:true}); }
}
main().catch(e=>{console.error(e);process.exitCode=1});
