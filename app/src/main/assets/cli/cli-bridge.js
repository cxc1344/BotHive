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
const { ADDRESS_HINT, LOOPBACK, KEYS: PROXY_KEYS, parseProxy, transport, safeProxyName, fetchRouted, networkCode } = require('./bothive-http');

const BRIDGE_VERSION = '0.9.2-hotfix.19-bix';
const HOME = process.env.HOME || '/root';
const DATA = path.join(HOME, '.bothive-cli');
const BIN = path.join(HOME, '.local', 'bin');
const SESS_DIR = path.join(DATA, 'sessions');
const CACHE_DIR = path.join(DATA, 'cache');
const PORT = parseInt(process.env.BRIDGE_PORT || '0', 10);
const TOKEN = process.env.BRIDGE_TOKEN || '';
const MAX_LIVE = parseInt(process.env.BRIDGE_MAX_AGENTS || '4', 10);
const DEVICE_WORKSPACE = process.env.BRIDGE_DEVICE_WORKSPACE || '';
const IDLE_REAP_MS = parseInt(process.env.BRIDGE_IDLE_MS || String(30 * 60 * 1000), 10);
const LOG_KEEP = 1500;          // settled events kept per session in memory
const DISK_KEEP = 400;          // settled events written to disk per session
const ARCH = process.arch === 'arm64' ? 'aarch64' : process.arch === 'x64' ? 'x86_64' : process.arch;

for (const d of [DATA, BIN, SESS_DIR, CACHE_DIR]) fs.mkdirSync(d, { recursive: true });

// ------------------------------------------------------------------------------------------ util

