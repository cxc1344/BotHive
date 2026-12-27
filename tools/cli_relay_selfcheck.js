#!/usr/bin/env node
// Exact App-only relay route through the real bridge into an offline fake native Codex runtime.
'use strict';
const assert = require('node:assert/strict');
const fs = require('node:fs'), path = require('node:path'), os = require('node:os'), http = require('node:http');
const { spawn } = require('node:child_process');
const { once } = require('node:events');
const { randomUUID } = require('node:crypto');
const { setTimeout: delay } = require('node:timers/promises');
const HOME = fs.mkdtempSync(path.join(os.tmpdir(),'bothive-relay-fixture-'));
const DATA = path.join(HOME,'.bothive-cli');
const BIN = path.join(HOME,'.local','bin');
const CLI = path.join(__dirname,'../app/src/main/assets/cli');
const APP = 'isolated-relay-app-bearer-only';
const ROOT = 'bix-12345678-123', API = 'bix-abcdef01-abc', CHILD = 'beta', NEXT = 'delta';
const RS = 's_123456789ab1', CS = 's_123456789ab2', NS = 's_123456789ab3';
const DEVICE = 's_123456789ab4', OLD_CHILD = 's_123456789ab5';
const APP_HEADERS = {Authorization:'Bearer '+APP,'Content-Type':'application/json'};
const selection = {lane:'task',model:'fixture-task',effort:'high',labelEffort:'high'};
const relayId = () => 'relay_' + randomUUID();
const original = '/literal 第一行  🐝\n第二行「只发给这一个子 Bot」';
fs.mkdirSync(BIN,{recursive:true});
fs.mkdirSync(DATA,{recursive:true});
fs.copyFileSync(path.join(CLI,'bothive-hive-mcp.js'),path.join(DATA,'bothive-hive-mcp.js'));
const AUTH = path.join(HOME,'.bothive','engines','codex','.codex','auth.json');
fs.mkdirSync(path.dirname(AUTH),{recursive:true});
fs.writeFileSync(AUTH,'{"fixture":"unchanged"}');
fs.writeFileSync(path.join(BIN,'codex'),'#!'+process.execPath+'\n'+[
  "const fs=require('node:fs'),p=require('node:path'),read=require('node:readline');",
  "const emit=x=>process.stdout.write(JSON.stringify(x)+'\\n');",
  "const trace=o=>fs.appendFileSync('relay-proof.jsonl',JSON.stringify(o)+'\\n');",
  "const thread='t-'+process.cwd();let n=0;",
  "read.createInterface({input:process.stdin}).on('line',line=>{const m=JSON.parse(line);if(!m.id)return;const out=result=>emit({id:m.id,result});",
  "if(m.method==='thread/start'||m.method==='thread/resume')return out({thread:{id:thread},model:'wire-default'});",
  "if(m.method==='model/list')return out({data:[",
  "  {id:'fixture-default',model:'wire-default',isDefault:true,supportedReasoningEfforts:[{reasoningEffort:'medium'}],defaultReasoningEffort:'medium'},",
  "  {id:'fixture-task',model:'wire-task',isDefault:false,supportedReasoningEfforts:[{reasoningEffort:'high'}],defaultReasoningEffort:'high'}]});",
  "if(m.method==='skills/list')return out({data:[{skills:[{name:'literal',path:'/not-a-real-skill',enabled:true}]}]});",
  "if(m.method==='turn/start'){const id='turn-'+(++n);const text=m.params.input[0].text;trace({input:m.params.input,model:m.params.model,effort:m.params.effort});out({turn:{id}});",
  "  setTimeout(()=>{emit({method:'item/completed',params:{threadId:thread,item:{id:'answer-'+id,type:'agentMessage',text:'fixture: '+text}}});emit({method:'turn/completed',params:{threadId:thread,turn:{id,status:'completed'}}});},text.includes('fixture slow')?700:30);return;}",
  "out({});});",
].join('\n'),{mode:0o755});

