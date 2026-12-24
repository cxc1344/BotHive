'use strict';

// Routes bridge-owned downloads in a separate Node isolate. A broken proxy never prevents
// the app-local HTTP server from binding, and never becomes an unproxied network request.
const { Worker, isMainThread, workerData, parentPort } = require('node:worker_threads');
const http = require('node:http');

const ADDRESS_HINT = '代理须是 http://、https://、socks5:// 或 socks5h:// 的主机和端口，不是订阅链接，不能带路径、查询参数或片段';
const LOOPBACK = ['localhost', '127.0.0.1', '::1', '[::1]'];
const KEYS = ['HTTPS_PROXY', 'HTTP_PROXY', 'ALL_PROXY', 'NO_PROXY', 'https_proxy', 'http_proxy', 'all_proxy', 'no_proxy', 'NODE_USE_ENV_PROXY', 'NODE_OPTIONS'];

const DIAGNOSTIC_CODES = new Set([
  'ENOTFOUND','EAI_AGAIN','ECONNRESET','ECONNREFUSED','ETIMEDOUT','EPIPE','ENETUNREACH','EHOSTUNREACH',
  'UND_ERR_CONNECT_TIMEOUT','UND_ERR_HEADERS_TIMEOUT','UND_ERR_BODY_TIMEOUT','UND_ERR_SOCKET',
  'ERR_TLS_CERT_ALTNAME_INVALID','UNABLE_TO_VERIFY_LEAF_SIGNATURE','UNABLE_TO_GET_ISSUER_CERT_LOCALLY',
  'CERT_HAS_EXPIRED','DEPTH_ZERO_SELF_SIGNED_CERT','SELF_SIGNED_CERT_IN_CHAIN','MANIFEST_TIMEOUT',
]);
function networkCode(err) {
  // These are fixed enum values, not request URLs, proxy addresses, tokens or upstream text.
  const queue = [err];
  for (let i = 0; i < queue.length && i < 12; i++) {
    const e = queue[i];
    if (!e) continue;
    if (DIAGNOSTIC_CODES.has(e.code)) return e.code;
    if (e.name === 'TimeoutError') return 'MANIFEST_TIMEOUT';
    if (e.cause) queue.push(e.cause);
    if (Array.isArray(e.errors)) queue.push(...e.errors.slice(0, 3));
  }
  return '';
}

