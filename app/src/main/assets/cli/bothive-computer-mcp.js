#!/usr/bin/env node
/*
 * bothive-computer: a stdio MCP server the local CLI bridge registers into an agent's CLI session
 * when that agent's 电脑 is an InstaBox cloud machine (v0.9.2).
 *
 * The CLI itself (Codex / Claude Code / Antigravity), its login and all model traffic stay on the
 * phone. Only shell commands and file operations go to the cloud machine, through InstaBox's own API
 * (https://api.instabox.sh, X-API-Key). The key is read from ~/.bothive-cli/instabox.json (mode 0600,
 * written by the bridge) and never printed.
 *
 * Usage: node bothive-computer-mcp.js <machineId> [workdir] [bridgeDataDir]
 * Node 18+ built-ins only.
 */
'use strict';
const fs = require('fs');
const path = require('path');

const HOME = process.env.HOME || '/root';
// The bridge passes its data folder: the agent's own HOME is its engine home, which has no keys.
const DATA_DIR = process.argv[4] || path.join(HOME, '.bothive-cli');
const KEY_FILE = path.join(DATA_DIR, 'instabox.json');
const API = process.env.INSTABOX_API_BASE || 'https://api.instabox.sh';
const MACHINE = process.argv[2] || '';
const WORKDIR = process.argv[3] || '/data/home';

/**
 * The CLIs must never run in the cloud: their accounts get flagged from datacenter IPs. Commands that
 * install or start them, or that touch their credential stores, are refused before they leave the phone.
 * Mirrored in CloudGuard.kt (keep both in sync).
 */
