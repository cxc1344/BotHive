#!/usr/bin/env node
// Offline OAuth: synthetic issuer and bundled Pi SDK, real bridge, loopback and worker IPC.
// The local fake CLIs only implement the native wire protocols. No provider network or user data.
'use strict';
const assert=require('node:assert/strict'),fs=require('node:fs'),path=require('node:path'),os=require('node:os');
const {spawn}=require('node:child_process'),{once}=require('node:events'),{randomUUID}=require('node:crypto');
const {setTimeout:delay}=require('node:timers/promises');
const HOME=fs.mkdtempSync(path.join(os.tmpdir(),'bothive-manual-models-'));
const SOURCE=path.join(__dirname,'../app/src/main/assets/cli/cli-bridge.js');
const TOKEN='local-model-test-token-fixture';
const bin=path.join(HOME,'.local','bin');
fs.mkdirSync(bin,{recursive:true});
const install=(name,script)=>fs.writeFileSync(path.join(bin,name),'#!'+process.execPath+'\n'+script,{mode:0o755});

install('codex',String.raw`const fs=require('node:fs'),read=require('node:readline');
const line=(entry)=>fs.appendFileSync(require('node:path').join(process.env.HOME,'codex-wire.jsonl'),JSON.stringify(entry)+'\n');
const say=o=>process.stdout.write(JSON.stringify(o)+'\n');
line({spawn:process.argv.slice(2)});
if(process.argv.includes('--version')){ console.log('codex 0.178.0'); process.exit(0) }
let turn=0, authenticated=process.env.BOTHIVE_PLAN_TOKEN==='mock-plan-token' && process.argv.includes('model_provider="bothive_plan"');
read.createInterface({input:process.stdin}).on('line',l=>{
 const req=JSON.parse(l), answer=result=>say({id:req.id,result});if(!req.id)return;
 const m=req.method;
 if(m==='account/login/start'){
   authenticated=req.params.type==='chatgptAuthTokens' && req.params.accessToken.startsWith('mock-pi-token.') && req.params.chatgptAccountId==='account';
   return answer({type:req.params.type});
 }
 if(m==='initialize')return answer({});
 if(m==='model/list')return answer({data:[
  {id:'fixture-dialog',model:'wire-dialog',isDefault:true,defaultReasoningEffort:'medium',supportedReasoningEfforts:[{reasoningEffort:'medium'},{reasoningEffort:'high'}]},
  {id:'fixture-task',model:'wire-task',isDefault:false,defaultReasoningEffort:'low',supportedReasoningEfforts:[{reasoningEffort:'low'},{reasoningEffort:'high'}]},
 ]});
 if(m==='thread/start'||m==='thread/resume')return answer({thread:{id:'native-thread-fixed'},model:'wire-dialog'});
 if(m==='account/read'){
   const flag=require('node:path').join(process.env.HOME,'route-failure');
   line({check:!process.env.BOTHIVE_PLAN_TOKEN});
   if(fs.existsSync(flag)){
     if(fs.readFileSync(flag,'utf8')==='once')fs.unlinkSync(flag);
     return say({id:req.id,error:{code:-32603,message:'workspace routing discovery failed'}});
   }
   return answer({account:authenticated?{type:'chatgpt'}:null,workspaceRouting:{chatgptAccountId:'account'}});
 }
 if(m==='skills/list')return answer({data:[]});
 if(m==='turn/start'){
   const id='turn-'+(++turn), text=req.params.input[0].text;
   line({prompt:req.params,authenticated});
   answer({turn:{id}});
   setTimeout(()=>{
    const threadId='native-thread-fixed';
    say({method:'item/completed',params:{threadId,item:{id:'answer-'+id,type:'agentMessage',text:'actual '+req.params.model+' '+req.params.effort}}});
    say({method:'turn/completed',params:{threadId,turn:{id,status:'completed'}}});
   },text.includes('slow')?430:12);
   return;
 }
 answer({});
});
`);


