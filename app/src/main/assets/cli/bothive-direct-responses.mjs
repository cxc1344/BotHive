// GPT direct (SIWC) talks to OpenAI Responses from Node. Codex app-server is
// not started, so ChatGPT workspace routing never runs on this path.
const DEFAULT_BASE = 'https://api.openai.com/v1';
const LOOPBACK = new Set(['127.0.0.1', 'localhost', '::1', '[::1]']);

export function directBaseUrl(env = process.env) {
  const raw = String(env.BOTHIVE_DIRECT_BASE_URL || DEFAULT_BASE).trim().replace(/\/+$/, '');
  let url;
  try { url = new URL(raw); } catch { throw new Error('直连服务地址无效'); }
  if (url.username || url.password || url.search || url.hash) throw new Error('直连服务地址无效');
  if (url.protocol === 'https:' && url.hostname === 'api.openai.com' && url.pathname === '/v1') return url.href.replace(/\/+$/, '');
  const host = String(url.hostname || '').replace(/^\[|\]$/g, '');
  if (url.protocol === 'http:' && LOOPBACK.has(host) && (url.pathname === '/v1' || url.pathname === ''))
    return (url.origin + '/v1');
  if (url.protocol === 'https:' && LOOPBACK.has(host)) return url.href.replace(/\/+$/, '');
  throw new Error('直连服务只接受官方 HTTPS 或本机测试地址');
}

export function parseCatalog(payload) {
  const rows = Array.isArray(payload?.models) ? payload.models
    : Array.isArray(payload?.data) ? payload.data : null;
  if (!rows) throw new Error('OpenAI 模型列表无效');
  const data = [];
  for (const row of rows) {
    const id = typeof row?.slug === 'string' && row.slug.trim() ? row.slug.trim()
      : typeof row?.id === 'string' && row.id.trim() ? row.id.trim() : '';
    if (!id) continue;
    if (row.visibility && row.visibility !== 'list') continue;
    if (row.hidden === true) continue;
    const efforts = [];
    const levels = Array.isArray(row.supported_reasoning_levels) ? row.supported_reasoning_levels
      : Array.isArray(row.supportedReasoningEfforts) ? row.supportedReasoningEfforts : [];
    for (const level of levels) {
      const effort = typeof level === 'string' ? level : (level?.effort || level?.reasoningEffort || '');
      if (effort && !efforts.includes(effort)) efforts.push(effort);
    }
    data.push({
      id,
      model: id,
      displayName: (typeof row.display_name === 'string' && row.display_name.trim())
        || (typeof row.displayName === 'string' && row.displayName.trim()) || id,
      description: typeof row.description === 'string' ? row.description : '',
      hidden: false,
      isDefault: data.length === 0 || row.is_default === true || row.isDefault === true,
      defaultReasoningEffort: row.default_reasoning_level || row.defaultReasoningEffort || efforts[0] || '',
      supportedReasoningEfforts: efforts.map((reasoningEffort) => ({ reasoningEffort })),
    });
  }
  if (data.length && !data.some((m) => m.isDefault)) data[0].isDefault = true;
  return data;
}

function tokenRejected(status, payload) {
  if (status === 401) return true;
  const code = payload?.error?.code || payload?.code || '';
  return code === 'invalid_token' || code === 'invalid_api_key';
}

async function readErrorPayload(response) {
  try {
    if (typeof response.json === 'function') return await response.json();
    const text = await new Response(response.body).text();
    return text ? JSON.parse(text) : null;
  } catch { return null; }
}

function nextSseSep(buf) {
  const lf = buf.indexOf('\n\n');
  const crlf = buf.indexOf('\r\n\r\n');
  if (lf < 0 && crlf < 0) return null;
  if (crlf < 0 || (lf >= 0 && lf < crlf)) return { idx: lf, len: 2 };
  return { idx: crlf, len: 4 };
}

