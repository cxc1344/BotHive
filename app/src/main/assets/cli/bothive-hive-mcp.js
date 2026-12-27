#!/usr/bin/env node
/*
 * bothive-hive: a stdio MCP server the local CLI bridge registers into the main agent's CLI session
 * (and a 管理 Agent's) when that agent runs on Codex / Claude Code / Antigravity (v0.9.2).
 *
 * The Device Agent retains its original management tools. A Bix foreground Agent only gets
 * draft tools. The root also receives handoff and group drafts. Both reply immediately;
 * no send, wait, or permissions. A draft receipt is not a completed action.
 *
 * Usage: node bothive-hive-mcp.js <sessionId> <tokenFile> <bridgePort> <scope>
 * Node 18+ built-ins only. No secret is printed.
 */
'use strict';
const fs = require('fs');
const http = require('http');

const SESSION = process.argv[2] || '';
const TOKEN_FILE = process.argv[3] || '';
const PORT = parseInt(process.argv[4] || '0', 10);
const DEVICE_SCOPE = !process.argv[5] || process.argv[5] === 'device';
const PROFILE_SCOPE = process.argv[5] === 'bix-profile';
const ROOT_SCOPE = PROFILE_SCOPE && process.argv[6] === 'root';

const str = (description) => ({ type: 'string', description });
const TOOLS = [
  { name: 'bot_list', description: '列出 BotHive 里的所有 Agent：名字、id、引擎（Codex / Claude Code / Antigravity / 自定义 ACP / BotHive）、模型、电脑（本机/云端）、权限模式，以及谁正在工作、在做哪一步。',
    inputSchema: { type: 'object', properties: {} } },
  { name: 'bot_create', description: '创建一个新 Agent（会先请用户确认）。engine: codex / claude / antigravity / bothive / 已注册的自定义 ACP id；mode: default / accept_edits / plan / read_only / auto / bypass；computer: local（默认）或 cloud（需 machine_id）。',
    inputSchema: { type: 'object', properties: { name: str('Agent 名字'), engine: str('codex / claude / antigravity / bothive / 自定义 ACP id，默认 codex'), model: str('可选，模型 id'), effort: str('可选，思考强度'), mode: str('可选，权限模式'), computer: str('可选，local 或 cloud'), machine_id: str('cloud 时的 InstaBox 机器 id'), instructions: str('可选，长期指令') }, required: ['name'] } },
  { name: 'bot_send', description: '把一段话原样作为用户消息发给某个 Agent（它的对话里会显示来自你）。wait=true（默认）等它这一轮做完并返回它的回复和改动的文件；wait=false 只投递不等。',
    inputSchema: { type: 'object', properties: { bot: str('Agent 的 id 或名字'), message: str('要派给它的话，写清目标与验收标准'), wait: { type: 'boolean', description: '是否等待结果，默认 true' }, timeout_sec: { type: 'integer', description: '最长等待秒数，默认 900' } }, required: ['bot', 'message'] } },
  { name: 'bot_status', description: '查看某个 Agent 现在的状态：是否在工作、在做哪一步、排队的消息、上下文用量、模型与权限模式。',
    inputSchema: { type: 'object', properties: { bot: str('Agent 的 id 或名字') }, required: ['bot'] } },
  { name: 'bot_cancel', description: '中断某个 Agent 正在进行的这一轮，并清掉它排队的消息。',
    inputSchema: { type: 'object', properties: { bot: str('Agent 的 id 或名字') }, required: ['bot'] } },
];