const BRIDGE=path.join(HOME,'cli-bridge.js');
fs.cpSync(path.dirname(SOURCE), HOME, {recursive:true});
const worker=path.join(HOME,'bothive-oauth.mjs');
fs.writeFileSync(worker, "import './issuer.mjs'\n"+fs.readFileSync(worker,'utf8'));
fs.writeFileSync(path.join(HOME,'issuer.mjs'),String.raw`
import fs from 'node:fs'
import {generateKeyPairSync,sign,createHash} from 'node:crypto'
const {publicKey,privateKey}=generateKeyPairSync('rsa',{modulusLength:2048})
const issuer='https://auth.openai.com'
const enc=x=>Buffer.from(JSON.stringify(x)).toString('base64url')
globalThis.fetch=async (url,{body})=>{
 if(url===issuer+'/.well-known/jwks.json')return Response.json({keys:[{kid:'fixture',...publicKey.export({format:'jwk'})}]})
 if(url===issuer+'/.well-known/openid-configuration')return Response.json({issuer,revocation_endpoint:issuer+'/revoke'})
 if(url===issuer+'/revoke')return new Response('')
 if(url===issuer+'/oauth/token'){
   const payload=enc({'https://api.openai.com/auth':{chatgpt_account_id:'account'}});
   return Response.json({access_token:'mock-pi-token.'+payload+'.test',refresh_token:'mock-refresh',expires_in:body.get('grant_type')==='refresh_token'?3600:1});
 }
 if(url!==issuer+'/api/accounts/oauth/token')throw Error()
 if(body.get('grant_type')==='refresh_token') return Response.json({token_type:'Bearer',access_token:'mock-plan-token',refresh_token:'mock-rotated',expires_in:3600})
 const p=new URL(fs.readFileSync('authorize','utf8')).searchParams
 if(createHash('sha256').update(body.get('code_verifier')).digest('base64url')!==p.get('code_challenge'))throw Error()
 const iat=Math.floor(Date.now()/1000)
 const data=enc({alg:'RS256',kid:'fixture'})+'.'+enc({iss:issuer,aud:'test_client',sub:'fixture',iat,exp:iat+3600,nonce:p.get('nonce')})
 return Response.json({token_type:'Bearer',access_token:'mock-plan-token',refresh_token:'mock-refresh',expires_in:1,scope:p.get('scope'),
  id_token:data+'.'+sign('RSA-SHA256',Buffer.from(data),privateKey).toString('base64url')})
}
`);
async function main(){
 let child, mock;
 try {
  const seen={posts:0,models:0};
  mock=require('node:http').createServer((req,res)=>{
    if(req.url==='/v1/models'){
      seen.models++;
      res.writeHead(200,{'Content-Type':'application/json'});
      res.end(JSON.stringify({models:[
        {slug:'fixture-dialog',display_name:'Dialog',visibility:'list',default_reasoning_level:'medium',supported_reasoning_levels:[{effort:'medium'},{effort:'high'}]},
        {slug:'fixture-task',display_name:'Task',visibility:'list',default_reasoning_level:'low',supported_reasoning_levels:[{effort:'low'},{effort:'high'}]},
        {slug:'wire-dialog',display_name:'Wire',visibility:'list',default_reasoning_level:'medium',supported_reasoning_levels:[{effort:'medium'},{effort:'high'}]},
        {slug:'wire-task',display_name:'Wire Task',visibility:'list',default_reasoning_level:'low',supported_reasoning_levels:[{effort:'low'},{effort:'high'}]},
      ]}));
      return;
    }
    if(req.url==='/v1/responses' && req.method==='POST'){
      seen.posts++;
      if(!String(req.headers.authorization||'').startsWith('Bearer mock-')){res.writeHead(401);res.end('{"error":{"code":"invalid_token"}}');return;}
      let body='';req.on('data',c=>body+=c);req.on('end',()=>{
        const payload=JSON.parse(body||'{}');
        res.writeHead(200,{'Content-Type':'text/event-stream'});
        res.write('event: response.output_text.delta\ndata: '+JSON.stringify({type:'response.output_text.delta',delta:'actual '+(payload.model||'')+' '+(payload.reasoning?.effort||'')})+'\n\n');
        res.write('event: response.completed\ndata: '+JSON.stringify({type:'response.completed',response:{status:'completed',output:[]}})+'\n\n');
        res.end();
      });
      return;
    }
    res.writeHead(404);res.end();
  });
  await new Promise(r=>mock.listen(0,'127.0.0.1',r));
  child=spawn(process.execPath,[BRIDGE],{env:{HOME,PATH:process.env.PATH,BRIDGE_TOKEN:TOKEN,BOTHIVE_NET_PENDING:'1',BOTHIVE_DIRECT_BASE_URL:'http://127.0.0.1:'+mock.address().port+'/v1'},stdio:['ignore','pipe','inherit']});
  const port=await new Promise((resolve,reject)=>{
   let buf='';const t=setTimeout(()=>reject(new Error('bridge timeout')),6000);
   child.once('exit',code=>{clearTimeout(t);reject(new Error('bridge exited '+code));});
   child.stdout.on('data',b=>{buf+=b;const m=/BRIDGE_READY (\d+)/.exec(buf);if(m){clearTimeout(t);resolve(+m[1]);}});
  });
  const api=async (p,body,code=200)=>{
   const r=await fetch('http://127.0.0.1:'+port+p,{method:body?'POST':'GET',headers:{Authorization:'Bearer '+TOKEN,'Content-Type':'application/json'},body:body&&JSON.stringify(body),signal:AbortSignal.timeout(15000)});
   const j=await r.json();assert.equal(r.status,code,p+' '+JSON.stringify(j));return j;
  };
  await api('/v1/net',{global:{url:''}});
  const cwd=path.join(HOME,'shared-native');
  const read=(d,f)=>fs.readFileSync(path.join(d,f),'utf8').trim().split('\n').map(JSON.parse);
  const codexHome=path.join(HOME,'.bothive','engines','codex');
  const wait=async(id,state)=>{
    for(let i=0;i<120;i++){
      const r=await api('/v1/login/'+id);
      assert(!JSON.stringify(r).includes('mock-'));
      if(r.state===state)return r;
      assert.notEqual(r.state,'failed',JSON.stringify(r));
      await delay(35);
    }
    throw Error('timeout '+state);
  };
  const begin=async method=>wait((await api('/v1/login',{engine:'codex',method})).id,'waiting');
  const cancel=await begin('siwc');
  await api('/v1/login/'+cancel.id+'/cancel',{});
  assert.equal((await wait(cancel.id,'cancelled')).url,'');
  for(const method of ['siwc','pi']){
    const l=await begin(method);
    if(method==='pi'){
      const params=new URL(l.url).searchParams;
      assert.equal(params.get('redirect_uri'),'http://localhost:1455/auth/callback');
      const url=new URL('http://127.0.0.1:1455/auth/callback');
      url.search=new URLSearchParams({code:'fake',state:params.get('state')});
      assert((await fetch(url)).ok);
    }
    if(method==='siwc'){
      const p=new URL(l.url).searchParams;
      assert.equal(p.get('agent_name_hint'),'bothive');
      fs.writeFileSync(path.join(HOME,'authorize'),l.url);
      const cb=new URL(p.get('redirect_uri'));
      cb.search=new URLSearchParams({code:'fake',state:'wrong',client_id:'test_client'});
      assert(!(await fetch(cb)).ok);
      cb.searchParams.set('state',p.get('state'));
      assert((await fetch(cb)).ok);
    }
    await wait(l.id,'success');
    const flag=path.join(codexHome,'route-failure');
    if(method==='pi'){
      fs.writeFileSync(flag,'persistent');
      const check=(await api('/v1/bix/check?engine=codex')).tools[0];
      assert.equal(check.loggedIn,false);assert.equal(check.routingFailed,true);
      assert.equal(read(codexHome,'codex-wire.jsonl').filter(r=>r.check).length,2);
      const swap=await begin('siwc');
      await api('/v1/login/'+swap.id+'/cancel',{});
      assert.equal((await wait(swap.id,'cancelled')).url,'');
      fs.writeFileSync(flag,'once');
    }
    const st=await api('/v1/bix/check?engine=codex');
    assert(st.tools[0].loggedIn,JSON.stringify(st));
    const file=path.join(HOME,'.bothive-cli/chatgpt-private.json');
    assert.equal(fs.statSync(file).mode & 0o777,0o600);
    const record=JSON.parse(fs.readFileSync(file)).grant;
    if(method==='siwc')assert.equal(record.refreshToken,'mock-rotated');
    else assert(record.expires>Date.now()+60000);
    assert(!JSON.stringify(st).includes('mock-'));
    const owner='test-'+method;
    const parent=await api('/v1/sessions',{botId:owner,engine:'codex',cwd});
    if(method==='pi'){
      assert.equal(read(codexHome,'codex-wire.jsonl').filter(r=>r.check).length,4);
      fs.writeFileSync(flag,'once');
    }
    const cid='turn-'+method;
    await api('/v1/sessions/'+parent.id+'/send',{botId:owner,engine:'codex',clientMsgId:cid,text:'test'});
    let result;
    for(let i=0;i<80;i++){result=await api('/v1/sessions/'+parent.id+'/turn?clientMsgId='+cid);if(result.done)break;await delay(40)}
    assert(result.done,JSON.stringify(result));
    const prompts=fs.existsSync(path.join(codexHome,'codex-wire.jsonl'))?read(codexHome,'codex-wire.jsonl').filter(r=>r.prompt):[];
    if(method==='pi'){
      // SIWC no longer writes a Codex prompt, so the shared wire log only has this Pi turn.
      assert.equal(prompts.length,1,JSON.stringify(result));
      assert(prompts.at(-1).authenticated);
    }else{
      assert.equal(prompts.length,0,JSON.stringify(result));
      assert.match(String(result.turn?.text||''),/actual /);
      assert.equal((await api('/v1/health')).version,'0.9.2-hotfix.17-direct');
    }
    if(method==='pi'){
      const direct=await begin('siwc');
      fs.writeFileSync(path.join(HOME,'authorize'),direct.url);
      const p=new URL(direct.url).searchParams;
      const cb=new URL(p.get('redirect_uri'));
      cb.search=new URLSearchParams({code:'fake',state:p.get('state'),client_id:'test_client'});
      assert((await fetch(cb)).ok);
      await wait(direct.id,'success');
      assert.equal(JSON.parse(fs.readFileSync(file)).method,'siwc');
      console.log('routing failure, recovery, exactly one turn, cancellation and direct switch OK');
    }
    await api('/v1/logout',{engine:'codex'});
    assert(!fs.existsSync(path.join(HOME,'.bothive-cli/chatgpt-private.json')));
    console.log(method,'login, account, authenticated turn, logout OK');
  }
 } finally {child?.kill();mock?.close();fs.rmSync(HOME,{recursive:true,force:true})}
}
main().catch(e=>{console.error(e);process.exitCode=1});
