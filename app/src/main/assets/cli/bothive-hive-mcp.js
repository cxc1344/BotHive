#!/usr/bin/env node
/*
 * bothive-hive: a stdio MCP server the local CLI bridge registers into the main agent's CLI session
 * (and a 管理 Agent's) when that agent runs on Codex / Claude Code / Antigravity (v0.9.2).
 *
 * The Device Agent retains its original management tools. A Bix foreground Agent only gets
 * bix_create_profile: a name + instruction draft. The root also receives bix_draft_handoff, which
 * only prepares one reviewed task brief. Both reply immediately; no send, wait, or permissions.
 * The two scopes never mix, and a draft receipt is not a profile-creation receipt.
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
// Unknown/obsolete scope is inert, never upgraded to device management.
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
  description: '仅在用户本轮直接叫你现在创建一个子 Bot 时，提议一个新子 Bot 的名字和长期指令。立即收到草稿已记录的回执后结束本轮，由 BotHive App 审核。不派活、不联络其他 Bot、不授予权限，也不能把草稿回执说成已经创建。',
  inputSchema: { type: 'object', additionalProperties: false, required: ['name','instructions'],
    properties: {
      name: { ...str('子 Bot 的名字'), minLength: 1, maxLength: 32 },
      instructions: { ...str('长期角色与行为指令，不含凭据，不是一次性任务'), minLength: 1, maxLength: 3200 },
    },
  },
};
const HANDOFF_TOOL = {
  name: 'bix_draft_handoff',
  description: '仅在本轮用户明确指定一个现有子 Bot 和一次工作时，写一份可供审核的任务说明。不能改接收人，不能写凭据、直接派发、取子 Bot 结果或授予权限。草稿回执后结束本轮，等 App 让用户确认。',
  inputSchema: { type: 'object', additionalProperties: false, required: ['brief'],
    properties: { brief: { ...str('根据当前明确目标写一份简短任务说明和验收标准'), minLength: 1, maxLength: 3000 } } },
};
function visibleTools() { return DEVICE_SCOPE ? TOOLS : ROOT_SCOPE ? [PROFILE_TOOL,HANDOFF_TOOL] : PROFILE_SCOPE ? [PROFILE_TOOL] : []; }

function token() {
  try { return fs.readFileSync(TOKEN_FILE, 'utf8').trim(); } catch (_) { return ''; }
}

/** One call to the bridge. http.request (not fetch): a bot_send may legitimately wait for an hour. */
function bridgeCall(tool, args, signal) {
  return new Promise((resolve) => {
    const draftId = tool === HANDOFF_TOOL.name ? /^d_[a-f0-9]{12}$/ : /^h_[a-f0-9]{12}$/;
    const tok = token();
    if (!SESSION || !tok || !PORT) { resolve({ text: 'bothive-hive 没有配置好（缺少会话或令牌），请在 BotHive 里重启 CLI 桥', isError: true }); return; }
    const body = JSON.stringify({ sessionId: SESSION, tool, arguments: args || {} });
    const req = http.request({ host: '127.0.0.1', port: PORT, path: '/v1/hive/call', method: 'POST', timeout: 0, signal,
      headers: { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(body), 'X-Hive-Token': tok } }, (res) => {
      let data = '';
      res.setEncoding('utf8');
      res.on('data', (d) => { data += d; });
      res.on('error', () => resolve({ text: 'CLI 桥没有返回创建结果', isError: true }));
      res.on('end', () => {
        let j = null;
        try { j = JSON.parse(data); } catch (_) {}
        if (res.statusCode !== 200) resolve({ text: `BotHive 拒绝了这次调用（HTTP ${res.statusCode}${j && j.error ? '：' + j.error : ''}）`, isError: true });
        else if (PROFILE_SCOPE && !(j && (j.isError === true ||
            j.draftRecorded === true && j.needsApproval === true && draftId.test(j.draftId || ''))))
          resolve({ text: 'BotHive 没有确认草稿已记录', isError: true });
        else resolve({ text: String((j && j.text) || ''), isError: !!(j && j.isError),
          ...(PROFILE_SCOPE && j?.draftRecorded === true ? { receipt: { draftRecorded: true, needsApproval: true,
            draftId: j.draftId, ...(typeof j.name === 'string' ? { name: j.name } : {}), expiresAt: j.expiresAt } } : {}) });
      });
    });
    req.on('error', (e) => resolve({ text: '连不上 BotHive 的 CLI 桥：' + (e.code || e.message), isError: true }));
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
  if (m.method === 'tools/list') return reply(m.id, { tools: visibleTools() });
  if (m.method === 'tools/call') {
    const name = m.params && m.params.name;
    if (!visibleTools().some((t) => t.name === name)) return reply(m.id, { content: [{ type: 'text', text: '未知工具 ' + name }], isError: true });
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