const PROFILE_TOOL = {
  name: 'bix_create_profile',
  description: '用户这轮想新建一位助手时，先记下名字和长期分工，等对方在 App 里确认。记下不等于已经建好。普通闲聊不要调用。不要把这件事说成已经完成，也不要顺手派活。',
  inputSchema: { type: 'object', additionalProperties: false, required: ['name','instructions'],
    properties: {
      name: { ...str('这位助手的名字'), minLength: 1, maxLength: 32 },
      instructions: { ...str('长期分工和做事方式，不要写密码或一次性任务'), minLength: 1, maxLength: 3200 },
    },
  },
};
const HANDOFF_TOOL = {
  name: 'bix_draft_handoff',
  description: '用户想把一件具体的事交给现有助手时，按当前名录选定对方，写一份简短说明。对方是谁用 targetId 或 targetName 指定。记下后等用户确认，不要自己去叫人，也不要等待结果。',
  inputSchema: { type: 'object', additionalProperties: false, required: ['brief'],
    properties: {
      targetId: { ...str('名录里的助手 id'), minLength: 1, maxLength: 64 },
      targetName: { ...str('名录里的助手名字'), minLength: 1, maxLength: 32 },
      brief: { ...str('要交给对方的事情和怎样算做完'), minLength: 1, maxLength: 3000 },
    } },
};
const GROUP_TOOL = {
  name: 'bix_draft_group',
  description: '用户想让几位现有助手一起做事时，提议群名、成员和第一轮分工。记下后等用户确认。不要自己建群，也不要连续追问成员。',
  inputSchema: { type: 'object', additionalProperties: false, required: ['name', 'members', 'brief'],
    properties: {
      name: { ...str('协作群的名字'), minLength: 1, maxLength: 32 },
      members: { type: 'array', minItems: 2, maxItems: 6, items: { type: 'object', additionalProperties: false,
        properties: { id: str('成员 id'), name: str('成员名字') } } },
      brief: { ...str('第一轮分工和怎样算做完'), minLength: 1, maxLength: 3000 },
    } },
};
function fallbackTools() { return DEVICE_SCOPE ? TOOLS : ROOT_SCOPE ? [PROFILE_TOOL, HANDOFF_TOOL, GROUP_TOOL] : PROFILE_SCOPE ? [] : []; }

function token() {
  try { return fs.readFileSync(TOKEN_FILE, 'utf8').trim(); } catch (_) { return ''; }
}

function visibleTools() {
  if (DEVICE_SCOPE) return Promise.resolve(TOOLS);
  return new Promise((resolve) => {
    const tok = token();
    if (!SESSION || !tok || !PORT) { resolve(fallbackTools()); return; }
    const req = http.request({ host: '127.0.0.1', port: PORT, path: '/v1/hive/tools?sessionId=' + encodeURIComponent(SESSION),
      method: 'GET', timeout: 4000, headers: { 'X-Hive-Token': tok } }, (res) => {
      let data = '';
      res.setEncoding('utf8');
      res.on('data', (d) => { data += d; });
      res.on('end', () => {
        try {
          const j = JSON.parse(data);
          if (res.statusCode === 200 && Array.isArray(j.tools)) { resolve(j.tools); return; }
        } catch (_) {}
        resolve(fallbackTools());
      });
    });
    req.on('error', () => resolve(fallbackTools()));
    req.on('timeout', () => { req.destroy(); resolve(fallbackTools()); });
    req.end();
  });
}

function humanError(status, detail) {
  if (status === 401) return '这边的连接已经失效，请回到 App 重新打开对话。';
  if (status === 403) return '这件事只能由主助手在你本人说话时处理。';
  if (status === 400 && detail) return detail;
  if (status === 409) return '已经有一份待确认的提议，先等用户处理完这一份。';
  if (detail) return '这次没能记下：' + detail;
  return '这次没能记下，请稍后再试。';
}

