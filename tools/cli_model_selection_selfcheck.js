#!/usr/bin/env node
// Exercises the app's authenticated /send and /bix/task against the real bridge.
// The local fake CLIs only implement the native wire protocols. No provider network or user data.
'use strict';
const assert=require('node:assert/strict'),fs=require('node:fs'),path=require('node:path'),os=require('node:os');
const {spawn}=require('node:child_process'),{once}=require('node:events'),{randomUUID}=require('node:crypto');
const {setTimeout:delay}=require('node:timers/promises');
const HOME=fs.mkdtempSync(path.join(os.tmpdir(),'bothive-manual-models-'));
const BRIDGE=path.join(__dirname,'../app/src/main/assets/cli/cli-bridge.js');
const TOKEN='local-model-test-token-fixture';
const bin=path.join(HOME,'.local','bin');
fs.mkdirSync(bin,{recursive:true});
const install=(name,script)=>fs.writeFileSync(path.join(bin,name),'#!'+process.execPath+'\n'+script,{mode:0o755});

install('codex',String.raw`const fs=require('node:fs'),read=require('node:readline');
const line=(entry)=>fs.appendFileSync(require('node:path').join(process.env.HOME,'codex-wire.jsonl'),JSON.stringify(entry)+'\n');
const say=o=>process.stdout.write(JSON.stringify(o)+'\n');
line({spawn:process.argv.slice(2),sqliteHome:process.env.CODEX_SQLITE_HOME||''});
let turn=0;
read.createInterface({input:process.stdin}).on('line',l=>{
 const req=JSON.parse(l), answer=result=>say({id:req.id,result});if(!req.id)return;
 const m=req.method;
 if(m==='initialize')return answer({});
 if(m==='model/list')return answer({data:[
  {id:'fixture-dialog',model:'wire-dialog',isDefault:true,defaultReasoningEffort:'medium',supportedReasoningEfforts:[{reasoningEffort:'medium'},{reasoningEffort:'high'}]},
  {id:'gpt-6-luna',model:'gpt-6-luna',displayName:'GPT-6-Luna',defaultReasoningEffort:'medium',supportedReasoningEfforts:[{reasoningEffort:'medium'},{reasoningEffort:'high'}]},
  {id:'fixture-task',model:'wire-task',isDefault:false,defaultReasoningEffort:'low',supportedReasoningEfforts:[{reasoningEffort:'low'},{reasoningEffort:'high'}]},
 ]});
 if(m==='thread/start'||m==='thread/resume')return answer({thread:{id:'native-thread-fixed'},model:'wire-dialog'});
 if(m==='account/read')return answer({account:null});
 if(m==='skills/list')return answer({data:[]});
 if(m==='turn/start'){
   const id='turn-'+(++turn), text=req.params.input[0].text;
   line({prompt:req.params});
   answer({turn:{id}});
   setTimeout(()=>{
    const threadId='native-thread-fixed';
    if(text.startsWith('reply-test-')){
      const item={id:'part-'+id,type:'agentMessage',text:'回复'};
      const end={id,status:'completed'};
      if(text.endsWith('delta') || text.endsWith('empty')){
        for(const delta of ['回','复']) say({method:'item/agentMessage/delta',params:{threadId,turnId:id,itemId:item.id,delta}});
        if(text.endsWith('empty')) say({method:'item/completed',params:{threadId,item:{...item,text:''}}});
      } else if(text.endsWith('error')){
        say({method:'error',params:{threadId,error:{message:'fixture network failed'},willRetry:false}});
        end.status='failed';
      } else {
        if(text.endsWith('both')) say({method:'item/completed',params:{threadId,item}});
        end.items=[item];
      }
      say({method:'turn/completed',params:{threadId,turn:end}});
      return;
    }
    say({method:'item/completed',params:{threadId,item:{id:'answer-'+id,type:'agentMessage',text:'actual '+req.params.model+' '+req.params.effort}}});
    say({method:'turn/completed',params:{threadId,turn:{id,status:'completed'}}});
   },text.includes('slow')?430:12);
   return;
 }
 answer({});
});
`);

install('claude',String.raw`const fs=require('node:fs'),read=require('node:readline');
const args=process.argv.slice(2);
const append=entry=>fs.appendFileSync(require('node:path').join(process.env.HOME,'claude-wire.jsonl'),JSON.stringify({pid:process.pid,...entry})+'\n');
append({spawn:args});
const say=o=>process.stdout.write(JSON.stringify(o)+'\n');
let model=args[args.indexOf('--model')+1];
if(!args.includes('--model'))model='default';
let effort=args[args.indexOf('--effort')+1];
if(!args.includes('--effort'))effort='';
process.on('SIGTERM',()=>{append({retired:true});process.exit(0)});
read.createInterface({input:process.stdin}).on('line',l=>{
 const x=JSON.parse(l);
 if(x.type==='control_request'){
   const r=x.request;
   if(r.subtype==='set_model'){model=r.model||'default';append({choose:model})}
   const data=r.subtype==='initialize'?{models:[
     {value:'default',supportsEffort:true,supportedEffortLevels:['low','high']},
     {value:'fixture-sonnet',supportsEffort:true,supportedEffortLevels:['low','high']}
   ]}:{};
   return say({type:'control_response',response:{request_id:x.request_id,subtype:'success',response:data}});
 }
 if(x.type==='user'){
  append({prompt:x.message.content, model, effort});
  say({type:'system',subtype:'init',session_id:'fixture-resumable',model});
  say({type:'assistant',message:{id:'assistant-'+Date.now(),content:[{type:'text',text:'Claude real args: '+model+' '+effort}]}});
  say({type:'result',subtype:'success',is_error:false});
 }
});
`);

