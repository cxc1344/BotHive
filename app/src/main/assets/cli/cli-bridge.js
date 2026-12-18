#!/usr/bin/env node
/*
 * BotHive CLI bridge (v0.9.2「CLI 舱」).
 *
 * One long-running Node process inside the shared "cli-hub" PRoot Ubuntu. The Android app starts it,
 * talks to it over HTTP on 127.0.0.1 (bearer token, long-poll for events) and lets it own the agent
 * processes, so sessions keep running when the UI leaves and a reconnecting UI replays what it missed.
 *
 * Engines:
 *   codex        `codex app-server` JSON-RPC over stdio (threads, turns, model/list, account/login/*)
 *   claude       Claude Agent SDK query() when the SDK is installed, else the CLI stream-json control
 *                protocol (`claude -p --input-format stream-json --output-format stream-json`)
 *   antigravity  ACP (Agent Client Protocol) over stdio: `agy acp`
 *   custom ACP   any command the user registers (Gemini CLI, OpenCode, ...), same ACP adapter
 *
 * Written for BotHive (MIT). The design follows the public description of DSH Go's multi-backend
 * agents (bridge on the host, sessions survive the app, replay on reconnect); no DSH Go code is used.
 * No npm dependencies: Node 18+ built-ins only.
 */
'use strict';

const http = require('http');
const fs = require('fs');
const fsp = require('fs/promises');
const path = require('path');
const crypto = require('crypto');
const { spawn, spawnSync } = require('child_process');
const { pathToFileURL } = require('url');

const BRIDGE_VERSION = '0.9.2-hotfix.1';
const HOME = process.env.HOME || '/root';
const DATA = path.join(HOME, '.bothive-cli');
const BIN = path.join(HOME, '.local', 'bin');
const SESS_DIR = path.join(DATA, 'sessions');
const CACHE_DIR = path.join(DATA, 'cache');
const PORT = parseInt(process.env.BRIDGE_PORT || '0', 10);
const TOKEN = process.env.BRIDGE_TOKEN || '';
const MAX_LIVE = parseInt(process.env.BRIDGE_MAX_AGENTS || '4', 10);
const IDLE_REAP_MS = parseInt(process.env.BRIDGE_IDLE_MS || String(30 * 60 * 1000), 10);
const LOG_KEEP = 1500;          // settled events kept per session in memory
const DISK_KEEP = 400;          // settled events written to disk per session
const ARCH = process.arch === 'arm64' ? 'aarch64' : process.arch === 'x64' ? 'x86_64' : process.arch;

for (const d of [DATA, BIN, SESS_DIR, CACHE_DIR]) fs.mkdirSync(d, { recursive: true });

// ------------------------------------------------------------------------------------------ util

const now = () => Date.now();
const rid = (p) => p + '_' + crypto.randomBytes(6).toString('hex');
function log(...a) {
  const line = new Date().toISOString() + ' ' + a.map((x) => (typeof x === 'string' ? x : JSON.stringify(x))).join(' ');
  try { fs.appendFileSync(path.join(DATA, 'bridge.log'), redact(line) + '\n'); } catch (_) {}
}
/** Secrets handed in by the app (setup token, API keys) never reach a log line. */
const secretValues = new Set();
function redact(s) {
  let out = String(s);
  for (const v of secretValues) if (v && v.length >= 6) out = out.split(v).join('[secret]');
  return out;
}
function readJson(file, dflt) { try { return JSON.parse(fs.readFileSync(file, 'utf8')); } catch (_) { return dflt; } }
function writeJson(file, obj) {
  const tmp = file + '.tmp';
  fs.writeFileSync(tmp, JSON.stringify(obj));
  fs.renameSync(tmp, file);
}
function exists(p) { try { fs.accessSync(p); return true; } catch (_) { return false; } }
function which(name) {
  if (name.includes('/')) return exists(name) ? name : null;
  for (const dir of agentPath().split(':')) {
    const p = path.join(dir, name);
    try { if (fs.statSync(p).isFile()) return p; } catch (_) {}
  }
  return null;
}
function nodeBinDir() { return path.dirname(process.execPath); }
function agentPath() {
  return [BIN, path.join(HOME, '.npm-global', 'bin'), nodeBinDir(), '/usr/local/sbin', '/usr/local/bin', '/usr/sbin', '/usr/bin', '/sbin', '/bin'].join(':');
}
/** Extra env per engine supplied by the app (e.g. CLAUDE_CODE_OAUTH_TOKEN); memory only. */
const injectedEnv = { codex: {}, claude: {}, antigravity: {} };
/**
 * Each engine gets its own HOME (/root/.bothive/engines/<engine>): its login, config and history live
 * there by default. This separates configuration, not kernel access: the PRoot filesystem is shared.
 * Each Bot starts under /bots/<id>; decline untrusted file access. No Claude Cage code is used.
 */
function engineHome(engine) {
  const safe = String(engine || 'shared').replace(/[^a-z0-9_-]/gi, '_');
  const h = path.join(HOME, '.bothive', 'engines', safe);
  try { fs.mkdirSync(h, { recursive: true, mode: 0o700 }); } catch (_) {}
  return h;
}
/**
 * Network settings. The global proxy is handed in by the app at bridge start (BOTHIVE_PROXY / NO_PROXY);
 * the app may then push per-engine and per-agent overrides (POST /v1/net). Each override is
 * { mode: 'inherit' | 'none' | 'custom', url }. Precedence: agent > engine > global. Mirrors
 * CliNet.resolve in the app (keep both in sync; both are unit-tested).
 */
const PROXY_KEYS = ['HTTPS_PROXY', 'HTTP_PROXY', 'ALL_PROXY', 'NO_PROXY', 'https_proxy', 'http_proxy', 'all_proxy', 'no_proxy'];
const netCfg = { global: { url: process.env.BOTHIVE_PROXY || '', noProxy: process.env.NO_PROXY || 'localhost,127.0.0.1,::1' }, engines: {}, agents: {} };
function overrideOf(o) {
  if (!o || typeof o !== 'object') return null;
  if (o.mode === 'none') return { mode: 'none', url: '' };
  if (o.mode === 'custom' && String(o.url || '').trim()) return { mode: 'custom', url: String(o.url).trim() };
  return null;
}
/** Effective proxy of one engine process: { url ('' = direct), noProxy, source: agent | engine | global }. */
function resolveProxy(cfg, engine, botId) {
  const a = botId ? overrideOf((cfg.agents || {})[botId]) : null;
  const e = overrideOf((cfg.engines || {})[engine]);
  const o = a || e;
  return { url: o ? o.url : String((cfg.global || {}).url || ''), noProxy: String((cfg.global || {}).noProxy || '') || 'localhost,127.0.0.1,::1', source: a ? 'agent' : e ? 'engine' : 'global' };
}
function proxyEnvFor(engine, botId) {
  const p = resolveProxy(netCfg, engine, botId);
  if (!p.url) return {};
  const out = {};
  for (const k of ['HTTPS_PROXY', 'HTTP_PROXY', 'ALL_PROXY', 'https_proxy', 'http_proxy', 'all_proxy']) out[k] = p.url;
  out.NO_PROXY = p.noProxy; out.no_proxy = p.noProxy;
  return out;
}
function proxyUrl(engine, botId) { return resolveProxy(netCfg, engine, botId).url; }
const maskProxy = (u) => String(u || '').replace(/\/\/[^@/]*@/, '//***@');
/** Kill-switch: with a proxy configured but unreachable, no engine starts (no silent direct fallback). */
function proxyReachable(timeoutMs = 4000, url) {
  const u = url === undefined ? proxyUrl() : url;
  if (!u) return Promise.resolve({ ok: true, configured: false });
  let host;
  let port;
  try { const x = new URL(u); host = x.hostname; port = parseInt(x.port || (x.protocol.startsWith('socks') ? '1080' : x.protocol === 'https:' ? '443' : '80'), 10); } catch (_) { return Promise.resolve({ ok: false, configured: true, error: '代理地址无效' }); }
  return new Promise((resolve) => {
    const sock = require('net').connect({ host, port });
    const t = setTimeout(() => { sock.destroy(); resolve({ ok: false, configured: true, error: `连不上代理 ${host}:${port}` }); }, timeoutMs);
    sock.once('connect', () => { clearTimeout(t); sock.end(); resolve({ ok: true, configured: true }); });
    sock.once('error', (e) => { clearTimeout(t); resolve({ ok: false, configured: true, error: `连不上代理 ${host}:${port}：${e.code || e.message}` }); });
  });
}
async function requireNetwork(engine, botId) {
  const r = await proxyReachable(4000, proxyUrl(engine, botId));
  if (!r.ok) throw new Error(r.error + '。已按设置保持离线（不会绕过代理直连）');
}
function agentEnv(engine, extra, botId) {
  const env = {
    HOME: engineHome(engine), USER: 'root', LANG: 'C.UTF-8', TERM: 'dumb', NO_COLOR: '1', TMPDIR: '/tmp',
    PATH: agentPath(),
    // PRoot runs everything as uid 0. Claude Code refuses bypassPermissions for root unless it is
    // told it runs in a sandbox; the PRoot rootfs is that sandbox.
    IS_SANDBOX: '1',
    // Never let a CLI try to launch a desktop browser inside PRoot: the app opens the system browser.
    BROWSER: '/bin/true',
    DISABLE_AUTOUPDATER: '1',
  };
  // No D-Bus in PRoot: without a session bus the keyring calls fail fast and CLIs that support it
  // fall back to their file credential store (see report: agy keyring).
  delete env.DBUS_SESSION_BUS_ADDRESS;
  Object.assign(env, proxyEnvFor(engine, botId), injectedEnv[engine] || {}, extra || {});
  return env;
}
function runCapture(cmd, args, opts = {}) {
  return new Promise((resolve) => {
    let out = '';
    let done = false;
    let p;
    try {
      p = spawn(cmd, args, { env: opts.env || agentEnv(opts.engine), cwd: opts.cwd || engineHome(opts.engine), stdio: ['pipe', 'pipe', 'pipe'] });
    } catch (e) { resolve({ code: -1, out: String(e.message || e) }); return; }
    const t = setTimeout(() => { if (!done) { try { p.kill('SIGKILL'); } catch (_) {} } }, opts.timeoutMs || 30000);
    p.stdout.on('data', (d) => { out += d; if (opts.onLine) splitLines(String(d), opts.onLine); });
    p.stderr.on('data', (d) => { out += d; if (opts.onLine) splitLines(String(d), opts.onLine); });
    p.on('error', (e) => { out += String(e.message || e); });
    p.on('close', (code) => { done = true; clearTimeout(t); resolve({ code: code == null ? -1 : code, out }); });
    if (opts.input != null) p.stdin.end(opts.input); else p.stdin.end();
  });
}
function splitLines(s, cb) { for (const l of s.split(/\r?\n/)) if (l.trim()) cb(l); }