async function start(){
  const proc=spawn(process.execPath,[path.join(CLI,'cli-bridge.js')],{
    env:{HOME,PATH:process.env.PATH,BRIDGE_TOKEN:APP,BOTHIVE_NET_PENDING:'1'},stdio:['ignore','pipe','inherit'],
  });
  const port=await new Promise((resolve,reject)=>{
    let found='';const t=setTimeout(()=>reject(new Error('bridge ready timeout')),6000);
    proc.stdout.on('data',d=>{found+=d;const m=/BRIDGE_READY (\d+)/.exec(found);if(m){clearTimeout(t);resolve(+m[1]);}});
    proc.once('exit',code=>{clearTimeout(t);reject(new Error('bridge exited '+code));});
  });
  const url='http://127.0.0.1:'+port;
  async function api(route,body,code=200,headers=APP_HEADERS){
    const r=await fetch(url+route,{method:body?'POST':'GET',headers,body:body&&JSON.stringify(body),signal:AbortSignal.timeout(6000)});
    const j=await r.json();assert.equal(r.status,code,route+' '+JSON.stringify(j));return j;
  }
  await api('/v1/net',{global:{url:''}});
  return {api,async close(){if(proc.exitCode===null && proc.signalCode===null){const d=once(proc,'exit');proc.kill();await d}}};
}
const rows = bot => {
  const location=path.join(HOME,bot,'relay-proof.jsonl');
  return fs.existsSync(location)?fs.readFileSync(location,'utf8').trim().split('\n').filter(Boolean).map(JSON.parse):[];
};
async function main(){
  let B;
  try {
    B=await start();
    const create=(id,botId,bixRoot=false)=>B.api('/v1/sessions',{sessionId:id,botId,bixRoot,engine:'codex',cwd:path.join(HOME,botId)});
    await create(RS,ROOT,true);
    await create(CS,CHILD);
    await create(NS,NEXT);
    await create(DEVICE,'agent');
    const events=(id)=>B.api('/v1/sessions/'+id+'/events?after=0');
    const oldEpoch=(await events(CS)).bridgeInstance;
    let epoch=oldEpoch;
    const spec=(over={})=>({sourceBotId:ROOT,sourceSessionId:RS,targetBotId:CHILD,targetSessionId:CS,
      clientMsgId:relayId(),bridgeInstance:epoch,text:original,selection,...over});
    const send=(b,code=200,h)=>B.api('/v1/bix/relay',b,code,h);
    async function turn(id,cid,done=true) {
      let r;
      for(let i=0;i<12;i++){
        r=await B.api('/v1/sessions/'+id+'/turn?clientMsgId='+cid+(done?'&wait=1':''));
        if(!done || r.done)return r;
      }
      throw new Error('target turn did not settle: '+JSON.stringify(r));
    }
    const request=spec();
    await send(request,401,{'Content-Type':'application/json'});
    await send(request,401,{'Content-Type':'application/json','X-Hive-Token':'mcp only'});
    await send(spec({profileIntent:true}),400);
    await send(spec({from:'Other Bot'}),400);
    await send(spec({sourceBotId:NEXT,sourceSessionId:NS}),403);
    await send(spec({sourceBotId:'agent',sourceSessionId:DEVICE}),403);
    await send(spec({targetBotId:NEXT}),403);
    await send(spec({targetBotId:ROOT,targetSessionId:RS}),403);
    await send(spec({targetBotId:'agent',targetSessionId:DEVICE}),403);
    await send(spec({sourceBotId:'made-up',sourceSessionId:undefined}),403);
    await send(spec({bridgeInstance:'bridge-stale'}),409);
    await send(spec({selection:{lane:'dialogue'}}),400);
    await send(spec({text:'a'.repeat(4001)}),400);
    await send(spec({text:'Bearer fixture-credential-too-long'}),400);
    await B.api('/v1/sessions/'+CS+'/send',{text:original,clientMsgId:request.clientMsgId},403);
    assert.deepEqual(rows(CHILD),[]);
    assert.deepEqual(rows(ROOT),[]);
    console.log('PASS App bearer plus exact epoch, owner, child session, message size, and non-management privileges');

    // Deliberately lose only the app HTTP response after the real bridge accepted and persisted it.
    const drop=http.createServer(async(req,res)=>{
      try { let chunks=[];for await(const x of req)chunks.push(x);
        const accepted=await send(JSON.parse(Buffer.concat(chunks)));assert.equal(accepted.accepted,true);
        res.destroy();
      } catch(e){res.statusCode=500;res.end(e.message);}
    });
    drop.listen(0,'127.0.0.1');await once(drop,'listening');
    try {
      await assert.rejects(fetch('http://127.0.0.1:'+drop.address().port,{
        method:'POST',body:JSON.stringify(request),signal:AbortSignal.timeout(4000),
      }), {name:'TypeError'});
    } finally {await new Promise(r=>drop.close(r));}
    const dup=await send(request);assert.equal(dup.duplicate,true);assert.equal(dup.clientMsgId,request.clientMsgId);
    await send({...request,text:original+' 改写'},409);
    await send({...request,targetBotId:NEXT,targetSessionId:NS},409);
    assert.equal((await turn(CS,request.clientMsgId)).turn.status,'completed');
    assert.deepEqual(rows(CHILD),[{input:[{type:'text',text:original}],model:'wire-task',effort:'high'}]);
    assert.equal((await events(CS)).events.find(e=>e.clientMsgId===request.clientMsgId&&e.type==='user').from,'Bix 代转 · 用户指示');
    assert.equal((await events(RS)).events.some(e=>e.type==='user'),false);
    assert.deepEqual(rows(NEXT),[]);
    console.log('PASS lost response retries once; child receives exact literal text and actual pinned task model; source/native skill never invoked');

    // A review ACK arriving while the source turn is in flight must not run the child.
    const rootMsg='ordinary-source';
    await B.api('/v1/sessions/'+RS+'/send',{clientMsgId:rootMsg,text:'fixture slow parent',roster:[]});
    const waiting=spec({text:'用户明确复核的另一条消息'});
    await send(waiting,409);
    assert.equal((await turn(CS,waiting.clientMsgId,false)).received,false);
    assert.equal((await turn(RS,rootMsg)).turn.status,'completed');
    assert.equal((await send(waiting)).accepted,true);
    await turn(CS,waiting.clientMsgId);
    await send(spec({sourceBotId:API,sourceSessionId:undefined,text:'API 主 Bix 用户确认的原文'}));
    const queuedA=spec({sourceBotId:API,sourceSessionId:'',text:'fixture slow queue first'});
    await send(queuedA);
    const queuedB=spec({sourceBotId:API,sourceSessionId:'',text:'第二条排队原文'});
    assert.equal((await send(queuedB)).queued,true);
    const q=await turn(CS,queuedB.clientMsgId,false);
    assert.equal(q.received,true);assert.equal(q.done,false);assert.equal(q.queued,true);
    await turn(CS,queuedB.clientMsgId);
    assert.deepEqual(rows(CHILD).slice(-2).map(x=>x.input[0].text),[queuedA.text,queuedB.text]);
    console.log('PASS native active root is rejected before enqueue; API root path and queued child receipt never await completion');

    // Synthetic STORAGE failure: same-dir atomic temp file is a directory. Nothing can be queued.
    const tmp=path.join(DATA,'sessions',NS+'.json.tmp');
    fs.mkdirSync(tmp);
    const unsaved=spec({targetBotId:NEXT,targetSessionId:NS,text:'不应在保存失败时产生幽灵消息'});
    try { await send(unsaved,507); }
    finally {fs.rmdirSync(tmp);}
    assert.equal((await turn(NS,unsaved.clientMsgId,false)).received,false);
    assert.deepEqual(rows(NEXT),[]);
    await send(unsaved);await turn(NS,unsaved.clientMsgId);
    assert.equal(rows(NEXT).length,1);
    await B.api('/v1/bix/lifecycle',{op:'release',botId:NEXT,sessionId:NS});
    await send(spec({targetBotId:NEXT,targetSessionId:NS}),403);
    await B.api('/v1/bix/lifecycle',{op:'restore',botId:NEXT,sessionId:NS});
    await delay(4);
    await create(OLD_CHILD,NEXT);
    await send(spec({targetBotId:NEXT,targetSessionId:NS}),403);
    assert.equal(rows(NEXT).length,1);
    console.log('PASS storage failure rolls back before dispatch; released and old replaced session bindings stay closed');

    const started=spec({text:'fixture slow before restart'});
    await send(started);
    const abandoned=spec({text:'重启后绝不能自动重发'});
    assert.equal((await send(abandoned)).queued,true);
    await B.close();B=await start();
    epoch=(await events(CS)).bridgeInstance;
    assert.notEqual(epoch,oldEpoch);
    await send(abandoned,409);
    const read=await turn(CS,abandoned.clientMsgId,false);
    assert.equal(read.received,true);assert.equal(read.queued,false);
    assert.equal(rows(CHILD).filter(x=>x.input[0].text===abandoned.text).length,0);
    assert.equal((await send({...abandoned,bridgeInstance:epoch})).duplicate,true);
    assert.equal(fs.readFileSync(AUTH,'utf8'),'{"fixture":"unchanged"}');
    console.log('PASS bridge restart preserves receipt and auth, abandons queued relay, and rejects stale-epoch retry');
  } finally {
    if(B)await B.close();
    fs.rmSync(HOME,{recursive:true,force:true});
  }
}
main().catch(e=>{console.error(e.stack);process.exitCode=1;});
