#!/usr/bin/env node
'use strict';
// Exercises the shipped bridge's authenticated install/jobs routes with isolated local CLI fixtures.
// The transport fixture stands in for official HTTPS hosts and checks which route was requested;
// the separate CLI proxy selfcheck exercises the real HTTPS proxy and body stream.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const net = require('node:net');
const crypto = require('node:crypto');
const { once } = require('node:events');
const { spawn, execFileSync } = require('node:child_process');
const { setTimeout: sleep } = require('node:timers/promises');

const assets = path.join(__dirname, '../app/src/main/assets/cli');
const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'bothive-codex-installer-'));
const home = path.join(tmp, 'home');
const data = path.join(home, '.bothive-cli');
const bin = path.join(home, '.local/bin');
const codex = path.join(bin, 'codex');
const shim = path.join(tmp, 'bin');
const node = path.join(shim, 'node');
const src = path.join(tmp, 'assets');
const eventFile = path.join(tmp, 'events');
const modeFile = path.join(tmp, 'case');
const token = 'installer-fixture-token-0123456';
const cpu = process.env.BOTHIVE_CODEX_TEST_ARCH || process.arch;
assert.ok(['x64', 'arm64'].includes(cpu), 'fixture supports Linux x64 and arm64');
const arch = cpu === 'x64' ? 'x86_64' : 'aarch64';
const versionExpected = '1.2.3';
const nativeVersion = versionExpected + '-linux-' + cpu;
const nativeAlias = '@openai/codex-linux-' + cpu;
const registry = 'https://registry.npmjs.org';
const nativeDir = arch + '-unknown-linux-musl';
const suffix = '-' + arch + '-unknown-linux-musl';

function write(file, source) { fs.writeFileSync(file, source, { mode: 0o755 }); }
function hardlink(old, target) { try { fs.linkSync(old, target); } catch (_) { fs.copyFileSync(old, target); } }
function events() {
  return fs.existsSync(eventFile) ? fs.readFileSync(eventFile, 'utf8').trim().split('\n').filter(Boolean).map(JSON.parse) : [];
}
function setup(m) { fs.writeFileSync(modeFile, m); fs.writeFileSync(eventFile, ''); }
function builds() { return fs.existsSync(path.join(data, 'codex-builds')) ? fs.readdirSync(path.join(data, 'codex-builds')).sort() : []; }
async function until(run, pred) {
  for (let n = 0; n < 140; n++) { const r = await run(); if (pred(r)) return r; await sleep(30); }
  throw new Error('local install fixture timed out');
}