export async function* iterateSse(body) {
  if (!body) return;
  const decoder = new TextDecoder();
  let buf = '';
  const emit = function* (block) {
    let event = '';
    const data = [];
    for (const line of block.split(/\r?\n/)) {
      if (line.startsWith('event:')) event = line.slice(6).trim();
      else if (line.startsWith('data:')) data.push(line.slice(5).trimStart());
    }
    if (!data.length) return;
    const raw = data.join('\n');
    if (raw === '[DONE]') { yield { type: 'done' }; return; }
    let parsed;
    try { parsed = JSON.parse(raw); } catch { throw new Error('OpenAI 返回了无法解析的事件流'); }
    yield { type: parsed?.type || event || '', event: parsed };
  };
  const flush = function* (final) {
    let sep;
    while ((sep = nextSseSep(buf))) {
      const block = buf.slice(0, sep.idx);
      buf = buf.slice(sep.idx + sep.len);
      yield* emit(block);
    }
    // A trailing CR may be the first half of the next CRLF separator.
    if (!final && buf.endsWith('\r')) return;
  };
  for await (const chunk of body) {
    buf += decoder.decode(chunk, { stream: true });
    yield* flush(false);
  }
  buf += decoder.decode();
  yield* flush(true);
  if (buf.trim()) yield* emit(buf);
}

export function createDirectClient({
  getAccessToken,
  refreshAccessToken,
  transport,
  baseUrl = directBaseUrl(),
  userAgent = 'BotHive-CLI-Bridge',
} = {}) {
  if (typeof getAccessToken !== 'function' || typeof transport !== 'function')
    throw new Error('直连客户端缺少授权或传输');

  async function authorized(path, { method, body, signal, retryAuth }) {
    let token = await getAccessToken(signal);
    if (typeof token !== 'string' || !token || /\s/.test(token)) throw new Error('请先使用 ChatGPT 直连登录');
    const send = async (access) => transport(baseUrl + path, {
      method,
      signal,
      exactUrl: true,
      headers: {
        Authorization: 'Bearer ' + access,
        Accept: body ? 'text/event-stream' : 'application/json',
        'User-Agent': userAgent,
        ...(body ? { 'Content-Type': 'application/json' } : {}),
      },
      ...(body ? { body } : {}),
    });
    let response = await send(token);
    // Chat POST: never replay a started stream. Refresh once only when the
    // HTTP admission is an explicit token rejection and no bytes were consumed.
    if (!response.ok && retryAuth && tokenRejected(response.status, await peekJson(response))) {
      try {
        const next = await refreshAccessToken(signal);
        if (typeof next === 'string' && next && next !== token) {
          try { response.dispose?.(); } catch (_) {}
          response = null;
          token = next;
          response = await send(token);
        }
      } catch (error) {
        try { response?.dispose?.(); } catch (_) {}
        throw error;
      }
    }
    return response;
  }

  async function peekJson(response) {
    if (response.ok) return null;
    const payload = await readErrorPayload(response);
    response._errorPayload = payload;
    return payload;
  }

  return {
    baseUrl,
    async listModels(signal) {
      let last;
      for (let attempt = 0; attempt < 2; attempt++) {
        try {
          const response = await authorized('/models', { method: 'GET', signal, retryAuth: attempt === 0 });
          if (!response.ok) {
            const payload = response._errorPayload || await readErrorPayload(response);
            const retryable = [500, 502, 503, 504].includes(response.status);
            last = new Error('无法读取 ChatGPT 模型列表（HTTP ' + response.status + (payload?.error?.code ? ' ' + payload.error.code : '') + '）');
            try { response.dispose?.(); } catch (_) {}
            if (attempt === 0 && retryable) continue;
            throw last;
          }
          const payload = await response.json();
          try { response.dispose?.(); } catch (_) {}
          return parseCatalog(payload);
        } catch (error) {
          last = error;
          if (signal?.aborted) throw error;
          if (attempt === 0 && (error?.name === 'TypeError' || error?.code === 'EAI_AGAIN' || error?.code === 'ENOTFOUND' || error?.code === 'ETIMEDOUT'))
            continue;
          throw error;
        }
      }
      throw last;
    },
    async createResponse(payload, signal) {
      const body = JSON.stringify(payload);
      const response = await authorized('/responses', { method: 'POST', body, signal, retryAuth: true });
      if (!response.ok) {
        const err = response._errorPayload || await readErrorPayload(response);
        try { response.dispose?.(); } catch (_) {}
        const code = err?.error?.code || err?.code || '';
        throw new Error('ChatGPT 直连请求失败（HTTP ' + response.status + (code ? ' ' + code : '') + '）');
      }
      return response;
    },
  };
}