/** One call to the bridge. http.request (not fetch): a bot_send may legitimately wait for an hour. */
function bridgeCall(tool, args, signal) {
  return new Promise((resolve) => {
    const draftId = tool === HANDOFF_TOOL.name ? /^d_[a-f0-9]{12}$/ : tool === GROUP_TOOL.name ? /^g_[a-f0-9]{12}$/ : /^h_[a-f0-9]{12}$/;
    const tok = token();
    if (!SESSION || !tok || !PORT) { resolve({ text: '助手这边还没连上，请在 BotHive 里重新打开对话。', isError: true }); return; }
    const body = JSON.stringify({ sessionId: SESSION, tool, arguments: args || {} });
    const req = http.request({ host: '127.0.0.1', port: PORT, path: '/v1/hive/call', method: 'POST', timeout: 0, signal,
      headers: { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(body), 'X-Hive-Token': tok } }, (res) => {
      let data = '';
      res.setEncoding('utf8');
      res.on('data', (d) => { data += d; });
      res.on('error', () => resolve({ text: '没有收到确认结果，请稍后再试。', isError: true }));
      res.on('end', () => {
        let j = null;
        try { j = JSON.parse(data); } catch (_) {}
        if (res.statusCode !== 200) resolve({ text: humanError(res.statusCode, j && j.error), isError: true });
        else if (PROFILE_SCOPE && !(j && (j.isError === true ||
            j.draftRecorded === true && j.needsApproval === true && draftId.test(j.draftId || ''))))
          resolve({ text: '还没确认这份提议已经记下，请稍后再试。', isError: true });
        else resolve({ text: String((j && j.text) || ''), isError: !!(j && j.isError),
          ...(PROFILE_SCOPE && j?.draftRecorded === true ? { receipt: { draftRecorded: true, needsApproval: true,
            draftId: j.draftId, ...(typeof j.name === 'string' ? { name: j.name } : {}), expiresAt: j.expiresAt } } : {}) });
      });
    });
    req.on('error', () => resolve({ text: '暂时连不上本机助手服务，请稍后再试。', isError: true }));
    req.end(body);
  });
}

function reply(id, result) { process.stdout.write(JSON.stringify({ jsonrpc: '2.0', id, result }) + '\n'); }
function fail(id, code, message) { process.stdout.write(JSON.stringify({ jsonrpc: '2.0', id, error: { code, message } }) + '\n'); }

const active = new Map();
async function handle(m) {
  if (m.method === 'notifications/cancelled') {
    active.get(m.params?.requestId)?.abort();
    return;
  }
  if (m.method === 'initialize') {
    return reply(m.id, { protocolVersion: (m.params && m.params.protocolVersion) || '2025-06-18', capabilities: { tools: {} }, serverInfo: { name: 'bothive-hive', version: '0.9.2' } });
  }
  if (m.method === 'tools/list') return reply(m.id, { tools: await visibleTools() });
  if (m.method === 'tools/call') {
    const name = m.params && m.params.name;
    const tools = await visibleTools();
    if (!tools.some((t) => t.name === name) && !(ROOT_SCOPE && [PROFILE_TOOL.name, HANDOFF_TOOL.name, GROUP_TOOL.name].includes(name)) &&
        !(PROFILE_SCOPE && name === PROFILE_TOOL.name))
      return reply(m.id, { content: [{ type: 'text', text: '这件事现在做不了。' }], isError: true });
    const ac = PROFILE_SCOPE ? new AbortController() : null;
    if (ac) active.set(m.id, ac);
    try {
      const r = await bridgeCall(name, (m.params && m.params.arguments) || {}, ac?.signal);
      if (ac?.signal.aborted) return;
      return reply(m.id, { content: [{ type: 'text', text: r.text || '(无输出)' }], isError: !!r.isError,
        ...(r.receipt ? { structuredContent: r.receipt } : {}) });
    } finally { if (ac) active.delete(m.id); }
  }
  if (m.method === 'ping') return reply(m.id, {});
  if (m.id != null) return fail(m.id, -32601, 'Method not found');
}

if (require.main === module) {
  let buf = '';
  process.stdin.on('error', () => {});
  process.stdin.on('data', (d) => {
    buf += d;
    let i;
    while ((i = buf.indexOf('\n')) >= 0) {
      const line = buf.slice(0, i).trim();
      buf = buf.slice(i + 1);
      if (!line) continue;
      let m;
      try { m = JSON.parse(line); } catch (_) { continue; }
      if (m && typeof m === 'object') void handle(m);
    }
  });
}

module.exports = { TOOLS };