const CLI_GUARD = [
  /(^|[\s;&|(`$])(codex|claude|agy|antigravity|gemini)(\s|$|;|&|\|)/i,
  /@openai\/codex|@anthropic-ai\/claude-code|@anthropic-ai\/claude-agent-sdk|@google\/gemini-cli/i,
  /claude\.ai\/install\.sh|antigravity\.google\/cli|antigravity-cli-auto-updater|github\.com\/openai\/codex\/releases/i,
  /(^|[\s"'=:/])\.(codex|claude|gemini)(\/|\s|$|["'])/i,
  /\.claude\.json|auth\.json|antigravity-oauth-token|CLAUDE_CODE_OAUTH_TOKEN|OPENAI_API_KEY|ANTHROPIC_API_KEY|GEMINI_API_KEY/i,
];
function guard(text) {
  const t = String(text || '');
  for (const re of CLI_GUARD) if (re.test(t)) return '拒绝：Codex / Claude Code / Antigravity 及其登录凭据只能在手机本机运行，不能在云端电脑安装、运行或复制（会被平台风控）。';
  return null;
}

/** Per-tool grants the user can revoke in the app; read on every call so a revoke applies at once. */
const GRANTS_FILE = path.join(DATA_DIR, 'grants.json');
function granted(tool) {
  try { const g = JSON.parse(fs.readFileSync(GRANTS_FILE, 'utf8'))['bothive-computer'] || {}; return g[tool] !== false; } catch (_) { return true; }
}
function apiKey() {
  const k = (() => { try { return JSON.parse(fs.readFileSync(KEY_FILE, 'utf8')).apiKey; } catch (_) { return ''; } })();
  if (!k) throw new Error('还没有设置 InstaBox API Key（在 BotHive「CLI 舱 → 云端电脑」里填写）');
  return k;
}
async function ib(method, p, body, extra = {}) {
  const headers = { 'X-API-Key': apiKey(), Accept: 'application/json', ...extra.headers };
  let payload;
  if (body !== undefined) {
    if (typeof body === 'string' && extra.raw) payload = body;
    else { payload = JSON.stringify(body); headers['Content-Type'] = 'application/json'; }
  }
  const r = await fetch(API + p, { method, headers, body: payload, signal: AbortSignal.timeout(extra.timeoutMs || 660000) });
  const text = await r.text();
  let j = null;
  try { j = text ? JSON.parse(text) : null; } catch (_) {}
  if (!r.ok) {
    const e = (j && j.error) || {};
    const ra = e.retryAfterSeconds || r.headers.get('retry-after');
    throw new Error(`InstaBox ${r.status} ${e.code || ''}: ${e.message || text.slice(0, 200)}${ra ? `（${ra} 秒后再试）` : ''}${e.cooldownUntil ? `，冷却到 ${e.cooldownUntil}` : ''}`);
  }
  return j;
}
const enc = encodeURIComponent;
function abs(p) { const s = String(p || '.'); return s.startsWith('/') ? s : path.posix.join(WORKDIR, s); }

const TOOLS = [
  { name: 'computer_exec', description: `在这个 Agent 的云端电脑（InstaBox 机器 ${MACHINE}）上用 bash -lc 运行命令，返回 stdout/stderr/exitCode。默认目录 ${WORKDIR}。跑代码、装依赖、构建、测试都用它，不要在本机 shell 里做。单次最长 600 秒。`,
    inputSchema: { type: 'object', properties: { command: { type: 'string' }, cwd: { type: 'string' }, timeoutSeconds: { type: 'integer' }, stdin: { type: 'string' } }, required: ['command'] } },
  { name: 'computer_read_file', description: '读取云端电脑上的文本文件（最大 256 KiB）。相对路径以工作目录为准。',
    inputSchema: { type: 'object', properties: { path: { type: 'string' } }, required: ['path'] } },
  { name: 'computer_write_file', description: '在云端电脑上写入（覆盖）一个文件，自动建父目录。',
    inputSchema: { type: 'object', properties: { path: { type: 'string' }, content: { type: 'string' } }, required: ['path', 'content'] } },
  { name: 'computer_list', description: '列出云端电脑上的目录。',
    inputSchema: { type: 'object', properties: { path: { type: 'string' } } } },
];

async function callTool(name, a) {
  if (!MACHINE) throw new Error('没有配置云端机器');
  if (!granted(name)) return { text: `用户已收回 ${name} 的授权（BotHive → Agent 资料 → 电脑 → 工具授权）`, isError: true };
  if (name === 'computer_exec') {
    const bad = guard(a.command) || guard(a.stdin);
    if (bad) return { text: bad, isError: true };
    const r = await ib('POST', `/v1/machines/${enc(MACHINE)}/exec`, {
      cmd: String(a.command), cwd: a.cwd ? abs(a.cwd) : WORKDIR,
      timeoutSeconds: Math.min(Math.max(parseInt(a.timeoutSeconds || 120, 10), 1), 600),
      ...(a.stdin ? { stdin: String(a.stdin) } : {}),
    });
    const out = [`exitCode: ${r.exitCode}${r.timedOut ? '（超时）' : ''}${r.truncated ? '（输出被截断）' : ''}`];
    if (r.stdout) out.push('stdout:\n' + String(r.stdout).slice(-20000));
    if (r.stderr) out.push('stderr:\n' + String(r.stderr).slice(-8000));
    return { text: out.join('\n'), isError: r.exitCode !== 0 };
  }
  if (name === 'computer_read_file') {
    const r = await ib('GET', `/v1/machines/${enc(MACHINE)}/files?path=${enc(abs(a.path))}`);
    if (r.type === 'dir') return { text: (r.entries || []).map((e) => `${e.type === 'dir' ? 'd' : '-'} ${e.name}`).join('\n') };
    return { text: String(r.content ?? r.text ?? '') };
  }
  if (name === 'computer_write_file') {
    const bad = guard(a.path) || guard(a.content);
    if (bad) return { text: bad, isError: true };
    const r = await ib('PUT', `/v1/machines/${enc(MACHINE)}/files?path=${enc(abs(a.path))}&parents=true`, String(a.content ?? ''), { raw: true, headers: { 'Content-Type': 'application/octet-stream' } });
    return { text: `已写入 ${r.path}（${r.size} 字节）` };
  }
  if (name === 'computer_list') {
    const r = await ib('GET', `/v1/machines/${enc(MACHINE)}/files?path=${enc(abs(a.path || '.'))}`);
    return { text: (r.entries || []).map((e) => `${e.type === 'dir' ? 'd' : '-'} ${String(e.size).padStart(9)} ${e.name}`).join('\n') || '(空目录)' };
  }
  throw new Error('未知工具 ' + name);
}

function reply(id, result) { process.stdout.write(JSON.stringify({ jsonrpc: '2.0', id, result }) + '\n'); }
function fail(id, code, message) { process.stdout.write(JSON.stringify({ jsonrpc: '2.0', id, error: { code, message } }) + '\n'); }

async function handle(m) {
  if (m.method === 'initialize') {
    return reply(m.id, { protocolVersion: (m.params && m.params.protocolVersion) || '2025-06-18', capabilities: { tools: {} }, serverInfo: { name: 'bothive-computer', version: '0.9.2' } });
  }
  if (m.method === 'tools/list') return reply(m.id, { tools: TOOLS.filter((t) => granted(t.name)) });
  if (m.method === 'tools/call') {
    try {
      const r = await callTool(m.params.name, m.params.arguments || {});
      return reply(m.id, { content: [{ type: 'text', text: r.text }], isError: !!r.isError });
    } catch (e) {
      return reply(m.id, { content: [{ type: 'text', text: String(e.message || e) }], isError: true });
    }
  }
  if (m.method === 'ping') return reply(m.id, {});
  if (m.id != null) return fail(m.id, -32601, 'Method not found');
}

if (require.main === module) {
  let buf = '';
  process.stdin.on('data', (d) => {
    buf += d;
    let i;
    while ((i = buf.indexOf('\n')) >= 0) {
      const line = buf.slice(0, i).trim();
      buf = buf.slice(i + 1);
      if (!line) continue;
      let m;
      try { m = JSON.parse(line); } catch (_) { continue; }
      handle(m);
    }
  });
}

module.exports = { guard };