/** Line-delimited JSON-RPC over a child's stdio. Handles both directions (agent → client requests). */
class JsonRpcProc {
  constructor(name, cmd, args, opts) {
    this.name = name;
    this.nextId = 1;
    this.pending = new Map();
    this.onNotify = () => {};
    this.onRequest = async () => { throw rpcError(-32601, 'Method not found'); };
    this.onExit = () => {};
    this.stderrTail = [];
    this.jsonrpcTag = opts.jsonrpcTag !== false; // codex omits "jsonrpc":"2.0" on the wire
    this.proc = spawn(cmd, args, { env: opts.env, cwd: opts.cwd, stdio: ['pipe', 'pipe', 'pipe'] });
    this.alive = true;
    let buf = '';
    this.proc.stdout.on('data', (d) => {
      buf += d;
      let i;
      while ((i = buf.indexOf('\n')) >= 0) {
        const line = buf.slice(0, i).trim();
        buf = buf.slice(i + 1);
        if (line) this._line(line);
      }
    });
    this.proc.stderr.on('data', (d) => {
      for (const l of String(d).split(/\r?\n/)) if (l.trim()) {
        this.stderrTail.push(l.replace(/\x1b\[[0-9;]*m/g, ''));
        if (this.stderrTail.length > 40) this.stderrTail.shift();
      }
    });
    this.proc.on('error', (e) => { this.stderrTail.push(String(e.message || e)); });
    this.proc.on('close', (code, sig) => {
      this.alive = false;
      for (const [, p] of this.pending) p.reject(new Error(`${name} 进程已退出 (code ${code}${sig ? ' ' + sig : ''})` + this.tail()));
      this.pending.clear();
      this.onExit(code, sig);
    });
  }
  tail() { return this.stderrTail.length ? '：' + this.stderrTail.slice(-3).join(' | ') : ''; }
  _write(obj) {
    if (!this.alive) return;
    if (this.jsonrpcTag) obj.jsonrpc = '2.0';
    try { this.proc.stdin.write(JSON.stringify(obj) + '\n'); } catch (_) {}
  }
  _line(line) {
    let m;
    try { m = JSON.parse(line); } catch (_) { return; }
    if (m.id != null && (m.result !== undefined || m.error !== undefined) && m.method === undefined) {
      const p = this.pending.get(m.id);
      if (!p) return;
      this.pending.delete(m.id);
      if (m.error) p.reject(Object.assign(new Error(m.error.message || 'RPC error'), { code: m.error.code, data: m.error.data }));
      else p.resolve(m.result);
    } else if (m.method && m.id != null) {
      Promise.resolve().then(() => this.onRequest(m.method, m.params || {}, m.id))
        .then((result) => this._write({ id: m.id, result: result === undefined ? null : result }))
        .catch((e) => this._write({ id: m.id, error: { code: e.code || -32603, message: String(e.message || e) } }));
    } else if (m.method) {
      try { this.onNotify(m.method, m.params || {}); } catch (e) { log('notify handler', this.name, String(e)); }
    }
  }
  request(method, params, timeoutMs) {
    const id = this.nextId++;
    return new Promise((resolve, reject) => {
      if (!this.alive) { reject(new Error(this.name + ' 未运行' + this.tail())); return; }
      const t = timeoutMs ? setTimeout(() => { this.pending.delete(id); reject(new Error(`${method} 超时`)); }, timeoutMs) : null;
      this.pending.set(id, {
        resolve: (v) => { if (t) clearTimeout(t); resolve(v); },
        reject: (e) => { if (t) clearTimeout(t); reject(e); },
      });
      this._write({ id, method, params: params || {} });
    });
  }
  notify(method, params) { this._write({ method, params: params || {} }); }
  kill() {
    if (!this.alive) return;
    try { this.proc.kill('SIGTERM'); } catch (_) {}
    const p = this.proc;
    setTimeout(() => { try { p.kill('SIGKILL'); } catch (_) {} }, 3000);
  }
}
function rpcError(code, message) { return Object.assign(new Error(message), { code }); }

// ------------------------------------------------------------------------------------------ engines

/** Unified permission modes shown in the app; each adapter maps them to the engine's real options. */
const MODES = ['default', 'accept_edits', 'plan', 'read_only', 'auto', 'bypass'];
/** Local tools a cloud-computer Claude agent may not use: its shell and file writes go through MCP instead. */
const CLAUDE_LOCAL_WORK_TOOLS = ['Bash', 'Write', 'Edit', 'MultiEdit', 'NotebookEdit'];
const READ_ONLY_TOOLS = new Set(['Read', 'Glob', 'Grep', 'LS', 'WebSearch', 'WebFetch', 'TodoWrite', 'NotebookRead', 'ToolSearch', 'ListMcpResources', 'ReadMcpResource']);

const AGENTS_FILE = path.join(DATA, 'agents.json');
function loadCustomAgents() {
  const raw = readJson(AGENTS_FILE, []);
  const ok = [];
  for (const a of Array.isArray(raw) ? raw : []) {
    if (a && /^[a-z0-9][a-z0-9_-]{0,31}$/.test(a.id || '') && typeof a.command === 'string' && a.command.trim()) {
      ok.push({ id: a.id, label: String(a.label || a.id).slice(0, 40), command: a.command.trim(), args: Array.isArray(a.args) ? a.args.map(String) : [], env: a.env && typeof a.env === 'object' ? a.env : {} });
    }
  }
  return ok;
}
let customAgents = loadCustomAgents();

function engineDef(id) {
  switch (id) {
    case 'codex': return { id, kind: 'codex', label: 'Codex', bin: () => which(path.join(BIN, 'codex')) || which('codex') };
    case 'claude': return { id, kind: 'claude', label: 'Claude Code', bin: claudeBin };
    case 'antigravity': return { id, kind: 'acp', label: 'Antigravity', bin: () => which(path.join(BIN, 'agy')) || which('agy'), acpArgs: ['acp'] };
    default: {
      const c = customAgents.find((a) => 'acp:' + a.id === id);
      if (!c) return null;
      return { id, kind: 'acp', label: c.label, custom: true, bin: () => which(c.command), acpArgs: c.args, env: c.env };
    }
  }
}
function allEngineIds() { return ['codex', 'claude', 'antigravity', ...customAgents.map((a) => 'acp:' + a.id)]; }

const CLAUDE_SDK_DIR = path.join(DATA, 'claude-sdk');
function claudeSdkEntry() {
  const p = path.join(CLAUDE_SDK_DIR, 'node_modules', '@anthropic-ai', 'claude-agent-sdk', 'sdk.mjs');
  return exists(p) ? p : null;
}
function claudeBundledBin() {
  const base = path.join(CLAUDE_SDK_DIR, 'node_modules', '@anthropic-ai');
  try {
    for (const d of fs.readdirSync(base)) {
      if (d.startsWith('claude-agent-sdk-linux')) {
        const p = path.join(base, d, 'claude');
        if (exists(p)) return p;
      }
    }
  } catch (_) {}
  return null;
}
function claudeBin() { return which(path.join(BIN, 'claude')) || which('claude') || claudeBundledBin(); }

// ------------------------------------------------------------------------------------------ install jobs

const jobs = new Map();
function newJob(engine) {
  const j = { id: rid('job'), engine, status: 'running', lines: [], startedAt: now(), endedAt: 0, proc: null, cancelled: false };
  jobs.set(j.id, j);
  return j;
}
function jobLog(j, line) {
  j.lines.push({ n: j.lines.length + 1, t: now(), text: redact(String(line)).slice(0, 600) });
  if (j.lines.length > 800) j.lines.splice(0, j.lines.length - 800);
}
async function fetchOk(url, opts = {}) {
  const r = await fetch(url, { redirect: 'follow', headers: { 'User-Agent': 'BotHive-CLI-Bridge/' + BRIDGE_VERSION, ...(opts.headers || {}) }, signal: AbortSignal.timeout(opts.timeoutMs || 60000) });
  if (!r.ok) throw new Error(`HTTP ${r.status} ${url}`);
  return r;
}
/** Streams a download to disk with progress lines and an optional digest check (sha256 / sha512). */
async function download(j, url, file, digest) {
  if (j.cancelled) throw new Error('已取消');
  const link = new URL(url);
  if (link.protocol !== 'https:' || link.username || link.password) throw new Error('只接受 HTTPS 发布包');
  jobLog(j, '下载 ' + link.hostname + link.pathname);
  const controller = new AbortController();
  const timeout = setTimeout(() => controller.abort(), 20 * 60 * 1000);
  j.download = controller;
  const hash = digest ? crypto.createHash(digest.algo) : null;
  let got = 0, total = 0;
  let lastPct = -1;
  try {
    const r = await fetch(url, { redirect: 'follow', signal: controller.signal,
      headers: { 'User-Agent': 'BotHive-CLI-Bridge/' + BRIDGE_VERSION } });
    if (!r.ok || !r.body || !r.url.startsWith('https://')) throw new Error('下载失败 HTTP ' + r.status);
    total = parseInt(r.headers.get('content-length') || '0', 10);
    const out = await fs.promises.open(file, 'wx', 0o600);
    try {
      for await (const value of r.body) {
        if (j.cancelled) throw new Error('已取消');
        got += value.length;
        if (got > 1024 * 1024 * 1024) throw new Error('发布文件超过 1 GiB');
        if (hash) hash.update(value);
        await out.writeFile(value);
        const pct = total ? Math.floor((got * 100) / total) : -1;
        if (pct >= 0 && pct >= lastPct + 5) { lastPct = pct; jobLog(j, `下载中 @{pct}% (@{(got / 1048576).toFixed(1)} MB)`); }
      }
    } finally { await out.close(); }
    if (j.cancelled) throw new Error('已取消');
  } finally {
    controller.abort();
    clearTimeout(timeout);
    j.download = null;
  }
  if (total && got !== total) throw new Error(`下载不完整：${got}/${total} 字节`);
  if (hash) {
    const actual = hash.digest('hex');
    if (actual.toLowerCase() !== digest.hex.toLowerCase()) throw new Error(`${digest.algo} 校验失败：期望 ${digest.hex.slice(0, 16)}… 实际 ${actual.slice(0, 16)}…`);
    jobLog(j, `${digest.algo.toUpperCase()} 校验通过`);
  } else {
    jobLog(j, '注意：该来源没有提供校验值');
  }
  jobLog(j, `下载完成 ${(got / 1048576).toFixed(1)} MB`);
}
function runJobCmd(j, cmd, args, opts = {}) {
  return new Promise((resolve) => {
    if (j.cancelled) { resolve(-1); return; }
    jobLog(j, '$ ' + [cmd, ...args].join(' '));
    // Installer scripts need transport settings, not an existing CLI credential or API key.
    const env = { ...(opts.env || agentEnv(j.engine)) };
    for (const key of Object.keys(injectedEnv[j.engine] || {})) delete env[key];
    const p = spawn(cmd, args, { env, cwd: opts.cwd || HOME, stdio: ['ignore', 'pipe', 'pipe'] });
    j.proc = p;
    p.stdout.on('data', (d) => splitLines(String(d), (l) => jobLog(j, l)));
    p.stderr.on('data', (d) => splitLines(String(d), (l) => jobLog(j, l)));
    p.on('error', (e) => jobLog(j, String(e.message || e)));
    p.on('close', (code) => { j.proc = null; resolve(j.cancelled || code == null ? -1 : code); });
  });
}
async function npmCmd() {
  const npm = which(path.join(nodeBinDir(), 'npm')) || which('npm');
  if (!npm) throw new Error('rootfs 里找不到 npm（Node 没装好）');
  return npm;
}
/** npm with the official registry first, then the npmmirror CDN of the same packages. */
async function npmInstall(j, args, cwd) {
  const npm = await npmCmd();
  const sources = ['https://registry.npmjs.org'];
  if (!j.officialOnly) sources.push('https://registry.npmmirror.com');
  for (const reg of sources) {
    const code = await runJobCmd(j, npm, [...args, '--registry', reg, '--no-audit', '--no-fund', '--loglevel', 'error'], { cwd });
    if (code === 0) return true;
    if (j.cancelled) return false;
    jobLog(j, `npm 退出码 ${code}，换下一个源重试`);
  }
  return false;
}

async function installCodex(j) {
  const asset = `codex-${ARCH}-unknown-linux-musl.tar.gz`;
  try {
    jobLog(j, '查询 github.com/openai/codex 最新发布');
    const rel = await (await fetchOk('https://api.github.com/repos/openai/codex/releases/latest', { headers: { Accept: 'application/vnd.github+json' } })).json();
    const a = (rel.assets || []).find((x) => x.name === asset);
    if (!a) throw new Error('最新发布里没有 ' + asset);
    jobLog(j, `版本 ${rel.tag_name}，文件 ${asset}`);
    const m = /^sha256:([0-9a-f]{64})$/i.exec(a.digest || '');
    if (j.officialOnly && !m) throw new Error('发布包没有 SHA-256，改用官方 npm');
    const tmp = path.join(DATA, 'dl-codex');
    fs.rmSync(tmp, { recursive: true, force: true });
    fs.mkdirSync(tmp, { recursive: true });
    const file = path.join(tmp, asset);
    await download(j, a.browser_download_url, file, m ? { algo: 'sha256', hex: m[1] } : null);
    if ((await runJobCmd(j, 'tar', ['-xzf', file, '-C', tmp])) !== 0) throw new Error('解压失败');
    const binName = fs.readdirSync(tmp).find((n) => n.startsWith('codex-') && !n.endsWith('.tar.gz'));
    if (!binName) throw new Error('压缩包里没有 codex 可执行文件');
    fs.copyFileSync(path.join(tmp, binName), path.join(BIN, 'codex'));
    fs.chmodSync(path.join(BIN, 'codex'), 0o755);
    // Optional helper Codex looks for next to its binary (code mode). Best effort: Codex runs without it.
    const helper = (rel.assets || []).find((x) => x.name === `codex-code-mode-host-${ARCH}-unknown-linux-musl.tar.gz`);
    if (helper && !j.cancelled) {
      try {
        const hm = /^sha256:([0-9a-f]{64})$/i.exec(helper.digest || '');
        if (j.officialOnly && !hm) throw new Error('组件没有 SHA-256');
        const hf = path.join(tmp, helper.name);
        await download(j, helper.browser_download_url, hf, hm ? { algo: 'sha256', hex: hm[1] } : null);
        const hdir = path.join(tmp, 'helper');
        fs.mkdirSync(hdir, { recursive: true });
        if ((await runJobCmd(j, 'tar', ['-xzf', hf, '-C', hdir])) === 0) {
          const hb = fs.readdirSync(hdir).find((n) => n.startsWith('codex-code-mode-host'));
          if (hb) { fs.copyFileSync(path.join(hdir, hb), path.join(BIN, 'codex-code-mode-host')); fs.chmodSync(path.join(BIN, 'codex-code-mode-host'), 0o755); }
        }
      } catch (e) { jobLog(j, '可选组件 code-mode-host 没装上（不影响使用）：' + (e.message || e)); }
    }
    fs.rmSync(tmp, { recursive: true, force: true });
    return true;
  } catch (e) {
    jobLog(j, '官方发布包安装失败：' + (e.message || e));
    if (j.cancelled) return false;
    jobLog(j, '改用 npm i -g @openai/codex');
    return npmInstall(j, ['i', '-g', '--prefix', path.join(HOME, '.local'), '@openai/codex@latest'], HOME);
  }
}

async function installClaude(j) {
  fs.mkdirSync(CLAUDE_SDK_DIR, { recursive: true });
  const pkg = path.join(CLAUDE_SDK_DIR, 'package.json');
  if (!exists(pkg)) writeJson(pkg, { name: 'bothive-claude-sdk', private: true, version: '1.0.0' });
  jobLog(j, '安装 Claude Agent SDK（自带当前平台的 Claude Code 原生程序，约 230 MB）');
  let ok = await npmInstall(j, ['i', '@anthropic-ai/claude-agent-sdk@latest', '--omit=dev'], CLAUDE_SDK_DIR);
  const bundled = claudeBundledBin();
  if (ok && bundled) {
    const link = path.join(BIN, 'claude');
    try { fs.rmSync(link, { force: true }); } catch (_) {}
    try { fs.symlinkSync(bundled, link); } catch (_) { fs.copyFileSync(bundled, link); fs.chmodSync(link, 0o755); }
    jobLog(j, 'claude 命令 → ' + bundled);
    return true;
  }
  if (j.cancelled) return false;
  jobLog(j, ok ? 'SDK 已装，但没有找到本平台的原生程序' : 'SDK 安装失败');
  jobLog(j, '改用 npm i -g @anthropic-ai/claude-code');
  ok = await npmInstall(j, ['i', '-g', '--prefix', path.join(HOME, '.local'), '@anthropic-ai/claude-code@latest'], HOME);
  return ok;
}

const AGY_MANIFEST_BASE = 'https://antigravity-cli-auto-updater-974169037036.us-central1.run.app/manifests/';
async function installAntigravity(j) {
  // Same source and checks as the official install.sh, done in Node: the Ubuntu base has no curl,
  // and a `curl | bash` pipe would pick the Android (bionic) build when uname -o says Android.
  const arch = ARCH === 'aarch64' ? 'arm64' : ARCH === 'x86_64' ? 'amd64' : ARCH;
  const platform = `linux_${arch}`;
  jobLog(j, '读取发布清单 ' + platform);
  const man = await (await fetchOk(AGY_MANIFEST_BASE + platform + '.json')).json();
  if (!man.url || !/^[0-9a-f]{128}$/i.test(man.sha512 || '')) throw new Error('发布清单格式不对');
  jobLog(j, '版本 ' + man.version);
  const tmp = path.join(DATA, 'dl-agy');
  fs.rmSync(tmp, { recursive: true, force: true });
  fs.mkdirSync(tmp, { recursive: true });
  const isTar = /\.tar\.gz(\?|$)/.test(man.url);
  const file = path.join(tmp, isTar ? 'agy.tar.gz' : 'agy');
  await download(j, man.url, file, { algo: 'sha512', hex: man.sha512 });
  let bin = file;
  if (isTar) {
    if ((await runJobCmd(j, 'tar', ['-xzf', file, '-C', tmp, 'antigravity'])) !== 0) throw new Error('解压失败');
    bin = path.join(tmp, 'antigravity');
  }
  fs.copyFileSync(bin, path.join(BIN, 'agy'));
  fs.chmodSync(path.join(BIN, 'agy'), 0o755);
  fs.rmSync(tmp, { recursive: true, force: true });
  return true;
}

function startInstall(engine, officialOnly = false) {
  for (const j of jobs.values()) if (j.engine === engine && j.status === 'running') {
    if (j.cancelled || officialOnly && !j.officialOnly) throw new Error('已有安装在进行，请稍后重试');
    return j;
  }
  const j = newJob(engine);
  j.officialOnly = officialOnly;
  const fn = engine === 'codex' ? installCodex : engine === 'claude' ? installClaude : engine === 'antigravity' ? installAntigravity : null;
  if (!fn) { j.status = 'failed'; jobLog(j, '这个 Agent 不能在这里安装：自定义 ACP 命令请自己装好'); j.endedAt = now(); return j; }
  (async () => {
    try {
      await requireNetwork(engine);
      if (j.cancelled) throw new Error('已取消');
      const ok = await fn(j);
      if (j.cancelled) throw new Error('已取消');
      const st = await engineStatus(engine, true);
      j.status = j.cancelled ? 'cancelled' : ok && st.installed ? 'done' : 'failed';
      jobLog(j, st.installed ? `已安装：${st.version || '(版本未知)'}` : '安装后仍找不到可执行文件');
    } catch (e) {
      j.status = j.cancelled ? 'cancelled' : 'failed';
      jobLog(j, '失败：' + (e.message || e));
    }
    j.endedAt = now();
  })();
  return j;
}

// ------------------------------------------------------------------------------------------ status, login

const statusCache = new Map();
async function engineStatus(engine, force) {
  const c = statusCache.get(engine);
  if (c && !force && now() - c.at < 60000) return c.value;
  const def = engineDef(engine);
  if (!def) return { id: engine, installed: false, error: '未知 Agent' };
  const bin = def.bin();
  const v = { id: engine, kind: def.kind, label: def.label, custom: !!def.custom, installed: !!bin, path: bin || '', version: '', loggedIn: null, account: null, canInstall: !def.custom };
  if (engine === 'claude') v.sdk = claudeSdkEntry() ? 'installed' : 'missing';
  if (bin) {
    const r = await runCapture(bin, ['--version'], { engine, timeoutMs: 25000 });
    v.version = (r.out.split(/\r?\n/).find((l) => /\d+\.\d+/.test(l)) || r.out).trim().slice(0, 80);
    // A found file can still be the wrong ABI, a broken symlink or a failing wrapper.
    v.runnable = r.code === 0 && /\d+\.\d+/.test(v.version);
    try {
      if (engine === 'codex') {
        const acct = await codexControl.request('account/read', { refreshToken: false }, 20000);
        v.loggedIn = !!acct.account;
        v.authVerified = v.loggedIn;
        v.account = acct.account || null;
        v.requiresAuth = acct.requiresOpenaiAuth;
      } else if (engine === 'claude') {
        const s = await runCapture(bin, ['auth', 'status'], { engine, timeoutMs: 25000 });
        let j = null;
        try { j = JSON.parse(s.out.slice(s.out.indexOf('{'))); } catch (_) {}
        v.loggedIn = s.code === 0 || !!(injectedEnv.claude.CLAUDE_CODE_OAUTH_TOKEN);
        // A locally injected token is not itself proof of a successful login.
        v.authVerified = s.code === 0 && !!j && j.loggedIn === true;
        v.account = j ? { authMethod: j.authMethod, email: j.email || null, apiProvider: j.apiProvider, viaSetupToken: !!injectedEnv.claude.CLAUDE_CODE_OAUTH_TOKEN } : null;
      } else if (engine === 'antigravity') {
        const s = await runCapture(bin, ['login', '--status'], { engine, timeoutMs: 25000 });
        v.loggedIn = s.code === 0;
        v.authVerified = v.loggedIn && /(?:logged in|authenticated|signed in|已登录|[A-Z0-9._%+-]+@[A-Z0-9.-]+\.[A-Z]{2,})/i.test(s.out) && !/(?:not (?:logged in|authenticated|signed in)|logged out|please log in|未登录)/i.test(s.out);
        v.account = { status: s.out.trim().slice(0, 200) };
      }
    } catch (e) {
      v.statusError = String(e.message || e).slice(0, 300);
    }
  }
  statusCache.set(engine, { at: now(), value: v });
  return v;
}

/** One shared app-server for account and model calls, so a login started here survives a page change. */
const codexControl = {
  rpc: null,
  idleTimer: null,
  listeners: new Set(),
  async get() {
    const bin = engineDef('codex').bin();
    if (!bin) throw new Error('Codex 未安装');
    if (!this.rpc || !this.rpc.alive) {
      const rpc = new JsonRpcProc('codex-control', bin, ['app-server'], { env: agentEnv('codex'), cwd: HOME, jsonrpcTag: false });
      rpc.onNotify = (m, p) => { for (const l of this.listeners) l(m, p); };
      this.rpc = rpc;
      await rpc.request('initialize', { clientInfo: { name: 'bothive', title: 'BotHive', version: BRIDGE_VERSION }, capabilities: { experimentalApi: true } }, 30000);
      rpc.notify('initialized', {});
    }
    clearTimeout(this.idleTimer);
    this.idleTimer = setTimeout(() => { if (!this.hasLogin()) { this.rpc && this.rpc.kill(); this.rpc = null; } }, 5 * 60 * 1000);
    return this.rpc;
  },
  hasLogin() { for (const l of logins.values()) if (l.engine === 'codex' && l.state === 'waiting') return true; return false; },
  async request(m, p, t) { return (await this.get()).request(m, p, t); },
};

const logins = new Map();
const BIX_ENGINES = ['codex', 'claude', 'antigravity'];
async function bixCheck(whichEngine = '') {
  if (whichEngine && !BIX_ENGINES.includes(whichEngine)) throw new Error('未知工具');
  // Never probe user-provided ACP commands in an unattended preflight or return account details.
  const engines = whichEngine ? [whichEngine] : BIX_ENGINES;
  const tools = await Promise.all(engines.map(async id => {
    const b = await engineStatus(id, true);
    return { id, present: b.installed, runnable: b.runnable === true, version: b.runnable ? b.version : '',
      loggedIn: b.authVerified === true };
  }));
  return { node: process.version, platform: process.platform, arch: ARCH, tools };
}
const URL_RE = /https:\/\/[^\s"'<>`]+/g;
function newLogin(engine, method) {
  const l = { id: rid('login'), engine, method, state: 'starting', url: '', userCode: '', lines: [], error: '', needsCode: false, startedAt: now(), proc: null, loginId: '' };
  logins.set(l.id, l);
  return l;
}
function loginLine(l, line) {
  if (!['starting', 'waiting'].includes(l.state)) return;
  const clean = redact(line.replace(/\x1b\[[0-9;?]*[a-zA-Z]/g, ''));
  l.lines.push(clean.slice(0, 2000));
  if (l.lines.length > 60) l.lines.shift();
  if (!l.url) {
    const m = clean.match(URL_RE);
    if (m) { l.url = m[0].replace(/[),.;]+$/, ''); l.state = 'waiting'; }
  }
  if (/paste|code/i.test(clean)) l.needsCode = true;
}
function finishLogin(l, ok, err) {
  if (l.state === 'success' || l.state === 'failed' || l.state === 'cancelled') return;
  if (l.listener) { codexControl.listeners.delete(l.listener); l.listener = null; }
  l.state = ok ? 'success' : 'failed';
  l.error = err || '';
  statusCache.delete(l.engine);
}
/** Runs a CLI login command as a long-lived process; the app opens l.url and may paste a code. */
function spawnLogin(l, bin, args) {
  const p = spawn(bin, args, { env: agentEnv(l.engine), cwd: HOME, stdio: ['pipe', 'pipe', 'pipe'] });
  l.proc = p;
  p.stdin.on('error', () => finishLogin(l, false, '登录输入已关闭'));
  for (const stream of [p.stdout, p.stderr]) {
    let tail = '', timer;
    const flush = () => {
      clearTimeout(timer);
      if (tail.trim()) loginLine(l, tail);
      tail = '';
    };
    stream.setEncoding('utf8');
    stream.on('data', chunk => {
      clearTimeout(timer);
      const parts = (tail + chunk).split(/[\r\n]/);
      tail = parts.pop().slice(-32768);
      for (const line of parts) if (line.trim()) loginLine(l, line);
      // Interactive prompts occasionally lack a newline.
      if (tail) timer = setTimeout(flush, 1200);
    });
    stream.once('end', flush);
  }
  p.on('error', (e) => finishLogin(l, false, String(e.message || e)));
  p.on('close', (code) => {
    l.proc = null;
    if (l.state === 'cancelled') return;
    finishLogin(l, code === 0, code === 0 ? '' : (l.lines.slice(-2).join(' ') || `退出码 ${code}`));
  });
  setTimeout(() => { if (l.proc && l.state !== 'success') { try { l.proc.kill('SIGTERM'); } catch (_) {} finishLogin(l, false, '登录超时（15 分钟）'); } }, 15 * 60 * 1000);
}
async function startLogin(engine, method, opts) {
  const def = engineDef(engine);
  if (!def || !def.bin()) throw new Error((def ? def.label : engine) + ' 未安装');
  await requireNetwork(engine);
  const l = newLogin(engine, method || 'browser');
  try { return await beginLogin(l, def, opts); }
  catch (e) {
    finishLogin(l, false, '登录服务启动失败');
    logins.delete(l.id);
    throw e;
  }
}
async function beginLogin(l, def, opts) {
  const engine = l.engine;
  if (engine === 'codex') {
    const rpc = await codexControl.get();
    let params;
    if (l.method === 'device') params = { type: 'chatgptDeviceCode' };
    else if (l.method === 'apikey') params = { type: 'apiKey', apiKey: String(opts.apiKey || '') };
    else params = { type: 'chatgpt' };
    if (params.apiKey) secretValues.add(params.apiKey);
    const listener = (m, p) => {
      if (m === 'account/login/completed' && p.loginId === l.loginId) {
        finishLogin(l, !!p.success, p.error || '');
        codexControl.listeners.delete(listener);
      }
    };
    l.listener = listener;
    codexControl.listeners.add(listener);
    const r = await rpc.request('account/login/start', params, 30000);
    l.loginId = r.loginId || '';
    if (r.type === 'apiKey') { finishLogin(l, true); codexControl.listeners.delete(listener); }
    l.url = r.authUrl || r.verificationUrl || '';
    l.userCode = r.userCode || '';
    if (l.state === 'starting') l.state = 'waiting';
    l.lines.push(l.method === 'device' ? '在浏览器打开验证地址并输入一次性代码（需先在 ChatGPT 安全设置里开启设备码登录）' : '浏览器登录完成后会回到 127.0.0.1:1455，由 Codex 接收');
    return l;
  }
  if (engine === 'claude') {
    spawnLogin(l, def.bin(), ['auth', 'login', ...(l.method === 'console' ? ['--console'] : ['--claudeai'])]);
    return l;
  }
  if (engine === 'antigravity') {
    // In PRoot there is no display, so `agy login` prints the URL and waits for the pasted code
    // (it also accepts the full callback URL). --no-browser forces the same path explicitly.
    spawnLogin(l, def.bin(), ['login', '--no-browser']);
    return l;
  }
  // Custom ACP agent: use the ACP authenticate method the agent advertises.
  l.state = 'waiting';
  (async () => {
    let probe;
    try {
      probe = await AcpProbe.open(engine);
      await probe.rpc.request('authenticate', { methodId: String(opts.methodId || (probe.init.authMethods || [])[0]?.id || '') }, 10 * 60 * 1000);
      finishLogin(l, true);
    } catch (e) { finishLogin(l, false, String(e.message || e)); }
    finally { probe && probe.close(); }
  })();
  return l;
}
function loginCode(l, code) {
  const c = String(code || '').trim();
  if (!c) throw new Error('代码为空');
  if (/[\r\n]/.test(c) || c.length > 4096) throw new Error('请输入一行授权码');
  if (l.state !== 'waiting' || !l.proc || !l.proc.stdin.writable) throw new Error('这个登录流程不接受粘贴代码');
  l.proc.stdin.write(c + '\n');
  l.lines.push('（已提交代码）');
}
async function cancelLogin(l) {
  if (!['starting', 'waiting'].includes(l.state)) return;
  if (l.listener) { codexControl.listeners.delete(l.listener); l.listener = null; }
  l.state = 'cancelled';
  l.userCode = ''; l.url = ''; l.lines = []; statusCache.delete(l.engine);
  if (l.proc) { try { l.proc.kill('SIGTERM'); } catch (_) {} }
  if (l.engine === 'codex' && l.loginId) { try { await codexControl.request('account/login/cancel', { loginId: l.loginId }, 10000); } catch (_) {} }
}
async function logout(engine) {
  const def = engineDef(engine);
  if (!def || !def.bin()) throw new Error('未安装');
  statusCache.delete(engine);
  if (engine === 'codex') return codexControl.request('account/logout', {}, 20000);
  if (engine === 'claude') { delete injectedEnv.claude.CLAUDE_CODE_OAUTH_TOKEN; return runCapture(def.bin(), ['auth', 'logout'], { engine }); }
  if (engine === 'antigravity') return runCapture(def.bin(), ['logout'], { engine });
  throw new Error('自定义 ACP Agent 请在它自己的 CLI 里退出');
}

// ------------------------------------------------------------------------------------------ models

/** Spawns an ACP agent just long enough to read initialize + a throwaway session's options. */
const AcpProbe = {
  async open(engine) {
    const def = engineDef(engine);
    const bin = def && def.bin();
    if (!bin) throw new Error('未安装');
    const rpc = new JsonRpcProc(engine + '-probe', bin, def.acpArgs || ['acp'], { env: agentEnv(engine, def.env), cwd: HOME });
    rpc.onRequest = async (m) => { if (m === 'session/request_permission') return { outcome: { outcome: 'cancelled' } }; throw rpcError(-32601, 'Method not found'); };
    const init = await rpc.request('initialize', acpInitParams(), 30000);
    return { rpc, init, close: () => rpc.kill() };
  },
};
function acpInitParams() {
  return { protocolVersion: 1, clientCapabilities: { fs: { readTextFile: true, writeTextFile: true }, terminal: false }, clientInfo: { name: 'bothive', title: 'BotHive', version: BRIDGE_VERSION } };
}

async function fetchModels(engine) {
  await requireNetwork(engine);
  const def = engineDef(engine);
  if (!def || !def.bin()) throw new Error((def ? def.label : engine) + ' 未安装');
  if (engine === 'codex') {
    const data = [];
    let cursor = null;
    for (let i = 0; i < 10; i++) {
      const r = await codexControl.request('model/list', { includeHidden: false, limit: 100, ...(cursor ? { cursor } : {}) }, 30000);
      data.push(...(r.data || []));
      cursor = r.nextCursor;
      if (!cursor) break;
    }
    return { format: 'codex-model-list', raw: { data } };
  }
  if (engine === 'claude') {
    const r = await claudeInitialize();
    return { format: 'claude-initialize', raw: r };
  }
  // ACP agents: the options a new session offers (model + thought level), else `agy models` text.
  let probe;
  try {
    probe = await AcpProbe.open(engine);
    const caps = (probe.init.agentCapabilities || {}).sessionCapabilities || {};
    const cwd = path.join(DATA, 'probe');
    fs.mkdirSync(cwd, { recursive: true });
    let res;
    if (caps.options) res = await probe.rpc.request('session/options', { cwd }, 60000);
    else {
      res = await probe.rpc.request('session/new', { cwd, mcpServers: [] }, 60000);
      if (caps.close && res.sessionId) probe.rpc.request('session/close', { sessionId: res.sessionId }, 5000).catch(() => {});
    }
    return { format: 'acp-session', raw: res };
  } catch (e) {
    if (engine !== 'antigravity') throw e;
    const t = await runCapture(def.bin(), ['models'], { engine, timeoutMs: 60000 });
    if (t.code !== 0 || /sign in/i.test(t.out)) throw new Error('ACP：' + (e.message || e) + '；agy models：' + t.out.trim().slice(0, 200));
    return { format: 'agy-models-text', raw: t.out };
  } finally { probe && probe.close(); }
}
async function models(engine, refresh) {
  const file = path.join(CACHE_DIR, 'models-' + engine.replace(/[^a-z0-9_-]/gi, '_') + '.json');
  const cached = readJson(file, null);
  if (cached && !refresh) return { engine, source: 'cache', ...cached };
  try {
    const r = await fetchModels(engine);
    const rec = { fetchedAt: now(), format: r.format, raw: r.raw };
    writeJson(file, rec);
    return { engine, source: 'cli', ...rec };
  } catch (e) {
    if (cached) return { engine, source: 'cache', error: String(e.message || e), ...cached };
    return { engine, source: 'none', error: String(e.message || e), fetchedAt: 0, format: '', raw: null };
  }
}

/** Claude's initialize control response: SDK initializationResult(), else the CLI control protocol. */
async function claudeInitialize() {
  const sdk = await loadClaudeSdk().catch(() => null);
  if (sdk) {
    const ac = new AbortController();
    const never = (async function* () { await new Promise((res) => ac.signal.addEventListener('abort', res)); })();
    const q = sdk.query({ prompt: never, options: { cwd: HOME, abortController: ac, env: agentEnv('claude'), pathToClaudeCodeExecutable: claudeBin() || undefined, settingSources: [] } });
    try {
      const init = await Promise.race([q.initializationResult(), new Promise((_, rej) => setTimeout(() => rej(new Error('initialize 超时')), 60000))]);
      return init;
    } finally { ac.abort(); }
  }
  const bin = claudeBin();
  if (!bin) throw new Error('Claude Code 未安装');
  const r = await runCapture(bin, ['-p', '--input-format', 'stream-json', '--output-format', 'stream-json', '--verbose'], {
    engine: 'claude', timeoutMs: 45000,
    input: JSON.stringify({ type: 'control_request', request_id: 'init1', request: { subtype: 'initialize' } }) + '\n',
  });
  for (const line of r.out.split(/\r?\n/)) {
    try {
      const m = JSON.parse(line);
      if (m.type === 'control_response' && m.response && m.response.request_id === 'init1') {
        if (m.response.subtype !== 'success') throw new Error(m.response.error || 'initialize 失败');
        return m.response.response;
      }
    } catch (e) { if (e.message && !e.message.startsWith('Unexpected')) throw e; }
  }
  throw new Error('CLI 没有返回 initialize 响应：' + r.out.slice(-200));
}
let claudeSdkPromise = null;
function loadClaudeSdk() {
  const entry = claudeSdkEntry();
  if (!entry) return Promise.reject(new Error('Claude Agent SDK 未安装'));
  if (!claudeSdkPromise) claudeSdkPromise = import(pathToFileURL(entry).href).catch((e) => { claudeSdkPromise = null; throw e; });
  return claudeSdkPromise;
}

// ------------------------------------------------------------------------------------------ sessions

const sessions = new Map();
const releasedBots = new Set();

class Session {
  constructor(meta) {
    this.meta = Object.assign({
      id: rid('s'), engine: 'codex', title: '', cwd: '/workspace', model: '', effort: '', mode: 'default',
      state: 'idle', createdAt: now(), lastActive: now(), resumeId: '', ephemeral: false, origin: 'user',
      context: null, account: null, commands: [], queue: [], usage: null, error: '', modes: [], configOptions: null,
      botId: '', agentName: '', bixRoot: false, computer: { kind: 'local', machineId: '' }, instructions: '', hive: false, handoff: '',
    }, meta);
    this.log = [];
    this.seq = 0;
    this.waiters = new Set();
    this.adapter = null;
    this.seenClientIds = [];
    this.turnText = [];
    this.turnFiles = null;
    this.turnWaiters = [];
    this.metaVersion = 0;
  }
  get live() { return !!(this.adapter && this.adapter.alive); }
  emit(type, data, opts = {}) {
    const ev = Object.assign({ seq: ++this.seq, t: now(), type }, data);
    if (opts.transient) ev.transient = true;
    this.log.push(ev);
    if (this.log.length > LOG_KEEP) this.log.splice(0, this.log.length - LOG_KEEP);
    this.wake();
    return ev;
  }
  /** A streamed item finished: drop its deltas from the replay log; the settled event replaces them. */
  settle(itemId, type, data) {
    this.log = this.log.filter((e) => !(e.transient && e.itemId === itemId));
    return this.emit(type, Object.assign({ itemId }, data));
  }
  setMeta(patch) {
    Object.assign(this.meta, patch);
    this.metaVersion++;
    this.wake();
  }
  wake() { for (const w of this.waiters) w(); this.waiters.clear(); }
  persist() {
    if (this.meta.ephemeral && this.meta.state === 'closed') return;
    const keep = this.log.filter((e) => !e.transient).slice(-DISK_KEEP);
    try { writeJson(path.join(SESS_DIR, this.meta.id + '.json'), { meta: this.meta, seq: this.seq, log: keep, seen: this.seenClientIds.slice(-200) }); } catch (e) { log('persist', String(e)); }
  }
  publicMeta() {
    const m = Object.assign({}, this.meta);
    m.live = this.live;
    m.lastSeq = this.seq;
    return m;
  }
}

function loadSessions() {
  for (const f of fs.readdirSync(SESS_DIR)) {
    if (!/^s_[0-9a-f]{12}\.json$/.test(f)) continue;
    const filename = path.join(SESS_DIR, f);
    try { if (!fs.lstatSync(filename).isFile()) continue; } catch (_) { continue; }
    const d = readJson(filename, null);
    if (!d || !d.meta || d.meta.id !== f.slice(0, -5)) continue;
    const s = new Session(d.meta);
    s.seq = d.seq || 0;
    s.log = Array.isArray(d.log) ? d.log : [];
    s.seenClientIds = Array.isArray(d.seen) ? d.seen : [];
    if (s.meta.state !== 'closed') s.meta.state = 'asleep';
    s.meta.queue = [];
    sessions.set(s.meta.id, s);
  }
}

function liveCount() { let n = 0; for (const s of sessions.values()) if (s.live) n++; return n; }
function protectedSession(s) {
  return s.meta.bixRoot || s.meta.botId === 'agent' || s.meta.hive;
}
function inUse(s) {
  return !!(s.releasing || s.pumping || s.meta.queue.length || s.pendingApprovals?.size ||
    s.meta.state === 'running' || s.meta.state === 'starting' ||
    [...logins.values()].some(l => l.engine === s.meta.engine && ['starting', 'waiting'].includes(l.state)));
}
function canNap(s) {
  return s.live && s.meta.state === 'idle' && !protectedSession(s) && !inUse(s);
}
function idleExpired(s, time, duration) {
  return canNap(s) && s.meta.lastActive > 0 && time - s.meta.lastActive >= duration;
}
/** Keeps at most MAX_LIVE agent processes: the least recently used idle one goes to sleep first. */
async function makeRoom(except) {
  while (liveCount() >= MAX_LIVE) {
    let victim = null;
    for (const s of sessions.values()) {
      if (s === except || !canNap(s)) continue;
      if (!victim || s.meta.lastActive < victim.meta.lastActive) victim = s;
    }
    if (!victim) throw new Error(`已有 ${MAX_LIVE} 个 Agent 正在工作，请等其中一个结束或先停止一个`);
    await sleepSession(victim, '为腾出位置自动休眠');
  }
}
async function sleepSession(s, why) {
  if (s.releasing) return s.releasing;
  s.releasing = stopAdapter(s, why);
  try { await s.releasing; } finally { s.releasing = null; }
}
async function stopAdapter(s, why) {
  if (s.adapter) { try { await s.adapter.stop(); } catch (_) {} }
  s.adapter = null;
  if (s.meta.state !== 'closed') s.setMeta({ state: 'asleep' });
  s.emit('status', { state: 'asleep', note: why || '' });
  s.persist();
}

function makeAdapter(s) {
  const def = engineDef(s.meta.engine);
  if (!def) throw new Error('未知 Agent：' + s.meta.engine);
  if (!def.bin()) throw new Error(def.label + ' 未安装');
  if (def.kind === 'codex') return new CodexAdapter(s, def);
  if (def.kind === 'claude') return claudeSdkEntry() ? new ClaudeSdkAdapter(s, def) : new ClaudeCliAdapter(s, def);
  return new AcpAdapter(s, def);
}
async function ensureLive(s) {
  if (s.restartPending) {
    s.restartPending = false;
    if (s.adapter) await sleepSession(s, '应用新的设置');
  }
  if (s.live) return;
  await makeRoom(s);
  await requireNetwork(s.meta.engine, s.meta.botId);
  try { writeInstructions(s); } catch (e) { log('instructions', String(e)); }
  if (isCloud(s) && !exists(MCP_SCRIPT)) throw new Error('缺少 bothive-computer MCP 脚本，请在 App 里重启 CLI 桥');
  if (s.meta.hive) {
    if (!exists(HIVE_SCRIPT)) throw new Error('缺少 bothive-hive MCP 脚本，请在 App 里重启 CLI 桥');
    ensureHiveToken(s);
  }
  if (isCloud(s) && !readJson(path.join(DATA, 'instabox.json'), {}).apiKey) throw new Error('云端电脑需要 InstaBox API Key（CLI 舱 → 云端电脑）');
  s.adapter = makeAdapter(s);
  s.setMeta({ state: 'starting', error: '' });
  s.emit('status', { state: 'starting' });
  try {
    await s.adapter.start();
    s.setMeta({ state: 'idle' });
    s.emit('status', { state: 'idle' });
  } catch (e) {
    const msg = String(e.message || e);
    try { await s.adapter.stop(); } catch (_) {}
    s.adapter = null;
    s.setMeta({ state: 'error', error: msg });
    s.emit('notice', { level: 'error', text: '启动失败：' + msg });
    s.persist();
    throw e;
  }
}

function normalizeComputer(c) {
  if (c && c.kind === 'cloud' && /^m_[a-z0-9]{6,40}$/i.test(String(c.machineId || ''))) return { kind: 'cloud', machineId: String(c.machineId), workdir: String(c.workdir || '/data/home') };
  return { kind: 'local', machineId: '' };
}
const isCloud = (s) => s.meta.computer && s.meta.computer.kind === 'cloud';
const MCP_SCRIPT = path.join(DATA, 'bothive-computer-mcp.js');
/** The stdio MCP server a cloud agent uses for commands and files (see bothive-computer-mcp.js). */
function computerMcp(s) {
  if (!isCloud(s)) return null;
  return { name: 'bothive-computer', command: process.execPath, args: [MCP_SCRIPT, s.meta.computer.machineId, s.meta.computer.workdir || '/data/home', DATA] };
}
/**
 * bothive-hive: a stdio MCP server that gives an agent (the main agent, or a 管理 Agent) the tools
 * bot_list / bot_create / bot_send / bot_status / bot_cancel. The script calls back to this bridge
 * (POST /v1/hive/call) with a per-session token stored in a 0600 file (never on the command line);
 * the bridge parks the call until the app picks it up (GET /v1/hive/pending), runs it through its own
 * policy (bot_create still asks the user) and answers (POST /v1/hive/:id/result).
 */
const HIVE_SCRIPT = path.join(DATA, 'bothive-hive-mcp.js');
const HIVE_DIR = path.join(DATA, 'hive');
const HIVE_TOOLS = ['bot_list', 'bot_create', 'bot_send', 'bot_status', 'bot_cancel'];
let LISTEN_PORT = 0;
function hiveTokenFile(s) { return path.join(HIVE_DIR, s.meta.id + '.token'); }
function ensureHiveToken(s) {
  if (!s.meta.hive) return;
  if (!s.hiveToken) s.hiveToken = crypto.randomBytes(24).toString('hex');
  fs.mkdirSync(HIVE_DIR, { recursive: true, mode: 0o700 });
  fs.writeFileSync(hiveTokenFile(s), s.hiveToken, { mode: 0o600 });
  try { fs.chmodSync(hiveTokenFile(s), 0o600); } catch (_) {}
}
function hiveMcp(s) {
  if (!s.meta.hive || !s.hiveToken || !LISTEN_PORT) return null;
  return { name: 'bothive-hive', command: process.execPath, args: [HIVE_SCRIPT, s.meta.id, hiveTokenFile(s), String(LISTEN_PORT)] };
}
function mcpServersOf(s) { return [computerMcp(s), hiveMcp(s)].filter(Boolean); }
const HIVE_NOTE = '## 管理其他 Agent\n你是 BotHive 的主智能体。通过 MCP 服务 bothive-hive 的工具管理其他 Agent：bot_list 看有哪些 Agent、bot_send 把任务原话派给某个 Agent（它的对话里会显示来自你，默认等它做完并返回回复与改动的文件）、bot_status 看进度、bot_cancel 中断、bot_create 新建（会先请用户确认）。转达时写清目标、约束和验收标准。';
const CLOUD_NOTE = (s) => `## 你的电脑\n你的电脑是云端 InstaBox 机器 ${s.meta.computer.machineId}（工作目录 ${s.meta.computer.workdir || '/data/home'}）。\n运行代码、装依赖、构建、测试、读写项目文件，一律用 MCP 工具 computer_exec / computer_read_file / computer_write_file / computer_list，在云端执行。\n不要用本机 shell 或本机文件工具干活：本机只运行你自己（CLI 与登录始终在手机本机，云端只负责执行命令和存文件）。\n不要在云端安装或运行 codex / claude / agy，也不要把任何登录凭据复制到云端。`;
/**
 * Writes the agent's standing instructions into the local working folder as AGENTS.md / CLAUDE.md /
 * GEMINI.md (the files the three CLIs read), inside a marked block so a user's own content survives.
 */
function writeInstructions(s) {
  const parts = [];
  if (s.meta.agentName) parts.push(`你是 BotHive 里的 Agent「${s.meta.agentName}」。`);
  if (s.meta.instructions.trim()) parts.push('## 指令\n' + s.meta.instructions.trim());
  if (isCloud(s)) parts.push(CLOUD_NOTE(s));
  if (s.meta.hive) parts.push(HIVE_NOTE);
  const block = parts.length ? `<!-- bothive:start (BotHive 自动维护，请勿手改此段) -->\n${parts.join('\n\n')}\n<!-- bothive:end -->` : '';
  for (const f of ['AGENTS.md', 'CLAUDE.md', 'GEMINI.md']) {
    const file = path.join(s.meta.cwd, f);
    let cur = '';
    try { cur = fs.readFileSync(file, 'utf8'); } catch (_) {}
    const stripped = cur.replace(/<!-- bothive:start[\s\S]*?<!-- bothive:end -->\n?/g, '');
    const next = block ? block + '\n' + stripped : stripped;
    if (next !== cur) { if (next.trim()) fs.writeFileSync(file, next); else { try { fs.rmSync(file, { force: true }); } catch (_) {} } }
  }
}

async function createSession(body) {
  if (releasedBots.has(String(body.botId || ''))) throw new Error('这个 Bot 已释放');
  const engine = String(body.engine || '');
  if (!engineDef(engine)) throw new Error('未知 Agent：' + engine);
  const mode = MODES.includes(body.mode) ? body.mode : 'default';
  const id = rid('s');
  const cwd = body.cwd && String(body.cwd).startsWith('/') ? String(body.cwd) : path.join('/workspace', 'cli-sessions', id);
  fs.mkdirSync(cwd, { recursive: true });
  const s = new Session({
    id, engine, cwd, mode,
    model: String(body.model || ''), effort: String(body.effort || ''),
    title: String(body.title || '').slice(0, 80), resumeId: String(body.resumeId || ''),
    ephemeral: !!body.ephemeral, origin: body.origin === 'subagent' ? 'subagent' : 'user',
    bixRoot: body.bixRoot === true, botId: String(body.botId || ''), agentName: String(body.agentName || '').slice(0, 40),
    computer: normalizeComputer(body.computer), instructions: String(body.instructions || '').slice(0, 20000),
    hive: body.hive === true, handoff: String(body.handoff || '').slice(0, 12000),
  });
  sessions.set(id, s);
  s.persist();
  return s;
}

function snapshotTree(root) {
  const out = new Map();
  let count = 0;
  const walk = (dir, depth) => {
    if (depth > 12 || count > 20000) return;
    let entries;
    try { entries = fs.readdirSync(dir, { withFileTypes: true }); } catch (_) { return; }
    for (const e of entries) {
      if (e.name === 'node_modules' || e.name === '.git') continue;
      const p = path.join(dir, e.name);
      if (e.isDirectory()) walk(p, depth + 1);
      else if (e.isFile()) {
        try { const st = fs.statSync(p); out.set(path.relative(root, p), st.size + ':' + st.mtimeMs); count++; } catch (_) {}
      }
    }
  };
  walk(root, 0);
  return out;
}
function diffTrees(a, b) {
  const changed = [];
  for (const [k, v] of b) { if (!a.has(k)) changed.push({ path: k, kind: 'added' }); else if (a.get(k) !== v) changed.push({ path: k, kind: 'modified' }); }
  for (const k of a.keys()) if (!b.has(k)) changed.push({ path: k, kind: 'deleted' });
  return changed.slice(0, 200);
}

async function sendMessage(s, clientMsgId, text, from) {
  if (s.releasing) await s.releasing;
  if (s.archiving || s.meta.state === 'closed') throw new Error('这个 Bot 已释放');
  const cid = String(clientMsgId || '') || rid('m');
  if (s.seenClientIds.includes(cid)) return { duplicate: true };
  const t = String(text || '');
  if (!t.trim()) throw new Error('消息为空');
  s.seenClientIds.push(cid);
  if (s.seenClientIds.length > 400) s.seenClientIds.splice(0, 200);
  s.meta.lastActive = now();
  if (s.meta.state === 'running' || s.meta.state === 'starting' || s.pumping) {
    s.meta.queue.push({ clientMsgId: cid, text: t, at: now(), from: from || '' });
    s.setMeta({ queue: s.meta.queue });
    s.emit('queue', { items: s.meta.queue.map((q) => ({ clientMsgId: q.clientMsgId, text: q.text, from: q.from || '' })) });
    return { queued: true, seq: s.seq };
  }
  s.meta.queue.push({ clientMsgId: cid, text: t, at: now(), from: from || '' });
  const seq = s.seq;
  pump(s);
  return { accepted: true, seq };
}
/** Runs queued messages one turn at a time. */
async function pump(s) {
  if (s.pumping) return;
  s.pumping = true;
  try {
    while (s.meta.queue.length && s.meta.state !== 'closed') {
      const item = s.meta.queue.shift();
      s.setMeta({ queue: s.meta.queue });
      s.emit('queue', { items: s.meta.queue.map((q) => ({ clientMsgId: q.clientMsgId, text: q.text })) });
      s.emit('user', { clientMsgId: item.clientMsgId, text: item.text, from: item.from || '' });
      try {
        await ensureLive(s);
      } catch (e) {
        const err = String(e.message || e);
        s.emit('turn_end', { status: 'failed', error: err, usage: null });
        s.emit('status', { state: s.meta.state });
        finishTurnWaiters(s, rememberTurn(s, item.clientMsgId, { status: 'failed', error: err }));
        s.persist();
        continue;
      }
      const before = snapshotTree(s.meta.cwd);
      s.turnText = [];
      s.setMeta({ state: 'running' });
      s.emit('status', { state: 'running' });
      let result;
      try {
        // One-time handoff after an engine switch (standing instructions + recent context from BotHive):
        // goes in front of the first prompt only; the transcript shows the user's own text.
        let promptText = item.text;
        if (s.meta.handoff) {
          promptText = '【交接：你接手了这个 Agent 之前在另一个引擎里的工作】\n' + s.meta.handoff + '\n\n---\n' + item.text;
          s.setMeta({ handoff: '' });
          s.emit('notice', { level: 'info', text: '已把切换前的长期指令和最近对话交接给这个引擎' });
          s.persist();
        }
        result = await s.adapter.prompt(promptText);
      } catch (e) {
        result = { status: 'failed', error: String(e.message || e) };
      }
      const changed = diffTrees(before, snapshotTree(s.meta.cwd));
      if (changed.length) s.emit('files', { changed });
      s.emit('turn_end', { status: result.status || 'completed', error: result.error || '', usage: result.usage || null });
      s.meta.lastActive = now();
      if (s.meta.state !== 'closed') s.setMeta({ state: s.live ? 'idle' : 'asleep' });
      s.emit('status', { state: s.meta.state });
      finishTurnWaiters(s, rememberTurn(s, item.clientMsgId, {
        status: result.status || 'completed', error: result.error || '', text: s.turnText.join('\n\n').trim(), files: changed
      }));
      s.persist();
    }
  } finally { s.pumping = false; }
}
function rememberTurn(s, clientMsgId, result) {
  const turn = { clientMsgId, text: '', files: [], error: '', at: now(), ...result };
  s.turnResults = (s.turnResults || []).concat(turn).slice(-200);
  s.wake();
  return turn;
}
function finishTurnWaiters(s, r) { const w = s.turnWaiters.shift(); if (w) w(r); }

async function interruptSession(s, dropQueue) {
  if (dropQueue) {
    for (const q of s.meta.queue) rememberTurn(s, q.clientMsgId, { status: 'interrupted', error: '排队已取消' });
    s.setMeta({ queue: [] });
    s.emit('queue', { items: [] });
    s.persist();
  }
  if (s.adapter && s.meta.state === 'running') await s.adapter.interrupt();
}

async function applySettings(s, body) {
  const patch = {};
  if (typeof body.model === 'string') patch.model = body.model;
  if (typeof body.effort === 'string') patch.effort = body.effort;
  if (typeof body.mode === 'string' && MODES.includes(body.mode)) patch.mode = body.mode;
  if (typeof body.title === 'string') patch.title = body.title.slice(0, 80);
  if (typeof body.agentName === 'string') patch.agentName = body.agentName.slice(0, 40);
  if (typeof body.instructions === 'string') patch.instructions = body.instructions.slice(0, 20000);
  if (body.computer) {
    const next = normalizeComputer(body.computer);
    if (JSON.stringify(next) !== JSON.stringify(s.meta.computer)) patch.computer = next;
  }
  if (typeof body.hive === 'boolean') patch.hive = body.hive;
  const changed = Object.keys(patch).filter((k) => patch[k] !== s.meta[k]);
  s.setMeta(patch);
  const restartKeys = ['computer', 'instructions', 'agentName', 'hive'];
  if (changed.some((k) => restartKeys.includes(k))) {
    // Instructions and the computer are read at start: the next message restarts the agent on the same session.
    try { writeInstructions(s); } catch (_) {}
    if (inUse(s)) s.restartPending = true;
    else if (s.live) await sleepSession(s, '设置已更新，下一条消息时重新启动');
  }
  if (s.live && changed.some((k) => !['title', ...restartKeys].includes(k))) {
    try { await s.adapter.applySettings(changed); }
    catch (e) { s.emit('notice', { level: 'warn', text: '设置会在下一轮生效：' + (e.message || e) }); }
  }
  s.emit('meta', { changed });
  s.persist();
}

/** Approval cards: the adapter parks a promise here until the app answers. */
function requestApproval(s, card) {
  const requestId = rid('ap');
  return new Promise((resolve) => {
    const mode = s.meta.mode;
    const auto = autoDecision(s, card);
    if (auto) { resolve(auto); return; }
    s.pendingApprovals = s.pendingApprovals || new Map();
    s.pendingApprovals.set(requestId, resolve);
    s.emit('approval', Object.assign({ requestId, mode }, card));
  });
}
/**
 * Mode rules the bridge enforces on top of the engine's own: read_only rejects anything that writes
 * or runs, bypass approves, and a sub-agent run (no human watching) rejects what its mode does not cover.
 */
function autoDecision(s, card) {
  const allow = (card.options || []).find((o) => o.kind === 'allow_once') || (card.options || []).find((o) => /allow|accept/i.test(o.kind || o.id));
  const deny = (card.options || []).find((o) => o.kind === 'reject_once') || (card.options || []).find((o) => /reject|decline|deny/i.test(o.kind || o.id));
  if (s.meta.mode === 'read_only' && !card.readOnly) return deny ? deny.id : 'deny';
  // Cloud computer: local shell/edit requests are refused so work cannot silently happen on the phone;
  // the agent's own MCP tools (computer_*) are not local work and follow the normal rules.
  if (isCloud(s) && !card.readOnly && !card.mcp && (card.category === 'execute' || card.category === 'edit')) return deny ? deny.id : 'deny';
  if (s.meta.mode === 'bypass') return allow ? allow.id : 'allow';
  if (s.meta.mode === 'accept_edits' && card.category === 'edit') return allow ? allow.id : 'allow';
  if (s.meta.origin === 'subagent') return deny ? deny.id : 'deny';
  return null;
}
function answerApproval(s, requestId, optionId) {
  const r = s.pendingApprovals && s.pendingApprovals.get(requestId);
  if (!r) throw new Error('这个批准请求已经结束');
  s.pendingApprovals.delete(requestId);
  s.emit('approval_resolved', { requestId, optionId: String(optionId) });
  r(String(optionId));
}
function cancelApprovals(s) {
  if (!s.pendingApprovals) return;
  for (const [id, r] of s.pendingApprovals) { s.emit('approval_resolved', { requestId: id, optionId: 'cancelled' }); r('cancelled'); }
  s.pendingApprovals.clear();
}

function contextFromCodex(tu) {
  if (!tu) return null;
  const last = (tu.last && (tu.last.totalTokens ?? tu.last.total_tokens)) ?? null;
  const win = tu.modelContextWindow ?? tu.model_context_window ?? null;
  if (last == null) return null;
  // Codex reserves a 12k baseline (system prompt etc.) before it counts the window.
  const eff = win ? Math.max(0, win - 12000) : 0;
  const used = Math.max(0, last - 12000);
  return { usedTokens: last, windowTokens: win, percent: eff > 0 ? Math.min(100, Math.round((used / eff) * 100)) : null };
}

// ------------------------------------------------------------------------------------------ Codex adapter

function codexPolicy(mode) {
  switch (mode) {
    case 'read_only': return { approvalPolicy: 'on-request', sandbox: 'read-only', sandboxPolicy: { type: 'readOnly' } };
    case 'plan': return { approvalPolicy: 'on-request', sandbox: 'read-only', sandboxPolicy: { type: 'readOnly' }, plan: true };
    case 'auto': case 'bypass': return { approvalPolicy: 'never', sandbox: 'danger-full-access', sandboxPolicy: { type: 'dangerFullAccess' } };
    default: return { approvalPolicy: 'on-request', sandbox: 'workspace-write', sandboxPolicy: { type: 'workspaceWrite', networkAccess: true } };
  }
}

class CodexAdapter {
  constructor(s, def) { this.s = s; this.def = def; this.rpc = null; this.threadId = ''; this.turnId = ''; this.turnDone = null; this.skills = []; this.wasPlan = false; }
  get alive() { return !!(this.rpc && this.rpc.alive); }
  async start() {
    const s = this.s;
    const args = ['app-server'];
    // bothive-computer (cloud computer) and bothive-hive (agent management) for this app-server only
    // (-c overrides, nothing written to config.toml).
    for (const mcp of mcpServersOf(s)) args.push('-c', `mcp_servers.${mcp.name}.command=${JSON.stringify(mcp.command)}`, '-c', `mcp_servers.${mcp.name}.args=${JSON.stringify(mcp.args)}`);
    const rpc = new JsonRpcProc('codex', this.def.bin(), args, { env: agentEnv('codex', null, s.meta.botId), cwd: s.meta.cwd, jsonrpcTag: false });
    this.rpc = rpc;
    rpc.onNotify = (m, p) => this.onNotify(m, p);
    rpc.onRequest = (m, p) => this.onRequest(m, p);
    rpc.onExit = (code) => {
      if (this.turnDone) this.turnDone({ status: 'failed', error: 'Codex 进程退出 ' + code + rpc.tail() });
      cancelApprovals(s);
    };
    await rpc.request('initialize', { clientInfo: { name: 'bothive', title: 'BotHive', version: BRIDGE_VERSION }, capabilities: { experimentalApi: true } }, 30000);
    rpc.notify('initialized', {});
    const pol = this.policy();
    let r;
    if (s.meta.resumeId) {
      r = await rpc.request('thread/resume', { threadId: s.meta.resumeId, excludeTurns: true }, 60000);
    } else {
      r = await rpc.request('thread/start', { cwd: s.meta.cwd, approvalPolicy: pol.approvalPolicy, sandbox: pol.sandbox, serviceName: 'bothive', ...(s.meta.model ? { model: s.meta.model } : {}) }, 60000);
    }
    this.threadId = r.thread.id;
    s.setMeta({ resumeId: this.threadId, model: s.meta.model || r.model || '', title: s.meta.title || r.thread.name || '' });
    this.refreshSideInfo();
  }
  async refreshSideInfo() {
    const s = this.s;
    try { const a = await this.rpc.request('account/read', { refreshToken: false }, 15000); s.setMeta({ account: a.account || null }); } catch (_) {}
    try {
      const k = await this.rpc.request('skills/list', { cwds: [s.meta.cwd] }, 15000);
      this.skills = ((k.data || [])[0] || {}).skills || [];
      s.setMeta({ commands: this.skills.filter((x) => x.enabled !== false).map((x) => ({ name: x.name, description: x.description || '', kind: 'skill' })) });
    } catch (_) {}
  }
  /** A cloud agent keeps its local sandbox read-only, so real work has to go through computer_exec. */
  policy() {
    const pol = codexPolicy(this.s.meta.mode);
    if (isCloud(this.s)) return Object.assign({}, pol, { sandbox: 'read-only', sandboxPolicy: { type: 'readOnly' }, approvalPolicy: pol.approvalPolicy === 'never' ? 'never' : 'on-request' });
    return pol;
  }
  buildInput(text) {
    const m = /^\/([A-Za-z0-9_.:-]+)(\s[\s\S]*)?$/.exec(text.trim());
    const sk = m && this.skills.find((x) => x.name === m[1]);
    if (sk) return [{ type: 'text', text: '$' + sk.name + (m[2] || '') }, { type: 'skill', name: sk.name, path: sk.path }];
    return [{ type: 'text', text }];
  }
  async prompt(text) {
    const s = this.s;
    const pol = this.policy();
    const params = { threadId: this.threadId, input: this.buildInput(text), approvalPolicy: pol.approvalPolicy, sandboxPolicy: pol.sandboxPolicy };
    if (s.meta.model) params.model = s.meta.model;
    if (s.meta.effort) params.effort = s.meta.effort;
    if (pol.plan || this.wasPlan) {
      params.collaborationMode = { mode: pol.plan ? 'plan' : 'default', settings: { model: s.meta.model || null, reasoning_effort: s.meta.effort || null, developer_instructions: null } };
      this.wasPlan = !!pol.plan;
    }
    const done = new Promise((res) => { this.turnDone = res; });
    const r = await this.rpc.request('turn/start', params, 60000);
    this.turnId = r.turn.id;
    s.emit('turn_start', { turnId: this.turnId });
    const out = await done;
    this.turnDone = null;
    this.turnId = '';
    return out;
  }
  onNotify(m, p) {
    const s = this.s;
    if (p.threadId && this.threadId && p.threadId !== this.threadId) return;
    switch (m) {
      case 'item/agentMessage/delta': s.emit('text', { itemId: p.itemId, delta: p.delta || '' }, { transient: true }); break;
      case 'item/reasoning/summaryTextDelta': case 'item/reasoning/textDelta': s.emit('reasoning', { itemId: p.itemId, delta: p.delta || '' }, { transient: true }); break;
      case 'item/plan/delta': s.emit('reasoning', { itemId: p.itemId, delta: p.delta || '' }, { transient: true }); break;
      case 'item/commandExecution/outputDelta': break; // the completed item carries the output tail
      case 'item/started': this.item(p.item, false); break;
      case 'item/completed': this.item(p.item, true); break;
      case 'turn/plan/updated': s.emit('plan', { entries: (p.plan || []).map((x) => ({ text: x.step, status: x.status })) }); break;
      case 'thread/tokenUsage/updated': s.setMeta({ context: contextFromCodex(p.tokenUsage) || s.meta.context, usage: p.tokenUsage || null }); break;
      case 'error': s.emit('notice', { level: p.willRetry ? 'warn' : 'error', text: ((p.error || {}).message || '错误') + (p.willRetry ? '（正在重试）' : '') }); break;
      case 'warning': s.emit('notice', { level: 'warn', text: p.message || '' }); break;
      case 'turn/completed': {
        const t = p.turn || {};
        if (this.turnDone && (!this.turnId || t.id === this.turnId)) this.turnDone({ status: t.status || 'completed', error: (t.error || {}).message || '' });
        break;
      }
      case 'thread/name/updated': if (p.name) s.setMeta({ title: p.name }); break;
      default: break;
    }
  }
  item(it, completed) {
    const s = this.s;
    if (!it) return;
    switch (it.type) {
      case 'agentMessage':
        if (completed) { s.settle(it.id, 'message', { text: it.text || '' }); if (it.text) s.turnText.push(it.text); }
        break;
      case 'reasoning':
        if (completed) s.settle(it.id, 'reasoning_done', { text: [].concat(it.summary || []).join('\n') });
        break;
      case 'plan':
        if (completed) s.settle(it.id, 'message', { text: it.text || '', plan: true });
        break;
      case 'commandExecution':
        s.emit('tool', { itemId: it.id, name: 'shell', title: it.command || '', status: completed ? (it.exitCode === 0 || it.status === 'completed' ? 'done' : it.status === 'declined' ? 'declined' : 'failed') : 'running', detail: completed ? String(it.aggregatedOutput || '').slice(-4000) : '' });
        break;
      case 'fileChange':
        s.emit('tool', { itemId: it.id, name: 'edit', title: (it.changes || []).map((c) => (c.kind && c.kind.type ? c.kind.type : c.kind || '') + ' ' + c.path).join('\n'), status: completed ? (it.status === 'completed' ? 'done' : it.status || 'done') : 'running', detail: completed ? (it.changes || []).map((c) => c.diff || '').join('\n').slice(0, 6000) : '' });
        break;
      case 'mcpToolCall': case 'dynamicToolCall': case 'webSearch': case 'imageView': case 'collabToolCall':
        s.emit('tool', { itemId: it.id, name: it.type, title: it.tool || it.query || it.path || it.type, status: completed ? (it.status === 'failed' ? 'failed' : 'done') : 'running', detail: '' });
        break;
      case 'contextCompaction':
        if (completed) s.emit('notice', { level: 'info', text: '上下文已压缩' });
        break;
      default: break;
    }
  }
  async onRequest(m, p) {
    const s = this.s;
    if (m === 'item/commandExecution/requestApproval' || m === 'item/fileChange/requestApproval') {
      const isEdit = m.includes('fileChange');
      const decisions = Array.isArray(p.availableDecisions) && p.availableDecisions.length
        ? p.availableDecisions.filter((d) => typeof d === 'string')
        : ['accept', 'acceptForSession', 'decline', 'cancel'];
      const label = { accept: '允许一次', acceptForSession: '本会话都允许', decline: '拒绝', cancel: '拒绝并停止' };
      const kind = { accept: 'allow_once', acceptForSession: 'allow_always', decline: 'reject_once', cancel: 'reject_always' };
      const choice = await requestApproval(s, {
        category: isEdit ? 'edit' : 'execute',
        title: isEdit ? '修改文件' : '执行命令',
        detail: isEdit ? (p.reason || '') : [p.command, p.cwd ? '目录 ' + p.cwd : '', p.reason || ''].filter(Boolean).join('\n'),
        options: decisions.map((d) => ({ id: d, label: label[d] || d, kind: kind[d] || '' })),
      });
      const valid = decisions.includes(choice) ? choice : choice === 'allow' ? 'accept' : 'decline';
      return { decision: valid };
    }
    if (m === 'item/permissions/requestApproval') return { permissions: {}, scope: 'turn' };
    throw rpcError(-32601, 'BotHive 暂不支持 ' + m);
  }
  async interrupt() {
    if (this.turnId) await this.rpc.request('turn/interrupt', { threadId: this.threadId, turnId: this.turnId }, 15000).catch(() => {});
  }
  async applySettings() { /* model, effort and policy go with every turn/start */ }
  async stop() { cancelApprovals(this.s); if (this.rpc) this.rpc.kill(); this.rpc = null; }
}

// ------------------------------------------------------------------------------------------ Claude adapters

function claudePermissionMode(mode) {
  switch (mode) {
    case 'accept_edits': return 'acceptEdits';
    case 'plan': return 'plan';
    case 'auto': return 'auto';
    case 'bypass': return 'bypassPermissions';
    default: return 'default'; // read_only = default + the bridge rejects every writing tool
  }
}
/** Maps Claude SDK / stream-json messages to session events (shared by both Claude adapters). */
class ClaudeMessages {
  constructor(s) { this.s = s; this.blocks = new Map(); this.toolNames = new Map(); }
  handle(msg) {
    const s = this.s;
    switch (msg.type) {
      case 'system':
        if (msg.subtype === 'init') {
          s.setMeta({
            resumeId: msg.session_id || s.meta.resumeId,
            model: s.meta.model || '',
            activeModel: msg.model || '',
            commands: (msg.slash_commands || []).map((n) => ({ name: n, description: '', kind: 'command' })).concat(s.meta.commands.filter((c) => c.kind === 'command-info')),
          });
        } else if (msg.subtype === 'compact_boundary') {
          s.emit('notice', { level: 'info', text: '上下文已压缩' });
        }
        break;
      case 'stream_event': {
        const e = msg.event || {};
        const key = (msg.uuid || '') + ':' + (e.index ?? '');
        if (e.type === 'message_start') this.msgId = (e.message && e.message.id) || msg.uuid || rid('m');
        if (e.type === 'content_block_start') this.blocks.set(e.index, { type: (e.content_block || {}).type, id: (this.msgId || 'm') + ':' + e.index });
        if (e.type === 'content_block_delta') {
          const b = this.blocks.get(e.index) || { id: key };
          const d = e.delta || {};
          if (d.type === 'text_delta') s.emit('text', { itemId: b.id, delta: d.text || '' }, { transient: true });
          else if (d.type === 'thinking_delta') s.emit('reasoning', { itemId: b.id, delta: d.thinking || '' }, { transient: true });
        }
        break;
      }
      case 'assistant': {
        const m = msg.message || {};
        if (msg.parent_tool_use_id) break; // subagent internals stay out of the main transcript
        (m.content || []).forEach((c, i) => {
          const id = (m.id || msg.uuid || 'm') + ':' + i;
          if (c.type === 'text') { s.settle(id, 'message', { text: c.text || '' }); if (c.text) s.turnText.push(c.text); }
          else if (c.type === 'thinking') s.settle(id, 'reasoning_done', { text: c.thinking || '' });
          else if (c.type === 'tool_use') {
            this.toolNames.set(c.id, c.name);
            s.emit('tool', { itemId: c.id, name: c.name, title: toolTitle(c.name, c.input), status: 'running', detail: '' });
          }
        });
        break;
      }
      case 'user': {
        const m = msg.message || {};
        if (msg.parent_tool_use_id || !Array.isArray(m.content)) break;
        for (const c of m.content) {
          if (c.type === 'tool_result') {
            const text = Array.isArray(c.content) ? c.content.map((x) => x.text || '').join('\n') : String(c.content || '');
            s.emit('tool', { itemId: c.tool_use_id, name: this.toolNames.get(c.tool_use_id) || 'tool', title: '', status: c.is_error ? 'failed' : 'done', detail: text.slice(-4000) });
          }
        }
        break;
      }
      case 'result':
        return { status: msg.subtype === 'success' ? (msg.is_error ? 'failed' : 'completed') : (msg.subtype === 'error_during_execution' && this.interrupted ? 'interrupted' : 'failed'), error: msg.is_error ? (msg.result || (msg.errors || []).join(' ') || msg.subtype) : '', usage: { costUsd: msg.total_cost_usd, usage: msg.usage, modelUsage: msg.modelUsage, turns: msg.num_turns } };
      default: break;
    }
    return null;
  }
}
function toolTitle(name, input) {
  const i = input || {};
  return String(i.command || i.file_path || i.path || i.pattern || i.url || i.query || i.description || '').slice(0, 300);
}
async function claudeCanUse(s, toolName, input) {
  const readOnly = READ_ONLY_TOOLS.has(toolName);
  const isEdit = /^(Edit|Write|MultiEdit|NotebookEdit)$/.test(toolName);
  const choice = await requestApproval(s, {
    category: isEdit ? 'edit' : readOnly ? 'read' : 'execute', readOnly, mcp: String(toolName).startsWith('mcp__'),
    title: toolName, detail: toolTitle(toolName, input) || JSON.stringify(input || {}).slice(0, 600),
    options: [{ id: 'allow', label: '允许', kind: 'allow_once' }, { id: 'deny', label: '拒绝', kind: 'reject_once' }],
  });
  if (choice === 'allow') return { behavior: 'allow', updatedInput: input };
  return { behavior: 'deny', message: s.meta.mode === 'read_only' ? '只读模式：不允许写文件或执行命令' : '用户没有批准', interrupt: choice === 'cancelled' };
}

class ClaudeSdkAdapter {
  constructor(s, def) { this.s = s; this.def = def; this.q = null; this.ac = null; this.inbox = []; this.inboxWake = null; this.turnDone = null; this.msgs = new ClaudeMessages(s); this.running = false; }
  get alive() { return this.running; }
  input() {
    const self = this;
    return (async function* () {
      while (!self.ac.signal.aborted) {
        if (self.inbox.length) { yield self.inbox.shift(); continue; }
        await new Promise((res) => { self.inboxWake = res; self.ac.signal.addEventListener('abort', res, { once: true }); });
        self.inboxWake = null;
      }
    })();
  }
  async start() {
    const s = this.s;
    const sdk = await loadClaudeSdk();
    this.ac = new AbortController();
    const pm = claudePermissionMode(s.meta.mode);
    const options = {
      cwd: s.meta.cwd,
      abortController: this.ac,
      env: agentEnv('claude', null, s.meta.botId),
      includePartialMessages: true,
      permissionMode: pm,
      allowDangerouslySkipPermissions: true, // lets the user switch into bypass later; the pick itself is explicit
      settingSources: ['user', 'project', 'local'],
      canUseTool: (toolName, input) => claudeCanUse(s, toolName, input),
      stderr: (d) => log('claude stderr', String(d).slice(0, 300)),
    };
    const bin = claudeBin();
    if (bin) options.pathToClaudeCodeExecutable = bin;
    const servers = mcpServersOf(s);
    if (servers.length) options.mcpServers = Object.fromEntries(servers.map((m) => [m.name, { type: 'stdio', command: m.command, args: m.args }]));
    if (isCloud(s)) options.disallowedTools = CLAUDE_LOCAL_WORK_TOOLS;
    if (s.meta.model && s.meta.model !== 'default') options.model = s.meta.model;
    if (s.meta.effort) options.effort = s.meta.effort;
    if (s.meta.resumeId) options.resume = s.meta.resumeId;
    this.q = sdk.query({ prompt: this.input(), options });
    this.running = true;
    this.loop();
    const init = await Promise.race([this.q.initializationResult(), new Promise((_, rej) => setTimeout(() => rej(new Error('Claude 初始化超时')), 90000))]);
    s.setMeta({
      account: init.account || null,
      commands: (init.commands || []).map((c) => ({ name: c.name, description: c.description || '', argumentHint: c.argumentHint || '', kind: 'command' })),
      claudeVersion: init.claude_code_version || '',
    });
  }
  async loop() {
    try {
      for await (const msg of this.q) {
        const r = this.msgs.handle(msg);
        if (r && this.turnDone) { const d = this.turnDone; this.turnDone = null; d(r); this.afterTurn(); }
      }
    } catch (e) {
      if (this.turnDone) { const d = this.turnDone; this.turnDone = null; d({ status: this.msgs.interrupted ? 'interrupted' : 'failed', error: String(e.message || e) }); }
    } finally {
      this.running = false;
      cancelApprovals(this.s);
    }
  }
  async afterTurn() {
    try {
      const u = await this.q.getContextUsage({ detail: 'summary' });
      if (u) this.s.setMeta({ context: { usedTokens: u.totalTokens, windowTokens: u.maxTokens, percent: Math.round(u.percentage) } });
    } catch (_) {}
  }
  prompt(text) {
    this.msgs.interrupted = false;
    const done = new Promise((res) => { this.turnDone = res; });
    this.inbox.push({ type: 'user', message: { role: 'user', content: text }, parent_tool_use_id: null, session_id: this.s.meta.resumeId || '' });
    if (this.inboxWake) this.inboxWake();
    this.s.emit('turn_start', {});
    return done;
  }
  async interrupt() { this.msgs.interrupted = true; cancelApprovals(this.s); try { await this.q.interrupt(); } catch (_) {} }
  async applySettings(changed) {
    const s = this.s;
    if (changed.includes('model')) await this.q.setModel(s.meta.model && s.meta.model !== 'default' ? s.meta.model : undefined);
    if (changed.includes('mode')) await this.q.setPermissionMode(claudePermissionMode(s.meta.mode));
    if (changed.includes('effort')) {
      // No live effort setter: restart on the same session id once idle.
      if (s.meta.state !== 'running') { await this.stop(); await this.start(); }
      else throw new Error('推理强度在本轮结束后生效');
    }
  }
  async stop() { cancelApprovals(this.s); if (this.ac) this.ac.abort(); this.running = false; }
}

/** Fallback when the SDK cannot load: the same control protocol, spoken directly to the CLI. */
class ClaudeCliAdapter {
  constructor(s, def) { this.s = s; this.def = def; this.p = null; this.turnDone = null; this.msgs = new ClaudeMessages(s); this.pendingCtl = new Map(); this.n = 0; }
  get alive() { return !!(this.p && this.p.exitCode === null && !this.p.killed); }
  write(o) { try { this.p.stdin.write(JSON.stringify(o) + '\n'); } catch (_) {} }
  ctl(request, timeoutMs) {
    const id = 'c' + (++this.n);
    return new Promise((resolve, reject) => {
      const t = setTimeout(() => { this.pendingCtl.delete(id); reject(new Error(request.subtype + ' 超时')); }, timeoutMs || 60000);
      this.pendingCtl.set(id, { resolve: (v) => { clearTimeout(t); resolve(v); }, reject: (e) => { clearTimeout(t); reject(e); } });
      this.write({ type: 'control_request', request_id: id, request });
    });
  }
  async start() {
    const s = this.s;
    const args = ['-p', '--input-format', 'stream-json', '--output-format', 'stream-json', '--verbose', '--include-partial-messages',
      '--permission-prompt-tool', 'stdio', '--permission-mode', claudePermissionMode(s.meta.mode), '--allow-dangerously-skip-permissions'];
    if (s.meta.model && s.meta.model !== 'default') args.push('--model', s.meta.model);
    if (s.meta.effort) args.push('--effort', s.meta.effort);
    if (s.meta.resumeId) args.push('--resume', s.meta.resumeId);
    const servers = mcpServersOf(s);
    if (servers.length) args.push('--mcp-config', JSON.stringify({ mcpServers: Object.fromEntries(servers.map((m) => [m.name, { type: 'stdio', command: m.command, args: m.args }])) }));
    if (isCloud(s)) args.push('--disallowedTools', CLAUDE_LOCAL_WORK_TOOLS.join(','));
    this.p = spawn(this.def.bin(), args, { env: agentEnv('claude', null, s.meta.botId), cwd: s.meta.cwd, stdio: ['pipe', 'pipe', 'pipe'] });
    const tail = [];
    let buf = '';
    this.p.stdout.on('data', (d) => {
      buf += d;
      let i;
      while ((i = buf.indexOf('\n')) >= 0) { const line = buf.slice(0, i).trim(); buf = buf.slice(i + 1); if (line) this.line(line); }
    });
    this.p.stderr.on('data', (d) => { tail.push(String(d).trim()); if (tail.length > 10) tail.shift(); });
    this.p.on('close', (code) => {
      for (const [, c] of this.pendingCtl) c.reject(new Error('Claude 进程退出 ' + code + ' ' + tail.slice(-2).join(' ')));
      this.pendingCtl.clear();
      if (this.turnDone) { const d = this.turnDone; this.turnDone = null; d({ status: 'failed', error: 'Claude 进程退出 ' + code + ' ' + tail.slice(-2).join(' ') }); }
      cancelApprovals(s);
    });
    const init = await this.ctl({ subtype: 'initialize' }, 90000);
    s.setMeta({
      account: init.account || null,
      commands: (init.commands || []).map((c) => ({ name: c.name, description: c.description || '', argumentHint: c.argumentHint || '', kind: 'command' })),
      claudeVersion: init.claude_code_version || '',
    });
  }
  async line(line) {
    let m;
    try { m = JSON.parse(line); } catch (_) { return; }
    if (m.type === 'control_response') {
      const r = m.response || {};
      const c = this.pendingCtl.get(r.request_id);
      if (c) { this.pendingCtl.delete(r.request_id); if (r.subtype === 'success') c.resolve(r.response || {}); else c.reject(new Error(r.error || 'control error')); }
      return;
    }
    if (m.type === 'control_request') {
      const req = m.request || {};
      if (req.subtype === 'can_use_tool') {
        const r = await claudeCanUse(this.s, req.tool_name, req.input);
        this.write({ type: 'control_response', response: { subtype: 'success', request_id: m.request_id, response: r } });
      } else {
        this.write({ type: 'control_response', response: { subtype: 'error', request_id: m.request_id, error: 'unsupported ' + req.subtype } });
      }
      return;
    }
    const r = this.msgs.handle(m);
    if (r && this.turnDone) {
      const d = this.turnDone; this.turnDone = null; d(r);
      this.ctl({ subtype: 'get_context_usage' }, 20000).then((u) => {
        if (u && u.maxTokens) this.s.setMeta({ context: { usedTokens: u.totalTokens, windowTokens: u.maxTokens, percent: Math.round(u.percentage) } });
      }).catch(() => {});
    }
  }
  prompt(text) {
    this.msgs.interrupted = false;
    const done = new Promise((res) => { this.turnDone = res; });
    this.write({ type: 'user', message: { role: 'user', content: text }, parent_tool_use_id: null, session_id: this.s.meta.resumeId || '' });
    this.s.emit('turn_start', {});
    return done;
  }
  async interrupt() { this.msgs.interrupted = true; cancelApprovals(this.s); await this.ctl({ subtype: 'interrupt' }, 15000).catch(() => {}); }
  async applySettings(changed) {
    const s = this.s;
    if (changed.includes('model')) await this.ctl({ subtype: 'set_model', model: s.meta.model && s.meta.model !== 'default' ? s.meta.model : undefined }, 20000);
    if (changed.includes('mode')) await this.ctl({ subtype: 'set_permission_mode', mode: claudePermissionMode(s.meta.mode) }, 20000);
    if (changed.includes('effort')) {
      if (s.meta.state !== 'running') { await this.stop(); await this.start(); }
      else throw new Error('推理强度在本轮结束后生效');
    }
  }
  async stop() { cancelApprovals(this.s); if (this.p) { try { this.p.kill('SIGTERM'); } catch (_) {} } this.p = null; }
}

// ------------------------------------------------------------------------------------------ ACP adapter

function acpOptionsFlat(opt) {
  const out = [];
  for (const o of (opt && opt.options) || []) { if (Array.isArray(o.options)) out.push(...o.options); else out.push(o); }
  return out;
}
function findConfig(configOptions, ids, category) {
  return (configOptions || []).find((c) => ids.includes(c.id)) || (configOptions || []).find((c) => c.category === category) || null;
}
/** Picks the agent's own mode id for a unified mode by name ("Accept edits", "Plan", "Auto", ...). */
function acpModeFor(mode, available) {
  const pick = (re) => (available || []).find((m) => re.test(m.id || '') || re.test(m.name || ''));
  switch (mode) {
    case 'accept_edits': return pick(/accept/i) || pick(/edit/i);
    case 'plan': return pick(/plan/i);
    case 'auto': return pick(/auto/i);
    case 'bypass': return pick(/bypass|yolo|full/i) || pick(/auto/i);
    default: return pick(/^default$/i) || pick(/default|ask/i) || (available || [])[0];
  }
}

// Brokered ACP operations are scoped to the session. This is not an OS sandbox.
async function workspaceFile(s, requested, writing) {
  const base = path.resolve(s.meta.cwd);
  const rel = path.relative(base, path.resolve(base, String(requested)));
  const refuse = () => { throw rpcError(-32000, '只能访问当前工作区内的普通文件'); };
  if (!rel || rel === '..' || rel.startsWith('../') || path.isAbsolute(rel)) refuse();
  const components = rel.split(path.sep);
  let current = await fsp.realpath(base);
  for (const [index, component] of components.entries()) {
    current = path.join(current, component);
    const last = index === components.length - 1;
    if (writing && !last) {
      try { await fsp.mkdir(current); } catch (e) { if (e.code !== 'EEXIST') throw e; }
    }
    const stat = await fsp.lstat(current).catch(e => {
      if (writing && last && e.code === 'ENOENT') return null;
      throw e;
    });
    if (stat && (last ? !stat.isFile() || stat.nlink > 1 : !stat.isDirectory())) refuse();
  }
  return current;
}

class AcpAdapter {
  constructor(s, def) { this.s = s; this.def = def; this.rpc = null; this.sessionId = ''; this.loading = false; this.msgItem = ''; this.thoughtItem = ''; this.tools = new Map(); this.textBuf = ''; }
  get alive() { return !!(this.rpc && this.rpc.alive); }
  async start() {
    const s = this.s;
    const rpc = new JsonRpcProc(this.def.id, this.def.bin(), this.def.acpArgs || ['acp'], { env: agentEnv(this.def.id, this.def.env, s.meta.botId), cwd: s.meta.cwd });
    this.rpc = rpc;
    rpc.onNotify = (m, p) => { if (m === 'session/update') this.update(p); };
    rpc.onRequest = (m, p) => this.onRequest(m, p);
    rpc.onExit = (code) => { if (this.turnDone) { const d = this.turnDone; this.turnDone = null; d({ status: 'failed', error: '进程退出 ' + code + rpc.tail() }); } cancelApprovals(s); };
    const init = await rpc.request('initialize', acpInitParams(), 60000);
    this.caps = init.agentCapabilities || {};
    s.setMeta({ authMethods: init.authMethods || [], agentInfo: init.agentInfo || null });
    const sc = this.caps.sessionCapabilities || {};
    let res;
    try {
      if (s.meta.resumeId && sc.resume) res = await rpc.request('session/resume', { sessionId: s.meta.resumeId, cwd: s.meta.cwd, mcpServers: this.mcpServers() }, 120000);
      else if (s.meta.resumeId && this.caps.loadSession) {
        this.loading = true; // history replays as updates; the transcript already has it
        res = await rpc.request('session/load', { sessionId: s.meta.resumeId, cwd: s.meta.cwd, mcpServers: this.mcpServers() }, 120000);
        this.loading = false;
      }
      if (!res) res = await rpc.request('session/new', { cwd: s.meta.cwd, mcpServers: this.mcpServers() }, 120000);
    } catch (e) {
      this.loading = false;
      if (/auth/i.test(String(e.message))) throw new Error('需要先登录：' + e.message);
      throw e;
    }
    this.sessionId = res.sessionId || s.meta.resumeId;
    this.applyState(res);
    s.setMeta({ resumeId: this.sessionId });
    await this.applySettings(['model', 'effort', 'mode']).catch((e) => s.emit('notice', { level: 'warn', text: String(e.message || e) }));
  }
  mcpServers() {
    return mcpServersOf(this.s).map((m) => ({ name: m.name, command: m.command, args: m.args, env: [] }));
  }
  applyState(res) {
    const s = this.s;
    const patch = {};
    if (res.configOptions) patch.configOptions = res.configOptions;
    if (res.modes) patch.modes = (res.modes.availableModes || []).map((m) => ({ id: m.id, name: m.name, description: m.description || '' }));
    if (res.modes && res.modes.currentModeId) patch.agentMode = res.modes.currentModeId;
    if (res.models) patch.acpModels = res.models;
    s.setMeta(patch);
  }
  async applySettings(changed) {
    const s = this.s;
    const co = s.meta.configOptions;
    if (changed.includes('model') && s.meta.model) {
      const opt = findConfig(co, ['model'], 'model');
      if (opt) this.applyState(await this.rpc.request('session/set_config_option', { sessionId: this.sessionId, configId: opt.id, value: s.meta.model }, 30000));
      else if (s.meta.acpModels) await this.rpc.request('session/set_model', { sessionId: this.sessionId, modelId: s.meta.model }, 30000);
    }
    if (changed.includes('effort') && s.meta.effort) {
      const opt = findConfig(s.meta.configOptions, ['thought_level', 'reasoning', 'effort'], 'thought_level');
      if (opt) {
        const val = acpOptionsFlat(opt).find((o) => o.value === s.meta.effort || String(o.name).toLowerCase() === s.meta.effort.toLowerCase());
        if (val) this.applyState(await this.rpc.request('session/set_config_option', { sessionId: this.sessionId, configId: opt.id, value: val.value }, 30000));
      }
    }
    if (changed.includes('mode')) {
      const modeOpt = findConfig(s.meta.configOptions, ['mode'], 'mode');
      const avail = modeOpt ? acpOptionsFlat(modeOpt).map((o) => ({ id: o.value, name: o.name })) : s.meta.modes;
      const target = acpModeFor(s.meta.mode, avail);
      if (target) {
        if (modeOpt) this.applyState(await this.rpc.request('session/set_config_option', { sessionId: this.sessionId, configId: modeOpt.id, value: target.id }, 30000));
        else await this.rpc.request('session/set_mode', { sessionId: this.sessionId, modeId: target.id }, 30000);
        s.setMeta({ agentMode: target.id });
      }
    }
  }
  update(p) {
    const s = this.s;
    if (this.loading || (p.sessionId && this.sessionId && p.sessionId !== this.sessionId)) return;
    const u = p.update || {};
    const text = (c) => (c && c.type === 'text' ? c.text || '' : '');
    switch (u.sessionUpdate) {
      case 'agent_message_chunk': {
        if (!this.msgItem) this.msgItem = rid('am');
        const t = text(u.content);
        this.textBuf += t;
        s.emit('text', { itemId: this.msgItem, delta: t }, { transient: true });
        break;
      }
      case 'agent_thought_chunk': {
        if (!this.thoughtItem) this.thoughtItem = rid('th');
        s.emit('reasoning', { itemId: this.thoughtItem, delta: text(u.content) }, { transient: true });
        break;
      }
      case 'tool_call': case 'tool_call_update': {
        this.flushText();
        const prev = this.tools.get(u.toolCallId) || {};
        const cur = Object.assign(prev, { title: u.title || prev.title || '', kind: u.kind || prev.kind || '', status: u.status || prev.status || 'pending' });
        this.tools.set(u.toolCallId, cur);
        const detail = (u.content || []).map((c) => (c.type === 'content' ? text(c.content) : c.type === 'diff' ? `${c.path}\n${String(c.newText || '').slice(0, 2000)}` : '')).join('\n').slice(-4000);
        s.emit('tool', { itemId: u.toolCallId, name: cur.kind || 'tool', title: cur.title, status: cur.status === 'completed' ? 'done' : cur.status === 'failed' ? 'failed' : 'running', detail });
        break;
      }
      case 'plan': s.emit('plan', { entries: (u.entries || []).map((e) => ({ text: e.content, status: e.status })) }); break;
      case 'available_commands_update': s.setMeta({ commands: (u.availableCommands || []).map((c) => ({ name: c.name, description: c.description || '', argumentHint: (c.input && c.input.hint) || '', kind: 'command' })) }); break;
      case 'current_mode_update': s.setMeta({ agentMode: u.currentModeId }); break;
      case 'config_option_update': s.setMeta({ configOptions: u.configOptions }); break;
      case 'usage_update': s.setMeta({ context: { usedTokens: u.used, windowTokens: u.size, percent: u.size ? Math.round((u.used * 100) / u.size) : null }, cost: u.cost || null }); break;
      case 'session_info_update': if (u.title) s.setMeta({ title: u.title }); break;
      default: break;
    }
  }
  flushText() {
    const s = this.s;
    if (this.msgItem) { s.settle(this.msgItem, 'message', { text: this.textBuf }); if (this.textBuf.trim()) s.turnText.push(this.textBuf); }
    if (this.thoughtItem) s.settle(this.thoughtItem, 'reasoning_done', { text: '' });
    this.msgItem = ''; this.thoughtItem = ''; this.textBuf = '';
  }
  async onRequest(m, p) {
    const s = this.s;
    if (m === 'session/request_permission') {
      const tc = p.toolCall || {};
      const kind = tc.kind || (this.tools.get(tc.toolCallId) || {}).kind || '';
      const opts = (p.options || []).map((o) => ({ id: o.optionId, label: o.name, kind: o.kind }));
      const choice = await requestApproval(s, {
        category: kind === 'edit' || kind === 'delete' || kind === 'move' ? 'edit' : kind === 'read' || kind === 'search' || kind === 'fetch' || kind === 'think' ? 'read' : 'execute',
        readOnly: ['read', 'search', 'fetch', 'think'].includes(kind),
        mcp: /computer_(exec|read_file|write_file|list)|bothive-computer/.test(String(tc.title || '') + JSON.stringify(tc.rawInput || {})),
        title: tc.title || (this.tools.get(tc.toolCallId) || {}).title || '工具调用', detail: kind, options: opts,
      });
      if (choice === 'cancelled' || !opts.some((o) => o.id === choice)) {
        const rej = opts.find((o) => o.kind === 'reject_once');
        if (choice !== 'cancelled' && rej) return { outcome: { outcome: 'selected', optionId: rej.id } };
        return { outcome: { outcome: 'cancelled' } };
      }
      return { outcome: { outcome: 'selected', optionId: choice } };
    }
    if (m === 'fs/read_text_file') {
      const txt = await fsp.readFile(await workspaceFile(s, p.path, false), { encoding: 'utf8', flag: fs.constants.O_RDONLY | fs.constants.O_NOFOLLOW });
      if (p.line || p.limit) {
        const lines = txt.split('\n');
        const start = Math.max(0, (p.line || 1) - 1);
        return { content: lines.slice(start, p.limit ? start + p.limit : undefined).join('\n') };
      }
      return { content: txt };
    }
    if (m === 'fs/write_text_file') {
      if (s.meta.mode === 'read_only' || s.meta.mode === 'plan') throw rpcError(-32000, '只读模式：不允许写文件');
      if (isCloud(s)) throw rpcError(-32000, '这个 Agent 的电脑在云端：请用 computer_write_file');
      const target = await workspaceFile(s, p.path, true);
      await fsp.writeFile(target, String(p.content ?? ''), {
        flag: fs.constants.O_WRONLY | fs.constants.O_CREAT | fs.constants.O_TRUNC | fs.constants.O_NOFOLLOW
      });
      return null;
    }
    throw rpcError(-32601, 'BotHive 暂不支持 ' + m);
  }
  async prompt(text) {
    const s = this.s;
    this.textBuf = ''; this.msgItem = ''; this.thoughtItem = '';
    s.emit('turn_start', {});
    const done = new Promise((res) => { this.turnDone = res; });
    this.rpc.request('session/prompt', { sessionId: this.sessionId, prompt: [{ type: 'text', text }] })
      .then((r) => { if (this.turnDone) { const d = this.turnDone; this.turnDone = null; d({ status: r.stopReason === 'cancelled' ? 'interrupted' : r.stopReason === 'refusal' ? 'failed' : 'completed', error: r.stopReason === 'refusal' ? '模型拒绝了请求' : '', usage: r.usage || null }); } })
      .catch((e) => { if (this.turnDone) { const d = this.turnDone; this.turnDone = null; d({ status: 'failed', error: String(e.message || e) }); } });
    const out = await done;
    this.flushText();
    return out;
  }
  async interrupt() { cancelApprovals(this.s); this.rpc.notify('session/cancel', { sessionId: this.sessionId }); }
  async stop() {
    cancelApprovals(this.s);
    if (this.rpc && this.sessionId && (this.caps.sessionCapabilities || {}).close) await this.rpc.request('session/close', { sessionId: this.sessionId }, 3000).catch(() => {});
    if (this.rpc) this.rpc.kill();
    this.rpc = null;
  }
}

// ------------------------------------------------------------------------------------------ sub-agent runs

/** Running sub-agent sessions by the caller's run id, so a stopped main agent can stop its sub-agent. */
const runs = new Map();
/** One headless turn for BotHive's main agent: new session, one prompt, wait, return text + files. */
async function runOnce(body) {
  const timeoutMs = Math.min(Math.max(parseInt(body.timeoutSec || 600, 10), 30), 3600) * 1000;
  const s = await createSession({ ...body, title: body.title || '子智能体任务', origin: 'subagent', ephemeral: false });
  const runId = String(body.runId || '');
  if (runId) runs.set(runId, s);
  const result = new Promise((res) => s.turnWaiters.push(res));
  await sendMessage(s, rid('m'), String(body.prompt || ''));
  let timer;
  const timed = new Promise((res) => { timer = setTimeout(() => res({ status: 'timeout' }), timeoutMs); });
  let r = await Promise.race([result, timed]);
  clearTimeout(timer);
  if (r.status === 'timeout') {
    await interruptSession(s, true).catch(() => {});
    const late = await Promise.race([result, new Promise((res) => setTimeout(() => res(null), 15000))]);
    r = Object.assign({ status: 'timeout', error: `超过 ${timeoutMs / 1000} 秒，已中断` }, late ? { text: late.text, files: late.files } : {});
  }
  if (runId) runs.delete(runId);
  await sleepSession(s, '子任务结束');
  return { sessionId: s.meta.id, engine: s.meta.engine, model: s.meta.model, status: r.status, error: r.error || '', text: r.text || '', filesChanged: r.files || [], cwd: s.meta.cwd };
}

// ------------------------------------------------------------------------------------------ HTTP

function send(res, code, obj) {
  const body = JSON.stringify(obj);
  res.writeHead(code, { 'Content-Type': 'application/json; charset=utf-8', 'Cache-Control': 'no-store' });
  res.end(body);
}
function readBody(req) {
  return new Promise((resolve, reject) => {
    let size = 0;
    const chunks = [];
    req.on('data', (c) => { size += c.length; if (size > 4 * 1024 * 1024) { reject(new Error('请求太大')); req.destroy(); } else chunks.push(c); });
    req.on('end', () => { const t = Buffer.concat(chunks).toString('utf8'); try { resolve(t ? JSON.parse(t) : {}); } catch (e) { reject(new Error('JSON 无效')); } });
    req.on('error', reject);
  });
}
function authorized(req) {
  const h = String(req.headers.authorization || '');
  const want = Buffer.from('Bearer ' + TOKEN);
  const got = Buffer.from(h);
  return TOKEN.length >= 16 && got.length === want.length && crypto.timingSafeEqual(got, want);
}
function sessionOr404(res, id) {
  const s = sessions.get(id);
  if (!s || s.archiving) { send(res, 404, { error: '会话不存在' }); return null; }
  return s;
}

const routes = [];
function route(method, pattern, fn) { routes.push({ method, re: new RegExp('^' + pattern.replace(/:([a-z]+)/g, '(?<$1>[^/]+)') + '$'), fn }); }

route('GET', '/v1/health', async () => ({ ok: true, port: LISTEN_PORT, version: BRIDGE_VERSION, node: process.version, arch: ARCH, home: HOME, live: liveCount(), maxLive: MAX_LIVE, sessions: sessions.size }));
// Local bootstrap checks only for files. Do not launch a provider (or its auto-updater) here.
route('GET', '/v1/bix/inventory', async () => ({
  node: process.version, platform: process.platform, arch: ARCH,
  tools: BIX_ENGINES.map(id => ({ id, present: !!engineDef(id).bin(), runnable: false, version: '', loggedIn: false }))
}));
route('GET', '/v1/bix/check', async q => bixCheck(q.get('engine') || ''));
route('GET', '/v1/backends', async (q) => ({ backends: await Promise.all(allEngineIds().map((id) => engineStatus(id, q.get('refresh') === '1'))), custom: customAgents }));
route('POST', '/v1/install', async (_q, b) => {
  const engine = String(b.engine || '');
  const joined = [...jobs.values()].some(j => j.engine === engine && j.status === 'running');
  const j = startInstall(engine, b.officialOnly === true);
  return { jobId: j.id, status: j.status, joined };
});
route('GET', '/v1/jobs/:id', async (q, _b, p) => {
  const j = jobs.get(p.id);
  if (!j) throw Object.assign(new Error('任务不存在'), { status: 404 });
  const after = parseInt(q.get('after') || '0', 10);
  return { id: j.id, engine: j.engine, status: j.status, lines: j.lines.filter((l) => l.n > after), startedAt: j.startedAt, endedAt: j.endedAt };
});
route('POST', '/v1/jobs/:id/cancel', async (_q, _b, p) => {
  const j = jobs.get(p.id);
  if (!j) throw Object.assign(new Error('任务不存在'), { status: 404 });
  if (j.status !== 'running') return { ok: true };
  j.cancelled = true;
  if (j.download) j.download.abort();
  if (j.proc) { try { process.kill(-j.proc.pid, 'SIGTERM'); } catch (_) { try { j.proc.kill('SIGTERM'); } catch (_) {} } }
  return { ok: true };
});
route('POST', '/v1/custom-agents', async (_q, b) => {
  const id = String(b.id || '').toLowerCase();
  if (!/^[a-z0-9][a-z0-9_-]{0,31}$/.test(id)) throw new Error('标识只能用小写字母、数字、- 和 _');
  if (['codex', 'claude', 'antigravity'].includes(id)) throw new Error('这个标识被内置 Agent 占用');
  if (!String(b.command || '').trim()) throw new Error('命令不能为空');
  const list = loadCustomAgents().filter((a) => a.id !== id);
  list.push({ id, label: String(b.label || id).slice(0, 40), command: String(b.command).trim(), args: Array.isArray(b.args) ? b.args.map(String) : [], env: b.env && typeof b.env === 'object' ? b.env : {} });
  writeJson(AGENTS_FILE, list);
  customAgents = loadCustomAgents();
  statusCache.delete('acp:' + id);
  return { ok: true, id: 'acp:' + id };
});
route('DELETE', '/v1/custom-agents/:id', async (_q, _b, p) => {
  writeJson(AGENTS_FILE, loadCustomAgents().filter((a) => a.id !== p.id && 'acp:' + a.id !== p.id));
  customAgents = loadCustomAgents();
  return { ok: true };
});
route('GET', '/v1/models', async (q) => models(String(q.get('engine') || ''), q.get('refresh') === '1'));
route('POST', '/v1/login', async (_q, b) => loginView(await startLogin(String(b.engine || ''), String(b.method || ''), b)));
route('GET', '/v1/login/:id', async (_q, _b, p) => { const l = logins.get(p.id); if (!l) throw Object.assign(new Error('登录流程不存在'), { status: 404 }); return loginView(l); });
route('POST', '/v1/login/:id/code', async (_q, b, p) => { const l = logins.get(p.id); if (!l) throw Object.assign(new Error('登录流程不存在'), { status: 404 }); loginCode(l, b.code); return loginView(l); });
route('POST', '/v1/login/:id/cancel', async (_q, _b, p) => { const l = logins.get(p.id); if (l) await cancelLogin(l); return { ok: true }; });
route('POST', '/v1/logout', async (_q, b) => { await logout(String(b.engine || '')); return { ok: true }; });
route('POST', '/v1/secrets', async (_q, b) => {
  const engine = String(b.engine || '');
  if (!injectedEnv[engine]) throw new Error('未知 Agent');
  const allowed = ['CLAUDE_CODE_OAUTH_TOKEN', 'ANTHROPIC_API_KEY', 'OPENAI_API_KEY', 'GEMINI_API_KEY'];
  for (const [k, v] of Object.entries(b.env || {})) {
    if (!allowed.includes(k)) continue;
    if (v) { injectedEnv[engine][k] = String(v); secretValues.add(String(v)); } else delete injectedEnv[engine][k];
  }
  statusCache.delete(engine);
  return { ok: true, keys: Object.keys(injectedEnv[engine]) };
});
route('GET', '/v1/sessions', async () => ({ sessions: [...sessions.values()].filter((s) => !s.archiving && s.meta.state !== 'closed').map((s) => s.publicMeta()).sort((a, b) => b.lastActive - a.lastActive) }));
route('POST', '/v1/sessions', async (_q, b) => (await createSession(b)).publicMeta());
route('GET', '/v1/sessions/:id/events', async (q, _b, p, res) => {
  const s = sessionOr404(res, p.id);
  if (!s) return undefined;
  const after = parseInt(q.get('after') || '0', 10);
  const wait = Math.min(parseInt(q.get('wait') || '0', 10), 30) * 1000;
  const mv = parseInt(q.get('mv') || '-1', 10);
  const pick = () => s.log.filter((e) => e.seq > after);
  let evs = pick();
  if (!evs.length && wait > 0 && mv === s.metaVersion) {
    await new Promise((resolve) => { const t = setTimeout(resolve, wait); s.waiters.add(() => { clearTimeout(t); resolve(); }); });
    evs = pick();
  }
  // A client further behind than the oldest kept event gets a full resync of what is kept.
  const oldest = s.log.length ? s.log[0].seq : s.seq + 1;
  return { events: evs, meta: s.publicMeta(), metaVersion: s.metaVersion, resync: after > 0 && after < oldest - 1, next: s.seq };
});
route('POST', '/v1/sessions/:id/send', async (_q, b, p, res) => { const s = sessionOr404(res, p.id); if (!s) return undefined; return sendMessage(s, b.clientMsgId, b.text, String(b.from || '').slice(0, 40)); });
// Waits for the turn that handled a given client message id (agent-to-agent dispatch waits on it).
route('GET', '/v1/sessions/:id/turn', async (q, _b, p, res) => {
  const s = sessionOr404(res, p.id);
  if (!s) return undefined;
  const cid = String(q.get('clientMsgId') || '');
  const wait = Math.min(parseInt(q.get('wait') || '0', 10), 30) * 1000;
  const find = () => (s.turnResults || []).find((t) => t.clientMsgId === cid) || null;
  let t = find();
  if (!t && wait > 0) {
    await new Promise((resolve) => { const tm = setTimeout(resolve, wait); const w = () => { clearTimeout(tm); resolve(); }; s.waiters.add(w); });
    t = find();
  }
  return { done: !!t, turn: t, state: s.meta.state, queued: s.meta.queue.some((x) => x.clientMsgId === cid), step: lastStep(s) };
});
route('POST', '/v1/sessions/:id/settings', async (_q, b, p, res) => { const s = sessionOr404(res, p.id); if (!s) return undefined; await applySettings(s, b); return s.publicMeta(); });
route('POST', '/v1/sessions/:id/interrupt', async (_q, b, p, res) => { const s = sessionOr404(res, p.id); if (!s) return undefined; await interruptSession(s, b.dropQueue !== false); return { ok: true }; });
route('POST', '/v1/sessions/:id/approve', async (_q, b, p, res) => { const s = sessionOr404(res, p.id); if (!s) return undefined; answerApproval(s, String(b.requestId || ''), String(b.optionId || '')); return { ok: true }; });
route('POST', '/v1/sessions/:id/sleep', async (_q, _b, p, res) => { const s = sessionOr404(res, p.id); if (!s) return undefined; if (inUse(s)) throw new Error('还有任务或登录进行中'); await sleepSession(s, '手动休眠'); return { ok: true }; });
route('POST', '/v1/sessions/:id/close', async (_q, _b, p, res) => {
  const s = sessionOr404(res, p.id);
  if (!s) return undefined;
  await sleepSession(s, '已关闭');
  s.setMeta({ state: 'closed' });
  try { fs.rmSync(path.join(SESS_DIR, s.meta.id + '.json'), { force: true }); } catch (_) {}
  sessions.delete(s.meta.id);
  return { ok: true };
});
// An archive is not a close. Stop only this child's processes and retain its original session files.
// The app's atomic state.json is the source of truth; a bridge restart never wakes a saved session.
async function childLifecycle(b) {
  const id = String(b.botId || '');
  const op = b.op;
  if (!/^[A-Za-z0-9_-]{1,64}$/.test(id) || ['agent', 'cli-hub', 'shared', '_user'].includes(id) ||
      !['release', 'restore', 'expire'].includes(op)) throw new Error('无效的子 Bot');
  const owned = [...sessions.values()].filter(s => s.meta.botId === id);
  if (owned.some(protectedSession)) throw new Error('主 Bot 不能释放');
  // Legacy duplicates may point at another Bot's session. Never touch that shared transcript.
  if (b.sessionId && sessions.has(b.sessionId) && !owned.includes(sessions.get(b.sessionId))) throw new Error('会话归属冲突');
  if (op === 'restore') {
    releasedBots.delete(id);
    for (const s of owned) s.archiving = false;
    return { ok: true };
  }
  if (b.engine && [...logins.values()].some(l => l.engine === b.engine && ['starting','waiting'].includes(l.state))) {
    throw new Error('还在登录，请稍后再试');
  }
  if (owned.some(inUse)) throw new Error('还有任务、排队、确认或登录进行中');
  if (b.idleBefore && owned.some(s => s.meta.lastActive > b.idleBefore)) throw new Error('最近使用过');
  releasedBots.add(id);
  for (const s of owned) s.archiving = true;
  for (const s of owned) {
    if (s.live || s.adapter) await sleepSession(s, '已释放，保留对话');
    if (op === 'expire') {
      if (!/^s_[a-f0-9]{12}$/.test(s.meta.id)) throw new Error('会话标识异常');
      fs.rmSync(path.join(SESS_DIR, s.meta.id + '.json'), { force: true });
      sessions.delete(s.meta.id);
    }
  }
  if (op === 'expire') releasedBots.delete(id);
  return { ok: true };
}
// Cold starts only: no running session is hidden or stopped by a profile migration.
route('POST', '/v1/bix/roster', async (_q, b) => {
  const ids = b.released;
  if (!Array.isArray(ids) || ids.some(id => !/^[A-Za-z0-9_-]{1,64}$/.test(id) || ['agent', 'cli-hub', '_user', 'shared'].includes(id)))
    throw new Error('无效的子 Bot 列表');
  const owned = [...sessions.values()].filter(s => ids.includes(s.meta.botId));
  if (owned.some(s => protectedSession(s) || inUse(s) || s.live)) throw new Error('助手仍在使用');
  for (const id of ids) releasedBots.add(id);
  for (const s of owned) s.archiving = true;
  return { ok: true };
});
route('POST', '/v1/bix/lifecycle', async (_q, b) => childLifecycle(b));

/** Derive views from actual public turn events, never tool arguments, reasoning or credentials. */
function activityFor(s) {
  const items = [];
  let cur;
  const clip = (v, n = 1800) => redact(v || '').slice(0, n);
  for (const e of s.log) {
    if (e.type === 'user') {
      cur = { id: String(e.clientMsgId || e.seq), text: clip(e.text), from: clip(e.from, 80),
        at: e.t, status: 'interrupted', steps: [], output: '', files: [] };
      items.push(cur);
    }
    if (!cur) continue;
    if (e.type === 'tool' && e.title) {
      const label = clip(e.title, 110);
      if (label !== cur.steps.at(-1)) cur.steps.push(label);
      if (cur.steps.length > 10) cur.steps.shift();
    }
    if (e.type === 'message' && e.text) cur.output = clip(e.text);
    if (e.type === 'files') cur.files = (e.changed || []).slice(0, 8).map(f => clip(f.path, 160));
    if (e.type === 'turn_end') {
      cur.status = e.status; cur.ended = e.t; cur.error = clip(e.error, 420); cur = null;
    }
  }
  if (cur && (s.pumping || ['running', 'starting'].includes(s.meta.state))) {
    cur.status = s.pendingApprovals?.size ? 'approval' : 'running';
    cur.step = clip(lastStep(s), 120);
  }
  for (const q of s.meta.queue) {
    items.push({ id: q.clientMsgId, text: clip(q.text), at: q.at, from: clip(q.from, 80), status: 'queued' });
  }
  return { id: s.meta.id, botId: s.meta.botId, live: s.live, state: s.meta.state,
    busy: inUse(s), lastActive: s.meta.lastActive, items: items.slice(-32).reverse() };
}
route('POST', '/v1/bix/activity', async (_q, b) => {
  if (!Array.isArray(b.bots)) throw new Error('缺少 Bot');
  const ids = new Set(b.bots.map(String));
  const rows = [...sessions.values()].filter(s => ids.has(s.meta.botId) && !s.archiving && s.meta.state !== 'closed');
  return { sessions: rows.map(activityFor) };
});
route('POST', '/v1/run', async (_q, b) => runOnce(b));
function lastStep(s) {
  for (let i = s.log.length - 1; i >= 0; i--) {
    const e = s.log[i];
    if (e.type === 'tool') return (e.status === 'running' ? '正在 ' : '') + (e.title || e.name || '').slice(0, 80);
    if (e.type === 'turn_start' || e.type === 'user') break;
  }
  return s.meta.state === 'running' ? '思考中' : '';
}
// "需要你 / 工作中": pending approvals and running agents across every session.
route('GET', '/v1/hud', async () => {
  const needsYou = [];
  const working = [];
  for (const s of sessions.values()) {
    if (s.pendingApprovals && s.pendingApprovals.size) {
      for (const e of s.log) if (e.type === 'approval' && s.pendingApprovals.has(e.requestId)) needsYou.push({ sessionId: s.meta.id, botId: s.meta.botId, agentName: s.meta.agentName, engine: s.meta.engine, requestId: e.requestId, title: e.title, detail: e.detail, options: e.options });
    }
    if (s.meta.state === 'running' || s.meta.state === 'starting' || s.meta.queue.length) working.push({ sessionId: s.meta.id, botId: s.meta.botId, agentName: s.meta.agentName, engine: s.meta.engine, state: s.meta.state, step: lastStep(s), queued: s.meta.queue.length });
  }
  return { needsYou, working };
});
// Terminal for a local agent computer: one command in the agent's folder, 60 s cap.
route('POST', '/v1/exec', async (_q, b) => {
  const cwd = String(b.cwd || '/workspace');
  if (!cwd.startsWith('/')) throw new Error('cwd 必须是绝对路径');
  fs.mkdirSync(cwd, { recursive: true });
  const r = await runCapture('/bin/bash', ['-lc', String(b.cmd || '')], { cwd, timeoutMs: Math.min(parseInt(b.timeoutSec || 60, 10), 300) * 1000 });
  return { exitCode: r.code, output: redact(r.out).slice(-30000) };
});
// 网络检查: exit IP as an engine process sees it (curl with the same env), and whether the proxy is up.
// Per engine (and per agent with ?botId=): the effective proxy, whether it answers, and the exit IP.
async function netcheckOne(engine, botId) {
  const eff = resolveProxy(netCfg, engine, botId);
  const proxy = await proxyReachable(4000, eff.url);
  const env = engine ? agentEnv(engine, null, botId) : Object.assign(agentEnv('netcheck'), proxyEnvFor('', ''));
  const ip = proxy.ok ? await runCapture('curl', ['-s', '-m', '15', 'https://api.ipify.org?format=json'], { engine: engine || 'netcheck', env, timeoutMs: 20000 }) : { code: -1, out: '' };
  let exitIp = '';
  try { exitIp = JSON.parse(ip.out.slice(ip.out.indexOf('{'))).ip || ''; } catch (_) {}
  return { engine, botId: botId || '', source: eff.source, proxyConfigured: !!eff.url, proxyReachable: proxy.ok, proxyError: proxy.error || '', proxy: maskProxy(eff.url), exitIp, curlExit: ip.code };
}
route('GET', '/v1/netcheck', async (q) => {
  const only = String(q.get('engine') || '');
  const botId = String(q.get('botId') || '');
  const global = await netcheckOne('', '');
  const list = only ? [only] : (q.get('all') === '1' ? allEngineIds() : []);
  const engines = [];
  for (const e of list) engines.push(await netcheckOne(e, botId));
  return Object.assign({}, global, { engines });
});
route('GET', '/v1/net', async () => ({ global: { url: maskProxy(netCfg.global.url), noProxy: netCfg.global.noProxy }, engines: Object.fromEntries(Object.entries(netCfg.engines).map(([k, v]) => [k, { mode: v.mode, url: maskProxy(v.url) }])), agents: Object.fromEntries(Object.entries(netCfg.agents).map(([k, v]) => [k, { mode: v.mode, url: maskProxy(v.url) }])) }));
route('POST', '/v1/net', async (_q, b) => {
  const clean = (o) => Object.fromEntries(Object.entries(o && typeof o === 'object' ? o : {}).map(([k, v]) => [String(k).slice(0, 80), overrideOf(v)]).filter(([, v]) => v));
  if (b.global && typeof b.global === 'object') netCfg.global = { url: String(b.global.url || '').trim(), noProxy: String(b.global.noProxy || '').trim() || 'localhost,127.0.0.1,::1' };
  if (b.engines) netCfg.engines = clean(b.engines);
  if (b.agents) netCfg.agents = clean(b.agents);
  return { ok: true };
});
// ---- bothive-hive channel (see hiveMcp) ----
const hiveCalls = new Map();
let hiveWaiters = [];
function wakeHive() { const w = hiveWaiters; hiveWaiters = []; for (const f of w) f(); }
function hiveCall(s, tool, args) {
  return new Promise((resolve) => {
    const id = rid('h');
    const c = { id, sessionId: s.meta.id, botId: s.meta.botId, agentName: s.meta.agentName, tool, args, createdAt: now(), delivered: false, resolve };
    hiveCalls.set(id, c);
    const done = (r) => { if (hiveCalls.get(id) === c) { hiveCalls.delete(id); clearTimeout(c.t1); clearTimeout(c.t2); resolve(r); } };
    c.done = done;
    // Nobody picked it up: the app is not running its hive loop (closed, or an old version).
    c.t1 = setTimeout(() => { if (!c.delivered) done({ text: 'BotHive App 没有响应这次调用（App 需要在运行中）。稍后再试。', isError: true }); }, 45000);
    const limit = tool === 'bot_send' ? 3700 : tool === 'bot_create' ? 900 : 120;
    c.t2 = setTimeout(() => done({ text: `等了 ${limit} 秒没有结果`, isError: true }), limit * 1000);
    wakeHive();
  });
}
route('GET', '/v1/hive/pending', async (q) => {
  const wait = Math.min(parseInt(q.get('wait') || '0', 10) || 0, 30) * 1000;
  const take = () => [...hiveCalls.values()].filter((c) => !c.delivered);
  if (!take().length && wait > 0) await new Promise((r) => { const t = setTimeout(r, wait); hiveWaiters.push(() => { clearTimeout(t); r(); }); });
  const out = take();
  for (const c of out) c.delivered = true;
  return { calls: out.map((c) => ({ id: c.id, sessionId: c.sessionId, botId: c.botId, agentName: c.agentName, tool: c.tool, args: c.args })) };
});
route('POST', '/v1/hive/:id/result', async (_q, b, p) => {
  const c = hiveCalls.get(p.id);
  if (!c) return { ok: false };
  c.done({ text: redact(String(b.text || '')).slice(0, 60000), isError: !!b.isError });
  return { ok: true };
});
/** Called by bothive-hive-mcp.js with its session's own token (not the app's bridge token). */
async function hiveEntry(req, res) {
  let b;
  try { b = await readBody(req); } catch (_) { send(res, 400, { error: 'bad body' }); return; }
  const s = sessions.get(String(b.sessionId || ''));
  const got = Buffer.from(String(req.headers['x-hive-token'] || ''));
  const want = Buffer.from(String((s && s.hiveToken) || ''));
  if (!s || !s.meta.hive || want.length < 32 || got.length !== want.length || !crypto.timingSafeEqual(got, want)) { send(res, 401, { error: 'unauthorized' }); return; }
  const tool = String(b.tool || '');
  if (!HIVE_TOOLS.includes(tool)) { send(res, 400, { error: '未知工具 ' + tool }); return; }
  const r = await hiveCall(s, tool, b.arguments && typeof b.arguments === 'object' ? b.arguments : {});
  if (!res.writableEnded) send(res, 200, r);
}
const GRANTS_FILE = path.join(DATA, 'grants.json');
route('GET', '/v1/grants', async () => readJson(GRANTS_FILE, {}));
route('POST', '/v1/grants', async (_q, b) => {
  const g = readJson(GRANTS_FILE, {});
  const server = String(b.server || '');
  if (!/^[a-z0-9-]{1,40}$/.test(server)) throw new Error('server 无效');
  g[server] = Object.assign(g[server] || {}, Object.fromEntries(Object.entries(b.tools || {}).map(([k, v]) => [String(k), !!v])));
  writeJson(GRANTS_FILE, g);
  return g;
});
route('POST', '/v1/instabox/key', async (_q, b) => {
  const file = path.join(DATA, 'instabox.json');
  const k = String(b.apiKey || '').trim();
  if (!k) { try { fs.rmSync(file, { force: true }); } catch (_) {} return { ok: true, set: false }; }
  if (!/^ibk_[A-Za-z0-9_-]{20,80}$/.test(k)) throw new Error('InstaBox API Key 应以 ibk_ 开头');
  secretValues.add(k);
  fs.writeFileSync(file, JSON.stringify({ apiKey: k }), { mode: 0o600 });
  fs.chmodSync(file, 0o600);
  return { ok: true, set: true };
});
route('POST', '/v1/run/:id/cancel', async (_q, _b, p) => { const s = runs.get(p.id); if (s) await interruptSession(s, true); return { ok: !!s }; });

function loginView(l) { return { id: l.id, engine: l.engine, method: l.method, state: l.state, url: l.url, userCode: l.userCode, needsCode: l.needsCode || (l.state === 'waiting' && !!l.proc), lines: l.lines.slice(-20), error: l.error, startedAt: l.startedAt }; }

const server = http.createServer(async (req, res) => {
  const u = new URL(req.url, 'http://127.0.0.1');
  if (req.method === 'POST' && u.pathname === '/v1/hive/call') { await hiveEntry(req, res); return; }
  if (!authorized(req)) { send(res, 401, { error: 'unauthorized' }); return; }
  for (const r of routes) {
    if (r.method !== req.method) continue;
    const m = r.re.exec(u.pathname);
    if (!m) continue;
    try {
      const body = req.method === 'POST' ? await readBody(req) : {};
      const out = await r.fn(u.searchParams, body, Object.fromEntries(Object.entries(m.groups || {}).map(([k, v]) => [k, decodeURIComponent(v)])), res);
      if (out !== undefined && !res.headersSent) send(res, 200, out);
    } catch (e) {
      log('route error', req.method, u.pathname, String(e.message || e));
      if (!res.headersSent) send(res, e.status || 400, { error: redact(String(e.message || e)) });
    }
    return;
  }
  send(res, 404, { error: 'not found' });
});
server.requestTimeout = 0;
server.headersTimeout = 60000;

// Idle reaper: a session nobody touched for 30 minutes gives its process back.
setInterval(() => {
  for (const s of sessions.values()) {
    if (idleExpired(s, now(), IDLE_REAP_MS)) sleepSession(s, '空闲 30 分钟，自动休眠');
  }
  for (const [id, l] of logins) {
    const age = now() - l.startedAt;
    if (age >= 15 * 60 * 1000 && ['starting', 'waiting'].includes(l.state)) void cancelLogin(l);
    if (age >= 60 * 60 * 1000) logins.delete(id);
  }
  for (const [id, j] of jobs) if (j.endedAt && now() - j.endedAt > 60 * 60 * 1000) jobs.delete(id);
}, 60000).unref();

function shutdown() {
  for (const s of sessions.values()) { try { if (s.adapter) s.adapter.stop(); } catch (_) {} s.persist(); }
  if (codexControl.rpc) codexControl.rpc.kill();
  setTimeout(() => process.exit(0), 500);
}
process.on('SIGTERM', shutdown);
process.on('SIGINT', shutdown);
process.on('uncaughtException', (e) => log('uncaught', String(e && e.stack || e)));
process.on('unhandledRejection', (e) => log('unhandled', String(e && e.stack || e)));

if (require.main === module) {
  if (!TOKEN || TOKEN.length < 16) { console.error('BRIDGE_TOKEN missing'); process.exit(2); }
  loadSessions();
  server.listen(PORT, '127.0.0.1', () => {
    const port = server.address().port;
    LISTEN_PORT = port;
    log('bridge up', port);
    console.log('BRIDGE_READY ' + port);
  });
}

module.exports = { idleExpired, activityFor, codexPolicy, claudePermissionMode, acpModeFor, contextFromCodex, diffTrees, autoDecision, MODES, resolveProxy };