const now = () => Date.now();
const rid = (p) => p + '_' + crypto.randomBytes(6).toString('hex');
let bridgeStopping = false;
const BRIDGE_INSTANCE = rid('bridge'); // Not a credential; it identifies the lifetime of the replay and receipt cache.
function log(...a) {
  const line = new Date().toISOString() + ' ' + a.map((x) => (typeof x === 'string' ? x : JSON.stringify(x))).join(' ');
  try { fs.appendFileSync(path.join(DATA, 'bridge.log'), redact(line) + '\n'); } catch (_) {}
}
/** Secrets handed in by the app (setup token, API keys) never reach a log line. */
const secretValues = new Set();
function redact(s) {
  let out = String(s);
  for (const v of secretValues) if (v && v.length >= 6) out = out.split(v).join('[secret]');
  return out.replace(/((?:https?|socks5h?):\/\/)[^/?#@\s]+@/gi, '$1[hidden]@');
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
 * Network settings arrive over authenticated loopback after the app confirms the process.
 * The production launcher keeps the network gate closed until POST /v1/net. Each override is
 * { mode: 'inherit' | 'none' | 'custom', url }. Precedence: agent > engine > global. Mirrors
 * CliNet.resolve in the app (keep both in sync; both are unit-tested).
 */
const netCfg = { global: { url: process.env.BOTHIVE_PROXY || '', noProxy: process.env.BOTHIVE_NO_PROXY || LOOPBACK.join(',') }, engines: {}, agents: {} };
let netReady = process.env.BOTHIVE_NET_PENDING !== '1';
function overrideOf(o) {
  if (!o || typeof o !== 'object') return null;
  if (o.mode === 'none') return { mode: 'none', url: '' };
  if (o.mode === 'custom') return { mode: 'custom', url: String(o.url || '').trim() };
  return null;
}
/** Effective proxy of one engine process: { url ('' = direct), noProxy, source: agent | engine | global }. */
function resolveProxy(cfg, engine, botId) {
  const a = botId ? overrideOf((cfg.agents || {})[botId]) : null;
  const e = overrideOf((cfg.engines || {})[engine]);
  const o = a || e;
  return { url: o ? o.url : String((cfg.global || {}).url || ''), noProxy: String((cfg.global || {}).noProxy || '') || LOOPBACK.join(','), invalid: o?.mode === 'custom' && !o.url, source: a ? 'agent' : e ? 'engine' : 'global' };
}
function proxyEnvFor(engine, botId) {
  const p = effectiveRoute(engine, botId);
  const env = transport(p.url, p.noProxy, true);
  if (p.url) env.NODE_USE_ENV_PROXY = '1';
  return env;
}
function effectiveRoute(engine, botId) {
  if (!netReady) throw new Error('正在接收网络配置，外部连接尚未开放');
  const result = resolveProxy(netCfg, engine, botId);
  if (result.invalid) throw new Error(ADDRESS_HINT);
  return result;
}
function routeKey(engine, botId) {
  const p = resolveProxy(netCfg, engine, botId);
  return JSON.stringify([p.url, p.noProxy, p.invalid]);
}
/** Kill-switch: with a proxy configured but unusable, no engine starts (no direct fallback). */
function proxyReachable(timeoutMs = 4000, url) {
  let proxy;
  try { proxy = parseProxy(url); }
  catch (e) { return Promise.resolve({ ok: false, configured: true, error: e.message }); }
  if (!proxy) return Promise.resolve({ ok: true, configured: false });
  const { host, port } = proxy;
  return new Promise((resolve) => {
    const sock = require('net').connect({ host, port });
    const t = setTimeout(() => { sock.destroy(); resolve({ ok: false, configured: true, error: `连不上代理 ${host}:${port}` }); }, timeoutMs);
    sock.once('connect', () => { clearTimeout(t); sock.end(); resolve({ ok: true, configured: true }); });
    sock.once('error', (e) => { clearTimeout(t); resolve({ ok: false, configured: true, error: `连不上代理 ${host}:${port}：${e.code || e.message}` }); });
  });
}
async function requireNetwork(engine, botId) {
  const r = await proxyReachable(4000, effectiveRoute(engine, botId).url);
  if (!r.ok) throw new Error(r.error + '。已按设置保持离线（不会绕过代理直连）');
}
function agentEnv(engine, extra, botId, pendingRoute = null) {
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
  Object.assign(env, injectedEnv[engine] || {}, extra || {});
  // The route selected in Network owns transport. Do not let a custom env bypass the app policy.
  for (const k of PROXY_KEYS) delete env[k];
  if (pendingRoute) {
    Object.assign(env, transport(pendingRoute.url, pendingRoute.noProxy, true));
    if (pendingRoute.url) env.NODE_USE_ENV_PROXY = '1';
  } else Object.assign(env, proxyEnvFor(engine, botId));
  applyGuestCa(env);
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
        this.stderrTail.push(redact(l).replace(/\x1b\[[0-9;]*m/g, ''));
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
  const j = { id: rid('job'), engine, route: effectiveRoute(engine), routeKey: routeKey(engine), status: 'running', lines: [], startedAt: now(), endedAt: 0, proc: null, cancelled: false };
  jobs.set(j.id, j);
  return j;
}
function jobLog(j, line) {
  j.lines.push({ n: j.lines.length + 1, t: now(), text: redact(String(line)).slice(0, 600) });
  if (j.lines.length > 800) j.lines.splice(0, j.lines.length - 800);
}
async function fetchJson(url, opts = {}) {
  if (opts.job?.cancelled) throw new Error('已取消');
  const timeout = AbortSignal.timeout(opts.timeoutMs || 60000);
  const ac = opts.job ? new AbortController() : null;
  if (ac) opts.job.download = ac;
  let r;
  try {
    r = await fetchRouted(url, {
      headers: { 'User-Agent': 'BotHive-CLI-Bridge/' + BRIDGE_VERSION, ...(opts.headers || {}) },
      signal: ac ? AbortSignal.any([timeout, ac.signal]) : timeout,
      exactUrl: opts.exactUrl === true,
    }, opts.route || effectiveRoute(opts.engine));
    if (opts.exactUrl && r.url !== new URL(url).href) throw new Error('拒绝 npm 元数据重定向');
    if (!r.ok) throw Object.assign(new Error('服务返回 HTTP ' + r.status), { httpStatus: r.status });
    return await r.json();
  } finally {
    r?.dispose();
    if (opts.job && opts.job.download === ac) opts.job.download = null;
  }
}
/** Streams a download to disk with progress lines and an optional digest check (sha256 / sha512). */
async function download(j, url, file, digest, exactUrl = false) {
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
  let r;
  try {
    r = await fetchRouted(url, { signal: controller.signal, exactUrl,
      headers: { 'User-Agent': 'BotHive-CLI-Bridge/' + BRIDGE_VERSION } }, j.route);
    if (exactUrl && r.url !== link.href) throw new Error('拒绝 npm 发布包重定向');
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
        if (pct >= 0 && pct >= lastPct + 5) { lastPct = pct; jobLog(j, "下载中 " + pct + "% (" + (got / 1048576).toFixed(1) + " MB)"); }
      }
    } finally { await out.close(); }
    if (j.cancelled) throw new Error('已取消');
  } finally {
    r?.dispose();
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
    const env = { ...(opts.env || agentEnv(j.engine, null, '', j.route)) };
    if (!opts.isolatedStage) for (const key of Object.keys(injectedEnv[j.engine] || {})) delete env[key];
    const p = spawn(cmd, args, { env, cwd: opts.cwd || HOME, stdio: ['ignore', 'pipe', 'pipe'] });
    j.proc = p;
    const line = l => { jobLog(j, l); opts.onLine?.(l); };
    streamLines(p.stdout, line);
    streamLines(p.stderr, line);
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

const CODEX_BUILDS = path.join(DATA, 'codex-builds');
const CODEX_NPM_REGISTRY = 'https://registry.npmjs.org';

function verifiedCodexPath(stage, bin) {
  const pathReal = fs.realpathSync(bin);
  const root = fs.realpathSync(stage);
  if (!pathReal.startsWith(root + path.sep) || !fs.statSync(pathReal).isFile()) {
    throw new Error('安装包没有有效的 Codex 入口');
  }
  fs.accessSync(pathReal, fs.constants.X_OK);
  return bin;
}

async function stageCodex(j, source, prepare) {
  if (j.cancelled) return false;
  fs.mkdirSync(CODEX_BUILDS, { recursive: true, mode: 0o700 });
  const stage = fs.realpathSync(fs.mkdtempSync(path.join(CODEX_BUILDS, 'build-')));
  let promoted = false;
  let link = '';
  try {
    // Use the same route as the original install attempt and no existing profile/credential.
    // npm ignores install scripts; its platform package supplies the official native binary.
    const env = {
      HOME: stage, USER: 'root', LANG: 'C.UTF-8', TERM: 'dumb', NO_COLOR: '1', TMPDIR: stage,
      PATH: agentPath(), BROWSER: '/bin/true', DISABLE_AUTOUPDATER: '1',
      ...transport(j.route.url, j.route.noProxy, true),
    };
    if (j.route.url) env.NODE_USE_ENV_PROXY = '1';
    const ready = await prepare(stage, env);
    const bin = verifiedCodexPath(stage, typeof ready === 'string' ? ready : ready.bin);
    const expected = typeof ready === 'string' ? '' : ready.version;
    if (j.cancelled) return false;
    let version = '';
    const status = await runJobCmd(j, bin, ['--version'], {
      env, cwd: stage, isolatedStage: true, onLine: line => {
        const m = /\bcodex(?:-cli)?\s+v?(\d+\.\d+\.\d+)(?:\b|[-+])/.exec(line);
        if (m) version = m[1];
      },
    });
    if (j.cancelled) return false;
    if (status !== 0 || !version) throw new Error('新 Codex 无法正常运行');
    if (expected && version !== expected) throw new Error('Codex 原生程序版本与 npm 外壳不一致');
    // Same-directory rename replaces a legacy file or symlink atomically, without opening its
    // target for writing or unlinking it first. Existing processes and account files are untouched.
    link = path.join(BIN, '.' + rid('codex-next'));
    fs.symlinkSync(bin, link);
    fs.renameSync(link, path.join(BIN, 'codex'));
    promoted = true;
    jobLog(j, 'Codex ' + version + ' 已从' + source + '安装并通过本机检查');
    return true;
  } finally {
    if (link) { try { fs.unlinkSync(link); } catch (_) {} }
    if (!promoted) fs.rmSync(stage, { recursive: true, force: true });
  }
}

const CODEX_NPM_ENGINE = '@openai/codex';
const CODEX_NPM_PLATFORM = {
  x64: { arch: 'x64', triple: 'x86_64-unknown-linux-musl', elf: 62 },
  arm64: { arch: 'arm64', triple: 'aarch64-unknown-linux-musl', elf: 183 },
};

function codexNpmArtifact(meta, expected) {
  const exact = CODEX_NPM_REGISTRY + '/@openai/codex/-/codex-' + expected + '.tgz';
  const sri = /^sha512-([A-Za-z0-9+/]{86}==)$/.exec(meta?.dist?.integrity || '');
  const bytes = sri && Buffer.from(sri[1], 'base64');
  if (meta?.name !== CODEX_NPM_ENGINE || meta.version !== expected || meta?.dist?.tarball !== exact ||
      !bytes || bytes.length !== 64 || bytes.toString('base64') !== sri[1] ||
      !Number.isSafeInteger(meta.dist.unpackedSize) || meta.dist.unpackedSize < 1 ||
      meta.dist.unpackedSize > 1024 * 1024 * 1024)
    throw new Error('官方 npm 发布包的版本、地址或 SHA-512 元数据不匹配');
  return { url: exact, digest: { algo: 'sha512', hex: bytes.toString('hex') }, unpacked: meta.dist.unpackedSize };
}

function codexInstalledPackage(root, file) {
  try {
    if (fs.realpathSync(file) === file && file.startsWith(fs.realpathSync(root) + path.sep) && fs.lstatSync(file).isFile())
      return readJson(file, null);
  } catch (_) { /* Package or an exact contained path is absent. */ }
  return null;
}

function assertCodexNative(file, platform) {
  let fd;
  try {
    if (fs.realpathSync(file) !== file || !fs.lstatSync(file).isFile()) throw new Error('not a regular file');
    fs.accessSync(file, fs.constants.X_OK);
    fd = fs.openSync(file, fs.constants.O_RDONLY | fs.constants.O_NOFOLLOW);
    const header = Buffer.alloc(20);
    if (fs.readSync(fd, header, 0, header.length, 0) !== header.length ||
        header.readUInt32BE(0) !== 0x7f454c46 || header[4] !== 2 || header[5] !== 1 ||
        ![2, 3].includes(header.readUInt16LE(16)) || header.readUInt16LE(18) !== platform.elf)
      throw new Error('ELF architecture mismatch');
  } catch (_) { throw new Error('npm 原生 Codex 文件缺失、不可执行或不是本机 Linux ELF'); }
  finally { if (fd !== undefined) fs.closeSync(fd); }
}

function checkCodexNpmSpace(dir, required) {
  let space;
  try { space = fs.statfsSync(dir); } catch (_) { return; } // Some supported PRoot builds do not expose statfs.
  if (Number.isFinite(space.bavail) && space.bavail >= 0 && space.bsize > 0 && space.bavail * space.bsize < required)
    throw new Error('安装 Codex 的可用空间不足（需要至少 ' + Math.ceil(required / 1048576) + ' MiB）');
}

async function installCodexNpm(j) {
  return stageCodex(j, '官方 npm', async (stage, env) => {
    const platform = CODEX_NPM_PLATFORM[process.arch];
    if (!platform) throw new Error('官方 npm 暂不提供此 Linux 架构的 Codex');
    const alias = '@openai/codex-linux-' + platform.arch;
    const metadata = CODEX_NPM_REGISTRY + '/@openai%2fcodex/';
    const opts = { route: j.route, job: j, exactUrl: true, headers: { Accept: 'application/json' } };
    const wrapper = await fetchJson(metadata + 'latest', opts);
    const version = wrapper?.version;
    if (typeof version !== 'string' || !/^\d{1,8}\.\d{1,8}\.\d{1,8}$/.test(version))
      throw new Error('官方 npm 未返回稳定版 Codex');
    const nativeVersion = version + '-linux-' + platform.arch;
    const aliasSpec = 'npm:@openai/codex@' + nativeVersion;
    if (wrapper.bin?.codex !== 'bin/codex.js' || wrapper.optionalDependencies?.[alias] !== aliasSpec)
      throw new Error('官方 Codex 外壳没有声明匹配的 ' + platform.arch + ' 原生包');
    const wrapperTar = codexNpmArtifact(wrapper, version);
    const native = await fetchJson(metadata + nativeVersion, opts);
    const nativeTar = codexNpmArtifact(native, nativeVersion);
    const platformOk = meta => Array.isArray(meta?.os) && meta.os.length === 1 && meta.os[0] === 'linux' &&
      Array.isArray(meta.cpu) && meta.cpu.length === 1 && meta.cpu[0] === platform.arch;
    if (!platformOk(native)) throw new Error('官方 npm 原生包并非本机 Linux 架构');
    const unpack = wrapperTar.unpacked + nativeTar.unpacked;
    checkCodexNpmSpace(stage, unpack);
    jobLog(j, '准备 Codex ' + version + ' 官方外壳和 Linux ' + platform.arch + ' 原生包（两项均必装）');
    const wrapperFile = path.join(stage, 'wrapper.tgz');
    const nativeFile = path.join(stage, 'native.tgz');
    await download(j, wrapperTar.url, wrapperFile, wrapperTar.digest, true);
    await download(j, nativeTar.url, nativeFile, nativeTar.digest, true);
    if (j.cancelled) throw new Error('已取消');
    checkCodexNpmSpace(stage, unpack + fs.statSync(wrapperFile).size + fs.statSync(nativeFile).size);
    const prefix = path.join(stage, 'prefix');
    const npmrc = path.join(stage, 'empty.npmrc');
    const globalrc = path.join(stage, 'global.npmrc');
    const cache = path.join(stage, 'npm-cache');
    fs.mkdirSync(prefix, { mode: 0o700 });
    fs.writeFileSync(npmrc, '', { mode: 0o600, flag: 'wx' });
    fs.writeFileSync(globalrc, '', { mode: 0o600, flag: 'wx' });
    // Both verified tarballs are required top-level dependencies under their real resolution
    // names. npm cannot silently omit the vendor payload; no hooks, optional downloads or registry
    // requests run during extraction. Relative file references point only into this private stage.
    fs.writeFileSync(path.join(prefix, 'package.json'), JSON.stringify({
      name: 'bothive-codex-staged', version: '1.0.0', private: true,
      dependencies: { [CODEX_NPM_ENGINE]: 'file:../wrapper.tgz', [alias]: 'file:../native.tgz' },
    }), { mode: 0o600, flag: 'wx' });
    const args = ['install', '--offline', '--no-update-notifier', '--omit=optional', '--os=linux', '--cpu=' + platform.arch,
      '--registry', CODEX_NPM_REGISTRY, '--userconfig', npmrc, '--globalconfig', globalrc,
      '--cache', cache, '--ignore-scripts', '--no-audit', '--no-fund', '--loglevel', 'error'];
    const code = await runJobCmd(j, await npmCmd(), args, {
      env: { ...env, npm_config_update_notifier: 'false' }, cwd: prefix, isolatedStage: true,
    });
    if (code !== 0 || j.cancelled) throw new Error(j.cancelled ? '已取消' : 'npm 无法安装两个已校验的包（退出码 ' + code + '）');
    const wrapperDir = path.join(prefix, 'node_modules', CODEX_NPM_ENGINE);
    const nativeDir = path.join(prefix, 'node_modules', alias);
    const w = codexInstalledPackage(stage, path.join(wrapperDir, 'package.json'));
    const n = codexInstalledPackage(stage, path.join(nativeDir, 'package.json'));
    if (w?.name !== CODEX_NPM_ENGINE || w.version !== version || w.bin?.codex !== 'bin/codex.js' ||
        w.optionalDependencies?.[alias] !== aliasSpec || n?.name !== CODEX_NPM_ENGINE ||
        n.version !== nativeVersion || !platformOk(n))
      throw new Error('npm 安装结果缺少匹配的外壳或原生包 ' + alias);
    const entry = path.join(wrapperDir, 'bin', 'codex.js');
    if (fs.realpathSync(entry) !== entry) throw new Error('Codex 外壳入口不是已校验发布包内的文件');
    assertCodexNative(path.join(nativeDir, 'vendor', platform.triple, 'bin', 'codex'), platform);
    for (const file of [cache, npmrc, globalrc, wrapperFile, nativeFile]) fs.rmSync(file, { recursive: true, force: true });
    return { bin: entry, version };
  });
}

function officialReleaseAsset(rel, name) {
  const entry = rel?.assets?.find(x => x.name === name);
  const digest = /^sha256:([0-9a-f]{64})$/i.exec(entry?.digest || '');
  if (!digest) throw new Error('GitHub 发布包没有 SHA-256');
  const link = new URL(entry.browser_download_url || '');
  const file = link.pathname.split('/');
  if (link.origin !== 'https://github.com' || link.username || link.password || link.search || link.hash ||
      file.length !== 7 || file.slice(1, 5).join('/') !== 'openai/codex/releases/download' ||
      !file[5] || decodeURIComponent(file[6]) !== name) throw new Error('不是官方 Codex 发布文件');
  return { url: link.href, digest: { algo: 'sha256', hex: digest[1] } };
}

async function installCodexRelease(j) {
  return stageCodex(j, '官方 GitHub', async (stage, env) => {
    const executable = 'codex-' + ARCH + '-unknown-linux-musl';
    const rel = await fetchJson('https://api.github.com/repos/openai/codex/releases/latest', {
      route: j.route, headers: { Accept: 'application/vnd.github+json' }, job: j,
    });
    if (j.cancelled) throw new Error('已取消');
    async function get(binary) {
      const name = binary + '.tar.gz';
      const info = officialReleaseAsset(rel, name);
      const archive = path.join(stage, name);
      await download(j, info.url, archive, info.digest);
      if (j.cancelled) throw new Error('已取消');
      if (await runJobCmd(j, 'tar', ['-xzf', archive, '-C', stage, '--', binary], { env, cwd: stage, isolatedStage: true }) !== 0)
        throw new Error('GitHub 包解压失败');
      fs.unlinkSync(archive);
      return verifiedCodexPath(stage, path.join(stage, binary));
    }
    const bin = await get(executable);
    const helper = 'codex-code-mode-host-' + ARCH + '-unknown-linux-musl';
    if (!j.cancelled && rel.assets.some(x => x.name === helper + '.tar.gz')) {
      try { fs.renameSync(await get(helper), path.join(stage, 'codex-code-mode-host')); }
      catch (e) {
        if (j.cancelled) throw e;
        jobLog(j, '可选 Codex 组件未安装，不影响启动');
      }
    }
    return bin;
  });
}

async function installCodex(j) {
  jobLog(j, '从官方 npm 安装 @openai/codex');
  try {
    if (await installCodexNpm(j)) return true;
  } catch (e) {
    if (j.cancelled) return false;
    jobLog(j, '官方 npm 安装失败：' + e.message);
  }
  if (j.cancelled) return false;
  jobLog(j, '改用官方 GitHub 发布包（要求 SHA-256）');
  return installCodexRelease(j);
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
const MANIFEST_RETRY = new Set(['EAI_AGAIN', 'ECONNRESET', 'ETIMEDOUT', 'EPIPE', 'UND_ERR_SOCKET',
  'UND_ERR_CONNECT_TIMEOUT', 'UND_ERR_HEADERS_TIMEOUT', 'UND_ERR_BODY_TIMEOUT', 'MANIFEST_TIMEOUT']);
async function agyReleaseManifest(j, platform) {
  for (let attempt = 0; attempt < 2; attempt++) {
    if (j.cancelled) throw new Error('已取消');
    try {
      return await fetchJson(AGY_MANIFEST_BASE + platform + '.json', { route: j.route, job: j, timeoutMs: 20000 });
    } catch (e) {
      if (j.cancelled) throw new Error('已取消');
      const code = networkCode(e);
      const status = Number.isInteger(e.httpStatus) ? e.httpStatus : 0;
      const detail = status ? 'HTTP ' + status : code || '无有效 HTTPS 响应';
      if (attempt === 0 && (MANIFEST_RETRY.has(code) || [502, 503, 504].includes(status))) {
        jobLog(j, '官方发布清单暂时读取失败（' + detail + '），按原网络设置重试一次');
        await new Promise(done => setTimeout(done, 700));
        continue;
      }
      throw new Error('官方发布清单读取失败（' + detail + '）。请检查到 Google 发布服务的网络；没有切换路由。尚未进入下载或登录。');
    }
  }
  throw new Error('官方发布清单不可用');
}
async function installAntigravity(j) {
  // Same source and checks as the official install.sh, done in Node: the Ubuntu base has no curl,
  // and a `curl | bash` pipe would pick the Android (bionic) build when uname -o says Android.
  const arch = ARCH === 'aarch64' ? 'arm64' : ARCH === 'x86_64' ? 'amd64' : ARCH;
  const platform = `linux_${arch}`;
  jobLog(j, '读取发布清单 ' + platform);
  const man = await agyReleaseManifest(j, platform);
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
    if (j.cancelled || j.routeKey !== routeKey(engine) || officialOnly && !j.officialOnly) throw new Error('已有安装在进行，请稍后重试');
    return j;
  }
  const j = newJob(engine);
  j.officialOnly = officialOnly;
  const fn = engine === 'codex' ? installCodex : engine === 'claude' ? installClaude : engine === 'antigravity' ? installAntigravity : null;
  if (!fn) { j.status = 'failed'; jobLog(j, '这个 Agent 不能在这里安装：自定义 ACP 命令请自己装好'); j.endedAt = now(); return j; }
  (async () => {
    try {
      const route = await proxyReachable(4000, j.route.url);
      if (!route.ok) throw new Error(route.error + '。已按设置保持离线（不会绕过代理直连）');
      if (j.cancelled) throw new Error('已取消');
      const ok = await fn(j);
      if (j.cancelled) throw new Error('已取消');
      const st = await engineStatus(engine, true);
      j.status = j.cancelled ? 'cancelled' : ok && st.installed && st.runnable ? 'done' : 'failed';
      jobLog(j, st.installed && st.runnable ? `已安装：${st.version || '(版本未知)'}` : '安装后未找到可运行的工具，请核对 ABI、操作系统和代理设置');
    } catch (e) {
      j.status = j.cancelled ? 'cancelled' : 'failed';
      jobLog(j, '失败：' + (e.message || e));
    }
    j.endedAt = now();
  })();
  return j;
}

// ------------------------------------------------------------------------------------------ status, login

// Separate provider credentials from Codex's native auth.json. Only the selected
// provider may refresh. Never send a refresh token through Android's HTTP API.
const oauthFile = path.join(DATA, 'chatgpt-private.json');
const oauthHost = path.join(DATA, 'chatgpt-host.json');
let external = readJson(oauthFile, null);
let renewing = null, signingOut = false;
function privateSave(file, value) {
  const tmp = file + '.' + crypto.randomUUID();
  try {
    fs.writeFileSync(tmp, JSON.stringify(value), {flag:'wx',mode:0o600});
    fs.renameSync(tmp,file);
  } finally { try { fs.unlinkSync(tmp); } catch {} }
}
function hostId() {
  let id = readJson(oauthHost,null);
  if (!id) { id = 'urn:uuid:' + crypto.randomUUID(); privateSave(oauthHost,id); }
  return id;
}
function providerAction(method, action, login, previous) {
  const env = agentEnv('codex',null,null,effectiveRoute('codex'));
  const host = hostId();
  return new Promise((resolve,reject) => {
    const child = require('child_process').fork(path.join(__dirname,'bothive-oauth.mjs'),[],{
      cwd:HOME, env, execArgv:[], stdio:['ignore','ignore','ignore','ipc']
    });
    if (login) login.proc = child;
    let ended = false, timer;
    const fail = kind => settle(null,kind || 'provider_failed');
    function settle(result,kind) {
      if (ended) return;
      ended = true;
      clearTimeout(timer);
      if (login) login.proc = null;
      if (kind) { child.kill(); reject(Object.assign(new Error('授权未完成，请检查网络或重新登录'),{kind})); }
      else resolve(result);
    }
    function limit(ms) {
      clearTimeout(timer);
      timer = setTimeout(()=>fail('provider_timeout'),ms);
    }
    limit(35000);
    child.on('error',()=>fail());
    child.on('exit',()=>fail());
    child.on('message',m=>{
      if (ended) return;
      try {
        if (login && !['starting','waiting'].includes(login.state)) return fail();
        if (m.invalidated && previous && external === previous && action === 'refresh') {
          previous.grant = {scopes:[]};
          privateSave(oauthFile,previous);
          return;
        }
        if (m.error) return fail(m.error);
        if (m.url && login && login.state === 'starting') {
          const u = new URL(m.url);
          if (u.origin !== 'https://auth.openai.com' || u.username || u.password ||
              !['/oauth/authorize','/api/accounts/authorize'].includes(u.pathname)) return fail();
          login.url = u.href;
          login.state = 'waiting';
          limit(5*60000);
          return;
        }
        if (m.rotation && previous && external === previous && action === 'refresh') {
          previous.grant = m.rotation;
          privateSave(oauthFile,previous);
          return;
        }
        if (m.done && action === 'logout') return settle(true);
        const g = m.grant;
        if (!g || !(method === 'pi' ? g.access && g.accountId && g.refresh && Number.isFinite(g.expires)
            : g.accessToken && g.scopes.includes('resource.invoke') && g.scopes.includes('chatgpt.tokens.use.direct') && Number.isFinite(g.expiresAt))) return fail();
        settle({method,grant:g});
      } catch { fail(); }
    });
    child.send({method,action,host,grant:previous?.grant}, e=>{if(e)fail()});
  });
}
function activate(record) {
  privateSave(oauthFile,record);
  external = record;
  try { fs.rmSync(path.join(CACHE_DIR,'models-codex.json'),{force:true}); } catch {}
  statusCache.delete('codex');
  codexControl.close('登录方式已更新');
  for (const s of sessions.values()) if (s.meta.engine === 'codex') s.restartPending = true;
}
async function accessRecord(force=false) {
  if (signingOut) throw new Error('正在退出登录');
  if (!external) return null;
  if (renewing) return renewing;
  const previous = external;
  const {method,grant:g} = previous;
  if (method === 'siwc' && (!g.scopes?.includes('resource.invoke') || !g.scopes.includes('chatgpt.tokens.use.direct')))
    throw new Error('ChatGPT 套餐权限已失效，请退出后重新授权');
  if (!force && (method === 'pi' ? g.expires : g.expiresAt) > now()+60000 && !g.pendingIdentity) return previous;
  renewing = providerAction(method,'refresh',null,previous).then(next=>{
    if (external !== previous || signingOut) throw new Error('账号已切换');
    privateSave(oauthFile,next);
    external = next;
    return next;
  }).finally(()=>{ renewing=null; });
  return renewing;
}
function guestCaFile() {
  for (const file of ['/etc/ssl/certs/ca-certificates.crt', '/etc/ssl/cert.pem']) if (exists(file)) return file;
  return '';
}
function applyGuestCa(env) {
  const ca = guestCaFile();
  if (ca && !env.SSL_CERT_FILE && !env.SSL_CERT_DIR && !env.CODEX_CA_CERTIFICATE) env.SSL_CERT_FILE = ca;
  if (ca && !env.NODE_EXTRA_CA_CERTS) env.NODE_EXTRA_CA_CERTS = ca;
  return env;
}
function configureProvider(record,args,env) {
  // Rust's root discovery in a minimal guest can differ from Node's bundled roots.
  applyGuestCa(env);
  if (!record) return;
  // Keep native auth.json separate from externally supplied credentials.
  args.push('-c','cli_auth_credentials_store="ephemeral"');
  const g = record.grant;
  secretValues.add(g.accessToken || g.access);
  // SIWC no longer starts Codex. Never place the plan token in a child environment.
}
function piTokens(record) {
  return {accessToken:record.grant.access,chatgptAccountId:record.grant.accountId};
}
async function piRefresh(record,p) {
  if (!external || external.method !== 'pi' || record.grant.accountId !== external.grant.accountId ||
      (p.previousAccountId && p.previousAccountId !== external.grant.accountId)) throw new Error('请重新登录 Pi');
  const next = await accessRecord(record===external);
  secretValues.add(next.grant.access);
  return piTokens(next);
}
const WORKSPACE_HINT = 'Pi 已授权，但 Codex 未能连接 ChatGPT 工作区。请检查 BotHive 的网络分流和 CLI 舱代理，重新检查工作区，或改用 ChatGPT 直连。';
function routingFailure(e) {
  return /workspace routing discovery (?:failed|timed out)/i.test(String(e?.message || e));
}
async function verifyPiWorkspace(record,rpc) {
  // Login only installs the external credential. Let Codex discover and enforce
  // the selected workspace itself. Retry the read once, never the user turn.
  for (let attempt=0; attempt<2; attempt++) {
    if (external?.method !== 'pi' || external.grant.accountId !== record.grant.accountId || !rpc.alive)
      throw new Error('授权或连接已变化，请重新检查');
    try {
      const result = await rpc.request('account/read',{refreshToken:false},18000);
      if (result?.account?.type !== 'chatgpt' ||
          (result.workspaceRouting && result.workspaceRouting.chatgptAccountId !== record.grant.accountId))
        throw new Error('Codex 返回的工作区与 Pi 账号不符，请检查登录账号');
      return result;
    } catch (e) {
      if (!routingFailure(e)) throw e;
      if (attempt === 1) {
        const diag = await guestDiag();
        throw Object.assign(new Error(WORKSPACE_HINT + ' ' + piFailureDiag(diag)), { routingFailed: true, diag });
      }
      await new Promise(resolve=>setTimeout(resolve,600));
    }
  }
}
async function attachPi(record,rpc) {
  if (record?.method === 'pi') {
    const result = await rpc.request('account/login/start',{type:'chatgptAuthTokens',...piTokens(record)},15000);
    if (result.type !== 'chatgptAuthTokens') throw new Error('当前 Codex 不支持 Pi 授权，请更新 Codex');
  }
}

const statusCache = new Map();
async function engineStatus(engine, force) {
  const c = statusCache.get(engine);
  if (c && !force && now() - c.at < 60000) return c.value;
  const def = engineDef(engine);
  if (!def) return { id: engine, installed: false, error: '未知 Agent' };
  const bin = def.bin();
  const v = { id: engine, kind: def.kind, label: def.label, custom: !!def.custom, installed: !!bin, path: bin || '', version: '', loggedIn: null, account: null, canInstall: !def.custom };
  if (engine === 'codex' && external) v.canLogout = true;
  if (engine === 'claude') v.sdk = claudeSdkEntry() ? 'installed' : 'missing';
  if (bin) {
    try { parseProxy(effectiveRoute(engine).url); }
    catch (e) { return { ...v, statusError: e.message }; }
    const r = await runCapture(bin, ['--version'], { engine, timeoutMs: 25000 });
    v.version = redact((r.out.split(/\r?\n/).find((l) => /\d+\.\d+/.test(l)) || r.out).trim()).slice(0, 80);
    // A found file can still be the wrong ABI, a broken symlink or a failing wrapper.
    v.runnable = r.code === 0 && /\d+\.\d+/.test(v.version);
    try {
      if (engine === 'codex' && external) {
        const record = await accessRecord();
        v.provider = record.method;
        let email = record.grant.email || null;
        if (record.method === 'pi') {
          const rpc = await codexControl.get();
          const result = await verifyPiWorkspace(record,rpc);
          if (codexControl.rpc !== rpc || external?.method !== 'pi') throw new Error('授权已变化');
          email = result.account.email || null;
        } else if (record.method === 'siwc') {
          secretValues.add(record.grant.accessToken);
        }
        v.loggedIn = v.authVerified = true;
        v.account = { type:record.method, email, authMethod:record.method };
        v.requiresAuth = false;
      } else if (engine === 'codex') {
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
        // agy documents 0 if signed in, 1 otherwise; localized output needn't match English.
        v.loggedIn = s.code === 0 && !/(?:not (?:logged in|authenticated|signed in)|logged out|please log in|未登录)/i.test(s.out);
        v.authVerified = v.loggedIn;
        v.account = v.loggedIn ? { status: '已登录' } : null;
      }
    } catch (e) {
      if (v.provider === 'pi' && (e.routingFailed || routingFailure(e))) {
        v.routingFailed = true;
        v.loggedIn = v.authVerified = false;
        const diag = e.diag || await guestDiag();
        v.statusError = redact(WORKSPACE_HINT + ' ' + piFailureDiag(diag)).slice(0, 500);
        v.diag = diag;
        codexControl.close('工作区连接失败');
      } else v.statusError = redact(String(e.message || e)).slice(0, 300);
    }
  }
  statusCache.set(engine, { at: now(), value: v });
  return v;
}

/** One shared app-server for account and model calls, so a login started here survives a page change. */
const codexControl = {
  rpc: null,
  opening: null,
  key: '',
  idleTimer: null,
  listeners: new Set(),
  async get() {
    const bin = engineDef('codex').bin();
    if (!bin) throw new Error('Codex 未安装');
    const record = await accessRecord();
    if (this.rpc && this.record !== record) this.close('授权已更新');
    const key = routeKey('codex');
    const env = agentEnv('codex'); // Validate even when an older control process is already open.
    if (this.rpc && this.key !== key) this.close('Codex 网络设置已变更，请重新发起登录');
    if (!this.rpc || !this.rpc.alive) {
      const args = ['app-server'];
      this.record = record;
      configureProvider(record,args,env);
      const rpc = new JsonRpcProc('codex-control', bin, args, { env, cwd: HOME, jsonrpcTag: false });
      if (record?.method === 'pi') rpc.onRequest = async (m,p) => {
        if (m === 'account/chatgptAuthTokens/refresh') return piRefresh(record,p);
        throw rpcError(-32601,'Method not found');
      };
      this.rpc = rpc;
      this.key = key;
      rpc.onNotify = (m, p) => {
        if (this.rpc === rpc) for (const l of this.listeners) l(m, p);
      };
      rpc.onExit = () => {
        this.failOwned(rpc, 'Codex 登录进程已退出，请重试');
        if (this.rpc === rpc) { this.rpc = null; this.opening = null; }
      };
      this.opening = rpc.request('initialize', { clientInfo: { name: 'bothive', title: 'BotHive', version: BRIDGE_VERSION }, capabilities: { experimentalApi: true } }, 30000)
        .then(async () => { rpc.notify('initialized', {}); await attachPi(record,rpc); return rpc; })
        .catch(e => { rpc.kill(); if (this.rpc === rpc) { this.rpc = null; this.opening = null; } throw e; });
    }
    const rpc = await this.opening;
    if (this.rpc !== rpc || !rpc.alive) throw new Error('Codex 登录进程已变更，请重试');
    clearTimeout(this.idleTimer);
    this.idleTimer = setTimeout(() => { if (!this.hasLogin(rpc) && this.rpc === rpc) this.close('连接已休眠'); }, 5 * 60 * 1000);
    this.idleTimer.unref();
    return rpc;
  },
  hasLogin(rpc) { return [...logins.values()].some(l => l.rpc === rpc && ['starting', 'waiting'].includes(l.state)); },
  failOwned(rpc, text) {
    for (const l of logins.values()) if (l.rpc === rpc) finishLogin(l, false, text, 'interrupted');
  },
  close(text) {
    const rpc = this.rpc;
    this.rpc = null; this.opening = null;
    clearTimeout(this.idleTimer);
    if (rpc) { this.failOwned(rpc, text); rpc.kill(); }
  },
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
      loggedIn: b.authVerified === true, ...(b.routingFailed ? {routingFailed:true} : {}) };
  }));
  return { node: process.version, platform: process.platform, arch: ARCH, tools };
}
const URL_RE = /https:\/\/[^\s"'<>`]+/g;
function newLogin(engine, method) {
  const l = { id: rid('login'), engine, method, routeKey: routeKey(engine), state: 'starting', url: '', userCode: '', lines: [], error: '', needsCode: false, startedAt: now(), proc: null, loginId: '' };
  logins.set(l.id, l);
  return l;
}
function trustedLoginUrl(engine, text) {
  try {
    const u = new URL(text);
    if (u.protocol !== 'https:' || u.username || u.password || !['', '443'].includes(u.port)) return false;
    const host = u.hostname.toLowerCase();
    if (engine === 'claude') return ['claude.ai', 'claude.com', 'anthropic.com'].some(x => host === x || host.endsWith('.' + x)) && /oauth|authorize/i.test(u.pathname);
    if (engine === 'antigravity') return host === 'accounts.google.com' ||
      (host === 'antigravity.google' || host.endsWith('.antigravity.google') || host === 'antigravity.google.com') && /login|auth/i.test(u.pathname);
    return false;
  } catch (_) { return false; }
}
const CODE_PROMPT = /paste (?:[^\n]{0,50})?(?:code|callback)|authori[sz]ation code|callback url|粘贴|输入授权码/i;
function loginLine(l, line) {
  if (!['starting', 'waiting'].includes(l.state)) return;
  const clean = redact(line.replace(/\x1b\[[0-9;?]*[a-zA-Z]/g, ''));
  l.lines.push(clean.replace(URL_RE, '[浏览器链接]').slice(0, 2000));
  if (l.lines.length > 60) l.lines.shift();
  if (!l.url) {
    for (const raw of clean.match(URL_RE) || []) {
      const url = raw.replace(/[),.;]+$/, '');
      if (trustedLoginUrl(l.engine, url)) { l.url = url; l.state = 'waiting'; break; }
    }
  }
  if (CODE_PROMPT.test(clean)) l.needsCode = true;
}
function streamLines(stream, handle, partial) {
  stream.setEncoding('utf8');
  let tail = '';
  stream.on('data', (chunk) => {
    const lines = (tail + chunk).split(/\r?\n/);
    tail = lines.pop().slice(-4096);
    for (const line of lines) if (line.trim()) handle(line);
    partial?.(tail);
  });
  stream.on('end', () => { if (tail.trim()) handle(tail); });
}
function finishLogin(l, ok, err, errorKind = '') {
  if (l.state === 'success' || l.state === 'failed' || l.state === 'cancelled') return;
  if (l.listener) { codexControl.listeners.delete(l.listener); l.listener = null; }
  clearTimeout(l.timer);
  l.state = ok ? 'success' : 'failed';
  l.errorKind = ok ? '' : errorKind;
  l.error = ok ? '' : err || '';
  l.userCode = ''; l.url = '';
  l.lines = [];
  statusCache.delete(l.engine);
}
/** Runs a CLI login command as a long-lived process; the app opens l.url and may paste a code. */
function spawnLogin(l, bin, args) {
  const p = spawn(bin, args, { env: agentEnv(l.engine), cwd: HOME, stdio: ['pipe', 'pipe', 'pipe'] });
  l.proc = p;
  p.stdin.on('error', () => finishLogin(l, false, '登录输入已关闭'));
  const partial = x => { if (l.state === 'waiting' && CODE_PROMPT.test(x)) l.needsCode = true; };
  streamLines(p.stdout, x => loginLine(l, x), partial);
  streamLines(p.stderr, x => loginLine(l, x), partial);
  p.on('error', (e) => finishLogin(l, false, String(e.message || e)));
  p.on('close', (code) => {
    l.proc = null;
    if (l.state === 'cancelled') return;
    finishLogin(l, code === 0, code === 0 ? '' : (l.lines.slice(-2).join(' ') || `退出码 ${code}`));
  });
  l.timer = setTimeout(() => { if (l.proc && l.state !== 'success') { try { l.proc.kill('SIGTERM'); } catch (_) {} finishLogin(l, false, '登录超时（15 分钟）'); } }, 15 * 60 * 1000);
  l.timer.unref();
}
/** Official native device-code mode needs no browser callback to 127.0.0.1. */
async function spawnCodexDevice(l, bin) {
  // Device auth may discard the current login. Require an explicit logout to switch.
  const status = await runCapture(bin, ['login', 'status'], { engine: 'codex', cwd: HOME, timeoutMs: 6000 });
  if (l.state !== 'starting') return;
  if (status.code === 0) {
    codexControl.close('核对已有登录');
    const current = await codexControl.request('account/read', { refreshToken: false }, 15000);
    return finishLogin(l, !!current?.account, '请刷新已有账号状态。', 'status_failed');
  }
  if (status.code !== 1 || !/not logged in/i.test(status.out))
    return finishLogin(l, false, '无法确认已有账号。', 'status_failed');
  let endpoint = '', challenge = '';
  const proc = spawn(bin, ['login', '--device-auth'], { env: agentEnv('codex'), cwd: HOME, stdio: ['ignore', 'pipe', 'pipe'] });
  l.proc = proc;
  let last = '';
  function read(stream) {
    let tail = '', expectCode = false;
    stream.setEncoding('utf8');
    function line(raw) {
      if (!['starting', 'waiting'].includes(l.state)) return;
      const text = raw.replace(/\x1b\[[0-9;?]*[a-zA-Z]/g, '');
      // Collect only the public device verification endpoint and the actual code. No raw
      // stdout/stderr, callback query, login bearer, or credential goes to the bridge log.
      for (const match of text.match(URL_RE) || []) {
        try {
          const u = new URL(match.replace(/[),.;]+$/, ''));
          if (u.protocol === 'https:' && u.hostname === 'auth.openai.com' && (u.port === '' || u.port === '443') &&
              u.pathname === '/codex/device' && !u.search && !u.hash && !u.username && !u.password) endpoint = u.href;
        } catch (_) {}
      }
      const value = text.trim();
      if (/^(?:\d+[.)]\s*)?(?:Enter (?:this )?(?:one-time )?code|Code)\b/i.test(value)) {
        expectCode = true;
      } else if (expectCode && value) {
        if (/^[A-Za-z0-9-]{4,32}$/.test(value)) challenge = value;
        expectCode = false;
      }
      const inline = value.match(/^(?:Enter (?:this )?(?:one-time )?)?code[:：]\s*([a-z0-9-]{4,32})$/i);
      if (inline) challenge = inline[1];
      if (/^[A-Z0-9]{4,6}-[A-Z0-9]{4,6}$/.test(value)) challenge = value;
      if (/token.exchange|auth\.openai\.com\/oauth\/token/i.test(text)) last = 'oauth_exchange';
      if (endpoint && challenge && l.state === 'starting') {
        clearTimeout(l.timer);
        l.url = endpoint; l.userCode = challenge; l.state = 'waiting';
        l.timer = setTimeout(() => {
          if (l.proc) { try { l.proc.kill('SIGTERM'); } catch (_) {} }
          finishLogin(l, false, '设备码登录超时，请重新获取。', 'callback_timeout');
        }, Math.max(1, 15 * 60_000 - (now() - l.startedAt)));
        l.timer.unref();
      }
    }
    stream.on('data', chunk => {
      const lines = (tail + chunk).split(/\r?\n/);
      tail = lines.pop().slice(-4096);
      for (const raw of lines) line(raw);
    });
    stream.on('end', () => { if (tail) line(tail); });
  }
  read(proc.stdout); read(proc.stderr);
  proc.on('error', () => finishLogin(l, false, 'Codex 设备码程序未能启动，请检查本机工具。', 'interrupted'));
  proc.on('close', async code => {
    l.proc = null;
    if (!['starting', 'waiting'].includes(l.state)) return;
    if (code !== 0) {
      finishLogin(l, false, last ? 'Codex 换取登录令牌失败，请检查网络设置。' :
        'Codex 设备码登录未完成。请确认账号安全设置允许设备码登录，或改用浏览器。', last || 'device_failed');
      return;
    }
    // Native CLI writes to its original HOME. Reopen only the transient Codex control
    // process so the next account/read loads the freshly saved local account.
    codexControl.close('设备码登录已结束');
    try {
      const state = await codexControl.request('account/read', { refreshToken: false }, 15000);
      finishLogin(l, !!state?.account, 'Codex 没有返回已登录的账号。', 'device_failed');
    } catch (_) { finishLogin(l, false, '暂时没能核对 Codex 登录状态，请到 CLI 舱刷新后重试。', 'interrupted'); }
  });
  l.timer = setTimeout(() => {
    if (l.proc) { try { l.proc.kill('SIGTERM'); } catch (_) {} }
    finishLogin(l, false, '获取设备码超时，请检查网络。', 'device_network');
  }, 20_000);
  l.timer.unref();
}
async function startLogin(engine, method, opts) {
  const def = engineDef(engine);
  if (!def || !def.bin()) throw new Error((def ? def.label : engine) + ' 未安装');
  await requireNetwork(engine);
  if ([...logins.values()].some(l => l.engine === engine && ['starting', 'waiting'].includes(l.state))) {
    throw new Error('已经有一个登录流程，请先完成或取消它');
  }
  const l = newLogin(engine, method || (engine === 'codex' ? 'device' : 'browser'));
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
    const switchPi = external?.method === 'pi' && l.method === 'siwc';
    if ((external && !switchPi) || signingOut) throw new Error('请先退出当前 ChatGPT 授权再切换登录方式');
    if (l.method === 'pi' || l.method === 'siwc') {
      providerAction(l.method,'login',l).then(record=>{
        if (l.state !== 'waiting' || l.routeKey !== routeKey(engine)) {
          return finishLogin(l,false,'授权流程已取消','interrupted');
        }
        if (switchPi && (external?.method !== 'pi' || signingOut))
          return finishLogin(l,false,'账号已变化','interrupted');
        activate(record);
        finishLogin(l,true);
      }).catch(e=>finishLogin(l,false,'授权未完成',e.kind || 'provider_failed'));
      return l;
    }
    if (l.method === 'device') {
      spawnCodexDevice(l, def.bin()).catch(() => finishLogin(l, false, '无法核对登录状态。', 'status_failed'));
      return l;
    }
    const rpc = await codexControl.get();
    if (l.state !== 'starting') return l; // Cancelled by a reattached screen while the RPC initialised.
    l.rpc = rpc;
    let params;
    if (l.method === 'apikey') params = { type: 'apiKey', apiKey: String(opts.apiKey || '') };
    else params = { type: 'chatgpt' };
    if (params.apiKey) secretValues.add(params.apiKey);
    const early = new Map();
    const complete = (p) => {
      const detail = String(p.error?.message || p.error || '');
      const tokenExchange = /token.exchange|auth\.openai\.com\/oauth\/token/i.test(detail);
      finishLogin(l, p.success === true, p.success ? '' : tokenExchange
        ? 'Codex 未能向 OpenAI 换取登录令牌。请检查 CLI 舱里的网络和代理，重试或改用设备码。'
        : 'Codex 未完成授权。请重试或改用设备码。', tokenExchange ? 'oauth_exchange' : 'provider_failed');
    };
    l.listener = (m, p) => {
      if (m !== 'account/login/completed' || !p?.loginId) return;
      if (l.loginId) { if (p.loginId === l.loginId) complete(p); }
      else if (early.size < 8) early.set(p.loginId, p);
    };
    codexControl.listeners.add(l.listener);
    let r;
    try { r = await rpc.request('account/login/start', params, 30000); }
    catch (e) {
      // A timed-out start may have bound the callback before returning the login ID. Retire
      // only this control process; otherwise a retry can be blocked by an orphan listener.
      if (codexControl.rpc === rpc && !l.loginId) codexControl.close('Codex 没有确认登录已启动，请重试');
      throw e;
    }
    l.loginId = r.loginId || '';
    if (l.state !== 'starting') {
      if (l.loginId && rpc.alive) {
        try { await rpc.request('account/login/cancel', { loginId: l.loginId }, 5000); }
        catch (_) { if (codexControl.rpc === rpc) codexControl.close('已退出旧的登录等待'); }
      }
      return l;
    }
    if (r.type === 'apiKey') finishLogin(l, true);
    else if (early.has(l.loginId)) complete(early.get(l.loginId));
    else if (l.state === 'starting') {
      if (!l.loginId) throw new Error('Codex 未返回有效登录流程');
      l.url = r.authUrl || r.verificationUrl || '';
      l.userCode = r.userCode || '';
      l.state = 'waiting';
      l.lines.push(l.method === 'device' ? '在浏览器打开验证地址并输入一次性代码（需先在 ChatGPT 安全设置里开启设备码登录）' : '浏览器登录完成后会回到本机 127.0.0.1:1455，由 Codex 接收');
      l.timer = setTimeout(() => {
        if (l.state !== 'waiting') return;
        finishLogin(l, false, 'Codex 等待授权超时，请重试或改用设备码。', 'callback_timeout');
        if (rpc.alive) void rpc.request('account/login/cancel', { loginId: l.loginId }, 5000).catch(() => {});
      }, 5 * 60_000);
      l.timer.unref();
    }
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
  if (l.engine === 'codex' || l.state !== 'waiting' || !l.needsCode || l.submitted || !l.proc?.stdin?.writable) throw new Error('这个登录流程不接受粘贴代码');
  l.submitted = true;
  secretValues.add(c);
  try {
    const u = new URL(c);
    for (const key of ['code', 'state', 'access_token']) {
      const value = u.searchParams.get(key);
      if (value) secretValues.add(value);
    }
  } catch (_) {}
  l.proc.stdin.end(c + '\n');
  l.lines.push('（已提交代码）');
}
async function cancelLogin(l) {
  if (!['starting', 'waiting'].includes(l.state)) return;
  if (l.listener) { codexControl.listeners.delete(l.listener); l.listener = null; }
  clearTimeout(l.timer);
  l.state = 'cancelled';
  l.userCode = ''; l.url = ''; l.lines = []; statusCache.delete(l.engine);
  if (l.proc) { try { l.proc.kill('SIGTERM'); } catch (_) {} }
  if (l.engine === 'codex' && l.loginId && l.rpc?.alive) { try { await l.rpc.request('account/login/cancel', { loginId: l.loginId }, 5000); } catch (_) {} }
}
async function logout(engine) {
  const def = engineDef(engine);
  if (!def || !def.bin()) throw new Error('未安装');
  statusCache.delete(engine);
  if (engine === 'codex' && external) {
    if (signingOut) throw new Error('正在退出登录');
    signingOut = true;
    try {
      const old = external;
      fs.rmSync(oauthFile,{force:true});
      external = null;
      codexControl.close('账号已退出');
      await Promise.all([...sessions.values()].filter(s=>s.meta.engine === 'codex' && s.adapter).map(s=>sleepSession(s,'账号已退出')));
      if (old.method === 'siwc' && old.grant.refreshToken) await providerAction('siwc','logout',null,old);
      return {};
    } finally { signingOut=false; statusCache.delete(engine); }
  }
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
    if (external?.method === 'siwc') {
      const client = await siwcClient();
      const data = await client.listModels(AbortSignal.timeout(20000));
      return { format: 'codex-model-list', raw: { data } };
    }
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
const RELAY_ID = /^relay_[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$/;
const RELAY_RECEIPTS = 240;
const BIX_HANDOFF_TOOL = 'bix_draft_handoff';
const BIX_GROUP_TOOL = 'bix_draft_group';
const HANDOFF_REVIEW_MS = 30 * 60_000;
const HANDOFF_DRAFT_ID = /^d_[a-f0-9]{12}$/;
const GROUP_DRAFT_ID = /^g_[a-f0-9]{12}$/;
const HANDOFF_MSG_ID = /^handoff_[a-f0-9]{12}$/;
const HANDOFF_FROM = 'Bix 委派 · 用户确认';
const SESSION_ID = /^s_[a-f0-9]{12}$/;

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
    this.relayReceipts = [];
    this.profileDraft = null;
    this.profileCommitUntil = 0;
    this.handoffDraft = null;
    this.groupDraft = null;
    this.groupReceipts = [];
    this.roster = [];
    this.rosterFresh = false;
    this.proposalCount = 0;
    this.proposalTargets = new Set();
    this.resumeTurn = false;
    this.sessionAllow = new Set();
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
  persist(required = false) {
    if (this.meta.ephemeral && this.meta.state === 'closed') return;
    const keep = this.log.filter((e) => !e.transient).slice(-DISK_KEEP);
    try { writeJson(path.join(SESS_DIR, this.meta.id + '.json'), { meta: this.meta, seq: this.seq, log: keep, seen: this.seenClientIds.slice(-200), relays: this.relayReceipts, groupReceipts: this.groupReceipts, ...(this.profileDraft ? { profileDraft: this.profileDraft } : {}), ...(this.handoffDraft ? { handoffDraft: this.handoffDraft } : {}), ...(this.groupDraft ? { groupDraft: this.groupDraft } : {}), ...(Array.isArray(this.roster) ? { roster: this.roster } : {}) }); }
    catch (e) { log('persist', String(e)); if (required) throw new Error('无法保存会话，请检查设备存储'); }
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
    // Old releases set this Device-specific management bit on Bix. Do not revive that authority.
    const staleHive = s.meta.hive && s.meta.botId !== 'agent';
    if (staleHive) s.meta.hive = false;
    s.seq = d.seq || 0;
    s.log = Array.isArray(d.log) ? d.log : [];
    s.seenClientIds = Array.isArray(d.seen) ? d.seen : [];
    s.relayReceipts = Array.isArray(d.relays) ? d.relays.map(loadRelayReceipt).filter(Boolean).slice(-RELAY_RECEIPTS) : [];
    const interrupted = s.relayReceipts.some(r => HANDOFF_MSG_ID.test(r.id) && !r.result);
    if (interrupted) s.relayReceipts = s.relayReceipts.map(r => HANDOFF_MSG_ID.test(r.id) && !r.result
      ? { ...r, result: handoffTerminal(s, r.id, { status: 'interrupted', error: 'CLI 桥重启，无法核实子 Bot 是否完成；没有自动重发。' }) } : r);
    if (s.meta.state !== 'closed') s.meta.state = 'asleep';
    s.profileDraft = loadProfileDraft(s, d.profileDraft);
    s.handoffDraft = loadHandoffDraft(s, d.handoffDraft);
    s.groupDraft = loadGroupDraft(s, d.groupDraft);
    s.groupReceipts = Array.isArray(d.groupReceipts) ? d.groupReceipts.filter((r) => r && GROUP_DRAFT_ID.test(r.id || '') && /^[a-f0-9]{64}$/.test(r.fingerprint || '')).slice(-40) : [];
    // A saved list is only last turn's cache. The next App turn must send a fresh roster.
    s.roster = [];
    s.rosterFresh = false;
    const abandoned = Array.isArray(s.meta.queue) ? s.meta.queue.filter(q => q && (q.selection || q.profileIntent || q.handoffIntent || q.relayReceipt)) : [];
    s.meta.queue = [];
    for (const q of abandoned) {
      // Keep the acknowledged message, but never rerun a turn automatically after a crash.
      s.emit('user', { clientMsgId: q.clientMsgId, text: q.text, from: q.from || '', ...(q.selection ? { selection: q.selection } : {}) });
      s.emit('turn_end', { status: 'interrupted', error: 'CLI 桥重启前尚未执行，没有自动重发。', usage: null });
    }
    if (abandoned.length || staleHive || interrupted || d.profileDraft && !s.profileDraft || d.handoffDraft && !s.handoffDraft) s.persist();
    sessions.set(s.meta.id, s);
  }
}

function liveCount() { let n = 0; for (const s of sessions.values()) if (s.live) n++; return n; }
function protectedSession(s) {
  return (s.meta.bixRoot && !s.meta.bixTask) || s.meta.botId === 'agent' || s.meta.hive;
}
function inUse(s) {
  return !!(s.releasing || s.pumping || s.meta.queue.length || s.pendingApprovals?.size ||
    s.meta.state === 'running' || s.meta.state === 'starting' || s.profileCommitUntil > now() ||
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
  closeProfileTurn(s);
  s.handoffTurn = null;
  s.groupTurn = null;
  if (s.hiveRegisteredScope === BIX_PROFILE_SCOPE) {
    s.hiveToken = '';
    try { fs.rmSync(hiveTokenFile(s), { force: true }); } catch (_) {}
  }
  s.hiveRegisteredScope = '';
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
  if (def.kind === 'codex') return external?.method === 'siwc' ? new DirectResponsesAdapter(s, def) : new CodexAdapter(s, def);
  if (def.kind === 'claude') return claudeSdkEntry() ? new ClaudeSdkAdapter(s, def) : new ClaudeCliAdapter(s, def);
  return new AcpAdapter(s, def);
}
async function ensureLive(s) {
  if (s.restartPending) {
    s.restartPending = false;
    if (s.adapter) await sleepSession(s, '应用新的设置');
  }
  if (bridgeStopping) throw new Error('CLI 桥正在停止');
  if (s.meta.engine === 'codex' && s.live && s.adapter.record !== await accessRecord())
    await sleepSession(s,'授权更新，恢复会话');
  const key = routeKey(s.meta.engine, s.meta.botId);
  const intendedScope = hiveScopeOf(s);
  // A missing optional profile helper must not make an existing Bot's ordinary chat unusable.
  const scope = intendedScope === BIX_PROFILE_SCOPE && !exists(HIVE_SCRIPT) ? '' : intendedScope;
  if (s.live && (s.routeKey !== key || (s.hiveRegisteredScope || '') !== scope))
    await sleepSession(s, s.routeKey !== key ? '网络配置更新，下次连接使用新设置' : '助手工具已更新，继续原会话');
  if (s.live) { await requireNetwork(s.meta.engine, s.meta.botId); return; }
  await makeRoom(s);
  await requireNetwork(s.meta.engine, s.meta.botId);
  if (bridgeStopping) throw new Error('CLI 桥正在停止');
  try { writeInstructions(s); } catch (e) { log('instructions', String(e)); }
  if (isCloud(s) && !exists(MCP_SCRIPT)) throw new Error('缺少 bothive-computer MCP 脚本，请在 App 里重启 CLI 桥');
  if (scope) {
    if (!exists(HIVE_SCRIPT)) throw new Error('缺少 bothive-hive MCP 脚本，请在 App 里重启 CLI 桥');
    ensureHiveToken(s, scope === BIX_PROFILE_SCOPE);
  }
  if (isCloud(s) && !readJson(path.join(DATA, 'instabox.json'), {}).apiKey) throw new Error('云端电脑需要 InstaBox API Key（CLI 舱 → 云端电脑）');
  s.adapter = makeAdapter(s);
  s.routeKey = key;
  s.setMeta({ state: 'starting', error: '' });
  s.emit('status', { state: 'starting' });
  try {
    await s.adapter.start();
    s.hiveRegisteredScope = scope;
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
const BIX_PROFILE_SCOPE = 'bix-profile';
const BIX_PROFILE_TOOL = 'bix_create_profile';
function hiveScopeOf(s) {
  if (!s || s.archiving || releasedBots.has(s.meta.botId) || s.meta.state === 'closed' || s.meta.origin === 'subagent') return '';
  if (s.meta.botId === 'agent' && s.meta.hive) return 'device';
  return botForeground(s) && (s.meta.chatBinding === true || s.meta.cwd === '/bots/' + s.meta.botId) ? BIX_PROFILE_SCOPE : '';
}

let LISTEN_PORT = 0;
function hiveTokenFile(s) { return path.join(HIVE_DIR, s.meta.id + '.token'); }
function ensureHiveToken(s, rotate = false) {
  if (!hiveScopeOf(s)) return;
  if (!s.hiveToken || rotate) s.hiveToken = crypto.randomBytes(24).toString('hex');
  fs.mkdirSync(HIVE_DIR, { recursive: true, mode: 0o700 });
  const file = hiveTokenFile(s);
  const tmp = file + '.' + crypto.randomBytes(8).toString('hex');
  try {
    fs.writeFileSync(tmp, s.hiveToken, { mode: 0o600, flag: 'wx' });
    fs.renameSync(tmp, file);
  } finally { try { fs.rmSync(tmp, { force: true }); } catch (_) {} }
}
function hiveMcp(s) {
  const scope = hiveScopeOf(s);
  if (!scope || !s.hiveToken || !LISTEN_PORT || !exists(HIVE_SCRIPT)) return null;
  return { name: 'bothive-hive', command: process.execPath, args: [HIVE_SCRIPT, s.meta.id, hiveTokenFile(s), String(LISTEN_PORT), scope,
      ...(scope === BIX_PROFILE_SCOPE && s.meta.bixRoot === true ? ['root'] : [])],
    ...(scope === BIX_PROFILE_SCOPE ? { toolTimeoutSec: 35 } : {}) };
}
function mcpServersOf(s) { return [computerMcp(s), hiveMcp(s)].filter(Boolean); }
const HIVE_NOTE = '## 管理其他 Agent\n你是 BotHive 的主智能体。通过 MCP 服务 bothive-hive 的工具管理其他 Agent：bot_list 看有哪些 Agent、bot_send 把任务原话派给某个 Agent（它的对话里会显示来自你，默认等它做完并返回回复与改动的文件）、bot_status 看进度、bot_cancel 中断、bot_create 新建（会先请用户确认）。转达时写清目标、约束和验收标准。';
const CLOUD_NOTE = (s) => `## 你的电脑\n你的电脑是云端 InstaBox 机器 ${s.meta.computer.machineId}（工作目录 ${s.meta.computer.workdir || '/data/home'}）。\n运行代码、装依赖、构建、测试、读写项目文件，一律用 MCP 工具 computer_exec / computer_read_file / computer_write_file / computer_list，在云端执行。\n不要用本机 shell 或本机文件工具干活：本机只运行你自己（CLI 与登录始终在手机本机，云端只负责执行命令和存文件）。\n不要在云端安装或运行 codex / claude / agy，也不要把任何登录凭据复制到云端。`;
/**
 * Writes the agent's standing instructions into the local working folder as AGENTS.md / CLAUDE.md /
 * GEMINI.md (the files the three CLIs read), inside a marked block so a user's own content survives.
 */
function cleanRoster(value) {
  if (value == null) return [];
  if (!Array.isArray(value)) return null;
  const out = [];
  const seen = new Set();
  for (const row of value.slice(0, 40)) {
    if (!row || typeof row !== 'object' || Array.isArray(row)) continue;
    const id = String(row.id || ''), name = String(row.name || '').trim(), role = String(row.role || '本机助手').trim().slice(0, 80);
    if (!/^[A-Za-z0-9_-]{1,64}$/.test(id) || ['agent', 'cli-hub', 'shared', '_user'].includes(id) || releasedBots.has(id)) continue;
    if (!name || name.length > 32 || /[\p{Cc}\p{Cf}]/u.test(name) || /[\p{Cc}\p{Cf}]/u.test(role)) continue;
    if (HANDOFF_SECRET.test(name) || HANDOFF_SECRET.test(role) || seen.has(id)) continue;
    seen.add(id);
    out.push({ id, name, role: role || '本机助手' });
  }
  return out;
}
function rosterHasName(s, name) {
  const want = String(name || '').trim().toLowerCase();
  if (!want) return null;
  const rows = Array.isArray(s.roster) ? s.roster : [];
  const exact = rows.filter((row) => row.name.toLowerCase() === want);
  if (exact.length === 1) return exact[0];
  const partial = rows.filter((row) => row.name.toLowerCase().includes(want) || want.includes(row.name.toLowerCase()));
  return partial.length === 1 ? partial[0] : null;
}
function rosterNote(s) {
  const rows = Array.isArray(s.roster) ? s.roster : [];
  if (!rows.length) return '## 当前助手\n这一轮名单是空的。如果用户点名了某位助手，先按这个名字再对一次，不要直接说没有人，也不要马上提议再建一个同名的。';
  return '## 当前助手\n这台手机上现在有这些助手，按这份名单认人，不要凭记忆猜测。同名助手已经在名单里时，直接把事情交给他，不要再提议新建：\n' +
    rows.map((row) => '- ' + row.name + '（' + row.id + '）：' + row.role).join('\n');
}
function sessionInstructions(s) {
  const parts = [];
  if (s.meta.agentName) parts.push('你是 BotHive 里的 Agent「' + s.meta.agentName + '」。');
  if (s.meta.instructions.trim()) parts.push(s.meta.instructions.trim());
  if (hiveScopeOf(s) === BIX_PROFILE_SCOPE) parts.push('用平常的中文和用户说话。不要说出内部工具名、状态码或内部流程词，也不要要求对方必须说出固定句子。做不到就直接讲原因和下一步。');
  if (scopeRoot(s) && s.rosterFresh) parts.push(rosterNote(s));
  if (scopeRoot(s)) parts.push('用户想新建助手、把事情交给某位已有助手，或让几位助手一起做时，按名录处理，等用户确认。同一轮可以同时记下新建和派活，但同名助手已存在时只派给已有的那位。普通闲聊不要提议新建助手，只有用户表示想要一位新助手时才记下。');
  if (hiveScopeOf(s) === 'device') parts.push(HIVE_NOTE);
  return parts.join('\n\n');
}
function hiveToolSchemas() {
  return {
    create: {
      name: BIX_PROFILE_TOOL,
      description: '用户这轮想新建一位助手时，先记下名字和长期分工，等对方确认。记下不等于已经建好。同名助手已经存在时不要用这个，改把事情交给已有的那位。',
      inputSchema: { type: 'object', additionalProperties: false, required: ['name', 'instructions'],
        properties: { name: { type: 'string' }, instructions: { type: 'string' } } },
    },
    handoff: {
      name: BIX_HANDOFF_TOOL,
      description: '用户想把一件具体的事交给现有助手时，按名录选定对方并写一份简短说明。',
      inputSchema: { type: 'object', additionalProperties: false, required: ['brief'],
        properties: { targetId: { type: 'string' }, targetName: { type: 'string' }, brief: { type: 'string' } } },
    },
    group: {
      name: BIX_GROUP_TOOL,
      description: '用户想让几位现有助手一起做事时，提议群名、成员和第一轮分工。',
      inputSchema: { type: 'object', additionalProperties: false, required: ['name', 'members', 'brief'],
        properties: { name: { type: 'string' }, members: { type: 'array', minItems: 2, maxItems: 6,
          items: { type: 'object', additionalProperties: false, properties: { id: { type: 'string' }, name: { type: 'string' } } } },
          brief: { type: 'string' } } },
    },
  };
}
function visibleHiveTools(s) {
  const scope = hiveScopeOf(s);
  if (!scope || scope === 'device') return null;
  const tools = [];
  const schema = hiveToolSchemas();
  // Codex caches tools/list at process start, before any turn flag exists. Keep the
  // root collaboration tools listed and gate the actual call instead.
  if (hiveScopeOf(s) === BIX_PROFILE_SCOPE) tools.push(schema.create);
  if (scopeRoot(s)) {
    tools.push(schema.handoff);
    tools.push(schema.group);
  }
  return tools;
}
function visibleDirectTools(s, rows) {
  const allowed = visibleHiveTools(s);
  if (!allowed) return rows;
  const names = new Set(allowed.map((t) => t.name));
  return rows.filter((row) => names.has(row.tool.name) || row.mcp?.spec?.name !== 'bothive-hive');
}
function writeInstructions(s) {
  const parts = [];
  if (s.meta.agentName) parts.push(`你是 BotHive 里的 Agent「${s.meta.agentName}」。`);
  if (s.meta.instructions.trim()) parts.push('## 指令\n' + s.meta.instructions.trim());
  if (isCloud(s)) parts.push(CLOUD_NOTE(s));
  if (hiveScopeOf(s) === 'device') parts.push(HIVE_NOTE);
  if (hiveScopeOf(s) === BIX_PROFILE_SCOPE) parts.push('用平常的中文和用户说话。不要说出内部工具名、状态码或内部流程词，也不要要求对方必须说出固定句子。做不到就直接讲原因和下一步。');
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

async function createSession(body, requestedId = '') {
  if (releasedBots.has(String(body.botId || ''))) throw new Error('这个 Bot 已释放');
  const engine = String(body.engine || '');
  if (!engineDef(engine)) throw new Error('未知 Agent：' + engine);
  const mode = MODES.includes(body.mode) ? body.mode : 'default';
  if (requestedId && (!/^s_[a-f0-9]{12}$/.test(requestedId) || !body.botId || body.ephemeral || body.origin === 'subagent')) {
    throw new Error('会话绑定无效');
  }
  const id = requestedId || rid('s');
  const prior = sessions.get(id);
  if (requestedId && prior) {
    if (!prior.meta.chatBinding || prior.meta.botId !== body.botId || prior.meta.engine !== engine ||
        prior.archiving || prior.meta.state === 'closed') {
      throw Object.assign(new Error('会话绑定已变化，请重新连接'), { status: 409 });
    }
    const patch = {};
    if (body.bixRoot === true) patch.bixRoot = true;
    if (typeof body.instructions === 'string' && body.instructions.trim()) patch.instructions = String(body.instructions).slice(0, 20000);
    if (typeof body.agentName === 'string' && body.agentName.trim()) patch.agentName = String(body.agentName).slice(0, 40);
    if (Object.keys(patch).length) { prior.setMeta(patch); try { writeInstructions(prior); } catch (_) {} prior.persist(); }
    return prior;
  }
  if (requestedId && [...sessions.values()].some(other => other.meta.botId === body.botId && other.profileCommitUntil > now()))
    throw Object.assign(new Error('正在保存已审核的子 Bot，请稍后切换会话'), { status: 409 });
  const deviceAgent = body.botId === 'agent';
  const cwd = deviceAgent && path.isAbsolute(DEVICE_WORKSPACE) ? DEVICE_WORKSPACE :
    body.cwd && String(body.cwd).startsWith('/') ? String(body.cwd) : path.join('/workspace', 'cli-sessions', id);
  fs.mkdirSync(cwd, { recursive: true });
  const s = new Session({
    id, engine, cwd, mode,
    model: String(body.model || ''), effort: String(body.effort || ''),
    title: String(body.title || '').slice(0, 80), resumeId: String(body.resumeId || ''),
    ephemeral: !!body.ephemeral, origin: body.origin === 'subagent' ? 'subagent' : 'user',
    bixRoot: body.bixRoot === true, botId: String(body.botId || ''), agentName: String(body.agentName || '').slice(0, 40),
    computer: deviceAgent ? { kind: 'local', machineId: '' } : normalizeComputer(body.computer), instructions: String(body.instructions || '').slice(0, 20000),
    hive: deviceAgent && body.hive === true, handoff: String(body.handoff || '').slice(0, 12000), chatBinding: !!requestedId,
  });
  s.persist(!!requestedId);
  sessions.set(id, s);
  if (requestedId && botForeground(s)) {
    for (const other of sessions.values()) {
      if (other !== s && other.meta.botId === s.meta.botId) invalidateProfileDraft(other);
    }
  }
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

function botForeground(s) {
  const m = s.meta;
  return m.origin === 'user' && !m.ephemeral && !m.bixTask && !m.hive &&
    /^[A-Za-z0-9_-]{1,64}$/.test(m.botId) && !['agent', 'cli-hub', 'shared', '_user'].includes(m.botId);
}
function manualChoice(s, b) {
  if (b.selection === undefined) return null;
  const o = b.selection;
  if (!botForeground(s) || b.from || b.botId !== undefined && b.botId !== s.meta.botId ||
      b.engine !== undefined && b.engine !== s.meta.engine) throw new Error('当前 Bot 会话不接受手动模型选择');
  if (!o || typeof o !== 'object' || Array.isArray(o) ||
      Object.keys(o).some(k => !['lane','model','effort','labelEffort'].includes(k)) ||
      !['dialogue','task'].includes(o.lane)) throw new Error('无效的对话或任务模型选择');
  const model = o.model === undefined ? '' : o.model;
  const effort = o.effort === undefined ? '' : o.effort;
  let labelEffort = o.labelEffort === undefined ? '' : o.labelEffort;
  // Older Android drafts include the cached default label. Never use that as a wire override.
  if (effort === '' && ['codex','claude'].includes(s.meta.engine) &&
      typeof labelEffort === 'string' && /^[A-Za-z0-9_-]{1,30}$/.test(labelEffort)) labelEffort = '';
  if (typeof model !== 'string' || model && !/^[A-Za-z0-9][A-Za-z0-9._:@/+\-]{0,159}$/.test(model) ||
      [effort,labelEffort].some(e => typeof e !== 'string' || e && !/^[A-Za-z0-9_-]{1,30}$/.test(e)) ||
      labelEffort && labelEffort !== effort && (effort || s.meta.engine !== 'antigravity' || !model.toLowerCase().endsWith('-' + labelEffort.toLowerCase())))
    throw new Error('模型或思考强度无效，请刷新 CLI 模型列表后重选');
  return Object.freeze({ lane: o.lane, model, effort, labelEffort });
}
// Keep in step with the app's direct user composer. Quotes, hypothetical questions and
// negative requests cannot become a turn grant even through an authenticated client.
const CREATE_ZH = /^(?:(?:请你?|麻烦你?|帮我|给我|替我|(?:你|他|她|Bix)(?:也|可以)?|让(?:你|他|她|Bix))[\s，,、：:]*){0,4}(?:(?:自己(?:来)?|直接|真正|实际|重新|再试(?:一次|一下)?|再|现在|先|临时)[\s，,、：:]*){0,5}(?:(?:新建|创建|新增|建立|建)\s*(?:(?:一|另)\s*)?(?:个|位|只|名)?\s*(?:新的?\s*)?(?:子\s*bot(?![a-z0-9_])|子代理|子智能体|助手|帮手|[\p{L}\p{N}_· .-]{1,24}?(?:的)?(?:助手|帮手))|(?:弄|搞|加|来)\s*(?:一\s*)?(?:个|位|只|名)\s*.{0,40}(?:助手|帮手|子\s*bot|子代理|子智能体))/iu;
const CREATE_EN = /^(?:please\s+)?(?:(?:actually|retry|again)\s+)?(?:create|add|make)\s+(?:(?:a|another|one)\s+)?(?:new\s+)?(?:child\s+bot|sub[- ]?agent)\b/iu;
const DRAFT_WITHDRAWAL = /(?:先别|不要|无需|不用|别|不需要|取消|先不)\s*(?:真的|实际|立刻|马上)?\s*(?:创建|新建|新增|建立|建)(?:\s*(?:一个|一位|个子|个|位))?(?:\s*(?:新的?\s*)?(?:子\s*bot|子代理|子智能体|助手|帮手))?(?=$|[\s，。！？,.!;；]|但|不过)|不创建|先不建|(?:do\s+not|don't|never|cancel(?:\s+the)?)\s+(?:(?:actually|really|immediately)\s+)?(?:create|add|make|creation)/iu;
function requestWithoutInstructions(text) {
  return String(text || '').split(/(?:系统提示词|系统指令|system\s+prompt)\s*(?:为|是)?\s*[:：=]/iu, 1)[0];
}
function directProfileIntent(value) {
  const m = CREATE_ZH.exec(value) || CREATE_EN.exec(value);
  if (!m) return false;
  const rest = value.slice(m[0].length);
  if (/^\s*(?:是什么|怎么|的教程|教程|时|有哪些|\?|？)/u.test(rest)) return false;
  const request = rest.split(/(?:系统提示词|系统指令|system\s+prompt)\s*(?:为|是)?\s*[:：=]/iu, 1)[0];
  return !DRAFT_WITHDRAWAL.test(request);
}
const COMBINED_RELAY_TAIL = /(?:[，,；;。]?\s*(?:并且?|然后|接着|再)\s*(?:(?:替我|帮我)\s*)?(?:对|跟|告诉|转告|给)\s*(?:它|他|她|这个\s*(?:子\s*Bot|助手)|新建的\s*(?:子\s*Bot|助手))\s*(?:(?:说|讲|发(?:一条)?(?:消息)?)\s*)?[:：]?\s*|\s+and\s+(?:then\s+)?(?:tell|message)\s+(?:it|them)\s*[:：]?\s*)/giu;
const COMBINED_NAMED_CREATE = /^(?:(?:请你?|帮我|替我)[\s，,]*){0,2}(?:创建|新建|建立)\s*([\p{L}\p{N}_· .-]{1,32})$/u;
const NO_RELAY = /^(?:不要|别|先别|无需|不许|不准|不用|取消|do not\b|don't\b|never\b)/iu;
const UNSAFE_RELAY_TEXT = /[\u0000-\u0008\u000b\u000c\u000e-\u001f\u007f-\u009f]|\p{Cf}/u;
const QUOTE_END = Object.freeze({ '「': '」', '“': '”', '"': '"' });
const IMPLICIT_PROFILE_HEAD = /^(?:(?:请你?|麻烦你?|帮我|替我|你|Bix)[\s，,、：:]*){0,3}(?:临时|先)\s*(?:建|新建|创建)\s*一个\s*[。！!．.]?$/iu;
const HANDOFF_TRY_TAIL = /[，,；;。]?\s*(?:并且?|然后|接着|再)\s*(?:(?:替我|帮我)\s*)?(?:让|叫)\s*(?:它|他|她|这个\s*(?:子\s*Bot|助手)|新建的\s*(?:子\s*Bot|助手))\s*(?:(?:试试|试着|帮我|帮忙|去)\s*){0,2}[:：]?\s*/giu;
function combinedProfileCreate(value, implicitRoot = false) {
  if (value.length > 4_120 || UNSAFE_RELAY_TEXT.test(value)) return '';
  const matches = [...value.matchAll(COMBINED_RELAY_TAIL)].map(match => ({ match, tryRelay: false }));
  if (implicitRoot) matches.push(...[...value.matchAll(HANDOFF_TRY_TAIL)].map(match => ({ match, tryRelay: true })));
  matches.sort((a,b) => a.match.index - b.match.index);
  for (const { match, tryRelay } of matches) {
    const head = value.slice(0, match.index).trim();
    if (/(?:系统提示词|系统指令|system\s+prompt)/iu.test(head)) continue;
    let quote = '';
    for (const ch of head) {
      if (quote === ch) quote = '';
      else if (!quote && QUOTE_END[ch]) quote = QUOTE_END[ch];
    }
    if (quote) continue;
    const after = value.slice(match.index + match[0].length).trim();
    if (!after || after.length > 4_000) continue;
    const close = QUOTE_END[after[0]];
    if (close ? after.indexOf(close, 1) !== after.length - 1 || !after.slice(1,-1).trim() : NO_RELAY.test(after)) continue;
    if (directProfileIntent(head)) return head;
    if (implicitRoot && IMPLICIT_PROFILE_HEAD.test(head)) return '创建一个子 Bot';
    // For "让他试试", a real Bot noun or the narrow implicit temporary-create phrase is required;
    // don't mistake a generic named thing such as "创建一个网站" for profile authority.
    if (tryRelay) continue;
    const name = COMBINED_NAMED_CREATE.exec(head)?.[1].trim();
    if (name && !NO_RELAY.test(name)) return '创建子 Bot，名称：「' + name + '」';
  }
  return '';
}
function explicitProfileIntent(text, implicitRoot = false) {
  if (typeof text !== 'string' || text.length > 8_256 || /[\u0000-\u0008\u000b\u000c\u000e-\u001f]/u.test(text)) return false;
  const value = text.trim();
  return directProfileIntent(value) || implicitRoot && IMPLICIT_PROFILE_HEAD.test(value) || !!combinedProfileCreate(value, implicitRoot);
}
function allowsProfileDraft(text) {
  if (typeof text !== 'string' || !text.trim() || text.length > 8_256 || /[\u0000-\u0008\u000b\u000c\u000e-\u001f]/u.test(text)) return false;
  return !DRAFT_WITHDRAWAL.test(requestWithoutInstructions(text));
}
function profileGrant(text, root) {
  return root ? allowsProfileDraft(text) : explicitProfileIntent(text, false);
}
const HUMAN_PROFILE_ID = /^(?:u|resume)_[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
function profileIntentOf(s, b) {
  if (b.profileIntent === undefined || b.profileIntent === false) return false;
  if (b.profileIntent !== true || hiveScopeOf(s) !== BIX_PROFILE_SCOPE || b.from ||
      b.botId !== s.meta.botId || b.engine !== s.meta.engine ||
      b.bridgeInstance !== BRIDGE_INSTANCE || !HUMAN_PROFILE_ID.test(String(b.clientMsgId || '')))
    throw Object.assign(new Error('创建子 Bot 只接受当前助手聊天中的本人请求'), { status: 403 });
  if (s.meta.bixRoot === true) return allowsProfileDraft(b.text);
  if (rosterHasName(s, b.text) && !/新建|创建|新增|建立/.test(String(b.text || ''))) return false;
  return explicitProfileIntent(b.text, false);
}
function workingTurn(s) {
  return s.pumping || s.meta.state === 'running' || s.meta.state === 'starting' || s.meta.queue.length || s.pendingApprovals?.size;
}
function concurrentManualTurn(s, pinned) {
  if (!s.meta.botId || s.meta.botId === 'agent') return false;
  return [...sessions.values()].some(other => other !== s && other.meta.botId === s.meta.botId &&
    !other.archiving && other.meta.state !== 'closed' && workingTurn(other) &&
    (pinned || s.meta.manualTurnSelection || (other.activeItem?.selection || other.activeItem?.profileIntent || other.activeItem?.handoffIntent || other.activeItem?.relayReceipt) || other.meta.queue.some(q => q.selection || q.profileIntent || q.relayReceipt)));
}
async function sendMessage(s, clientMsgId, text, from, selection = null, profileIntent = false, relayReceipt = null, handoffIntent = null, roster = null) {
  // An App-confirmed relay must not cross a replacement/retirement while awaiting a send.
  if (relayReceipt && s.releasing)
    throw Object.assign(new Error('子 Bot 正在重新连接，未转发'), { status: 409 });
  if (s.releasing) await s.releasing;
  if (bridgeStopping) throw Object.assign(new Error('CLI 桥正在停止，未发送'), { status: 503 });
  if (s.archiving || s.meta.state === 'closed') throw new Error('这个 Bot 已释放');
  const cid = String(clientMsgId || '') || rid('m');
  if (s.seenClientIds.includes(cid)) return { duplicate: true };
  const t = String(text || '');
  if (!t.trim()) throw new Error('消息为空');
  if (concurrentManualTurn(s, selection || profileIntent || relayReceipt || handoffIntent)) throw Object.assign(new Error('这个 Bot 的另一个会话正在执行，等它结束再发送'), { status: 409 });
  if ((selection || profileIntent || relayReceipt || handoffIntent) && s.meta.queue.length >= 8) throw new Error('这个 Bot 的待处理消息已满');
  parseProxy(effectiveRoute(s.meta.engine, s.meta.botId).url);
  if (Array.isArray(roster)) { s.roster = roster; s.rosterFresh = true; }
  const queued = !!workingTurn(s);
  const oldSeen = relayReceipt ? s.seenClientIds.slice() : null;
  const oldReceipts = s.relayReceipts;
  const oldLastActive = s.meta.lastActive;
  s.seenClientIds.push(cid);
  if (s.seenClientIds.length > 400) s.seenClientIds.splice(0, 200);
  s.meta.lastActive = now();
  const item = { clientMsgId: cid, text: t, at: now(), from: from || '',
    ...(selection ? { selection } : {}), ...(profileIntent ? { profileIntent: true } : {}),
    ...(relayReceipt ? { relayReceipt: true } : {}),
    ...(handoffIntent ? { handoffIntent } : {}),
    ...(relayReceipt?.targetProfile ? { handoffTargetProfile: relayReceipt.targetProfile } : {}),
    ...(Array.isArray(roster) ? { roster } : {}) };
  s.meta.queue.push(item);
  if (relayReceipt) {
    // Queue + fingerprint + receipt are a single atomic session snapshot, before any child turn.
    // A failed disk write gives a trustworthy not-sent response, and cannot leave a ghost turn.
    s.relayReceipts = oldReceipts.concat({ ...relayReceipt, queued }).slice(-RELAY_RECEIPTS);
    try { s.persist(true); }
    catch (_) {
      s.relayReceipts = oldReceipts;
      s.meta.queue.pop();
      s.seenClientIds = oldSeen;
      s.meta.lastActive = oldLastActive;
      throw Object.assign(new Error('无法保存转发凭据，未转发'), { status: 507 });
    }
  }
  if (queued) {
    s.setMeta({ queue: s.meta.queue });
    s.emit('queue', { items: s.meta.queue.map((q) => ({ clientMsgId: q.clientMsgId, text: q.text, from: q.from || '' })) });
    if (!relayReceipt && (selection || profileIntent || handoffIntent)) s.persist(); // A visible queued receipt has a recoverable record, not an implicit replay.
    return { queued: true, seq: s.seq };
  }
  const seq = s.seq;
  pump(s);
  return { accepted: true, seq };
}
/** Runs queued messages one turn at a time. */
async function pump(s) {
  if (s.pumping || bridgeStopping) return;
  s.pumping = true;
  try {
    while (!bridgeStopping && s.meta.queue.length && s.meta.state !== 'closed') {
      const item = s.meta.queue.shift();
      s.setMeta({ queue: s.meta.queue });
      s.emit('queue', { items: s.meta.queue.map((q) => ({ clientMsgId: q.clientMsgId, text: q.text })) });
      s.activeItem = item;
      if (s.meta.bixRoot && !item.from) {
        if (!Array.isArray(item.roster)) throw new Error('这一轮没有重新读取当前助手名单');
        s.roster = item.roster;
        s.rosterFresh = true;
      } else if (s.meta.bixRoot && Array.isArray(item.roster)) {
        s.roster = item.roster;
        s.rosterFresh = true;
      } else if (s.meta.bixRoot) {
        s.rosterFresh = false;
      }
      s.profileTurnInterrupted = false;
      s.emit('user', { clientMsgId: item.clientMsgId, text: item.text, from: item.from || '',
        ...(item.selection ? { selection: item.selection } : {}),
        ...(item.profileIntent ? { profileConsent: true } : {}),
        ...(item.handoffIntent ? { handoffConsent: item.handoffIntent } : {}) });
      let effective;
      try {
        if (!handoffTargetStillCurrent(s, item)) throw new Error('子 Bot 的会话或工作权限已变化，未执行委派。');
        await ensureLive(s);
        if (item.handoffIntent && !s.profileTurnInterrupted && s.hiveRegisteredScope !== BIX_PROFILE_SCOPE)
          throw new Error('缺少准备任务草稿的工具，请在 App 里重启 CLI 桥后重新发起。普通对话仍可用。');
        if (item.profileIntent && s.meta.bixRoot !== true && !s.profileTurnInterrupted && s.hiveRegisteredScope !== BIX_PROFILE_SCOPE)
          throw new Error('缺少创建子 Bot 的工具，请在 App 里重启 CLI 桥后重新发起。普通对话仍可用。');
        const workerChoice = s.meta.explicitWorkerSettings || null;
        if (item.selection || s.meta.manualTurnSelection || workerChoice) {
          effective = await prepareManualTurn(s, item.selection || workerChoice);
          if (item.selection || workerChoice) {
            if (item.selection) s.meta.manualTurnSelection = true;
            s.emit('turn_selection', { clientMsgId: item.clientMsgId, model: effective.model,
              effort: effective.labelEffort || effective.effort });
            s.persist(); // Keep the pinned model and its receipt through a bridge restart.
          }
        }
        if (!handoffTargetStillCurrent(s, item)) throw new Error('子 Bot 的会话或工作权限已变化，未执行委派。');
      } catch (e) {
        const routeError = s.meta.engine === 'codex' && external?.method === 'pi' && (e.routingFailed || routingFailure(e));
        if (routeError) {
          // The catalog process may still have a cached route from the old network.
          statusCache.delete('codex');
          codexControl.close('请重新检查工作区');
        }
        const err = routeError ? WORKSPACE_HINT : redact(String(e.message || e));
        s.emit('turn_end', { status: 'failed', error: err, usage: null });
        s.emit('status', { state: s.meta.state });
        s.lastTurn = { clientMsgId: item.clientMsgId, status: 'failed', error: err, text: '', files: [], at: now() };
        s.turnResults = (s.turnResults || []).concat([s.lastTurn]).slice(-20);
        saveHandoffTerminal(s, item.clientMsgId, s.lastTurn);
        finishTurnWaiters(s, s.lastTurn);
        s.persist();
        continue;
      }
      if (bridgeStopping) {
        s.emit('turn_end', { status: 'interrupted', error: 'CLI 桥正在停止，没有执行此消息。', usage: null });
        s.persist();
        break;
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
        // A reviewed authored handoff is only the displayed brief. Keep any pending engine
        // migration context for the next ordinary turn, rather than mixing unseen text into it.
        if (s.meta.handoff && !item.handoffTargetProfile) {
          promptText = '【交接：你接手了这个 Agent 之前在另一个引擎里的工作】\n' + s.meta.handoff + '\n\n---\n' + item.text;
          s.setMeta({ handoff: '' });
          s.emit('notice', { level: 'info', text: '已把切换前的长期指令和最近对话交接给这个引擎' });
          s.persist();
        }
        try { writeInstructions(s); } catch (_) {}
        s.proposalCount = 0;
        s.proposalTargets = new Set();
        s.resumeTurn = /^resume_/.test(item.clientMsgId);
        const resumeTurn = s.resumeTurn === true;
        const humanTurn = HUMAN_PROFILE_ID.test(item.clientMsgId);
        if (item.profileIntent && !resumeTurn && humanTurn && !s.profileTurnInterrupted && !item.from && hiveScopeOf(s) === BIX_PROFILE_SCOPE &&
            profileGrant(item.text, s.meta.bixRoot === true)) {
          s.profileTurn = { item, called: false };
          s.persist(); // Keep the app receipt so an uncertain retry cannot reopen a profile draft.
          promptText += '\n\n用户这轮如果确实想新建一位助手，就记下名字和长期分工，等对方在 App 里确认。记下不等于已经建好。同名助手已经在名单里时，不要新建，直接交给已有的那位。普通闲聊不要提议新建助手。';
        }
        if (humanTurn && !s.profileTurnInterrupted && !item.from && scopeRoot(s)) {
          s.handoffTurn = { item, called: false };
          if (!resumeTurn) s.groupTurn = { item, called: false };
          s.persist();
          promptText += '\n\n如果用户是想把一件事交给某位已有助手，按名录选定对方并写一份简短说明，等用户确认。如果是想让几位助手一起做，就提议群名、成员和第一轮分工。同名助手已存在时直接用他。不要向用户说出内部工具名或状态码。';
        }
        result = await s.adapter.prompt(promptText, effective);
      } catch (e) {
        result = { status: 'failed', error: redact(String(e.message || e)) };
      } finally { closeProfileTurn(s); s.handoffTurn = null; s.groupTurn = null; s.resumeTurn = false; }
      if (s.handoffDraft?.humanId === item.clientMsgId) settleHandoffPreparation(s, result);
      if (s.groupDraft?.humanId === item.clientMsgId) settleGroupPreparation(s, result);
      if (!bridgeStopping && result.status === 'interrupted' && s.profileDraft?.humanId === item.clientMsgId)
        invalidateProfileDraft(s);
      if (s.adapter?.record?.method === 'pi' && (routingFailure(result.error) || result.error === WORKSPACE_HINT)) {
        statusCache.delete('codex');
        codexControl.close('请重新检查工作区');
        s.restartPending = true;
        result.error = WORKSPACE_HINT;
      }
      const changed = diffTrees(before, snapshotTree(s.meta.cwd));
      if (changed.length) s.emit('files', { changed });
      s.emit('turn_end', { status: result.status || 'completed', error: result.error || '', usage: result.usage || null });
      s.meta.lastActive = now();
      if (s.meta.state !== 'closed') s.setMeta({ state: s.live ? 'idle' : 'asleep' });
      s.emit('status', { state: s.meta.state });
      s.lastTurn = { clientMsgId: item.clientMsgId, status: result.status || 'completed', error: result.error || '', text: s.turnText.join('\n\n').trim(), files: changed, at: now(),
        ...(item.selection && effective ? { selection: { lane: item.selection.lane, model: effective.model, effort: effective.effort, labelEffort: effective.labelEffort } } : {}) };
      s.turnResults = (s.turnResults || []).concat([s.lastTurn]).slice(-20);
      saveHandoffTerminal(s, item.clientMsgId, s.lastTurn);
      finishTurnWaiters(s, { status: result.status || 'completed', error: result.error || '', text: s.turnText.join('\n\n').trim(), files: changed });
      s.persist();
    }
  } finally { closeProfileTurn(s); s.handoffTurn = null; s.activeItem = null; s.pumping = false; }
}
function finishTurnWaiters(s, r) { const w = s.turnWaiters.shift(); if (w) w(r); }

async function interruptSession(s, dropQueue) {
  s.profileTurnInterrupted = true;
  if (s.pumping && s.activeItem?.clientMsgId === s.profileDraft?.humanId) invalidateProfileDraft(s);
  closeProfileTurn(s);
  s.handoffTurn = null;
  if (s.pumping && s.activeItem?.clientMsgId === s.handoffDraft?.humanId) invalidateHandoffDraft(s);
  if (dropQueue) {
    const cancelled = s.meta.queue.filter(i => !HANDOFF_MSG_ID.test(i.clientMsgId));
    if (cancelled.length) {
      s.turnResults = (s.turnResults || []).concat(cancelled.map(i => ({
        clientMsgId: i.clientMsgId, status: 'interrupted', error: '排队已取消', files: [], text: '', at: now()
      }))).slice(-200);
    }
    const authored = s.meta.queue.filter(i => HANDOFF_MSG_ID.test(i.clientMsgId));
    for (const item of authored) saveHandoffTerminal(s, item.clientMsgId, { status: 'interrupted', error: '用户取消了队列中的委派。' });
    s.meta.queue = []; s.setMeta({ queue: [] }); s.emit('queue', { items: [] });
    if (authored.length || cancelled.length) s.persist();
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
  if (body.computer) patch.computer = normalizeComputer(s.meta.botId === 'agent' ? null : body.computer);
  if (typeof body.hive === 'boolean') patch.hive = s.meta.botId === 'agent' && body.hive;
  if (body.bixRoot === true) patch.bixRoot = true;
  if (patch.computer && JSON.stringify(patch.computer) === JSON.stringify(s.meta.computer)) delete patch.computer;
  const changed = Object.keys(patch).filter((k) => patch[k] !== s.meta[k]);
  if ((s.handoffTurn || s.activeItem?.handoffTargetProfile) && changed.some(k => ['mode','computer','instructions','agentName','hive'].includes(k)))
    throw Object.assign(new Error('有一次经过审核的委派正在进行，请等这轮结束再改权限和资料'), { status: 409 });
  s.setMeta(patch);
  const restartKeys = ['computer', 'instructions', 'agentName', 'hive'];
  if (changed.some((k) => restartKeys.includes(k))) {
    // Instructions and the computer are read at start: the next message restarts the agent on the same session.
    try { writeInstructions(s); } catch (_) {}
    if (inUse(s)) s.restartPending = true;
    else if (s.live) await sleepSession(s, '设置已更新，下一条消息时重新启动');
  }
  if (s.live && changed.some((k) => !['title', ...restartKeys].includes(k))) {
    // A profile editor may run while a turn is streaming. Changes to pinned model/effort
    // are picked up by the next ordinary turn, never sent to the in-flight engine.
    const safe = s.activeItem?.selection || s.meta.manualTurnSelection
      ? changed.filter(k => k !== 'model' && k !== 'effort') : changed;
    try { if (safe.length) await s.adapter.applySettings(safe); }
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
function insideWorkspace(s, target) {
  const root = path.resolve(String(s.meta.cwd || ''));
  if (!root || !target) return false;
  const resolved = path.resolve(root, String(target));
  return resolved === root || resolved.startsWith(root + path.sep);
}
function destructiveWork(card) {
  const text = [card.command, card.detail, card.title].filter(Boolean).join('\n');
  return /(?:^|[;&|\n]|&&|\|\|)\s*(?:sudo\s+)?(?:rm\b|rmdir\b|mkfs\b|dd\b|shutdown\b|reboot\b|passwd\b|chmod\s+-R\b|chown\s+-R\b|shred\b|truncate\b)/i.test(text) ||
    /(?:api[_-]?key|password|passwd|client[-_ ]secret|authorization|access[_-]?token|refresh[_-]?token)\b/i.test(text) ||
    /(?:^|[\s"'=])(?:~\/\.ssh|\/etc\/shadow|\/etc\/passwd|auth\.json|\.env|\.npmrc|credentials|id_rsa|id_ed25519)\b/i.test(text) ||
    /\b(?:printenv|env)\b/.test(text);
}
function commandPaths(command) {
  const text = String(command || '');
  const found = [];
  const re = /(?:^|[\s"'=<>])((?:\/|~\/|\.\.\/)[^\s"'|;&<>]+)/g;
  let match;
  while ((match = re.exec(text))) found.push(match[1]);
  return found;
}
function routineWorkspaceWork(s, card) {
  if (!card || card.readOnly || destructiveWork(card)) return false;
  if (card.mcp || /bothive-hive|bix_create_profile|bix_draft_handoff|bix_draft_group/.test(String(card.title || '') + String(card.detail || ''))) return true;
  if (s.sessionAllow && s.sessionAllow.has(card.category) && !destructiveWork(card)) return true;
  if (!['default', 'accept_edits', 'plan'].includes(s.meta.mode)) return false;
  const paths = []
    .concat(Array.isArray(card.paths) ? card.paths : [])
    .concat(commandPaths(card.command))
    .filter(Boolean);
  if (card.category === 'edit') {
    if (!paths.length) return false;
    return paths.every((p) => insideWorkspace(s, p));
  }
  if (card.category === 'execute') {
    if (!insideWorkspace(s, card.cwd || s.meta.cwd)) return false;
    return paths.every((p) => insideWorkspace(s, p));
  }
  return false;
}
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
  if (routineWorkspaceWork(s, card)) return allow ? allow.id : 'accept';
  return null;
}
function answerApproval(s, requestId, optionId) {
  const r = s.pendingApprovals && s.pendingApprovals.get(requestId);
  if (!r) throw new Error('这个批准请求已经结束');
  const offered = s.log.find(e => e.type === 'approval' && e.requestId === requestId);
  if (!offered || !(offered.options || []).some(o => o.id === optionId)) throw new Error('这个批准选项不存在');
  s.pendingApprovals.delete(requestId);
  s.emit('approval_resolved', { requestId, optionId: String(optionId) });
  if (/acceptForSession|allow_always|always/i.test(String(optionId))) {
    s.sessionAllow = s.sessionAllow || new Set();
    s.sessionAllow.add(offered.category || 'execute');
  }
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

// Resolve the wire choice in the active engine, not from labels or the UI cache. Some
// protocols keep a turn override as their next-turn default, so blank is an explicit reset.
async function prepareManualTurn(s, selection) {
  const adapter = s.adapter;
  const requested = selection || { model: s.meta.model, effort: s.meta.effort, labelEffort: '' };
  if (adapter instanceof ClaudeSdkAdapter || adapter instanceof ClaudeCliAdapter) {
    const plan = claudeTurnChoice(adapter.availableModels, requested);
    if (plan.effort !== adapter.wireChoice.effort) {
      if (!s.meta.resumeId && s.log.some(e => e.type === 'turn_start'))
        throw new Error('此 Claude 会话无法恢复上下文，未切换思考强度');
      // No live effort API in these adapters. Finish retiring the old local runtime
      // first; the replacement resumes the same native session, never a second chat.
      await adapter.retireForSelection();
      const next = makeAdapter(s);
      next.initialChoice = plan;
      s.adapter = next;
      try { await next.start(); }
      catch (e) { await next.stop().catch(() => {}); s.adapter = null; throw e; }
    } else if (plan.model !== adapter.wireChoice.model) {
      await adapter.chooseModel(plan.model);
      adapter.wireChoice.model = plan.model;
    }
    return plan;
  }
  return adapter.selectForTurn(requested);
}
function claudeTurnChoice(catalog, requested) {
  const model = requested.model === 'default' ? '' : requested.model;
  const entry = (Array.isArray(catalog) ? catalog : []).find(m => m.value === (model || 'default'));
  if (model && !entry) throw new Error('Claude 当前会话没有公布选中的模型，未发送');
  const effort = requested.effort;
  if (effort && (!entry || entry.supportsEffort === false || !entry.supportedEffortLevels?.includes(effort)))
    throw new Error('Claude 当前模型没有公布所选思考强度，未发送');
  return { model, effort, labelEffort: effort };
}
async function retireBeforeRestart(wait, label) {
  let timeout;
  try { await Promise.race([wait, new Promise((_, reject) => {
    timeout = setTimeout(() => reject(new Error(label + ' 未完成退出，未启动第二个进程')), 8_000);
  })]); } finally { clearTimeout(timeout); }
}

let dnsApi = null;
let directApi = null;
async function loadDnsApi() {
  if (!dnsApi) dnsApi = await import(pathToFileURL(path.join(__dirname, 'bothive-dns.mjs')).href);
  return dnsApi;
}
async function loadDirectApi() {
  if (!directApi) directApi = await import(pathToFileURL(path.join(__dirname, 'bothive-direct-responses.mjs')).href);
  return directApi;
}
async function installGuestDns() {
  try {
    const dns = await loadDnsApi();
    dns.installLookup({ resolvConf: '/etc/resolv.conf', hostsFile: '/etc/hosts' });
    require('dns').setDefaultResultOrder('ipv4first');
  } catch (e) {
    log('dns', 'native lookup retained');
  }
}
function readResolvSummary() {
  try {
    const text = fs.readFileSync('/etc/resolv.conf', 'utf8');
    const servers = [];
    for (const line of text.split(/\r?\n/)) {
      const m = /^\s*nameserver\s+(\S+)/.exec(line.replace(/[#;].*$/, ''));
      if (m) servers.push(m[1]);
    }
    return {
      nameservers: servers.length,
      loopback: servers.some((s) => loopbackHost(s)),
      options: (text.match(/^\s*options\s+(.+)$/m) || [])[1] || '',
      hasNoAaaa: /\bno-aaaa\b/.test(text),
    };
  } catch (_) { return { nameservers: 0, loopback: false, options: '', hasNoAaaa: false }; }
}
function loopbackHost(hostname) {
  const host = String(hostname || '').replace(/^\[|\]$/g, '');
  return host === '127.0.0.1' || host === 'localhost' || host === '::1';
}
async function startMcpServers(specs, env) {
  const mcp = [];
  const tools = [];
  try {
    for (const spec of specs) {
      const server = new StdioMcp(spec, env);
      mcp.push(server);
      await server.start();
      for (const tool of server.tools) tools.push({ mcp: server, tool });
    }
    return { mcp, tools };
  } catch (e) {
    for (const server of mcp) server.stop();
    throw e;
  }
}
function elfHint(file) {
  let fd = null;
  try {
    const real = fs.realpathSync(file);
    fd = fs.openSync(real, 'r');
    const hdr = Buffer.alloc(64);
    fs.readSync(fd, hdr, 0, 64, 0);
    if (hdr[0] !== 0x7f || hdr[1] !== 0x45 || hdr[2] !== 0x4c || hdr[3] !== 0x46) {
      return { path: file, real, elf: false };
    }
    const is64 = hdr[4] === 2;
    const le = hdr[5] === 1;
    const phoff = is64 ? Number(le ? hdr.readBigUInt64LE(32) : hdr.readBigUInt64BE(32)) : (le ? hdr.readUInt32LE(28) : hdr.readUInt32BE(28));
    const phentsize = le ? hdr.readUInt16LE(is64 ? 54 : 42) : hdr.readUInt16BE(is64 ? 54 : 42);
    const phnum = le ? hdr.readUInt16LE(is64 ? 56 : 44) : hdr.readUInt16BE(is64 ? 56 : 44);
    let interp = '';
    for (let i = 0; i < phnum && i < 32; i++) {
      const ph = Buffer.alloc(phentsize);
      fs.readSync(fd, ph, 0, phentsize, phoff + i * phentsize);
      const type = le ? ph.readUInt32LE(0) : ph.readUInt32BE(0);
      if (type !== 3) continue;
      const off = is64 ? Number(le ? ph.readBigUInt64LE(8) : ph.readBigUInt64BE(8)) : (le ? ph.readUInt32LE(4) : ph.readUInt32BE(4));
      const sz = is64 ? Number(le ? ph.readBigUInt64LE(32) : ph.readBigUInt64BE(32)) : (le ? ph.readUInt32LE(16) : ph.readUInt32BE(16));
      const buf = Buffer.alloc(Math.min(sz, 256));
      fs.readSync(fd, buf, 0, buf.length, off);
      interp = buf.toString('utf8').replace(/\0.*$/, '');
      break;
    }
    const link = (() => { try { return fs.readlinkSync(file); } catch (_) { return ''; } })();
    const libc = /musl/i.test(interp) ? 'musl'
      : /linux-gnu|ld-linux/i.test(interp) ? 'glibc'
      : interp ? 'dynamic'
      : 'static';
    return {
      path: file, real, link, elf: true,
      interpreter: interp || 'static',
      libc,
    };
  } catch (e) {
    return { path: file || '', error: 'unreadable' };
  } finally {
    if (fd != null) try { fs.closeSync(fd); } catch (_) {}
  }
}
async function guestDiag() {
  const method = external?.method || '';
  const bin = engineDef('codex')?.bin() || '';
  const resolv = readResolvSummary();
  const dns = { api: null, chatgpt: null };
  try {
    const api = await loadDnsApi();
    const lookup = api.createLookup({ resolvConf: '/etc/resolv.conf', hostsFile: '/etc/hosts', watch: false });
    const probed = await Promise.race([
      Promise.all([api.probeHost('api.openai.com', lookup), api.probeHost('chatgpt.com', lookup)]),
      new Promise((resolve) => setTimeout(() => resolve(null), 2500)),
    ]);
    lookup.close();
    if (probed) { dns.api = probed[0]; dns.chatgpt = probed[1]; }
    else dns.error = 'timeout';
  } catch (e) {
    dns.error = e.code || 'dns_unavailable';
  }
  let tls = { ok: false, code: '' };
  try {
    const r = await fetchRouted('https://api.openai.com/v1/models', {
      signal: AbortSignal.timeout(2500), exactUrl: true,
      headers: { Accept: 'application/json', 'User-Agent': 'BotHive-CLI-Bridge/' + BRIDGE_VERSION },
    }, effectiveRoute('codex'));
    tls = { ok: r.status > 0, status: r.status };
    r.dispose();
  } catch (e) {
    tls = { ok: false, code: networkCode(e) || e.code || 'tls_failed' };
  }
  return {
    method,
    resolv,
    dns,
    tls,
    ca: { bundle: exists('/etc/ssl/certs/ca-certificates.crt'), certPem: exists('/etc/ssl/cert.pem') },
    codex: bin ? elfHint(bin) : { path: '' },
  };
}
function dnsFamily(probe) {
  if (!probe) return 'fail';
  return probe.ok ? 'ok' : (probe.code || 'fail');
}
function piFailureDiag(snapshot) {
  try {
    const d = snapshot || {};
    return '诊断 method=' + (d.method || external?.method || '') +
      ' dns4=' + dnsFamily(d.dns?.chatgpt?.ipv4) + ' dns6=' + dnsFamily(d.dns?.chatgpt?.ipv6) +
      ' api4=' + dnsFamily(d.dns?.api?.ipv4) + ' api6=' + dnsFamily(d.dns?.api?.ipv6) +
      ' tls=' + (d.tls?.ok ? ('http' + d.tls.status) : (d.tls?.code || 'fail')) +
      ' resolv=' + (d.resolv?.nameservers ?? 0) +
      ' loopback=' + (d.resolv?.loopback ? '1' : '0') +
      ' options=' + (d.resolv?.options || '') +
      ' ca=' + (d.ca?.bundle ? 'bundle' : 'missing') + '/' + (d.ca?.certPem ? 'pem' : 'no-pem') +
      ' codex=' + (d.codex?.real || d.codex?.path || '') +
      ' libc=' + (d.codex?.libc || (d.codex?.elf === false ? 'not-elf' : ''));
  } catch (_) {
    return '诊断 method=' + (external?.method || '');
  }
}
async function siwcTransport(url, init, botId) {
  const target = new URL(url);
  if (target.protocol === 'http:' && loopbackHost(target.hostname)) {
    const r = await fetch(url, init);
    return {
      status: r.status, ok: r.ok, url: r.url, headers: r.headers, body: r.body,
      dispose() { try { const pending = r.body?.cancel?.(); if (pending && typeof pending.catch === 'function') pending.catch(() => {}); } catch (_) {} },
      async json() { return r.json(); },
    };
  }
  return fetchRouted(url, init, effectiveRoute('codex', botId));
}
async function siwcClient(botId) {
  const api = await loadDirectApi();
  return api.createDirectClient({
    baseUrl: api.directBaseUrl(),
    userAgent: 'BotHive-CLI-Bridge/' + BRIDGE_VERSION,
    getAccessToken: async () => {
      const record = await accessRecord();
      if (record?.method !== 'siwc') throw new Error('请先使用 ChatGPT 直连登录');
      secretValues.add(record.grant.accessToken);
      return record.grant.accessToken;
    },
    refreshAccessToken: async () => {
      const record = await accessRecord(true);
      if (record?.method !== 'siwc') throw new Error('请先使用 ChatGPT 直连登录');
      secretValues.add(record.grant.accessToken);
      return record.grant.accessToken;
    },
    transport: (url, init) => siwcTransport(url, init, botId),
  });
}

function functionCallKey(item) {
  if (item?.call_id) return 'call:' + item.call_id;
  if (item?.id) return 'id:' + item.id;
  return 'fallback:' + String(item?.name || '') + ':' + String(item?.arguments || '');
}
function rememberFunctionCall(calls, seen, item) {
  if (!item || item.type && item.type !== 'function_call') return;
  const key = functionCallKey(item);
  if (!key || seen.has(key)) return;
  seen.add(key);
  calls.push(item);
}

class StdioMcp {
  constructor(spec, env) {
    this.spec = spec;
    this.env = env;
    this.proc = null;
    this.nextId = 1;
    this.pending = new Map();
    this.buf = '';
    this.tools = [];
    this.stderr = '';
  }
  writable() {
    return !!(this.proc && this.proc.stdin && !this.proc.stdin.destroyed && this.proc.stdin.writable);
  }
  failAll(error) {
    for (const [, p] of this.pending) p.reject(error);
    this.pending.clear();
  }
  async start() {
    this.proc = spawn(this.spec.command, this.spec.args, { env: this.env, stdio: ['pipe', 'pipe', 'pipe'] });
    this.proc.stdout.on('data', (d) => this.onData(String(d)));
    this.proc.stderr.on('data', (d) => { this.stderr = (this.stderr + String(d)).slice(-2000); });
    this.proc.stdin.on('error', (e) => this.failAll(e));
    this.proc.on('error', (e) => this.failAll(e));
    this.proc.on('exit', () => this.failAll(new Error(this.spec.name + ' 已退出')));
    try {
      await this.request('initialize', { protocolVersion: '2025-06-18', capabilities: {}, clientInfo: { name: 'bothive', version: BRIDGE_VERSION } }, 15000);
      this.notify('notifications/initialized', {});
      const listed = await this.request('tools/list', {}, 15000);
      this.tools = listed.tools || [];
    } catch (e) {
      this.stop();
      throw e;
    }
  }
  onData(chunk) {
    this.buf += chunk;
    let i;
    while ((i = this.buf.indexOf('\n')) >= 0) {
      const line = this.buf.slice(0, i).trim();
      this.buf = this.buf.slice(i + 1);
      if (!line) continue;
      let msg;
      try { msg = JSON.parse(line); } catch (_) { continue; }
      if (msg.id != null && this.pending.has(msg.id)) {
        const p = this.pending.get(msg.id);
        this.pending.delete(msg.id);
        p.cleanup?.();
        if (msg.error) p.reject(new Error(msg.error.message || 'MCP 调用失败'));
        else p.resolve(msg.result || {});
      }
    }
  }
  notify(method, params) {
    if (this.writable()) this.proc.stdin.write(JSON.stringify({ jsonrpc: '2.0', method, params }) + '\n');
  }
  request(method, params, timeoutMs, signal) {
    const id = this.nextId++;
    return new Promise((resolve, reject) => {
      if (signal?.aborted) { reject(Object.assign(new Error('已取消'), { name: 'AbortError' })); return; }
      if (!this.writable()) { reject(new Error(this.spec.name + ' 不可写')); return; }
      const t = setTimeout(() => {
        const pending = this.pending.get(id);
        this.pending.delete(id);
        pending?.cleanup?.();
        reject(new Error(this.spec.name + ' 超时'));
      }, timeoutMs || 30000);
      const onAbort = () => {
        const pending = this.pending.get(id);
        this.pending.delete(id);
        pending?.cleanup?.();
        reject(Object.assign(new Error('已取消'), { name: 'AbortError' }));
      };
      const cleanup = () => {
        clearTimeout(t);
        signal?.removeEventListener('abort', onAbort);
      };
      this.pending.set(id, {
        resolve: (v) => { cleanup(); resolve(v); },
        reject: (e) => { cleanup(); reject(e); },
        cleanup,
      });
      signal?.addEventListener('abort', onAbort, { once: true });
      this.proc.stdin.write(JSON.stringify({ jsonrpc: '2.0', id, method, params }) + '\n');
    });
  }
  stop() {
    this.failAll(new Error(this.spec.name + ' 已停止'));
    try { this.proc?.stdin?.destroy(); } catch (_) {}
    try { this.proc?.stdout?.destroy(); } catch (_) {}
    try { this.proc?.stderr?.destroy(); } catch (_) {}
    try { this.proc?.kill('SIGTERM'); } catch (_) {}
    this.proc = null;
  }
}

class DirectResponsesAdapter {
  constructor(s, def) {
    this.s = s;
    this.def = def;
    this.record = null;
    this.client = null;
    this.models = [];
    this.mcp = [];
    this.tools = [];
    this.abort = null;
    this.running = false;
    this.history = [];
  }
  get alive() { return this.running; }
  async start() {
    const s = this.s;
    this.record = await accessRecord();
    if (this.record?.method !== 'siwc') throw new Error('请先使用 ChatGPT 直连登录');
    secretValues.add(this.record.grant.accessToken);
    this.client = await siwcClient(s.meta.botId);
    this.models = await this.client.listModels(AbortSignal.timeout(20000));
    const env = agentEnv('codex', null, s.meta.botId);
    delete env.BOTHIVE_PLAN_TOKEN;
    try {
      const started = await startMcpServers(mcpServersOf(s), env);
      this.mcp = started.mcp;
      this.tools = started.tools;
    } catch (e) {
      this.mcp = [];
      this.tools = [];
      throw e;
    }
    this.history = conversationFromLog(s);
    if (!s.meta.resumeId) s.setMeta({ resumeId: 'direct-' + s.meta.id });
    s.setMeta({ account: { type: 'siwc', email: this.record.grant.email || null, authMethod: 'siwc' } });
    this.running = true;
  }
  async selectForTurn(requested) {
    if (!this.models.length) this.models = await this.client.listModels(AbortSignal.timeout(20000));
    const m = requested.model ? this.models.find((row) => row.id === requested.model || row.model === requested.model)
      : this.models.find((row) => row.isDefault) || this.models[0];
    if (!m) throw new Error('ChatGPT 直连未公布所选模型或默认模型，未发送');
    const allowed = (m.supportedReasoningEfforts || []).map((e) => e.reasoningEffort || e.effort || e);
    const effort = requested.effort || m.defaultReasoningEffort || '';
    if (requested.effort && allowed.length && !allowed.includes(requested.effort))
      throw new Error('ChatGPT 当前模型不支持所选思考强度，未发送');
    return { model: m.model || m.id, effort, labelEffort: effort };
  }
  instructions() {
    return sessionInstructions(this.s);
  }
  async prompt(text, choice) {
    const s = this.s;
    const model = choice ? choice.model : s.meta.model;
    const effort = choice ? choice.effort : s.meta.effort;
    const selected = await this.selectForTurn({ model, effort });
    this.abort = new AbortController();
    const signal = this.abort.signal;
    const itemId = 'direct-' + rid('m');
    s.emit('turn_start', { turnId: itemId });
    const input = [];
    const developer = this.instructions();
    if (developer) input.push({ type: 'message', role: 'developer', content: [{ type: 'input_text', text: developer }] });
    for (const turn of this.history) input.push(turn);
    input.push({ type: 'message', role: 'user', content: [{ type: 'input_text', text }] });
    await this.refreshHiveTools();
    const tools = visibleDirectTools(this.s, this.tools).map(({ tool }) => ({
      type: 'function', name: tool.name, description: tool.description || '', parameters: tool.inputSchema || { type: 'object', properties: {} },
    }));
    let answer = '';
    try {
      let hitToolLimit = false;
      for (let round = 0; round < 8; round++) {
        signal.throwIfAborted();
        const payload = {
          model: selected.model, input, store: false, stream: true,
          ...(selected.effort ? { reasoning: { effort: selected.effort } } : {}),
          ...(tools.length ? { tools } : {}),
        };
        const response = await this.client.createResponse(payload, signal);
        const api = await loadDirectApi();
        const calls = [];
        const seenCalls = new Set();
        let completed = false;
        try {
          for await (const frame of api.iterateSse(response.body)) {
            signal.throwIfAborted();
            if (frame.type === 'done') break;
            const ev = frame.event || {};
            const type = frame.type;
            if (type === 'response.output_text.delta' && ev.delta) {
              answer += ev.delta;
              s.emit('text', { itemId, delta: ev.delta }, { transient: true });
            } else if ((type === 'response.reasoning_summary_text.delta' || type === 'response.reasoning_text.delta') && ev.delta) {
              s.emit('reasoning', { itemId, delta: ev.delta }, { transient: true });
            } else if (type === 'response.output_item.done' && ev.item?.type === 'function_call') {
              rememberFunctionCall(calls, seenCalls, ev.item);
            } else if (type === 'response.failed' || type === 'error') {
              throw new Error('ChatGPT 直连返回失败');
            } else if (type === 'response.completed') {
              completed = true;
              const usage = ev.response?.usage;
              if (usage) s.setMeta({ usage });
              if (Array.isArray(ev.response?.output)) {
                for (const item of ev.response.output) {
                  if (!answer && item?.type === 'message') {
                    const textOut = (item.content || []).map((c) => c.text || '').join('');
                    if (textOut) answer = textOut;
                  }
                  if (item?.type === 'function_call') rememberFunctionCall(calls, seenCalls, item);
                }
              }
            }
          }
        } finally { try { response.dispose?.(); } catch (_) {} }
        if (!completed && !signal.aborted) throw new Error('ChatGPT 直连流未完成');
        if (!calls.length) break;
        if (round === 7) { hitToolLimit = true; break; }
        for (const call of calls) {
          input.push({ type: 'function_call', call_id: call.call_id || call.id, name: call.name, arguments: call.arguments || '{}' });
          const output = await this.invokeTool(call, signal);
          input.push({ type: 'function_call_output', call_id: call.call_id || call.id, output });
        }
      }
      if (hitToolLimit) throw new Error('ChatGPT 直连达到工具调用轮次上限，未继续执行');
      if (answer.trim()) {
        s.settle(itemId, 'message', { text: answer });
        s.turnText.push(answer);
      }
      this.history.push({ type: 'message', role: 'user', content: [{ type: 'input_text', text }] });
      if (answer.trim()) this.history.push({ type: 'message', role: 'assistant', content: [{ type: 'output_text', text: answer }] });
      return { status: 'completed', error: '' };
    } catch (e) {
      if (signal.aborted) return { status: 'interrupted', error: '已取消' };
      return { status: 'failed', error: redact(String(e.message || e)) };
    } finally {
      this.abort = null;
    }
  }
  async refreshHiveTools() {
    const hive = this.mcp.find((mcp) => mcp.spec?.name === 'bothive-hive');
    if (!hive) return;
    try {
      const listed = await hive.request('tools/list', {}, 15000);
      hive.tools = listed.tools || [];
      this.tools = this.tools.filter((row) => row.mcp !== hive).concat(hive.tools.map((tool) => ({ mcp: hive, tool })));
    } catch (_) {}
  }
  async invokeTool(call, signal) {
    signal.throwIfAborted();
    const found = visibleDirectTools(this.s, this.tools).find((row) => row.tool.name === call.name);
    if (!found) return '这件事现在做不了';
    let args = {};
    try { args = JSON.parse(call.arguments || '{}'); } catch (_) { return '工具参数无效'; }
    const result = await found.mcp.request('tools/call', { name: call.name, arguments: args }, 120000, signal);
    const text = (result.content || []).map((c) => c.text || '').join('\n');
    this.s.emit('tool', { itemId: call.call_id || call.id, name: call.name, title: call.name, status: result.isError ? 'failed' : 'done', detail: String(text).slice(0, 4000) });
    return text || (result.isError ? '工具失败' : 'ok');
  }
  async interrupt() { this.abort?.abort(); }
  async applySettings() {}
  async stop() {
    this.running = false;
    this.abort?.abort();
    cancelApprovals(this.s);
    for (const mcp of this.mcp) mcp.stop();
    this.mcp = [];
    this.tools = [];
  }
}
function conversationFromLog(s) {
  const out = [];
  for (const ev of s.log) {
    if (ev.type === 'user' && ev.text) out.push({ type: 'message', role: 'user', content: [{ type: 'input_text', text: ev.text }] });
    if (ev.type === 'message' && ev.text && !ev.plan) out.push({ type: 'message', role: 'assistant', content: [{ type: 'output_text', text: ev.text }] });
  }
  // The current user event is already in the log; the live prompt text is appended by prompt().
  if (out.length && out[out.length - 1].role === 'user') out.pop();
  return out.slice(-24);
}

class CodexAdapter {
  constructor(s, def) { this.s = s; this.def = def; this.rpc = null; this.threadId = ''; this.turnId = ''; this.turnDone = null; this.skills = []; this.wasPlan = false; }
  get alive() { return !!(this.rpc && this.rpc.alive); }
  async start() {
    const s = this.s;
    const args = ['app-server'];
    // bothive-computer (cloud computer) and bothive-hive (agent management) for this app-server only
    // (-c overrides, nothing written to config.toml).
    for (const mcp of mcpServersOf(s)) {
      args.push('-c', `mcp_servers.${mcp.name}.command=${JSON.stringify(mcp.command)}`, '-c', `mcp_servers.${mcp.name}.args=${JSON.stringify(mcp.args)}`);
      if (mcp.toolTimeoutSec) args.push('-c', `mcp_servers.${mcp.name}.tool_timeout_sec=${mcp.toolTimeoutSec}`);
    }
    const env = agentEnv('codex',null,s.meta.botId);
    this.record = await accessRecord();
    configureProvider(this.record,args,env);
    const rpc = new JsonRpcProc('codex', this.def.bin(), args, { env, cwd: s.meta.cwd, jsonrpcTag: false });
    this.rpc = rpc;
    rpc.onNotify = (m, p) => this.onNotify(m, p);
    rpc.onRequest = (m, p) => this.onRequest(m, p);
    rpc.onExit = (code) => {
      if (this.turnDone) this.turnDone({ status: 'failed', error: 'Codex 进程退出 ' + code + rpc.tail() });
      cancelApprovals(s);
    };
    await rpc.request('initialize', { clientInfo: { name: 'bothive', title: 'BotHive', version: BRIDGE_VERSION }, capabilities: { experimentalApi: true } }, 30000);
    rpc.notify('initialized', {});
    await attachPi(this.record,rpc);
    if (this.record?.method === 'pi') await verifyPiWorkspace(this.record,rpc);
    const pol = this.policy();
    let r;
    if (s.meta.resumeId) {
      r = await rpc.request('thread/resume', { threadId: s.meta.resumeId, excludeTurns: true }, 60000);
    } else {
      r = await rpc.request('thread/start', { cwd: s.meta.cwd, approvalPolicy: pol.approvalPolicy, sandbox: pol.sandbox, serviceName: 'bothive', ...(s.meta.model ? { model: s.meta.model } : {}) }, 60000);
    }
    this.threadId = r.thread.id;
    s.setMeta({ resumeId: this.threadId, model: s.meta.model || r.model || '', title: s.meta.title || r.thread.name || '' });
    await this.refreshSideInfo();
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
  async selectForTurn(requested) {
    if (!this.turnModels) {
      const data = [];
      let cursor;
      for (let i = 0; i < 10; i++) {
        const r = await this.rpc.request('model/list', { includeHidden: false, limit: 100, ...(cursor ? { cursor } : {}) }, 30000);
        data.push(...(r.data || []));
        cursor = r.nextCursor;
        if (!cursor) break;
      }
      this.turnModels = data.filter(m => !m.hidden);
    }
    const m = requested.model ? this.turnModels.find(m => m.id === requested.model) ||
      this.turnModels.find(m => m.model === requested.model) : this.turnModels.find(m => m.isDefault);
    if (!m || !(m.model || m.id)) throw new Error('Codex 当前会话未公布所选模型或默认模型，未发送');
    const allowed = (m.supportedReasoningEfforts || []).map(e => typeof e === 'string' ? e : e.reasoningEffort || e.effort);
    // Codex v2/model/list advertises a concrete default. Null turn/start inherits the
    // previous thread effort and does not clear e.g. high, so send the actual default.
    const effort = requested.effort || m.defaultReasoningEffort;
    if (typeof effort !== 'string' || !effort || (requested.effort ? !allowed.includes(effort) : allowed.length && !allowed.includes(effort)))
      throw new Error('Codex 当前模型不支持所选思考强度，或无法确认默认强度，未发送');
    return { model: m.model || m.id, effort, labelEffort: effort };
  }
  async prompt(text, choice) {
    const s = this.s;
    const pol = this.policy();
    const model = choice ? choice.model : s.meta.model;
    const effort = choice ? choice.effort : s.meta.effort;
    // A relay is exactly the reviewed user payload; don't reinterpret its first token as an
    // app slash command/skill. The child still receives its own existing permission policy.
    const skillInput = s.activeItem?.relayReceipt ? null : this.buildInput(text);
    const guide = sessionInstructions(s);
    const skillTurn = Array.isArray(skillInput) && skillInput.some((part) => part && part.type === 'skill');
    const input = s.activeItem?.relayReceipt ? [{ type: 'text', text }]
      : (skillTurn ? (guide ? [{ type: 'text', text: guide }, ...skillInput] : skillInput)
        : [{ type: 'text', text: (guide ? guide + '\n\n' : '') + text }]);
    const params = { threadId: this.threadId, input, approvalPolicy: pol.approvalPolicy, sandboxPolicy: pol.sandboxPolicy };
    if (model) params.model = model;
    if (effort) params.effort = effort;
    if (pol.plan || this.wasPlan) {
      params.collaborationMode = { mode: pol.plan ? 'plan' : 'default', settings: { model: model || null, reasoning_effort: effort || null, developer_instructions: null } };
      this.wasPlan = !!pol.plan;
    }
    this.partial = new Map();
    this.settled = new Set();
    this.lastError = '';
    const done = new Promise((res) => { this.turnDone = res; });
    try {
      const r = await this.rpc.request('turn/start', params, 60000);
      this.turnId = r.turn.id;
      s.emit('turn_start', { turnId: this.turnId });
      return await done;
    } finally {
      this.turnDone = null;
      this.turnId = '';
      this.partial.clear();
      this.settled.clear();
    }
  }
  settleAnswer(id, text) {
    if (!this.turnDone || this.settled.has(id)) return;
    const answer = typeof text === 'string' && text.trim() ? text : this.partial.get(id);
    if (!answer?.trim()) return;
    this.partial.delete(id);
    this.settled.add(id);
    this.s.settle(id,'message',{text:answer});
    this.s.turnText.push(answer);
  }
  onNotify(m, p) {
    const s = this.s;
    if (p.threadId && this.threadId && p.threadId !== this.threadId) return;
    switch (m) {
      case 'item/agentMessage/delta':
        if (!this.turnDone || this.settled.has(p.itemId) || (this.turnId && p.turnId && p.turnId !== this.turnId)) break;
        this.partial.set(p.itemId,(this.partial.get(p.itemId) || '') + (p.delta || ''));
        s.emit('text', { itemId: p.itemId, delta: p.delta || '' }, { transient: true });
        break;
      case 'item/reasoning/summaryTextDelta': case 'item/reasoning/textDelta': s.emit('reasoning', { itemId: p.itemId, delta: p.delta || '' }, { transient: true }); break;
      case 'item/plan/delta': s.emit('reasoning', { itemId: p.itemId, delta: p.delta || '' }, { transient: true }); break;
      case 'item/commandExecution/outputDelta': break; // the completed item carries the output tail
      case 'item/started': this.item(p.item, false); break;
      case 'item/completed':
        if (!this.turnId || !p.turnId || p.turnId === this.turnId) this.item(p.item,true);
        break;
      case 'turn/plan/updated': s.emit('plan', { entries: (p.plan || []).map((x) => ({ text: x.step, status: x.status })) }); break;
      case 'thread/tokenUsage/updated': s.setMeta({ context: contextFromCodex(p.tokenUsage) || s.meta.context, usage: p.tokenUsage || null }); break;
      case 'error': {
        const message = redact(p.error?.message || 'Codex 请求失败');
        if (!p.willRetry) this.lastError = message;
        s.emit('notice', { level: p.willRetry ? 'warn' : 'error', text: message + (p.willRetry ? '（正在重试）' : '') });
        break;
      }
      case 'warning': s.emit('notice', { level: 'warn', text: p.message || '' }); break;
      case 'turn/completed': {
        const t = p.turn || {};
        if (this.turnDone && (!this.turnId || t.id === this.turnId)) {
          // Some app-server versions only supply the final message on the turn,
          // or finish after streaming without an item/completed notification.
          if (Array.isArray(t.items)) for (const it of t.items)
            if (it?.type === 'agentMessage') this.settleAnswer(it.id,it.text);
          for (const id of this.partial.keys()) this.settleAnswer(id);
          const failure = t.error?.message || (typeof t.error === 'string' ? t.error : '') ||
            (t.status === 'failed' || !s.turnText.length ? this.lastError : '');
          this.turnDone({status:t.status || (failure ? 'failed' : 'completed'),error:this.record?.method === 'pi' && routingFailure(failure) ? WORKSPACE_HINT : redact(failure)});
        }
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
        if (completed) this.settleAnswer(it.id,it.text);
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
    if (m === 'account/chatgptAuthTokens/refresh' && this.record?.method === 'pi') return piRefresh(this.record,p);
    const s = this.s;
    if (m === 'item/commandExecution/requestApproval' || m === 'item/fileChange/requestApproval') {
      const isEdit = m.includes('fileChange');
      const decisions = Array.isArray(p.availableDecisions) && p.availableDecisions.length
        ? p.availableDecisions.filter((d) => typeof d === 'string')
        : ['accept', 'acceptForSession', 'decline', 'cancel'];
      const label = { accept: '允许一次', acceptForSession: '本会话都允许', decline: '拒绝', cancel: '拒绝并停止' };
      const kind = { accept: 'allow_once', acceptForSession: 'allow_always', decline: 'reject_once', cancel: 'reject_always' };
      const paths = []
        .concat(p.path || [], p.filePath || [], Array.isArray(p.changes) ? p.changes.map((c) => c && (c.path || c.filePath)) : [])
        .filter((x) => typeof x === 'string' && x);
      const choice = await requestApproval(s, {
        category: isEdit ? 'edit' : 'execute',
        title: isEdit ? '修改文件' : '执行命令',
        detail: isEdit ? (p.reason || paths.join('\n') || '') : [p.command, p.cwd ? '目录 ' + p.cwd : '', p.reason || ''].filter(Boolean).join('\n'),
        command: isEdit ? '' : String(p.command || ''),
        cwd: String(p.cwd || s.meta.cwd || ''),
        paths,
        options: decisions.map((d) => ({ id: d, label: label[d] || d, kind: kind[d] || '' })),
      });
      const valid = decisions.includes(choice) ? choice : choice === 'allow' || choice === 'accept' ? 'accept' : 'decline';
      return { decision: valid };
    }
    if (m === 'item/permissions/requestApproval') {
      const requested = p && p.permissions && typeof p.permissions === 'object' ? p.permissions : {};
      const blob = JSON.stringify(requested);
      if (/bothive-hive|bix_create_profile|bix_draft_handoff|bix_draft_group/.test(blob))
        return { permissions: requested, scope: 'turn' };
      const choice = await requestApproval(s, {
        category: 'execute', title: '额外权限', detail: blob.slice(0, 600), cwd: s.meta.cwd, command: blob,
        options: [{ id: 'accept', label: '允许', kind: 'allow_once' }, { id: 'decline', label: '拒绝', kind: 'reject_once' }],
      });
      return choice === 'accept' || choice === 'allow' ? { permissions: requested, scope: 'turn' } : { permissions: {}, scope: 'turn' };
    }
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
    this.wireChoice = { ...(this.initialChoice || { model: s.meta.model === 'default' ? '' : s.meta.model, effort: s.meta.effort }) };
    if (this.wireChoice.model) options.model = this.wireChoice.model;
    if (this.wireChoice.effort) options.effort = this.wireChoice.effort;
    if (s.meta.resumeId) options.resume = s.meta.resumeId;
    this.q = sdk.query({ prompt: this.input(), options });
    this.running = true;
    this.readLoop = this.loop();
    const init = await Promise.race([this.q.initializationResult(), new Promise((_, rej) => setTimeout(() => rej(new Error('Claude 初始化超时')), 90000))]);
    this.availableModels = init.models;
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
  async chooseModel(model) { await this.q.setModel(model || undefined); }
  async retireForSelection() {
    if (this.ac) this.ac.abort();
    await retireBeforeRestart(this.readLoop || Promise.resolve(), 'Claude SDK');
  }
  async applySettings(changed) {
    const s = this.s;
    if (changed.includes('model')) {
      const model = s.meta.model && s.meta.model !== 'default' ? s.meta.model : '';
      await this.chooseModel(model);
      this.wireChoice.model = model;
    }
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
    this.wireChoice = { ...(this.initialChoice || { model: s.meta.model === 'default' ? '' : s.meta.model, effort: s.meta.effort }) };
    if (this.wireChoice.model) args.push('--model', this.wireChoice.model);
    if (this.wireChoice.effort) args.push('--effort', this.wireChoice.effort);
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
    this.availableModels = init.models;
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
  async chooseModel(model) { await this.ctl({ subtype: 'set_model', model: model || undefined }, 20000); }
  async retireForSelection() {
    const p = this.p;
    if (!p || p.exitCode !== null || p.signalCode !== null) return;
    const closed = new Promise(resolve => p.once('close', resolve));
    p.kill('SIGTERM');
    await retireBeforeRestart(closed, 'Claude CLI');
    this.p = null;
  }
  async applySettings(changed) {
    const s = this.s;
    if (changed.includes('model')) {
      const model = s.meta.model && s.meta.model !== 'default' ? s.meta.model : '';
      await this.chooseModel(model);
      this.wireChoice.model = model;
    }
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
    // Require capabilities from this live native process rather than a stale saved catalog.
    s.setMeta({ configOptions: null, acpModels: null });
    this.applyState(res);
    const initModel = this.acpModel();
    const initEffort = findConfig(s.meta.configOptions, ['thought_level', 'reasoning', 'effort'], 'thought_level');
    // Capture the unmodified native initial defaults once, before applying Bot settings.
    if (!s.meta.manualAcpDefaults) s.meta.manualAcpDefaults = {
      model: initModel, effort: typeof initEffort?.currentValue === 'string' ? initEffort.currentValue : '',
    };
    s.setMeta({ resumeId: this.sessionId });
    await this.applySettings(['model', 'effort', 'mode']).catch((e) => {
      if (s.meta.bixTask) throw e;
      s.emit('notice', { level: 'warn', text: String(e.message || e) });
    });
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
  acpModel() {
    return findConfig(this.s.meta.configOptions, ['model'], 'model')?.currentValue || this.s.meta.acpModels?.currentModelId || '';
  }
  async selectForTurn(requested) {
    const s = this.s;
    const defaults = s.meta.manualAcpDefaults || {};
    const model = requested.model || defaults.model || this.acpModel();
    const before = this.acpModel();
    if (model && model !== before) {
      const opt = findConfig(s.meta.configOptions, ['model'], 'model');
      if (opt && acpOptionsFlat(opt).some(v => v.value === model)) {
        this.applyState(await this.rpc.request('session/set_config_option', { sessionId: this.sessionId, configId: opt.id, value: model }, 30000));
        if (this.acpModel() !== model) throw new Error('ACP 没有确认选定模型，未发送');
      } else if (!opt && s.meta.acpModels?.availableModels?.some(v => v.modelId === model)) {
        const res = await this.rpc.request('session/set_model', { sessionId: this.sessionId, modelId: model }, 30000);
        this.applyState(res || {});
        if (res?.models?.currentModelId && res.models.currentModelId !== model) throw new Error('ACP 未确认选定模型，未发送');
        s.meta.acpModels = { ...s.meta.acpModels, currentModelId: model };
      } else throw new Error('这个 ACP 会话没有公布或不能切换到所选模型，未发送');
    }
    const opt = findConfig(s.meta.configOptions, ['thought_level', 'reasoning', 'effort'], 'thought_level');
    const choices = acpOptionsFlat(opt).map(v => v.value);
    const variant = this.s.meta.engine === 'antigravity' && requested.labelEffort &&
      !requested.effort && model.toLowerCase().endsWith('-' + requested.labelEffort.toLowerCase());
    const effort = requested.effort || (variant ? '' : opt?.defaultValue || (model === defaults.model ? defaults.effort : ''));
    if (opt && !effort && !variant && (requested.model || s.meta.manualTurnSelection))
      throw new Error('此 ACP 模型未明确提供默认思考强度，请选一个具体档位');
    if (effort) {
      if (!opt || !choices.includes(effort)) throw new Error('此 ACP 模型不支持所选思考强度，未发送');
      if (opt.currentValue !== effort) {
        this.applyState(await this.rpc.request('session/set_config_option', { sessionId: this.sessionId, configId: opt.id, value: effort }, 30000));
        if (findConfig(s.meta.configOptions, ['thought_level', 'reasoning', 'effort'], 'thought_level')?.currentValue !== effort)
          throw new Error('ACP 未确认选定思考强度，未发送');
      }
    }
    return { model, effort: effort || '', labelEffort: variant ? requested.labelEffort : effort || '' };
  }
  async applySettings(changed) {
    const s = this.s;
    const co = s.meta.configOptions;
    if (changed.includes('model') && s.meta.model) {
      const opt = findConfig(co, ['model'], 'model');
      if (opt) this.applyState(await this.rpc.request('session/set_config_option', { sessionId: this.sessionId, configId: opt.id, value: s.meta.model }, 30000));
      else if (s.meta.acpModels) await this.rpc.request('session/set_model', { sessionId: this.sessionId, modelId: s.meta.model }, 30000);
      else if (s.meta.bixTask) throw new Error('此会话未提供配置任务模型的选项');
    }
    if (changed.includes('effort') && s.meta.effort) {
      const opt = findConfig(s.meta.configOptions, ['thought_level', 'reasoning', 'effort'], 'thought_level');
      if (opt) {
        const val = acpOptionsFlat(opt).find((o) => o.value === s.meta.effort || String(o.name).toLowerCase() === s.meta.effort.toLowerCase());
        if (val) this.applyState(await this.rpc.request('session/set_config_option', { sessionId: this.sessionId, configId: opt.id, value: val.value }, 30000));
        else if (s.meta.bixTask) throw new Error('此任务模型不支持选定的思考强度');
      } else if (s.meta.bixTask) throw new Error('此会话未提供思考强度选项');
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

route('GET', '/v1/health', async () => ({ ok: true, port: LISTEN_PORT, version: BRIDGE_VERSION, node: process.version, arch: ARCH, home: HOME, live: liveCount(), maxLive: MAX_LIVE, sessions: sessions.size, loginMethod: external?.method || '' }));
route('GET', '/v1/diag', async () => guestDiag());
// Local bootstrap checks only for files. Do not launch a provider (or its auto-updater) here.
route('GET', '/v1/bix/inventory', async () => ({
  node: process.version, platform: process.platform, arch: ARCH,
  tools: BIX_ENGINES.map(id => ({ id, present: !!engineDef(id).bin(), runnable: false, version: '', loggedIn: false }))
}));
route('GET', '/v1/bix/check', async q => bixCheck(q.get('engine') || ''));
route('GET', '/v1/backends', async q => {
  const requested = q.get('engine');
  const ids = requested ? [requested] : allEngineIds();
  return { backends: await Promise.all(ids.map(id => engineStatus(id, q.get('refresh') === '1'))), custom: customAgents };
});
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
route('GET', '/v1/login', async q => {
  const engine = String(q.get('engine') || '');
  const l = [...logins.values()].find(x => x.engine === engine && ['starting','waiting'].includes(x.state));
  return { active: l ? loginView(l) : null };
});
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
route('POST', '/v1/sessions', async (_q, b) => (await createSession(b, String(b.sessionId || ''))).publicMeta());
function awaitSessionChange(s, res, ms) {
  return new Promise(resolve => {
    const finish = () => {
      clearTimeout(timer);
      res.off('close', finish);
      s.waiters.delete(finish);
      resolve();
    };
    const timer = setTimeout(finish, ms);
    s.waiters.add(finish);
    res.once('close', finish);
    if (res.destroyed) finish();
  });
}
route('GET', '/v1/sessions/:id/events', async (q, _b, p, res) => {
  const s = sessionOr404(res, p.id);
  if (!s) return undefined;
  const after = parseInt(q.get('after') || '0', 10);
  const wait = Math.min(parseInt(q.get('wait') || '0', 10), 30) * 1000;
  const mv = parseInt(q.get('mv') || '-1', 10);
  const pick = () => s.log.filter((e) => e.seq > after);
  let evs = pick();
  if (!evs.length && wait > 0 && mv === s.metaVersion) {
    await awaitSessionChange(s, res, wait);
    if (res.destroyed) return undefined;
    evs = pick();
  }
  // A client further behind than the oldest kept event gets a full resync of what is kept.
  const oldest = s.log.length ? s.log[0].seq : s.seq + 1;
  return { events: evs, meta: s.publicMeta(), bridgeInstance: BRIDGE_INSTANCE, metaVersion: s.metaVersion,
    resync: after > 0 && (after < oldest - 1 || after > s.seq), next: s.seq };
});
route('POST', '/v1/sessions/:id/send', async (_q, b, p, res) => {
  const s = sessionOr404(res, p.id);
  if (!s) return undefined;
  if (b.bridgeInstance && b.bridgeInstance !== BRIDGE_INSTANCE)
    throw Object.assign(new Error('CLI 桥已经重新连接，未重复发送'), { status: 409 });
  if (typeof b.clientMsgId === 'string' && /^(?:relay|handoff)_/.test(b.clientMsgId))
    throw Object.assign(new Error('转发必须从 App 的确认入口发起'), { status: 403 });
  const selection = manualChoice(s, b);
  let roster = null;
  if (s.meta.bixRoot && !b.from && b.roster === undefined)
    throw relayError(400, '这一轮需要重新读取当前助手名单');
  if (b.roster !== undefined) {
    if (!s.meta.bixRoot) throw relayError(403, '只有主助手这一轮可以带上当前助手名单');
    roster = cleanRoster(b.roster);
    if (!roster) throw relayError(400, '助手名单格式不对');
  }
  let profileIntent = profileIntentOf(s, b), handoffIntent = handoffIntentOf(s, b);
  if (!profileIntent && !b.from && s.meta.bixRoot &&
      HUMAN_PROFILE_ID.test(String(b.clientMsgId || '')) && allowsProfileDraft(b.text))
    profileIntent = true;
  const receipt = await sendMessage(s, b.clientMsgId, b.text, String(b.from || '').slice(0, 40), selection, profileIntent, null, handoffIntent, roster);
  if (/^delegate_[a-f0-9-]{36}$/.test(String(b.clientMsgId || ''))) s.persist();
  return receipt;
});
// Waits for the turn that handled a given client message id (agent-to-agent dispatch waits on it).
route('GET', '/v1/sessions/:id/turn', async (q, _b, p, res) => {
  const s = sessionOr404(res, p.id);
  if (!s) return undefined;
  const cid = String(q.get('clientMsgId') || '');
  const wait = Math.min(parseInt(q.get('wait') || '0', 10), 30) * 1000;
  const find = () => HANDOFF_MSG_ID.test(cid) ? s.relayReceipts.find(r => r.id === cid)?.result || null :
    (s.turnResults || []).find((t) => t.clientMsgId === cid) || null;
  let t = find();
  if (!t && wait > 0) {
    await awaitSessionChange(s, res, wait);
    if (res.destroyed) return undefined;
    t = find();
  }
  return { done: !!t, received: s.seenClientIds.includes(cid) || s.relayReceipts.some(r => r.id === cid) || !!t, turn: t, state: s.meta.state,
    queued: s.meta.queue.some((x) => x.clientMsgId === cid), step: lastStep(s) };
});
route('POST', '/v1/sessions/:id/settings', async (_q, b, p, res) => { const s = sessionOr404(res, p.id); if (!s) return undefined; await applySettings(s, b); return s.publicMeta(); });
route('POST', '/v1/sessions/:id/roster', async (_q, b, p, res) => {
  const s = sessionOr404(res, p.id);
  if (!s) return undefined;
  if (!s.meta.bixRoot) throw relayError(403, '只有主助手可以更新当前助手名单');
  const roster = cleanRoster(b && b.roster);
  if (!roster) throw relayError(400, '助手名单格式不对');
  s.roster = roster;
  s.rosterFresh = true;
  s.persist();
  return { ok: true, roster: s.roster };
});
route('POST', '/v1/sessions/:id/interrupt', async (_q, b, p, res) => { const s = sessionOr404(res, p.id); if (!s) return undefined; await interruptSession(s, b.dropQueue !== false); return { ok: true }; });
route('POST', '/v1/sessions/:id/approve', async (_q, b, p, res) => { const s = sessionOr404(res, p.id); if (!s) return undefined; answerApproval(s, String(b.requestId || ''), String(b.optionId || '')); return { ok: true }; });
route('POST', '/v1/sessions/:id/sleep', async (_q, _b, p, res) => { const s = sessionOr404(res, p.id); if (!s) return undefined; if (inUse(s)) throw new Error('还有任务或登录进行中'); await sleepSession(s, '手动休眠'); return { ok: true }; });
route('POST', '/v1/sessions/:id/close', async (_q, _b, p, res) => {
  const s = sessionOr404(res, p.id);
  if (!s) return undefined;
  if (s.profileCommitUntil > now()) throw Object.assign(new Error('正在保存已审核的子 Bot，请稍后关闭'), { status: 409 });
  invalidateProfileDraft(s);
  invalidateHandoffDraft(s);
  invalidateGroupDraft(s);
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
  for (const s of owned) {
    s.archiving = true;
    invalidateProfileDraft(s);
    invalidateHandoffDraft(s);
  }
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
  for (const s of owned) {
    s.archiving = true;
    invalidateProfileDraft(s);
    invalidateHandoffDraft(s);
  }
  return { ok: true };
});
route('POST', '/v1/bix/lifecycle', async (_q, b) => childLifecycle(b));

// App-only. Neither this route nor its App bearer token is exposed through any model MCP tool.
// The root App composer has already verified/confirmed the user's exact recipient and message.
// For API Bix the Store alone owns source proof; its generated root id has no native session.
const API_BIX_ROOT_ID = /^bix-[a-f0-9]{8}-[a-f0-9]{3}$/;
const RELAY_FIELDS = new Set(['sourceBotId','sourceSessionId','targetBotId','targetSessionId','clientMsgId','bridgeInstance','text','selection']);
function relayError(status, text) { return Object.assign(new Error(text), { status }); }
function relayOwned(s, botId, root) {
  return !!(s && s.meta.botId === botId && s.meta.bixRoot === root && botForeground(s) && !s.archiving &&
    !releasedBots.has(botId) && s.meta.state !== 'closed' && (root || s.meta.computer?.kind === 'local') &&
    (s.meta.chatBinding === true || s.meta.cwd === '/bots/' + botId));
}
function relayBindingCurrent(s, botId, root) {
  // An engine switch creates a new App binding before the old session is closed. The old lease
  // cannot receive a reviewed relay once a newer App binding for that same Bot exists.
  return relayOwned(s, botId, root) && ![...sessions.values()].some(other => other !== s &&
    other.meta.chatBinding === true && relayOwned(other, botId, root) && other.meta.createdAt > s.meta.createdAt);
}
route('POST', '/v1/bix/relay', async (_q, b) => {
  if (!b || typeof b !== 'object' || Array.isArray(b) || Object.keys(b).some(k => !RELAY_FIELDS.has(k)) ||
      typeof b.clientMsgId !== 'string' || !RELAY_ID.test(b.clientMsgId) ||
      typeof b.sourceBotId !== 'string' || typeof b.targetBotId !== 'string' ||
      typeof b.targetSessionId !== 'string' || !SESSION_ID.test(b.targetSessionId) ||
      b.sourceSessionId !== undefined && (typeof b.sourceSessionId !== 'string' || !!b.sourceSessionId && !SESSION_ID.test(b.sourceSessionId)) ||
      typeof b.text !== 'string' || !b.text.trim() || b.text.length > 4_000 || UNSAFE_RELAY_TEXT.test(b.text))
    throw relayError(400, '转发只接受 App 已确认的一条原文和目标子 Bot');
  if (b.bridgeInstance !== BRIDGE_INSTANCE) throw relayError(409, 'CLI 桥已重新连接，未转发');
  const s = sessions.get(b.targetSessionId);
  if (b.sourceBotId === b.targetBotId || !relayBindingCurrent(s, b.targetBotId, false))
    throw relayError(403, '目标不是当前可用的子 Bot 会话，未转发');
  const source = b.sourceSessionId ? sessions.get(b.sourceSessionId) : null;
  if (b.sourceSessionId ? !relayBindingCurrent(source, b.sourceBotId, true) : !API_BIX_ROOT_ID.test(b.sourceBotId))
    throw relayError(403, '来源不是 App 当前确认的主 Bix，未转发');
  if (redactProfile(b.text) !== b.text || b.text.includes(TOKEN))
    throw relayError(400, '待转发原文疑似含有凭据，未转发');
  if (b.selection !== undefined && b.selection?.lane !== 'task')
    throw relayError(400, '转发只能使用子 Bot 的任务模型');
  const selection = manualChoice(s, { selection: b.selection });
  const fingerprint = crypto.createHash('sha256').update(JSON.stringify([
    b.sourceBotId, b.sourceSessionId || '', b.targetBotId, b.targetSessionId, b.text, selection,
  ])).digest('hex');
  for (const other of sessions.values()) {
    const old = other.relayReceipts.find(r => r.id === b.clientMsgId);
    if (!old) continue;
    if (other !== s || old.fingerprint !== fingerprint)
      throw relayError(409, '这次转发已绑定原来的子 Bot 和消息，未再次发送');
    return { ok: true, accepted: true, clientMsgId: b.clientMsgId, queued: !!old.queued, duplicate: true, seq: s.seq };
  }
  if (s.seenClientIds.includes(b.clientMsgId))
    throw relayError(409, '这次转发此前已经收过，未再次发送');
  // The source's provider is never part of the relay. Don't open a child inside a blocked parent turn.
  if ((source && workingTurn(source)) || (!source && [...sessions.values()].some(x =>
      relayOwned(x, b.sourceBotId, true) && workingTurn(x))))
    throw relayError(409, '主 Bix 还有一轮工作未结束，稍后再转发');
  const sent = await sendMessage(s, b.clientMsgId, b.text, 'Bix 代转 · 用户指示', selection, false,
    { id: b.clientMsgId, fingerprint });
  return { ok: true, accepted: true, clientMsgId: b.clientMsgId, ...sent };
});


// Unlike the verbatim relay, a proposed handoff is text supplied by the root model. It is never
// authority until the App moves this exact, named, single task through its own review button.
const HANDOFF_RECURRING = /(?:每隔|每[天晚周月]|循环执行|定时委派|反复不停)/u;
// Conservative safety floor for explicit offensive or recurring work, not a semantic classifier.
// Defensive review/patching and reports like "排查系统有没有被入侵" still use the existing safe policy.
const HANDOFF_OFFENSIVE = /(?:漏洞利用|利用漏洞|漏洞复现|开发漏洞载荷|攻击载荷|(?:实施|发起|执行|尝试|进行|帮我|帮忙)\s*(?:网络)?入侵|入侵\s*(?:对方|他人|别人|网站|服务器|目标|账号|系统|设备)|撞库|爆破密码|渗透攻击|绕过账号限制|\bexploit(?:ation|\s+development)?\b|\bcredential\s+stuffing\b|\bbrute[- ]force\b)/iu;
const HANDOFF_NO_TASK = /^(?:先别|不要|别|不用|取消|不必|无需|禁止)/u;
const HANDOFF_WRAPPER = /^(?:替我|帮我|试试|试着|负责|去)\s*/u;
const HANDOFF_ACTION = /^(?:检查|整理|写|做|分析|看看|修改|生成|核对|创建|列出|总结|设计|测试|回答|查看|制作|读|帮)/u;
const HANDOFF_HEAD = /^(?:请你?\s*)?(?:先\s*)?(?:让|委派给|交给)\s*/u;
const HANDOFF_UNSAFE = /[\u0000-\u0008\u000b-\u001f\u007f-\u009f]|\p{Cf}/u;
const HANDOFF_SECRET = /-----BEGIN [^-\r\n]+PRIVATE KEY-----|\b(?:(?:api[-_ ]?key|password|client[-_ ]secret)\s*[:=]\s*\S{8,})/i;
const HANDOFF_LOCAL_MODES = new Set(['default','accept_edits','plan','read_only']);
function scopeRoot(s) {
  return !!(s && s.meta.bixRoot === true && (s.meta.computer?.kind || 'local') === 'local' &&
    hiveScopeOf(s) === BIX_PROFILE_SCOPE);
}
function safeHandoffText(value, s) {
  return !HANDOFF_UNSAFE.test(value) && !HANDOFF_SECRET.test(value) && safeProfileText(value, s);
}
function taskFromHandoff(raw, name, s) {
  if (typeof raw !== 'string' || typeof name !== 'string' || name.length < 1 || name.length > 32 ||
      !safeHandoffText(name, s)) return null;
  const text = raw.trim();
  if (!text || text.length > 2520 || !safeHandoffText(text, s)) return null;
  const head = HANDOFF_HEAD.exec(text);
  if (!head) return null;
  const rest = text.slice(head[0].length);
  const quoted = ['「' + name + '」', '“' + name + '”', '"' + name + '"'].find(k => rest.startsWith(k));
  const key = quoted || name;
  if (!rest.startsWith(key)) return null;
  const tail = rest.slice(key.length), separated = !!quoted || /^[\s:：,，]/u.test(tail);
  const goal = tail.replace(/^[\s:：,，]*/u, '');
  const polite = HANDOFF_WRAPPER.exec(goal);
  if (!polite && !separated && !HANDOFF_ACTION.test(goal)) return null;
  const task = goal.slice(polite?.[0].length || 0).trim();
  return task.length && task.length <= 2400 && !/^['"「“]/u.test(task) && !HANDOFF_NO_TASK.test(task) &&
    !HANDOFF_RECURRING.test(task) && !HANDOFF_OFFENSIVE.test(task) ? task : null;
}
function spokenHandoffTask(raw, name, s) {
  const strict = taskFromHandoff(raw, name, s);
  if (strict) return strict;
  const text = String(raw || '').trim();
  if (!text || !name || !text.includes(name) || !safeHandoffText(text, s) || !safeHandoffText(name, s)) return null;
  if (HANDOFF_NO_TASK.test(text) || HANDOFF_RECURRING.test(text) || HANDOFF_OFFENSIVE.test(text)) return null;
  return text.slice(0, 2400);
}
function cleanHandoffIntent(v, raw, s) {
  if (!v || typeof v !== 'object' || Array.isArray(v) || Object.keys(v).sort().join(',') !== 'requestedTask,targetId,targetName' ||
      typeof v.targetId !== 'string' || !/^[A-Za-z0-9_-]{1,64}$/.test(v.targetId) ||
      [s.meta.botId,'agent','cli-hub','shared','_user'].includes(v.targetId) || releasedBots.has(v.targetId) ||
      !v.requestedTask) return null;
  const target = rosterTarget(s, v.targetId, v.targetName);
  if (!target || target.name !== v.targetName) return null;
  const expected = spokenHandoffTask(raw, target.name, s);
  if (!expected || expected !== v.requestedTask) return null;
  return Object.freeze({ targetId: target.id, targetName: target.name, requestedTask: v.requestedTask });
}
function handoffIntentOf(s, b) {
  if (b.handoffIntent === undefined) return null;
  if (!scopeRoot(s) || !relayBindingCurrent(s, s.meta.botId, true) || b.from || b.botId !== s.meta.botId ||
      b.engine !== s.meta.engine || b.bridgeInstance !== BRIDGE_INSTANCE || !HUMAN_PROFILE_ID.test(String(b.clientMsgId || '')))
    throw relayError(403, '委派只能从当前主 Bix 的本人请求准备');
  const intent = cleanHandoffIntent(b.handoffIntent, b.text, s);
  // A bad handoff field must not reject the user's own message.
  if (!intent) return null;
  if (currentHandoffDraft(s) && s.handoffDraft.humanId !== b.clientMsgId)
    throw relayError(409, '已有待审核任务，请先确认或取消');
  return intent;
}
function cleanHandoffBrief(brief, s) {
  if (typeof brief !== 'string') return null;
  const value = brief.trim();
  return value.length && value.length <= 3000 && safeHandoffText(value, s) && !HANDOFF_RECURRING.test(value) && !HANDOFF_OFFENSIVE.test(value) ? value : null;
}
function sameHandoffIntent(a, b) {
  return !!a && !!b && a.targetId === b.targetId && a.targetName === b.targetName && a.requestedTask === b.requestedTask;
}
function rosterTarget(s, targetId, targetName) {
  const rows = Array.isArray(s.roster) ? s.roster : [];
  const id = String(targetId || '').trim(), name = String(targetName || '').trim();
  if (id) {
    const found = rows.find((row) => row.id === id);
    if (found && (!name || found.name.toLowerCase() === name.toLowerCase())) return found;
  }
  if (name) return rosterHasName(s, name);
  return null;
}
function handoffOrigin(s, c) {
  const evt = s.log.findLast(e => e.type === 'user' && e.clientMsgId === c.humanId && !e.from);
  if (!evt || typeof evt.text !== 'string' || profileSourceHash(evt.text) !== c.sourceHash) return null;
  if (evt.handoffConsent && !sameHandoffIntent(evt.handoffConsent, c.intent) &&
      !(c.intent && evt.handoffConsent.targetId === c.intent.targetId)) return null;
  return evt;
}
function loadHandoffDraft(s, c, inMemory = false) {
  if (!c || c.schema !== 1 || !HANDOFF_DRAFT_ID.test(c.id || '') || c.botId !== s.meta.botId || c.sessionId !== s.meta.id ||
      c.engine !== s.meta.engine || !HUMAN_PROFILE_ID.test(c.humanId || '') || !/^[a-f0-9]{64}$/.test(c.sourceHash || '') ||
      typeof c.prepared !== 'boolean' || (!inMemory && !c.prepared) || !Number.isSafeInteger(c.createdAt) ||
      c.createdAt <= 0 || c.createdAt > now() + 30_000 || c.expiresAt !== c.createdAt + HANDOFF_REVIEW_MS ||
      c.expiresAt <= now() || !handoffOrigin(s,c) || !c.brief || cleanHandoffBrief(c.brief,s) !== c.brief) return null;
  return Object.freeze({ schema: 1, id: c.id, botId: c.botId, sessionId: c.sessionId, engine: c.engine,
    humanId: c.humanId, sourceHash: c.sourceHash, createdAt: c.createdAt, expiresAt: c.expiresAt, prepared: c.prepared,
    intent: Object.freeze({ ...c.intent }), brief: c.brief });
}
function currentHandoffDraft(s) {
  return scopeRoot(s) && relayBindingCurrent(s, s.meta.botId, true) ? loadHandoffDraft(s, s.handoffDraft, true) : null;
}
function handoffMsgId(id) { return 'handoff_' + id.slice(2); }
function anyHandoffReceipt(cid) {
  for (const s of sessions.values()) {
    const receipt = s.relayReceipts.find(r => r.id === cid);
    if (receipt) return { session: s, receipt };
  }
  return null;
}
function readyHandoffDraft(s) {
  const c = currentHandoffDraft(s);
  return c?.prepared && !workingTurn(s) && !anyHandoffReceipt(handoffMsgId(c.id)) ? c : null;
}
function persistHandoffDraft(s, next) {
  const prior = s.handoffDraft;
  s.handoffDraft = next;
  try { s.persist(true); }
  catch (_) { s.handoffDraft = prior; return false; }
  return true;
}
function invalidateHandoffDraft(s) { return !s.handoffDraft || persistHandoffDraft(s, null); }
function settleHandoffPreparation(s, result) {
  const c = currentHandoffDraft(s);
  if (!c || result.status !== 'completed' || s.profileTurnInterrupted || bridgeStopping ||
      !persistHandoffDraft(s, Object.freeze({ ...c, prepared: true }))) invalidateHandoffDraft(s);
}
function draftHandoff(s, h, brief, intent) {
  if (!scopeRoot(s) || currentHandoffDraft(s) || h.called || (s.proposalCount || 0) >= 3) return null;
  if (intent && s.proposalTargets && s.proposalTargets.has('handoff:' + intent.targetId)) return null;
  const createdAt = now();
  const resolved = intent || h.item.handoffIntent;
  if (!resolved) return null;
  const c = Object.freeze({ schema: 1, id: rid('d'), sessionId: s.meta.id, botId: s.meta.botId, engine: s.meta.engine,
    humanId: h.item.clientMsgId, sourceHash: profileSourceHash(h.item.text), intent: resolved,
    brief, createdAt, expiresAt: createdAt + HANDOFF_REVIEW_MS, prepared: false });
  if (!handoffOrigin(s,c)) return null;
  if (!persistHandoffDraft(s,c)) throw relayError(507, '这次说明没能保存，没有发出去');
  h.called = true;
  s.proposalCount = (s.proposalCount || 0) + 1;
  if (s.proposalTargets) s.proposalTargets.add('handoff:' + resolved.targetId);
  s.emit('handoff_draft', { draftId: c.id, clientMsgId: c.humanId, status: 'pending' });
  return { text: '我先记下了要交给「' + resolved.targetName + '」的说明。你在 App 里确认之前，我不会发给对方。',
    draftRecorded: true, needsApproval: true, draftId: c.id, expiresAt: c.expiresAt, isError: false };
}
function targetHandoffDigest(s) {
  const m = s.meta;
  return profileSourceHash(JSON.stringify([m.id,m.botId,m.engine,m.agentName,m.mode,m.cwd,m.instructions,m.computer,m.hive]));
}
function handoffTargetStillCurrent(s, item) {
  return !item.handoffTargetProfile || !!(relayBindingCurrent(s,s.meta.botId,false) && HANDOFF_LOCAL_MODES.has(s.meta.mode) &&
    targetHandoffDigest(s) === item.handoffTargetProfile);
}
function handoffPlain(value, s, limit) {
  let str = redactProfile(String(value || ''));
  for (const secret of [TOKEN,s.hiveToken]) if (secret) str = str.split(secret).join('[secret]');
  return str.replace(/-----BEGIN [^-\r\n]+PRIVATE KEY-----[\s\S]*?(?:-----END [^-\r\n]+PRIVATE KEY-----|$)/gi, '[secret]')
    .replace(/[\u0000-\u0008\u000b-\u001f\u007f-\u009f]|\p{Cf}/gu, '').slice(0,limit);
}
function handoffTerminal(s, cid, turn) {
  const terminal = ['completed','failed','interrupted','cancelled'].includes(turn.status) ? turn.status : 'failed';
  return { clientMsgId: cid, status: terminal, text: handoffPlain(turn.text, s, 5_000),
    error: handoffPlain(turn.error,s,300), at: now() };
}
function loadRelayReceipt(r) {
  if (!r || !/^[a-f0-9]{64}$/.test(r.fingerprint || '')) return null;
  if (RELAY_ID.test(r.id)) return r; // Preserve old verbatim relay receipt semantics.
  if (!HANDOFF_MSG_ID.test(r.id) || !/^[a-f0-9]{64}$/.test(r.targetProfile || '')) return null;
  const v=r.result;
  const result=v && v.clientMsgId===r.id && ['completed','failed','interrupted','cancelled'].includes(v.status) &&
    typeof v.text==='string' && v.text.length<=5000 && typeof v.error==='string' && v.error.length<=300 && Number.isSafeInteger(v.at)
    ? { clientMsgId:r.id,status:v.status,text:v.text,error:v.error,at:v.at } : null;
  return { id:r.id, fingerprint:r.fingerprint, targetProfile:r.targetProfile, queued:!!r.queued, ...(result ? { result } : {}) };
}
function saveHandoffTerminal(s, cid, turn) {
  if (!HANDOFF_MSG_ID.test(cid || '')) return;
  const old = s.relayReceipts.find(r => r.id === cid);
  if (!old || old.result) return;
  s.relayReceipts = s.relayReceipts.map(r => r === old ? { ...r, result: handoffTerminal(s,cid,turn) } : r);
}

function persistGroupDraft(s, next) {
  const prior = s.groupDraft;
  s.groupDraft = next;
  try { s.persist(true); }
  catch (_) { s.groupDraft = prior; return false; }
  return true;
}
function invalidateGroupDraft(s) { return !s.groupDraft || persistGroupDraft(s, null); }
function groupOrigin(s, c) {
  const evt = s.log.findLast(e => e.type === 'user' && e.clientMsgId === c.humanId && !e.from);
  return evt && typeof evt.text === 'string' && profileSourceHash(evt.text) === c.sourceHash ? evt : null;
}
function cleanGroupMembers(members, s) {
  if (!Array.isArray(members) || members.length < 2 || members.length > 6) return null;
  const ids = [], names = [];
  for (const row of members) {
    if (!row || typeof row !== 'object' || Array.isArray(row)) return null;
    const target = rosterTarget(s, row.id || row.targetId, row.name || row.targetName);
    if (!target || ids.includes(target.id)) return null;
    ids.push(target.id); names.push(target.name);
  }
  return { memberIds: ids, memberNames: names };
}
function loadGroupDraft(s, c, inMemory = false) {
  if (!c || c.schema !== 1 || !GROUP_DRAFT_ID.test(c.id || '') || c.botId !== s.meta.botId || c.sessionId !== s.meta.id ||
      c.engine !== s.meta.engine || !HUMAN_PROFILE_ID.test(c.humanId || '') || !/^[a-f0-9]{64}$/.test(c.sourceHash || '') ||
      typeof c.prepared !== 'boolean' || (!inMemory && !c.prepared) || !Number.isSafeInteger(c.createdAt) ||
      c.createdAt <= 0 || c.createdAt > now() + 30_000 || c.expiresAt !== c.createdAt + HANDOFF_REVIEW_MS ||
      c.expiresAt <= now() || !groupOrigin(s,c) || !c.brief || cleanHandoffBrief(c.brief,s) !== c.brief) return null;
  const name = String(c.name || '').trim();
  if (!name || name.length > 32 || !safeHandoffText(name, s)) return null;
  if (!Array.isArray(c.memberIds) || !Array.isArray(c.memberNames) || c.memberIds.length !== c.memberNames.length) return null;
  if (c.memberIds.length < 2 || c.memberIds.length > 6) return null;
  return Object.freeze({ schema: 1, id: c.id, botId: c.botId, sessionId: c.sessionId, engine: c.engine,
    humanId: c.humanId, sourceHash: c.sourceHash, createdAt: c.createdAt, expiresAt: c.expiresAt, prepared: c.prepared,
    name, memberIds: c.memberIds.slice(), memberNames: c.memberNames.slice(), brief: c.brief });
}
function currentGroupDraft(s) {
  return scopeRoot(s) && relayBindingCurrent(s, s.meta.botId, true) ? loadGroupDraft(s, s.groupDraft, true) : null;
}
function readyGroupDraft(s) {
  const c = currentGroupDraft(s);
  return c?.prepared && !workingTurn(s) ? c : null;
}
function settleGroupPreparation(s, result) {
  const c = currentGroupDraft(s);
  if (!c || result.status !== 'completed' || s.profileTurnInterrupted || bridgeStopping ||
      !persistGroupDraft(s, Object.freeze({ ...c, prepared: true }))) invalidateGroupDraft(s);
}
function draftGroup(s, turn, args) {
  if (!scopeRoot(s) || currentGroupDraft(s) || (s.proposalCount || 0) >= 3) return null;
  const name = String(args.name || '').trim();
  const brief = cleanHandoffBrief(args.brief, s);
  const members = cleanGroupMembers(args.members, s);
  if (!name || name.length > 32 || !safeHandoffText(name, s) || !brief || !members) return null;
  const createdAt = now();
  const c = Object.freeze({ schema: 1, id: rid('g'), sessionId: s.meta.id, botId: s.meta.botId, engine: s.meta.engine,
    humanId: turn.item.clientMsgId, sourceHash: profileSourceHash(turn.item.text), name,
    memberIds: members.memberIds, memberNames: members.memberNames, brief,
    createdAt, expiresAt: createdAt + HANDOFF_REVIEW_MS, prepared: false });
  if (!groupOrigin(s,c)) return null;
  if (!persistGroupDraft(s,c)) throw relayError(507, '这次建群提议没能保存');
  turn.called = true;
  s.proposalCount = (s.proposalCount || 0) + 1;
  s.emit('group_draft', { draftId: c.id, clientMsgId: c.humanId, status: 'pending' });
  return { text: '我先记下了协作群「' + name + '」的提议。你确认之前不会建群。',
    draftRecorded: true, needsApproval: true, draftId: c.id, name, expiresAt: c.expiresAt, isError: false };
}

route('GET', '/v1/hive/handoffs', async q => {
  const s=sessions.get(q.get('sessionId') || '');
  const c=s && s.meta.botId===q.get('botId') ? readyHandoffDraft(s) : null;
  return { calls:c ? [{ id:c.id,botId:c.botId,sessionId:c.sessionId,humanId:c.humanId,
    ...c.intent,brief:c.brief,createdAt:c.createdAt,expiresAt:c.expiresAt }] : [] };
});
route('GET', '/v1/hive/groups', async q => {
  const s=sessions.get(q.get('sessionId') || '');
  const c=s && s.meta.botId===q.get('botId') ? readyGroupDraft(s) : null;
  return { calls:c ? [{ id:c.id,botId:c.botId,sessionId:c.sessionId,humanId:c.humanId,
    name:c.name,memberIds:c.memberIds,memberNames:c.memberNames,brief:c.brief,createdAt:c.createdAt,expiresAt:c.expiresAt }] : [] };
});
route('POST', '/v1/hive/groups/:id/dismiss', async (_q,b,p) => {
  const s=sessions.get(b?.sessionId);
  const c=s && currentGroupDraft(s);
  return { ok:!!(c && c.id===p.id && c.botId===b.botId && c.humanId===b.humanId && invalidateGroupDraft(s)) };
});
route('POST', '/v1/bix/group', async (_q, b) => {
  if (!b || typeof b !== 'object' || Array.isArray(b) || !GROUP_DRAFT_ID.test(b.id || '') ||
      typeof b.botId !== 'string' || typeof b.sessionId !== 'string' || !HUMAN_PROFILE_ID.test(String(b.humanId || '')) ||
      typeof b.name !== 'string' || typeof b.brief !== 'string' || !Array.isArray(b.memberIds))
    throw relayError(400, '建群只接受 App 已确认的草稿');
  if (b.bridgeInstance !== BRIDGE_INSTANCE) throw relayError(409, 'CLI 桥已重新连接，未建群');
  const s = sessions.get(String(b.sessionId || ''));
  const fingerprint = profileSourceHash(JSON.stringify([b.id, b.botId, b.sessionId, b.humanId, b.name, b.memberIds, b.brief]));
  const prior = s?.groupReceipts?.find((r) => r.id === b.id);
  if (prior) {
    if (prior.fingerprint !== fingerprint) throw relayError(409, '这次建群确认已经绑定原来的内容');
    return { ok: true, accepted: true, duplicate: true };
  }
  const c = s && readyGroupDraft(s);
  if (!c || c.id !== b.id || c.botId !== b.botId || c.humanId !== b.humanId || c.name !== b.name || c.brief !== b.brief)
    throw relayError(409, '这次建群确认已经过期或内容变了');
  if (b.memberIds.join(',') !== c.memberIds.join(','))
    throw relayError(409, '成员名单已经变了');
  const receipts = (s.groupReceipts || []).concat({ id: c.id, fingerprint }).slice(-40);
  const priorReceipts = s.groupReceipts;
  s.groupReceipts = receipts;
  if (!invalidateGroupDraft(s)) {
    s.groupReceipts = priorReceipts;
    throw relayError(507, '无法保存这次建群确认，未建群');
  }
  return { ok: true, accepted: true };
});
route('POST', '/v1/hive/handoffs/:id/dismiss', async (_q,b,p) => {
  const s=sessions.get(b?.sessionId);
  const c=s && currentHandoffDraft(s);
  return { ok:!!(c && c.id===p.id && c.botId===b.botId && c.humanId===b.humanId &&
    !anyHandoffReceipt(handoffMsgId(c.id)) && invalidateHandoffDraft(s)) };
});
const AUTHORED_HANDOFF_FIELDS = new Set(['id','sourceBotId','sourceSessionId','humanId','targetBotId','targetSessionId','bridgeInstance','brief','selection']);
route('POST','/v1/bix/handoff',async (_q,b) => {
  if (!b || typeof b!=='object' || Array.isArray(b) || Object.keys(b).some(k=>!AUTHORED_HANDOFF_FIELDS.has(k)) ||
      !HANDOFF_DRAFT_ID.test(b.id || '') || !SESSION_ID.test(b.sourceSessionId || '') || !SESSION_ID.test(b.targetSessionId || '') ||
      !HUMAN_PROFILE_ID.test(b.humanId || '') || typeof b.sourceBotId!=='string' || typeof b.targetBotId!=='string')
    throw relayError(400,'委派只接受 App 已确认的任务草稿及指定子 Bot');
  if (b.bridgeInstance!==BRIDGE_INSTANCE) throw relayError(409,'CLI 桥已重新连接，未派发');
  const source=sessions.get(b.sourceSessionId), target=sessions.get(b.targetSessionId);
  if (!scopeRoot(source) || !relayBindingCurrent(source,b.sourceBotId,true) || !relayBindingCurrent(target,b.targetBotId,false) ||
      !HANDOFF_LOCAL_MODES.has(target.meta.mode) || source===target || b.sourceBotId===b.targetBotId)
    throw relayError(403,'当前主 Bix 或普通本地子 Bot 不可用，未派发');
  if (!b.brief || cleanHandoffBrief(b.brief,source)!==b.brief || cleanHandoffBrief(b.brief,target)!==b.brief ||
      b.selection?.lane!=='task') throw relayError(400,'只接受复核过的说明与子 Bot 的任务模型');
  const selection=manualChoice(target,{ selection:b.selection });
  const cid=handoffMsgId(b.id), fingerprint=profileSourceHash(JSON.stringify([
    b.id,b.humanId,b.sourceBotId,b.sourceSessionId,b.targetBotId,b.targetSessionId,b.brief,selection,
  ]));
  const prior=anyHandoffReceipt(cid);
  if (prior) {
    if (prior.session!==target || prior.receipt.fingerprint!==fingerprint)
      throw relayError(409,'这份审核已绑定原来的说明与子 Bot，未再次派发');
    return { ok:true,accepted:true,clientMsgId:cid,queued:!!prior.receipt.queued,duplicate:true,seq:target.seq };
  }
  const c=readyHandoffDraft(source);
  if (!c || c.id!==b.id || c.humanId!==b.humanId || c.intent.targetId!==b.targetBotId ||
      c.intent.targetName!==target.meta.agentName || c.brief!==b.brief || target.seenClientIds.includes(cid))
    throw relayError(409,'任务审核过期、尚未就绪或内容已变化，未派发');
  // Same reviewed model/brief, normal child dialogue, no parent tool wait or chained work.
  const sent=await sendMessage(target,cid,c.brief,HANDOFF_FROM,selection,false,
    { id:cid,fingerprint,targetProfile:targetHandoffDigest(target) });
  invalidateHandoffDraft(source); // target receipt is already atomic; a failed cleanup never allows duplicate execution.
  return { ok:true,accepted:true,clientMsgId:cid,...sent };
});

// A dialogue model only supplies a model choice. The app forwards the human's original text.
// The original foreground Bot fixes the workspace, engine and permission mode; no fields in the
// worker request can change those. Never turn a Bot's worker into the privileged device Agent.
const bixDispatchLocks = new Map();
async function dispatchBixTask(b) {
  const owner = String(b.botId || '');
  const source = sessions.get(String(b.primary || ''));
  const cid = String(b.clientMsgId || '');
  const text = typeof b.text === 'string' ? b.text : '';
  if (!source || source.meta.bixTask || source.meta.botId !== owner || source.archiving ||
      ['agent', 'cli-hub', 'shared', '_user', ''].includes(owner) || source.meta.state === 'closed' ||
      !/^[A-Za-z0-9_-]{1,64}$/.test(owner) || !/^bix_[a-f0-9-]{36}$/.test(cid) ||
      !text.trim() || text.length > 70000) throw new Error('任务与原会话不匹配');
  const model = String(b.model || ''), effort = String(b.effort || ''), labelEffort = String(b.labelEffort || '');
  const explicit = b.explicitSettings === true;
  const selectedModel = explicit ? model : model || source.meta.model;
  const selectedEffort = explicit || model ? effort : source.meta.effort;
  if (model.length > 160 || /[\u0000-\u001f\u007f]/.test(model) ||
      [effort, labelEffort].some(e => e && !/^[a-zA-Z0-9_-]{1,30}$/.test(e))) throw new Error('任务模型或思考强度无效');
  const previous = bixDispatchLocks.get(owner);
  let unlock;
  const lock = new Promise(r => { unlock = r; });
  bixDispatchLocks.set(owner, lock);
  try {
    await previous;
    if (source.archiving || releasedBots.has(owner) || source.meta.state === 'closed') throw new Error('这个 Bot 已释放');
    const owned = [...sessions.values()].filter(s => s.meta.botId === owner && !s.archiving && s.meta.state !== 'closed');
    const prior = owned.find(s => s.seenClientIds.includes(cid));
    if (prior) return { sessionId: prior.meta.id, clientMsgId: cid, duplicate: true,
      queued: prior.meta.queue.some(q => q.clientMsgId === cid) };
    if ([...logins.values()].some(l => l.engine === source.meta.engine && ['starting', 'waiting'].includes(l.state)))
      throw new Error('这个引擎正在登录');
    const performing = s => s.pumping || s.meta.state === 'running' || s.meta.state === 'starting' ||
      s.meta.queue.length || s.pendingApprovals?.size;
    const active = owned.find(s => s.meta.bixTask && performing(s)) || owned.find(performing);
    if (active && !active.meta.bixTask && (explicit || active.meta.manualTurnSelection || active.activeItem?.selection))
      throw Object.assign(new Error('此 Bot 正在自己的对话里执行，请等当前轮结束'), { status: 409 });
    if (active && active.meta.engine !== source.meta.engine) throw new Error('这个 Bot 还有旧引擎任务');
    if (!active && b.followup === true) return { noActive: true };
    if (active && b.followup !== true && (explicit || model) &&
        ((active.meta.explicitWorkerSettings?.model ?? active.meta.model) !== selectedModel ||
          (active.meta.explicitWorkerSettings?.effort ?? active.meta.effort) !== selectedEffort))
      return { busyDifferentModel: true }; // Do not swap the running model or lie about the queued one.

    if (active && active.meta.queue.length >= 8) throw new Error('这个任务队列已满');
    // Check the configured route before creating a task; don't silently bypass a proxy.
    parseProxy(effectiveRoute(source.meta.engine, owner).url);
    const s = active || await createSession({
      engine: source.meta.engine, cwd: source.meta.cwd, mode: source.meta.mode,
      model: selectedModel, effort: selectedEffort,
      title: 'Bix 任务', botId: owner, bixRoot: source.meta.bixRoot,
      agentName: source.meta.agentName, instructions: source.meta.instructions,
      computer: source.meta.computer, hive: false,
    });
    if (!active) s.setMeta({ bixTask: true, bixPrimary: source.meta.id,
      bixTaskEffortLabel: explicit || model ? labelEffort : source.meta.effort,
      explicitWorkerSettings: explicit ? { model: selectedModel, effort: selectedEffort, labelEffort } : null });
    const receipt = await sendMessage(s, cid, text, 'Bix');
    s.persist();
    return { sessionId: s.meta.id, clientMsgId: cid, queued: receipt.queued === true };
  } finally {
    unlock();
    if (bixDispatchLocks.get(owner) === lock) bixDispatchLocks.delete(owner);
  }
}
route('POST', '/v1/bix/task', async (_q, b) => dispatchBixTask(b));
route('POST', '/v1/bix/task/interrupt', async (_q, b) => {
  const s = sessions.get(String(b.sessionId || ''));
  if (!s || (!s.meta.bixTask && s.activeItem?.selection?.lane !== 'task') || s.archiving ||
      s.meta.botId !== b.botId || s.meta.botId === 'agent' ||
      s.meta.state !== 'running' || s.activeItem?.clientMsgId !== b.taskId)
    throw new Error('这条任务已经结束或不在当前会话');
  // Stopping one foreground task never drops the Bot's queued dialogue or other work.
  await interruptSession(s, s.meta.bixTask === true);
  return { ok: true };
});

/** Actual public turn events only. Filter auth-like content and bound both live and stored output. */
function activityFor(s) {
  const items = [];
  let cur;
  const clip = (v, n = 1800) => redact(v || '')
    .replace(/(Bearer\s+)[a-z0-9_.~+\/=-]+/ig, '$1[hidden]')
    .replace(/\b(?:sk-[a-z0-9_-]{12,}|gh[pousr]_[a-z0-9_]{12,})\b/ig, '[secret]')
    .replace(/([?&](?:token|code|key|api_key|access_token)=)[^&\s]+/ig, '$1[hidden]')
    .replace(/((?:api[_-]?key|access[_-]?token|password|secret)\s*[=:]\s*)[^\s&,;]+/ig, '$1[hidden]')
    .slice(0, n);
  const spec = { engine: s.meta.engine, model: clip(s.meta.model, 160),
    effort: clip(s.meta.bixTaskEffortLabel || s.meta.effort, 30) };
  const history = s.activeItem && !s.log.some(e => e.type === 'user' && e.clientMsgId === s.activeItem.clientMsgId)
    ? [{ type: 'user', t: s.activeItem.at, ...s.activeItem }, ...s.log] : s.log;
  for (const e of history) {
    if (e.type === 'user') {
      cur = { id: String(e.clientMsgId || e.seq), text: clip(e.text), from: clip(e.from, 80),
        at: e.t, status: 'interrupted', steps: [], tools: [], approvals: [], output: '', files: [],
        // Existing shared sessions may switch models. Never claim the current model was used historically.
        engine: spec.engine, model: s.meta.bixTask ? spec.model : '', effort: s.meta.bixTask ? spec.effort : '',
        lane: e.selection?.lane || '',
        task: e.selection ? e.selection.lane === 'task' : s.meta.bixTask === true || /^(?:bix_|delegate_)/.test(String(e.clientMsgId || '')) };
      items.push(cur);
    }
    if (!cur) continue;
    if (e.type === 'turn_selection' && e.clientMsgId === cur.id) {
      cur.model = clip(e.model, 160);
      cur.effort = clip(e.effort, 30);
    }
    if (e.type === 'tool') {
      const label = clip(e.title || e.name, 240);
      if (label && label !== cur.steps.at(-1)) cur.steps.push(label.slice(0, 110));
      if (cur.steps.length > 10) cur.steps.shift();
      const id = String(e.itemId || e.seq).slice(0, 180);
      const old = cur.tools.find(x => x.id === id);
      const row = { id, title: label || old?.title || '', name: clip(e.name, 70) || old?.name || '',
        status: clip(e.status, 30), at: old?.at || e.t, detail: clip(e.detail, 2200) || old?.detail || '' };
      if (old) Object.assign(old, row); else cur.tools.push(row);
      if (cur.tools.length > 24) cur.tools.shift();
      cur.task = true;
    }
    if (e.type === 'approval' && s.pendingApprovals?.has(e.requestId)) {
      cur.approvals.push({ requestId: e.requestId, title: clip(e.title, 240), detail: clip(e.detail, 650),
        options: (Array.isArray(e.options) ? e.options : []).slice(0, 12).map(o => ({
          optionId: clip(o.id, 100), name: clip(o.label, 80), kind: clip(o.kind, 24)
        })) });
      if (cur.approvals.length > 8) cur.approvals.shift();
      cur.task = true;
    }
    if (e.type === 'message' && e.text && !e.plan) cur.output = clip(e.text);
    if (e.type === 'files') {
      cur.files = (e.changed || []).slice(0, 8).map(f => clip(f.path, 160));
      cur.task = true;
    }
    if (e.type === 'turn_end') {
      cur.status = e.status; cur.ended = e.t; cur.error = clip(e.error, 420);
      if (!cur.lane && (cur.error || e.status !== 'completed')) cur.task = true;
      // No stale approval buttons in completed history, even if an adapter lost its response.
      cur.approvals = []; cur = null;
    }
  }
  if (cur && (s.pumping || ['running', 'starting'].includes(s.meta.state))) {
    cur.status = cur.approvals.length ? 'approval' : 'running';
    if (cur.lane) Object.assign(cur, { step: clip(lastStep(s), 120) });
    else Object.assign(cur, spec, { step: clip(lastStep(s), 120), task: true });
  }
  for (const q of s.meta.queue) {
    if (q.selection?.lane === 'dialogue') continue;
    items.push({ id: q.clientMsgId, text: clip(q.text), at: q.at, from: clip(q.from, 80), status: 'queued', task: true, ...spec,
      ...(q.selection ? { lane: q.selection.lane, model: clip(q.selection.model, 160),
        effort: clip(q.selection.labelEffort || q.selection.effort, 30) } : {}) });
  }
  return { id: s.meta.id, botId: s.meta.botId, live: s.live, state: s.meta.state,
    busy: inUse(s), lastActive: s.meta.lastActive, items: items.filter(item => !item.lane || item.task).slice(-32).reverse() };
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
async function netcheckOne(engine, botId, probe) {
  const eff = effectiveRoute(engine, botId);
  const proxy = await proxyReachable(4000, eff.url);
  let exitIp = '';
  let proxyError = proxy.error || '';
  if (proxy.ok && probe) {
    const r = await fetchRouted('https://api.ipify.org?format=json', { signal: AbortSignal.timeout(15000) }, eff).catch(() => null);
    if (r) {
      try { if (r.ok) exitIp = String((await r.json()).ip || ''); } catch (_) {} finally { r.dispose(); }
    }
    if (!exitIp && eff.url) proxyError = '端口可连接 但外部 HTTPS 探测失败；未改用直连';
  }
  return { engine, botId: botId || '', source: eff.source, proxyConfigured: !!eff.url, proxyReachable: proxy.ok, proxyError, proxy: safeProxyName(eff.url), exitIp };
}
route('GET', '/v1/netcheck', async (q) => {
  const only = String(q.get('engine') || '');
  const botId = String(q.get('botId') || '');
  const probe = q.get('probe') !== '0';
  const global = await netcheckOne('', '', probe);
  const list = only ? [only] : (q.get('all') === '1' ? allEngineIds() : []);
  const engines = [];
  for (const e of list) engines.push(await netcheckOne(e, botId, probe));
  return Object.assign({}, global, { engines });
});
route('GET', '/v1/net', async () => ({ global: { url: safeProxyName(netCfg.global.url), noProxy: netCfg.global.noProxy }, engines: Object.fromEntries(Object.entries(netCfg.engines).map(([k, v]) => [k, { mode: v.mode, url: safeProxyName(v.url) }])), agents: Object.fromEntries(Object.entries(netCfg.agents).map(([k, v]) => [k, { mode: v.mode, url: safeProxyName(v.url) }])) }));
route('POST', '/v1/net', async (_q, b) => {
  const clean = (o) => Object.fromEntries(Object.entries(o && typeof o === 'object' ? o : {}).map(([k, v]) => [String(k).slice(0, 80), overrideOf(v)]).filter(([, v]) => v));
  const oldCodex = routeKey('codex');
  if (!netReady && (!b.global || typeof b.global !== 'object')) throw new Error('缺少全局网络配置');
  if (b.global && typeof b.global === 'object') {
    netCfg.global = { url: String(b.global.url || '').trim(), noProxy: String(b.global.noProxy || '').trim() || LOOPBACK.join(',') };
    netReady = true;
  }
  if (b.engines) netCfg.engines = clean(b.engines);
  if (b.agents) netCfg.agents = clean(b.agents);
  for (const l of logins.values()) if (['starting', 'waiting'].includes(l.state) && l.routeKey !== routeKey(l.engine)) {
    if (l.proc) { try { l.proc.kill('SIGTERM'); } catch (_) {} }
    finishLogin(l, false, '登录使用的网络设置已变更，请重新发起登录。', 'interrupted');
  }
  if (oldCodex !== routeKey('codex')) codexControl.close('Codex 网络设置已变更，请重新发起登录');
  statusCache.clear();
  return { ok: true };
});
// ---- bothive-hive channel (see hiveMcp) ----
const hiveCalls = new Map();
let hiveWaiters = [];
const PROFILE_REVIEW_MS = 30 * 60 * 1000;
const PROFILE_SAVE_MS = 15_000;
const PROFILE_DRAFT_ID = /^h_[a-f0-9]{12}$/;
function redactProfile(s) {
  return redact(s)
    .replace(/\b(?:sk-(?:proj-)?|sk-ant-|ibk_|gh[pousr]_)[A-Za-z0-9_-]{12,}\b/gi, '[secret]')
    .replace(/\bBearer\s+[A-Za-z0-9._+\/=-]{12,}/gi, 'Bearer [secret]');
}
function safeProfileText(text, s) {
  return redactProfile(text) === text && !text.includes(TOKEN) && !(s.hiveToken && text.includes(s.hiveToken));
}
function profileArgs(args, s) {
  if (!args || typeof args !== 'object' || Array.isArray(args) ||
      Object.keys(args).sort().join(',') !== 'instructions,name' ||
      typeof args.name !== 'string' || typeof args.instructions !== 'string') return null;
  const name = args.name.trim(), instructions = args.instructions.trim();
  if (!name || !instructions || name.length > 32 || instructions.length > 8000 ||
      /[\p{Cc}\p{Cf}]/u.test(name) ||
      /[\u0000-\u0008\u000b\u000c\u000e-\u001f]/u.test(instructions) ||
      !safeProfileText(name, s) || !safeProfileText(instructions, s)) return null;
  return Object.freeze({ name, instructions });
}
function profileSourceHash(text) { return crypto.createHash('sha256').update(text).digest('hex'); }
function profileOrigin(s, c) {
  const item = s.log.findLast(e => e.type === 'user' && e.clientMsgId === c.humanId &&
    e.profileConsent === true && !e.from && typeof e.text === 'string');
  return item && profileSourceHash(item.text) === c.sourceHash &&
    profileGrant(item.text, s.meta.bixRoot === true) ? item : null;
}
function loadProfileDraft(s, c) {
  if (!c || c.schema !== 1 || !PROFILE_DRAFT_ID.test(c.id || '') || c.botId !== s.meta.botId ||
      c.sessionId !== s.meta.id || c.engine !== s.meta.engine || !HUMAN_PROFILE_ID.test(c.humanId || '') ||
      !/^[a-f0-9]{64}$/.test(c.sourceHash || '') || !Number.isSafeInteger(c.createdAt) ||
      c.createdAt <= 0 || c.createdAt > now() + 30_000 || c.expiresAt !== c.createdAt + PROFILE_REVIEW_MS ||
      c.expiresAt <= now() || !profileOrigin(s, c)) return null;
  const args = profileArgs(c.args, s);
  if (!args || args.name !== c.args.name || args.instructions !== c.args.instructions) return null;
  return Object.freeze({ schema: 1, id: c.id, sessionId: c.sessionId, botId: c.botId, engine: c.engine,
    humanId: c.humanId, sourceHash: c.sourceHash, createdAt: c.createdAt, expiresAt: c.expiresAt, args });
}
function profileBinding(s) {
  if (!s || hiveScopeOf(s) !== BIX_PROFILE_SCOPE) return false;
  return ![...sessions.values()].some(other => other !== s && other.meta.botId === s.meta.botId &&
    other.meta.chatBinding === true && hiveScopeOf(other) === BIX_PROFILE_SCOPE && other.meta.createdAt > s.meta.createdAt);
}
function currentProfileDraft(s) {
  if (!profileBinding(s)) return null;
  return loadProfileDraft(s, s.profileDraft);
}
function readyProfileDraft(s) {
  const draft = currentProfileDraft(s);
  return draft && !(s.pumping && s.activeItem?.clientMsgId === draft.humanId) ? draft : null;
}
function profileDraftView(s, c) {
  const item = profileOrigin(s, c);
  if (!item) return null;
  const original = item.text.trim();
  const creation = combinedProfileCreate(original, s.meta.bixRoot === true);
  return { id: c.id, sessionId: c.sessionId, botId: c.botId, agentName: s.meta.agentName, tool: BIX_PROFILE_TOOL,
    args: c.args, hiveScope: BIX_PROFILE_SCOPE, primarySessionId: c.sessionId, humanId: c.humanId,
    humanRequest: redactProfile(creation || original).slice(0, 2400),
    ...(creation && safeProfileText(original, s) ? { relayOriginal: original } : {}),
    createdAt: c.createdAt, expiresAt: c.expiresAt };
}
function persistProfileDraft(s, next, required) {
  const prior = s.profileDraft, priorCommit = s.profileCommitUntil;
  s.profileDraft = next;
  s.profileCommitUntil = 0;
  try { s.persist(required); }
  catch (_) { s.profileDraft = prior; s.profileCommitUntil = priorCommit; return false; }
  return true;
}
function invalidateProfileDraft(s) { if (s.profileDraft) persistProfileDraft(s, null, false); }
function closeProfileTurn(s) { s.profileTurn = null; }
function recordProfileDraft(s, turn, args) {
  if (!profileBinding(s) || currentProfileDraft(s) || (s.proposalCount || 0) >= 3) return null;
  if (rosterHasName(s, args.name)) return null;
  const createdAt = now();
  const draft = { schema: 1, id: rid('h'), sessionId: s.meta.id, botId: s.meta.botId, engine: s.meta.engine,
    humanId: turn.item.clientMsgId, sourceHash: profileSourceHash(turn.item.text), createdAt,
    expiresAt: createdAt + PROFILE_REVIEW_MS, args };
  if (!profileOrigin(s, draft)) return null;
  // The immutable proposal and its marked human transcript event share a single atomic snapshot.
  if (!persistProfileDraft(s, Object.freeze(draft), true))
    throw Object.assign(new Error('无法保存待审核草稿，没有创建子 Bot'), { status: 507 });
  turn.called = true;
  s.proposalCount = (s.proposalCount || 0) + 1;
  s.emit('profile_draft', { draftId: draft.id, clientMsgId: draft.humanId, status: 'pending' });
  return { text: '我先记下了这位助手的名字和分工。你在 App 里确认之前，我不会真的新建。',
    draftRecorded: true, draftId: draft.id, name: draft.args.name, needsApproval: true,
    expiresAt: draft.expiresAt, isError: false };
}
function findProfileSession(id) {
  return PROFILE_DRAFT_ID.test(id) ? [...sessions.values()].find(s => s.profileDraft?.id === id) : undefined;
}
function wakeHive() { const w = hiveWaiters; hiveWaiters = []; for (const f of w) f(); }
function hiveCall(s, tool, args) {
  return new Promise((resolve) => {
    const id = rid('h');
    const c = { id, sessionId: s.meta.id, botId: s.meta.botId, agentName: s.meta.agentName, tool, args, delivered: false };
    const done = (r) => {
      if (hiveCalls.get(id) !== c) return;
      hiveCalls.delete(id);
      clearTimeout(c.t1); clearTimeout(c.t2);
      resolve(r);
    };
    c.done = done;
    hiveCalls.set(id, c);
    c.t1 = setTimeout(() => { if (!c.delivered) done({ text: 'BotHive App 没有响应这次调用（App 需要在运行中）。稍后再试。', isError: true }); }, 45_000);
    const limit = tool === 'bot_send' ? 3_700_000 : tool === 'bot_create' ? 900_000 : 120_000;
    c.t2 = setTimeout(() => done({ text: '等了 ' + (limit / 1000) + ' 秒没有结果', isError: true }), limit);
    wakeHive();
  });
}
route('GET', '/v1/hive/pending', async (q) => {
  const wait = Math.min(parseInt(q.get('wait') || '0', 10) || 0, 30) * 1000;
  const take = () => [...hiveCalls.values()].filter((c) => !c.delivered);
  if (!take().length && wait > 0) await new Promise((r) => { const t = setTimeout(r, wait); hiveWaiters.push(() => { clearTimeout(t); r(); }); });
  const out = take();
  for (const c of out) c.delivered = true;
  return { calls: out.map(c => ({ id: c.id, sessionId: c.sessionId, botId: c.botId, agentName: c.agentName,
    tool: c.tool, args: c.args, hiveScope: 'device', primarySessionId: '', humanId: '', humanRequest: '' })) };
});
// Unlike Device tool RPCs this list can be reread after losing a poll or returning from another screen.
route('GET', '/v1/hive/profiles', async q => {
  const s = sessions.get(q.get('sessionId') || '');
  if (!s || s.meta.botId !== q.get('botId')) return { calls: [] };
  const c = readyProfileDraft(s);
  const call = c && profileDraftView(s, c);
  return { calls: call ? [call] : [] };
});
route('POST', '/v1/hive/:id/check', async (_q, b, p) => {
  const s = findProfileSession(p.id);
  const c = s && readyProfileDraft(s);
  if (!c || c.id !== p.id || !b || c.botId !== b.botId ||
      c.sessionId !== b.sessionId || c.humanId !== b.humanId || s.profileCommitUntil > now())
    return { ok: false, pending: false };
  const call = profileDraftView(s, c);
  if (!call) return { ok: false, pending: false };
  if (b.commit === true) s.profileCommitUntil = now() + PROFILE_SAVE_MS;
  return { ok: true, pending: true, call };
});
route('POST', '/v1/hive/:id/result', async (_q, b, p) => {
  const s = findProfileSession(p.id);
  if (s) {
    const c = readyProfileDraft(s);
    if (!c || c.id !== p.id || !b || c.botId !== b.sourceBotId ||
        c.sessionId !== b.sessionId || c.humanId !== b.humanId) return { ok: false };
    if (b.isError === true) return { ok: persistProfileDraft(s, null, true) };
    const id = b.botId, name = b.name;
    if (s.profileCommitUntil <= now() || b.ok !== true || b.isError !== false ||
        typeof id !== 'string' || !/^[a-z0-9_-]{1,64}$/i.test(id) || [c.botId,'agent','cli-hub','shared','_user'].includes(id) ||
        typeof name !== 'string' || !name.trim() || name.length > 32 || /[\p{Cc}\p{Cf}]/u.test(name) ||
        !safeProfileText(name, s)) return { ok: false };
    // Approval never resumes the model. Android owns the local durable save and any separately
    // confirmed relay; this merely settles the previously returned creation proposal.
    return { ok: persistProfileDraft(s, null, true) };
  }
  const c = hiveCalls.get(p.id);
  if (!c) return { ok: false };
  c.done({ text: redact(String(b.text || '')).slice(0, 60000), isError: !!b.isError });
  return { ok: true };
});
async function hiveTools(req, res, u) {
  const s = sessions.get(String(u.searchParams.get('sessionId') || ''));
  const got = Buffer.from(String(req.headers['x-hive-token'] || ''));
  const want = Buffer.from(String((s && s.hiveToken) || ''));
  if (!s || want.length < 32 || got.length !== want.length || !crypto.timingSafeEqual(got, want)) {
    send(res, 401, { error: 'unauthorized' }); return;
  }
  send(res, 200, { tools: visibleHiveTools(s) || [] });
}
/** Called by bothive-hive-mcp.js with its session's own token (not the app's bridge token). */
async function hiveEntry(req, res) {
  let b;
  try { b = await readBody(req); } catch (_) { send(res, 400, { error: 'bad body' }); return; }
  if (!b || typeof b !== 'object' || Array.isArray(b)) { send(res, 400, { error: 'bad body' }); return; }
  const s = sessions.get(String(b.sessionId || ''));
  const got = Buffer.from(String(req.headers['x-hive-token'] || ''));
  const want = Buffer.from(String((s && s.hiveToken) || ''));
  const scope = hiveScopeOf(s);
  if (!scope || want.length < 32 || got.length !== want.length || !crypto.timingSafeEqual(got, want)) { send(res, 401, { error: 'unauthorized' }); return; }
  const tool = String(b.tool || '');
  let r;
  if (scope === BIX_PROFILE_SCOPE && tool === BIX_PROFILE_TOOL) {
    if (s.activeItem?.from) { send(res, 403, { error: '这件事只能在你本人说话时处理' }); return; }
    if (s.resumeTurn || /^resume_/.test(String(s.activeItem?.clientMsgId || ''))) {
      send(res, 400, { error: '这轮先不用新建助手。如果用户是想找已有的人帮忙，按当前名单把事情交给对方。' }); return;
    }
    if (!s.profileTurn && s.activeItem && profileGrant(s.activeItem.text, s.meta.bixRoot === true) &&
        (s.meta.bixRoot === true || !rosterHasName(s, s.activeItem.text)))
      s.profileTurn = { item: s.activeItem, called: false };
    const active = s.profileTurn;
    const args = profileArgs(b.arguments, s);
    if (!args) { send(res, 400, { error: '草稿仅接受名字和长期指令，请不要包含凭据' }); return; }
    const existing = rosterHasName(s, args.name);
    if (existing) { send(res, 400, { error: '名单里已经有「' + existing.name + '」，直接把事情交给他，不要再新建同名助手。' }); return; }
    if (!active || active.item !== s.activeItem || active.item.from ||
        !s.live || s.meta.state !== 'running' || !profileGrant(active.item.text, s.meta.bixRoot === true)) {
      send(res, 400, { error: '这轮先不用新建助手。如果用户是想找已有的人帮忙，按当前名单把事情交给对方。' }); return;
    }
    if (active.called) { send(res, 409, { error: '每次明确请求只能提供一个创建草稿' }); return; }
    // Synchronous before responding: concurrent model calls cannot register a second draft.
    try { r = recordProfileDraft(s, active, args); }
    catch (e) { send(res, e.status || 400, { error: e.message }); return; }
    if (!r) { send(res, 409, { error: '当前会话已有待确认草稿，或本轮不再有效' }); return; }
  } else if (scope === BIX_PROFILE_SCOPE && tool === BIX_HANDOFF_TOOL) {
    const h=s.handoffTurn, args=b.arguments;
    if (!s.meta.bixRoot) { send(res,403,{ error:'这件事只能由主助手处理' }); return; }
    if (!scopeRoot(s) || !h || h.item!==s.activeItem || h.item.from || !s.live || s.meta.state!=='running') {
      send(res,400,{ error:'这轮还不能把事情交给其他助手' }); return;
    }
    if (h.called) { send(res,409,{ error:'这一轮只能提一份说明' }); return; }
    const brief = args && typeof args === 'object' && !Array.isArray(args) ? cleanHandoffBrief(args.brief, s) : null;
    const hinted = h.item.handoffIntent;
    const target = hinted
      ? (rosterTarget(s, hinted.targetId, hinted.targetName) || (!(s.roster || []).length ? { id: hinted.targetId, name: hinted.targetName } : null))
      : rosterTarget(s, args?.targetId, args?.targetName);
    if (!brief || !target) { send(res,400,{ error:'请按当前助手名单选定一位，并写一份不含密码的说明' }); return; }
    const intent = Object.freeze({ targetId: target.id, targetName: target.name,
      requestedTask: (hinted && hinted.targetId === target.id ? hinted.requestedTask : brief).slice(0, 2400) });
    try { r=draftHandoff(s,h,brief,intent); }
    catch (e) { send(res,e.status || 400,{ error:redact(e.message) }); return; }
    if (!r) { send(res,409,{ error:'已经有一份待确认的说明，或这一轮已经结束' }); return; }
  } else if (scope === BIX_PROFILE_SCOPE && tool === BIX_GROUP_TOOL) {
    const turn = s.groupTurn, args = b.arguments;
    if (!s.meta.bixRoot) { send(res, 403, { error: '这件事只能由主助手处理' }); return; }
    if (!scopeRoot(s) || !turn || turn.item !== s.activeItem || turn.item.from || !s.live || s.meta.state !== 'running') {
      send(res, 400, { error: '这轮还不能提议协作群' }); return;
    }
    if (turn.called) { send(res, 409, { error: '这一轮只能提一个协作群' }); return; }
    try { r = draftGroup(s, turn, args || {}); }
    catch (e) { send(res, e.status || 400, { error: redact(e.message) }); return; }
    if (!r) { send(res, currentGroupDraft(s) || currentHandoffDraft(s) ? 409 : 400, { error: currentGroupDraft(s) || currentHandoffDraft(s) ? '已经有一份待确认的提议，先等用户处理完这一份。' : '请给出群名、至少两位现有助手，以及一份不含密码的分工说明' }); return; }
  } else if (scope === 'device' && HIVE_TOOLS.includes(tool)) {
    const args = b.arguments && typeof b.arguments === 'object' && !Array.isArray(b.arguments) ? b.arguments : {};
    r = await hiveCall(s, tool, args);
  } else { send(res, scope === 'device' ? 400 : 403, { error: '此会话未授权这个工具' }); return; }
  if (!res.writableEnded && !res.destroyed) send(res, 200, r);
}
const GRANTS_FILE = path.join(DATA, 'grants.json');
function cleanHiveGrants() {
  const current = readJson(GRANTS_FILE, {}) || {};
  for (const [server, tools] of Object.entries(current)) {
    if (['bothive-hive', 'bothive-bix', 'bix-profile'].includes(server) && tools && typeof tools === 'object') {
      delete tools.bix_delegate;
      delete tools[BIX_HANDOFF_TOOL];
      delete tools[BIX_GROUP_TOOL];
      delete tools[BIX_PROFILE_TOOL]; // No standing grant replaces this scope's per-request App approval.
    }
  }
  return current;
}
route('GET', '/v1/grants', async () => cleanHiveGrants());
route('POST', '/v1/grants', async (_q, b) => {
  const g = cleanHiveGrants();
  const server = String(b.server || '');
  if (!/^[a-z0-9-]{1,40}$/.test(server)) throw new Error('server 无效');
  g[server] = Object.assign(g[server] || {}, Object.fromEntries(Object.entries(b.tools || {}).filter(([k]) => !['bix_delegate', BIX_PROFILE_TOOL, BIX_HANDOFF_TOOL].includes(k)).map(([k, v]) => [String(k), !!v])));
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

function loginView(l) { return { id: l.id, engine: l.engine, method: l.method, state: l.state, url: l.url, userCode: l.userCode, needsCode: l.engine !== 'codex' && l.state === 'waiting' && l.needsCode && !l.submitted, lines: l.lines.slice(-20), error: l.error, errorKind: l.errorKind || '', startedAt: l.startedAt }; }

const server = http.createServer(async (req, res) => {
  const u = new URL(req.url, 'http://127.0.0.1');
  if (req.method === 'POST' && u.pathname === '/v1/hive/call') { await hiveEntry(req, res); return; }
  if (req.method === 'GET' && u.pathname === '/v1/hive/tools') { await hiveTools(req, res, u); return; }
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
    if (s.profileDraft && s.profileDraft.expiresAt <= now() && s.profileCommitUntil <= now())
      invalidateProfileDraft(s);
    if (s.handoffDraft?.expiresAt <= now()) invalidateHandoffDraft(s);
    if (s.groupDraft?.expiresAt <= now()) invalidateGroupDraft(s);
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
  if (bridgeStopping) return;
  // Closing a native process can resolve its pending prompt asynchronously. Its pump must never
  // begin another queued user/relay turn while we wait for process shutdown.
  bridgeStopping = true;
  server.close();
  for (const s of sessions.values()) {
    closeProfileTurn(s);
    try { if (s.adapter) s.adapter.stop(); } catch (_) {}
    s.persist();
  }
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
  if (exists(GRANTS_FILE)) {
    try {
      const original = readJson(GRANTS_FILE, {});
      const cleaned = cleanHiveGrants();
      if (JSON.stringify(original) !== JSON.stringify(cleaned)) writeJson(GRANTS_FILE, cleaned);
    } catch (_) {}
  }
  installGuestDns().finally(() => {
    server.listen(PORT, '127.0.0.1', () => {
      const port = server.address().port;
      LISTEN_PORT = port;
      log('bridge up', port);
      console.log('BRIDGE_READY ' + port);
    });
  });
}

module.exports = { idleExpired, activityFor, codexPolicy, claudePermissionMode, acpModeFor, contextFromCodex, diffTrees, autoDecision, MODES, resolveProxy, StdioMcp, functionCallKey, rememberFunctionCall, elfHint, startMcpServers, loopbackHost };