function parseProxy(value) {
  const text = String(value || '').trim();
  if (!text) return null;
  if (text.length > 2048 || /[\s\\\x00-\x1f\x7f]/.test(text) || !/^(https?|socks5h?):\/\/[^/?#]+\/?$/i.test(text))
    throw new Error(ADDRESS_HINT);
  let u;
  try {
    u = new URL(text);
    decodeURIComponent(u.username);
    decodeURIComponent(u.password);
  } catch (_) { throw new Error(ADDRESS_HINT); }
  if (!u.hostname || u.hostname.includes('%') || u.port === '0' ||
      /:\/\/[^/]*:\/?$/.test(text) || !['', '/'].includes(u.pathname)) throw new Error(ADDRESS_HINT);
  const scheme = u.protocol.slice(0, -1);
  const port = Number(u.port || (scheme === 'https' ? 443 : scheme === 'http' ? 80 : 1080));
  const host = u.hostname.replace(/^\[|\]$/g, '');
  return { text, scheme, host, port, address: scheme + '://' + u.hostname + ':' + port,
    // Node's SOCKS5 connector sends the original target hostname in the SOCKS request.
    node: text.replace(/^socks5h:/i, 'socks5:') };
}

function transport(url, bypass, forNode = false) {
  const p = parseProxy(url);
  if (!p) return {};
  const np = [...new Set(LOOPBACK.concat(String(bypass || '').split(',').map(x => x.trim()).filter(Boolean)))].join(',');
  const proxy = forNode ? p.node : p.text;
  return { HTTPS_PROXY: proxy, HTTP_PROXY: proxy, ALL_PROXY: proxy, https_proxy: proxy, http_proxy: proxy, all_proxy: proxy, NO_PROXY: np, no_proxy: np };
}

function workerCaEnv() {
  const env = {};
  for (const key of ['NODE_EXTRA_CA_CERTS', 'SSL_CERT_FILE']) {
    const value = process.env[key];
    if (typeof value === 'string' && value.startsWith('/') && !value.includes('\0') && value.length < 512)
      env[key] = value;
  }
  return env;
}

function safeProxyName(url) {
  try { return parseProxy(url)?.address || ''; }
  catch (_) { return '无效代理地址'; }
}

function httpsUrl(value, base) {
  const u = new URL(value, base);
  if (u.protocol !== 'https:' || u.username || u.password) throw new Error('只接受 HTTPS 服务');
  return u;
}

async function HTTPS(value, init) {
  let url = httpsUrl(value);
  let headers = new Headers(init.headers);
  const method = init.method || 'GET';
  for (let hops = 0; hops < 6; hops++) {
    const r = await fetch(url, {
      method, redirect: 'manual', headers, signal: init.signal,
      ...(init.body != null && method !== 'GET' && method !== 'HEAD' ? { body: init.body } : {}),
    });
    const location = r.headers.get('location');
    if (![301, 302, 303, 307, 308].includes(r.status) || !location) return r;
    await r.body?.cancel();
    if (init.exactUrl) throw new Error('此官方请求不允许重定向');
    const next = httpsUrl(location, url);
    if (next.origin !== url.origin) {
      headers = new Headers([...headers].filter(([k]) => k === 'user-agent' || k === 'accept'));
    }
    url = next;
  }
  throw new Error('重定向次数过多');
}

async function installWorkerDns() {
  try {
    const { pathToFileURL } = require('node:url');
    const dns = await import(pathToFileURL(require('node:path').join(__dirname, 'bothive-dns.mjs')).href);
    dns.installLookup({ resolvConf: '/etc/resolv.conf', hostsFile: '/etc/hosts' });
  } catch (_) { /* Native lookup stays in place if the guest resolver file is missing. */ }
}

async function worker() {
  const ac = new AbortController();
  const config = transport(workerData.url, workerData.noProxy, true);
  // Only documented Node support. If an old migrated Node can't route, stay offline.
  if (typeof http.setGlobalProxyFromEnv !== 'function') throw new Error('unsupported runtime');
  await installWorkerDns();
  const restore = http.setGlobalProxyFromEnv(config);
  try {
    const r = await HTTPS(workerData.target, {
      method: workerData.method, body: workerData.body, headers: workerData.headers,
      signal: ac.signal, exactUrl: workerData.exactUrl,
    });
    const reader = r.body?.getReader();
    parentPort.postMessage({ event: 'head', status: r.status, url: r.url, headers: [...r.headers], body: !!reader });
    if (!reader) return;
    // Backpressure: at most one outstanding read and one transferred chunk. A bare transferable
    // ReadableStream can hang forever if the worker dies while a receive is pending.
    await new Promise((resolve) => {
      let reading = false;
      const listen = async (m) => {
        if (m !== 'pull' || reading) return;
        reading = true;
        try {
          const { value, done } = await reader.read();
          if (done) {
            parentPort.postMessage({ event: 'end' });
            parentPort.off('message', listen);
            resolve();
          } else {
            const bytes = Uint8Array.from(value);
            parentPort.postMessage({ event: 'chunk', bytes }, [bytes.buffer]);
          }
        } catch (e) {
          parentPort.postMessage({ event: 'error', code: networkCode(e) });
          parentPort.off('message', listen);
          resolve();
        } finally { reading = false; }
      };
      parentPort.on('message', listen);
    });
  } finally {
    ac.abort();
    restore();
  }
}

/** Always call dispose after consuming the body, including errors and non-2xx responses. */
async function fetchRouted(value, init, route) {
  httpsUrl(value);
  const p = parseProxy(route.url);
  if (!p) {
    const r = await HTTPS(value, init);
    return response(r.status, r.url, r.headers, r.body, () => r.body?.cancel().catch(() => {}));
  }
  if (init.signal?.aborted) throw init.signal.reason;
  return new Promise((resolve, reject) => {
    const w = new Worker(__filename, {
      workerData: {
        target: String(value), headers: init.headers, url: p.text, noProxy: route.noProxy,
        exactUrl: init.exactUrl === true, method: init.method || 'GET',
        body: typeof init.body === 'string' ? init.body : undefined,
      },
      env: workerCaEnv(), // CA file paths only; never tokens or inherited proxy
    });
    let phase = 'headers';
    let controller;
    let onPull;
    const offline = code => Object.assign(
      new Error('请求未通过配置的代理，未切换直连。请检查代理协议、端口、证书和网络'),
      DIAGNOSTIC_CODES.has(code) ? { code } : {},
    );
    function stop(error) {
      if (phase === 'done') return;
      if (phase === 'headers') reject(error || offline());
      if (phase === 'body' && error && controller) controller.error(error);
      phase = 'done';
      onPull?.();
      onPull = null;
      init.signal?.removeEventListener('abort', cancel);
      void w.terminate().catch(() => {});
    }
    const cancel = () => stop(init.signal.reason || offline());
    const dispose = () => stop(offline());
    init.signal?.addEventListener('abort', cancel, { once: true });
    w.on('error', () => stop(offline()));
    w.once('exit', () => stop(offline()));
    w.on('message', (reply) => {
      if (phase === 'done') return;
      if (reply.event === 'head' && phase === 'headers') {
        phase = reply.body ? 'body' : 'no-body';
        const body = reply.body ? new ReadableStream({
          start(c) { controller = c; },
          pull() {
            if (phase !== 'body') return;
            return new Promise(r => { onPull = r; w.postMessage('pull'); });
          },
          cancel() { stop(); },
        }, { highWaterMark: 0 }) : null;
        resolve(response(reply.status, reply.url, new Headers(reply.headers), body, dispose));
        if (!body) stop();
      } else if (phase === 'body' && reply.event === 'chunk') {
        controller.enqueue(reply.bytes);
        onPull?.();
        onPull = null;
      } else if (phase === 'body' && reply.event === 'end') {
        controller.close();
        stop();
      } else stop(offline(reply.code));
    });
  });
}

function response(status, url, headers, body, dispose) {
  return {
    status, ok: status >= 200 && status < 300, url, headers, body, dispose,
    async json() {
      let n = 0;
      const chunks = [];
      for await (const bytes of body || []) {
        n += bytes.length;
        if (n > 8 * 1024 * 1024) throw new Error('服务响应过大');
        chunks.push(Buffer.from(bytes));
      }
      return JSON.parse(Buffer.concat(chunks).toString('utf8'));
    },
  };
}

module.exports = { ADDRESS_HINT, LOOPBACK, KEYS, parseProxy, transport, safeProxyName, fetchRouted, networkCode, workerCaEnv };
if (!isMainThread && workerData) worker().catch(e => parentPort.postMessage({ event: 'error', code: networkCode(e) }));