async function main() {
  let bridge, proxySocket;
  try {
    fs.mkdirSync(bin, { recursive: true });
    fs.mkdirSync(shim);
    fs.mkdirSync(src);
    hardlink(process.execPath, node);
    const header = '#!' + node + '\n';
    const fake = '#!/bin/sh\nprintf "%s\\n" "codex-cli 9.8.7"\n';
    const authFixture = path.join(home, '.bothive/engines/codex/.codex/auth-fixture');
    fs.mkdirSync(path.dirname(authFixture), { recursive: true });
    fs.writeFileSync(authFixture, 'pre-existing fixture (never real credentials)');
    const tar = binary => {
      const dir = path.join(tmp, binary);
      fs.mkdirSync(dir);
      write(path.join(dir, binary), fake);
      const filename = path.join(tmp, binary + '.tar.gz');
      execFileSync('tar', ['-czf', filename, '-C', dir, '--', binary]);
      return [path.basename(filename), filename, crypto.createHash('sha256').update(fs.readFileSync(filename)).digest('hex')];
    };
    const release = [tar('codex' + suffix), tar('codex-code-mode-host' + suffix)];
    const agy = tar('antigravity')[1];
    const agyHash = crypto.createHash('sha512').update(fs.readFileSync(agy)).digest('hex');
    const tarballs = {
      wrapper: Buffer.from('official wrapper fixture content (the npm unpacker is an isolated shim)'),
      native: Buffer.from('official native ' + cpu + ' fixture content (the npm unpacker is an isolated shim)'),
    };
    const wrapper = { name: '@openai/codex', version: versionExpected, bin: {codex: 'bin/codex.js'},
      optionalDependencies: {[nativeAlias]: 'npm:@openai/codex@' + nativeVersion} };
    const native = { name: '@openai/codex', version: nativeVersion, os: ['linux'], cpu: [cpu] };
    const manifest = (fields, bytes) => ({ ...fields, dist: {
      tarball: registry + '/@openai/codex/-/codex-' + fields.version + '.tgz',
      integrity: 'sha512-' + crypto.createHash('sha512').update(bytes).digest('base64'),
      unpackedSize: 4096,
    } });
    const config = { tmp, cpu, wrapper, native, nativeDir, nativeAlias, header, registry,
      wrapperMeta: manifest(wrapper, tarballs.wrapper), nativeMeta: manifest(native, tarballs.native),
      wrapperBody: tarballs.wrapper.toString('base64'), nativeBody: tarballs.native.toString('base64') };
    fs.writeFileSync(path.join(tmp, 'npm-fixture.json'), JSON.stringify(config));
    write(path.join(shim, 'npm'), header + 'const cfg=require(' + JSON.stringify(path.join(tmp, 'npm-fixture.json')) + ');('
      + String(function offlineNpm(cfg) {
        const fs = require('node:fs');
        const path = require('node:path');
        const assert = require('node:assert/strict');
        const state = fs.readFileSync(path.join(cfg.tmp, 'case'), 'utf8');
        const event = (name, info) => fs.appendFileSync(path.join(cfg.tmp, 'events'), JSON.stringify([name, info]) + '\n');
        const a = process.argv.slice(2);
        const get = k => a[a.indexOf(k) + 1];
        const prefix = process.cwd();
        assert.equal(a[0], 'install');
        for (const flag of ['--offline', '--no-update-notifier', '--omit=optional', '--ignore-scripts', '--os=linux', '--cpu=' + cfg.cpu,
          '--no-audit', '--no-fund']) assert.ok(a.includes(flag), 'missing install flag ' + flag);
        assert.equal(get('--registry'), cfg.registry);
        assert.ok(!a.includes('--global') && !a.includes('@openai/codex@latest'));
        assert.notEqual(get('--userconfig'), get('--globalconfig'));
        for (const key of ['--userconfig', '--globalconfig']) assert.equal(fs.readFileSync(get(key), 'utf8'), '');
        assert.ok(get('--cache').startsWith(process.env.HOME + path.sep));
        assert.ok(prefix.startsWith(process.env.HOME + path.sep));
        assert.ok(process.env.HOME.includes('/codex-builds/build-'));
        assert.ok(!process.env.OPENAI_API_KEY);
        const manifest = JSON.parse(fs.readFileSync(path.join(prefix, 'package.json'), 'utf8'));
        assert.deepEqual(manifest.dependencies, {
          '@openai/codex': 'file:../wrapper.tgz', [cfg.nativeAlias]: 'file:../native.tgz',
        });
        assert.ok(!manifest.optionalDependencies || !Object.keys(manifest.optionalDependencies).length);
        for (const type of ['wrapper', 'native'])
          assert.deepEqual(fs.readFileSync(path.join(prefix, '../' + type + '.tgz')), Buffer.from(cfg[type + 'Body'], 'base64'));
        event('npm-offline', process.env.HTTPS_PROXY || '');
        if (state === 'cancel-npm') { setTimeout(() => process.exit(3), 25000); return; }
        if (!['success', 'version-hang', 'bad-entry', 'version-mismatch', 'bad-native-elf', 'bad-native-permission', 'missing-native-bin',
          'installed-native-mismatch', 'installed-wrapper-mismatch'].includes(state)) process.exit(4);

        const pkg = name => path.join(prefix, 'node_modules', name);
        const save = (dir, value) => {
          fs.mkdirSync(dir, {recursive: true});
          fs.writeFileSync(path.join(dir, 'package.json'), JSON.stringify(value));
        };
        save(pkg('@openai/codex'), {...cfg.wrapper, ...(state === 'installed-wrapper-mismatch' ? {version:'1.2.9'} : {})});
        save(pkg(cfg.nativeAlias), {...cfg.native, ...(state === 'installed-native-mismatch' ? {version:'1.2.9-linux-' + cfg.cpu} : {})});
        const wrapperBin = path.join(pkg('@openai/codex'), 'bin', 'codex.js');
        fs.mkdirSync(path.dirname(wrapperBin), {recursive: true});
        if (state === 'bad-entry') fs.symlinkSync('/bin/sh', wrapperBin);
        else {
          const ver = state === 'version-mismatch' ? '7.7.7' : cfg.wrapper.version;
          const fake = 'if (process.argv[2]==="--version") console.log("codex-cli ' + ver + '");';
          const eventSource = 'require("node:fs").appendFileSync(' + JSON.stringify(path.join(cfg.tmp,'events')) +
            ',JSON.stringify(["version"])+"\\n");setTimeout(()=>process.exit(1),25000);';
          fs.writeFileSync(wrapperBin, cfg.header + (state === 'version-hang' ? eventSource : fake), {mode: 0o755});
        }
        const nativeBin = path.join(pkg(cfg.nativeAlias), 'vendor', cfg.nativeDir, 'bin', 'codex');
        fs.mkdirSync(path.dirname(nativeBin), {recursive: true});
        if (state !== 'missing-native-bin') {
          const elf = Buffer.alloc(192);
          elf.set([0x7f, 69, 76, 70, 2, 1, 1]); // ELF64, little endian, current
          elf.writeUInt16LE(2, 16);
          const machine = cfg.cpu === 'arm64' ? 183 : 62;
          elf.writeUInt16LE(state === 'bad-native-elf' ? (machine === 62 ? 183 : 62) : machine, 18);
          elf.writeUInt32LE(1, 20);
          elf.writeUInt16LE(64, 52);
          fs.writeFileSync(nativeBin, elf, {mode: state === 'bad-native-permission' ? 0o644 : 0o755});
        }
      }) + ')(cfg);\n');
    fs.copyFileSync(path.join(assets, 'cli-bridge.js'), path.join(src, 'cli-bridge.js'));
    fs.copyFileSync(path.join(assets, 'bothive-http.js'), path.join(src, 'transport-real.js'));
    fs.writeFileSync(path.join(src, 'bothive-http.js'), [
      'const fs=require("node:fs");const path=require("node:path");const real=require("./transport-real");',
      'const dir=' + JSON.stringify(tmp) + ';const configured=' + JSON.stringify(release) + ';',
      'const fakeAgy=' + JSON.stringify(agy) + ';const sha512=' + JSON.stringify(agyHash) + ';',
      'let lastCase="";let manifestAttempts=0;',
      'const log=(event,route)=>fs.appendFileSync(path.join(dir,"events"),JSON.stringify([event,route.url])+"\\n");',
      'module.exports={...real,fetchRouted:async (url,opts,route)=>{',
      '  const state=fs.readFileSync(path.join(dir,"case"),"utf8");',
      '  if(state!==lastCase){lastCase=state;manifestAttempts=0;}',
      '  const cfg=require(path.join(dir,"npm-fixture.json"));',
      '  const missing = () => ({ok:false,status:404,url,dispose(){}});',
      '  if (url.startsWith(cfg.registry+"/")){',
      '    if(opts.exactUrl!==true)throw new Error("registry access must use exactUrl");',
      '    const resource=decodeURIComponent(url.slice(cfg.registry.length));',
      '    if(resource==="/@openai/codex/latest" || resource==="/@openai/codex/"+cfg.native.version){',
      '      const isNative=resource.endsWith("/"+cfg.native.version);',
      '      log(isNative?"npm-native-meta":"npm-wrapper-meta",route);',
      '      if(state==="cancel-registry-meta" && !isNative) return new Promise((_,reject)=>{if(opts.signal.aborted)return reject(opts.signal.reason);opts.signal.addEventListener("abort",()=>reject(opts.signal.reason),{once:true});});',
      '      if(state==="missing-native-meta" && isNative)return missing();',
      '      const m=JSON.parse(JSON.stringify(isNative?cfg.nativeMeta:cfg.wrapperMeta));',
      '      if(isNative && state==="wrong-native-version")m.version="1.9.9-linux-"+cfg.cpu;',
      '      if(isNative && state==="wrong-native-cpu")m.cpu=[cfg.cpu==="arm64"?"x64":"arm64"];',
      '      if(isNative && state==="wrong-native-os")m.os=["darwin"];',
      '      if(isNative && state==="bad-native-sri")m.dist.integrity="sha512-"+Buffer.alloc(64,1).toString("base64");',
      '      if(isNative && state==="noncanonical-native-sri"){',
      '        const base64="ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";',
      '        const v=m.dist.integrity; m.dist.integrity=v.slice(0,-3)+base64[base64.indexOf(v.at(-3))+1]+"==";',
      '      }',
      '      if(isNative && state==="missing-native-sri")delete m.dist.integrity;',
      '      if(isNative && state==="wrong-native-origin")m.dist.tarball=m.dist.tarball.replace(cfg.registry,"https://example.invalid");',
      '      if(!isNative && state==="wrong-wrapper-bin")m.bin.codex="wrong.js";',
      '      if(!isNative && state==="wrong-wrapper-alias")m.optionalDependencies[cfg.nativeAlias]="npm:@openai/codex@1.9.9-linux-"+cfg.cpu;',
      '      if(!isNative && state==="missing-wrapper-alias")delete m.optionalDependencies[cfg.nativeAlias];',
      '      if(!isNative && state==="wrong-wrapper-unpacked-size")m.dist.unpackedSize=0;',
      '      const finalUrl=state==="redirect-wrapper-metadata"&&!isNative?url+"?unexpected":url;',
      '      return {ok:true,status:200,url:finalUrl,json:async()=>m,dispose(){}};',
      '    }',
      '    const isNative=url===cfg.nativeMeta.dist.tarball;',
      '    if(!isNative && url!==cfg.wrapperMeta.dist.tarball)throw new Error("unexpected npm fixture request: "+url);',
      '    log(isNative?"npm-native-tar":"npm-wrapper-tar",route);',
      '    if(isNative && state==="cancel-native-download") return new Promise((_,reject)=>{if(opts.signal.aborted)return reject(opts.signal.reason);opts.signal.addEventListener("abort",()=>reject(opts.signal.reason),{once:true});});',
      '    if(isNative && state==="missing-native-tar")return missing();',
      '    const bytes=Buffer.from(isNative?cfg.nativeBody:cfg.wrapperBody,"base64");',
      '    const finalUrl=state==="redirect-native-archive"&&isNative?url+"?unexpected":url;',
      '    return {ok:true,status:200,url:finalUrl,headers:new Headers({"Content-Length":bytes.length}),body:[bytes],dispose(){}};',
      '  }',
      '  const storage="https://storage.googleapis.com/deterministic-fixture/agy.tar.gz";',
      '  if(url.startsWith("https://antigravity-cli-auto-updater-974169037036.us-central1.run.app/manifests/linux_")){',
      '    log("agy-manifest",route);manifestAttempts++;',
      '    if(state==="agy-retry" && manifestAttempts===1)throw Object.assign(new Error("fixture-private-query-should-not-leak"),{code:"ECONNRESET"});',
      '    if(state==="agy-http")return {ok:false,status:403,dispose(){}};',
      '    if(state==="agy-tls")throw Object.assign(new Error("fixture-private-query-should-not-leak"),{code:"CERT_HAS_EXPIRED"});',
      '    return {ok:true,status:200,json:async()=>({version:"9.8.7",sha512,url:storage}),dispose(){}};',
      '  }',
      '  if(url===storage){log("agy-download",route);const stream=fs.createReadStream(fakeAgy);return {ok:true,status:200,url,headers:new Headers({"Content-Length":fs.statSync(fakeAgy).size}),body:stream,dispose(){stream.destroy();}};}',
      '  const base="https://github.com/openai/codex/releases/download/rust-v9.8.7/";',
      '  const names=configured.map(([name,p,d])=>({name,digest:state==="missing-hash"?"":"sha256:"+(state==="bad-hash"?"1".repeat(64):d),browser_download_url:(state==="wrong-origin"?"https://example.invalid/not-official/":base)+name}));',
      '  if(url==="https://api.github.com/repos/openai/codex/releases/latest"){',
      '    log("github-api",route);',
      '    if(state==="cancel-meta") return new Promise((_,reject)=>{if(opts.signal.aborted)return reject(opts.signal.reason);opts.signal.addEventListener("abort",()=>reject(opts.signal.reason),{once:true});});',
      '    return {ok:true,status:200,json:async()=>({assets:names}),dispose(){}};',
      '  }',
      '  if(!url.startsWith(base))throw new Error("unexpected outbound request: "+url);',
      '  const [name,file]=configured.find(([n])=>url.endsWith("/"+n));',
      '  log(name.includes("code-mode-host")?"github-helper":"github-package",route);',
      '  const body=fs.createReadStream(file);',
      '  return {ok:true,url,status:200,headers:new Headers({"Content-Length":fs.statSync(file).size}),body,dispose(){body.destroy();}};',
      '}};',
    ].join('\n'));
    proxySocket = net.createServer(s => s.end());
    proxySocket.listen(0, '127.0.0.1'); await once(proxySocket, 'listening');
    const proxy = 'http://127.0.0.1:' + proxySocket.address().port;
    const preload = path.join(src, 'fixture-arch.js');
    fs.writeFileSync(preload, 'Object.defineProperty(process,"arch",{value:' + JSON.stringify(cpu) + '});');
    bridge = spawn(node, ['--require', preload, path.join(src, 'cli-bridge.js')], {
      env: { HOME: home, PATH: shim + ':/usr/bin:/bin', BRIDGE_PORT: '0', BRIDGE_TOKEN: token, BOTHIVE_NET_PENDING: '1' },
      stdio: ['ignore', 'pipe', 'pipe'],
    });
    let traces='';
    bridge.stderr.on('data', d => { traces+=d; });
    const port = await new Promise((resolve, reject) => {
      const t = setTimeout(() => reject(new Error('bridge not started: '+traces)), 6000);
      bridge.stdout.on('data', d => { const m = /BRIDGE_READY (\d+)/.exec(String(d)); if (m) { clearTimeout(t); resolve(+m[1]); } });
      bridge.once('exit', c => { clearTimeout(t); reject(new Error('bridge exit ' + c)); });
    });
    const api = async (p, b) => {
      const r = await fetch('http://127.0.0.1:' + port + p, {
        method: b ? 'POST' : 'GET', headers: { Authorization: 'Bearer ' + token, 'Content-Type': 'application/json' },
        body: b && JSON.stringify(b), signal: AbortSignal.timeout(7000),
      });
      const out = await r.json();
      if (!r.ok) throw new Error(out.error || r.status);
      return out;
    };
    const start = (officialOnly, engine = 'codex') => api('/v1/install', { engine, officialOnly });
    async function done(job, result) {
      const state = await until(() => api('/v1/jobs/' + job.jobId), s => s.status !== 'running');
      assert.equal(state.status, result, JSON.stringify(state.lines));
      return state;
    }
    const seen = () => events().map(x => x[0]);
    const version = () => execFileSync(codex, ['--version'], { env: { PATH:shim+':/usr/bin:/bin' }, encoding:'utf8' }).trim();
    await api('/v1/net', { global: { url: proxy } });

    const npm = ['npm-wrapper-meta', 'npm-native-meta', 'npm-wrapper-tar', 'npm-native-tar', 'npm-offline'];
    const github = ['github-api', 'github-package', 'github-helper'];
    const sameRoute = order => assert.deepEqual(events(), order.map(e => [e, proxy]));
    setup('success');
    await done(await start(true), 'done');
    sameRoute(npm);
    assert.equal(version(), 'codex-cli 1.2.3');
    assert.ok(fs.realpathSync(codex).startsWith(path.join(data, 'codex-builds') + path.sep));
    console.log('ok  Bix ' + cpu + ' fresh install uses only verified official npm inputs and the configured proxy');

    fs.unlinkSync(codex); write(codex, fake);
    const fd = fs.openSync(codex, 'r');
    setup('success');
    await done(await start(false), 'done');
    const original = fs.readFileSync(fd,'utf8'); fs.closeSync(fd);
    assert.equal(original, fake); assert.equal(version(), 'codex-cli 1.2.3'); sameRoute(npm);
    console.log('ok  manual upgrade atomically replaces an existing GitHub binary after verified offline npm assembly');

    setup('npm-fail');
    await done(await start(true), 'done');
    sameRoute([...npm, ...github]);
    assert.equal(version(), 'codex-cli 9.8.7');
    const backup = fs.readlinkSync(codex);
    const dirs = builds();
    console.log('ok  npm failure uses verified official GitHub package and optional helper');

    for (const [c,want] of [['bad-hash',['github-api','github-package']],['missing-hash',['github-api']],['wrong-origin',['github-api']]]) {
      setup(c); await done(await start(false), 'failed');
      sameRoute([...npm, ...want]); assert.equal(fs.readlinkSync(codex),backup); assert.deepEqual(builds(),dirs);
      assert.equal(version(),'codex-cli 9.8.7');
    }
    console.log('ok  failed staged npm and malformed GitHub input preserve the working installation and remove failed stages');

    // A safe GitHub fallback must be visible when the mandatory native component or matching
    // wrapper cannot be accepted; returning success without it would silently bypass this check.
    const rejectedNpm = [
      ['wrong-wrapper-bin',1], ['wrong-wrapper-alias',1], ['missing-wrapper-alias',1], ['wrong-wrapper-unpacked-size',1], ['redirect-wrapper-metadata',1],
      ['missing-native-meta',2], ['wrong-native-version',2], ['wrong-native-cpu',2], ['wrong-native-os',2],
      ['missing-native-sri',2], ['noncanonical-native-sri',2], ['wrong-native-origin',2], ['bad-native-sri',4], ['missing-native-tar',4], ['redirect-native-archive',4],
      ['bad-entry',5], ['bad-native-elf',5], ['bad-native-permission',5], ['missing-native-bin',5], ['installed-native-mismatch',5],
      ['installed-wrapper-mismatch',5], ['version-mismatch',5],
    ];
    for (const [mode,count] of rejectedNpm) {
      const before = new Set(builds());
      setup(mode);
      await done(await start(true), 'done');
      sameRoute([...npm.slice(0,count),...github]);
      assert.equal(version(),'codex-cli 9.8.7', mode);
      const next = fs.readlinkSync(codex);
      assert.deepEqual(builds().filter(d => !before.has(d)), [path.basename(path.dirname(next))],
        'only the promoted GitHub stage may remain: ' + mode);
    }
    const prior = fs.readlinkSync(codex), priorDirs = builds();
    console.log('ok  ' + rejectedNpm.length + ' npm metadata, tarball, architecture, installed file and version regressions fall back, never silent optional success');

    for (const [c,expect] of [
      ['cancel-npm',npm], ['version-hang',[...npm,'version']], ['cancel-meta',[...npm,'github-api']],
      ['cancel-registry-meta',npm.slice(0,1)], ['cancel-native-download',npm.slice(0,4)],
    ]) {
      setup(c);
      const job=await start(true);
      await until(seen, e=>e.length===expect.length);
      assert.equal(fs.readlinkSync(codex),prior);
      await api('/v1/jobs/' + job.jobId + '/cancel',{});
      await done(job,'cancelled');
      assert.equal(fs.readlinkSync(codex),prior); assert.deepEqual(seen(),expect); assert.deepEqual(builds(),priorDirs);
    }
    console.log('ok  cancellation at metadata, archive, offline npm, version or fallback prevents promotion and leaves working install');

    setup('agy-retry');
    let result = await done(await start(true, 'antigravity'), 'done');
    assert.deepEqual(events(), [['agy-manifest',proxy],['agy-manifest',proxy],['agy-download',proxy]]);
    assert.match(JSON.stringify(result.lines), /ECONNRESET/);
    assert.ok(!JSON.stringify(result.lines).includes('fixture-private-query'));
    console.log('ok  agy retries a transient official manifest error once over the original route');

    for (const [type, message] of [['agy-http',/HTTP 403/],['agy-tls',/CERT_HAS_EXPIRED/]]) {
      setup(type); result = await done(await start(true,'antigravity'),'failed');
      assert.deepEqual(events(), [['agy-manifest',proxy]]);
      assert.match(JSON.stringify(result.lines),message);
      assert.ok(!JSON.stringify(result.lines).includes('fixture-private-query'));
      assert.equal(fs.readlinkSync(codex),prior);
    }
    console.log('ok  agy authorization and certificate errors stop with sanitized diagnostics, not a different route');

    setup('agy-retry');
    const agyWait = await start(true, 'antigravity');
    await until(seen, e => e.length === 1);
    await api('/v1/jobs/' + agyWait.jobId + '/cancel', {});
    await done(agyWait, 'cancelled');
    assert.deepEqual(events(), [['agy-manifest',proxy]]);
    console.log('ok  cancelling agy during bounded backoff prevents another request');

    await api('/v1/net', { global: { url: 'http://127.0.0.1:0/invalid' } });
    setup('success');
    await done(await start(false), 'failed');
    assert.deepEqual(seen(),[]); assert.equal(fs.readlinkSync(codex),prior);
    assert.equal(fs.readFileSync(authFixture,'utf8'),'pre-existing fixture (never real credentials)');
    console.log('ok  bad proxy blocks both sources and preserves existing account files');
    console.log('installer checks passed for ' + cpu + ' (including ' + rejectedNpm.length + ' npm rejection cases)');
  } finally {
    if (bridge) { bridge.kill('SIGTERM'); await Promise.race([once(bridge,'exit').catch(()=>{}),sleep(500)]); }
    proxySocket?.close();
    fs.rmSync(tmp,{recursive:true,force:true});
  }
}
main().catch(e=>{console.error(e);process.exitCode=1;});