async function main(){
 let child;
 try {
  child=spawn(process.execPath,[BRIDGE],{env:{HOME,PATH:process.env.PATH,BRIDGE_TOKEN:TOKEN,BOTHIVE_NET_PENDING:'1'},stdio:['ignore','pipe','inherit']});
  const port=await new Promise((resolve,reject)=>{
   let buf='';const t=setTimeout(()=>reject(new Error('bridge timeout')),6000);
   child.once('exit',code=>{clearTimeout(t);reject(new Error('bridge exited '+code));});
   child.stdout.on('data',b=>{buf+=b;const m=/BRIDGE_READY (\d+)/.exec(buf);if(m){clearTimeout(t);resolve(+m[1]);}});
  });
  const api=async (p,body,code=200)=>{
   const r=await fetch('http://127.0.0.1:'+port+p,{method:body?'POST':'GET',headers:{Authorization:'Bearer '+TOKEN,'Content-Type':'application/json'},body:body&&JSON.stringify(body),signal:AbortSignal.timeout(6000)});
   const j=await r.json();assert.equal(r.status,code,p+' '+JSON.stringify(j));return j;
  };
  await api('/v1/net',{global:{url:''}});
  const cwd=path.join(HOME,'shared-native');
  const read=(d,f)=>fs.readFileSync(path.join(d,f),'utf8').trim().split('\n').map(JSON.parse);
  const codexHome=path.join(HOME,'.bothive','engines','codex');
  const claudeHome=path.join(HOME,'.bothive','engines','claude');
  const owner='native-fixture';
  const parent=await api('/v1/sessions',{botId:owner,bixRoot:true,engine:'codex',cwd});
  const send=async(lane,model,effort,text,clientMsgId,code=200)=>api('/v1/sessions/'+parent.id+'/send',
    {botId:owner,engine:'codex',clientMsgId,text,selection:{lane,model,effort,labelEffort:effort}},code);
  async function turn(id,cid){
   for(let i=0;i<70;i++){const r=await api('/v1/sessions/'+id+'/turn?clientMsgId='+cid);if(r.done)return r.turn;await delay(30);}
   throw new Error('turn result timeout');
  }
  assert((await send('task','fixture-task','high','slow task','pinned-a')).accepted);
  for(let i=0;i<80 && (!fs.existsSync(path.join(codexHome,'codex-wire.jsonl'))||!read(codexHome,'codex-wire.jsonl').some(x=>x.prompt));i++)await delay(15);
  assert(read(codexHome,'codex-wire.jsonl').some(x=>x.prompt),'fixture Codex never got the first turn');
  const workerBody={primary:parent.id,botId:owner,clientMsgId:'bix_'+randomUUID(),text:'run a separate fixture',model:'',effort:'high',labelEffort:'high',explicitSettings:true};
  await api('/v1/bix/task',workerBody,409);
  assert((await send('dialogue','fixture-dialog','','reply with configured default','pinned-b')).queued);
  assert((await send('dialogue','','high','must not replace queued med effort','pinned-b')).duplicate);
  assert.equal((await turn(parent.id,'pinned-a')).selection.effort,'high');
  assert.equal((await turn(parent.id,'pinned-b')).selection.effort,'medium');
  const events=read(codexHome,'codex-wire.jsonl');
  assert.equal(events.filter(x=>x.spawn).length,1);
  assert.equal(events[0].spawn[0],'app-server');
  assert.equal(events[0].sqliteHome,path.join(codexHome,'sqlite',parent.id));
  assert(events[0].spawn.includes('sqlite_home='+JSON.stringify(events[0].sqliteHome)));
  const p=events.filter(x=>x.prompt).map(x=>[x.prompt.threadId,x.prompt.model,x.prompt.effort]);
  assert.deepEqual(p,[['native-thread-fixed','wire-task','high'],['native-thread-fixed','wire-dialog','medium']]);
  const act=(await api('/v1/bix/activity',{bots:[owner]})).sessions[0].items;
  assert.equal(act.find(x=>x.id==='pinned-a').model,'wire-task');
  assert.equal(act.some(x=>x.id==='pinned-b'),false);
  await send('task','fixture-dialog','xhigh','never use unknown','pinned-bad');
  assert.equal((await turn(parent.id,'pinned-bad')).status,'failed');
  assert.equal(read(codexHome,'codex-wire.jsonl').filter(x=>x.prompt).length,2);
  console.log('ok Codex uses original thread, real concrete wire ids and advertised default effort, queues immutably, no duplicate or fallback');
  // Older Android builds sent a display-only default even when effort was unset.
  for(const [lane,labelEffort] of [['task','medium'],['dialogue',''],['task','high']]){
    const clientMsgId='luna-'+lane+'-'+(labelEffort||'default');
    const res=await api('/v1/sessions/'+parent.id+'/send',{botId:owner,engine:'codex',clientMsgId,
      text:lane==='task'?'帮我做一个网页':'你好',selection:{lane,model:'gpt-6-luna',effort:'',labelEffort}});
    assert(res.accepted);
    const done=await turn(parent.id,clientMsgId);
    assert.equal(done.status,'completed');
    assert.equal(done.selection.effort,'medium');
    const wire=read(codexHome,'codex-wire.jsonl').filter(x=>x.prompt).at(-1).prompt;
    assert.equal(wire.model,'gpt-6-luna');assert.equal(wire.effort,'medium');
  }
  for (const [effort,labelEffort] of [['medium','high'],['','invalid label']]) {
    const invalid=await api('/v1/sessions/'+parent.id+'/send',{botId:owner,engine:'codex',clientMsgId:'invalid-'+randomUUID(),
      text:'must stay local',selection:{lane:'task',model:'gpt-6-luna',effort,labelEffort}},400);
    assert.match(invalid.error,/模型或思考强度无效/);
  }
  assert.equal(read(codexHome,'codex-wire.jsonl').filter(x=>x.prompt).length,5);
  console.log('ok Luna dialogue and task defaults use live effort even with a stale UI label');
  for(const kind of ['delta','empty','final','both','error']){
    const cid='reply-test-'+kind;
    await send('dialogue','gpt-6-luna','medium',cid,cid);
    const result=await turn(parent.id,cid);
    if(kind==='error')assert.equal(result.error,'fixture network failed');
    else assert.equal(result.text,'回复',kind);
  }
  const replay=await api('/v1/sessions/'+parent.id+'/events?after=0&wait=0');
  assert.equal(replay.events.filter(e=>e.type==='message' && e.text==='回复').length,4);
  console.log('ok streamed-only, empty final, final-only, duplicate final, terminal failure and replay');
  const worker=await api('/v1/bix/task',workerBody);
  assert.notEqual(worker.sessionId,parent.id);
  assert.equal((await turn(worker.sessionId,worker.clientMsgId)).status,'completed');
  const w=read(codexHome,'codex-wire.jsonl').filter(x=>x.prompt).at(-1).prompt;
  assert.equal(w.model,'wire-dialog'); assert.equal(w.effort,'high');
  console.log('ok optional separate worker respects explicit blank provider model + requested effort after foreground idles');

  const cdir=path.join(HOME,'claude-native');
  const cl=await api('/v1/sessions',{botId:'claude-fixture',engine:'claude',cwd:cdir});
  const cs=(text,clientMsgId,lane,model,effort)=>api('/v1/sessions/'+cl.id+'/send',
    {text,clientMsgId,selection:{lane,model,effort,labelEffort:effort}});
  await cs('turn one','cl-a','task','fixture-sonnet','high');
  assert.equal((await turn(cl.id,'cl-a')).status,'completed');
  await cs('turn two','cl-b','dialogue','fixture-sonnet','');
  assert.equal((await turn(cl.id,'cl-b')).status,'completed');
  await cs('turn three','cl-c','dialogue','','');
  assert.equal((await turn(cl.id,'cl-c')).status,'completed');
  const clTrace=read(claudeHome,'claude-wire.jsonl'), actual=clTrace.filter(x=>x.prompt);
  assert.deepEqual(actual.map(x=>[x.model,x.effort]),[['fixture-sonnet','high'],['fixture-sonnet',''],['default','']]);
  assert.notEqual(actual[0].pid,actual[1].pid);
  assert.equal(actual[1].pid,actual[2].pid);
  const idx=clTrace.findIndex(x=>x.pid===actual[1].pid&&x.spawn);
  assert(idx>0 && clTrace.slice(0,idx).some(x=>x.pid===actual[0].pid&&x.retired));
  const resume=clTrace[idx].spawn;
  assert.equal(resume[resume.indexOf('--resume')+1],'fixture-resumable');
  assert.equal(resume.includes('--effort'),false);
  console.log('ok native Claude retires before effort restart, resumes original transcript, live native model reset');
 } finally {
  if(child&&child.exitCode===null){const exit=once(child,'exit');child.kill();await Promise.race([exit,delay(3000)]);}
  fs.rmSync(HOME,{recursive:true,force:true});
 }
}
main().catch(e=>{console.error(e.stack||e);process.exitCode=1});
