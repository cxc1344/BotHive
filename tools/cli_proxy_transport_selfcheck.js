#!/usr/bin/env node
// Offline regression on Linux with OpenSSL and the bundled Node generation:
//   node tools/cli_proxy_transport_selfcheck.js
// 127.0.0.2 is a reachable direct-route trap. All other sockets stay on 127.0.0.1.
// No real CLI, credentials, DNS lookup or changes to the system trust store.
'use strict';

const assert = require('node:assert/strict');
const { execFileSync } = require('node:child_process');
const fs = require('node:fs');
const http = require('node:http');
const https = require('node:https');
const net = require('node:net');
const os = require('node:os');
const path = require('node:path');
const { setTimeout: delay } = require('node:timers/promises');
const { fetchRouted, safeProxyName } = require('../app/src/main/assets/cli/bothive-http.js');

function runWithTemporaryCA() {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'bh-transport-'));
  try {
    execFileSync('openssl', ['req', '-x509', '-newkey', 'ec', '-pkeyopt', 'ec_paramgen_curve:P-256',
      '-nodes', '-days', '1', '-subj', '/CN=loopback-test', '-addext',
      'subjectAltName=IP:127.0.0.1,IP:127.0.0.2', '-keyout', 'test.key', '-out', 'test.crt'],
    { cwd: tmp, stdio: 'pipe', timeout: 10000 });
    // Node loads NODE_EXTRA_CA_CERTS at start; trust this certificate in the test process only.
    execFileSync(process.execPath, [__filename, '--fixture'], {
      cwd: tmp, stdio: 'inherit', timeout: 60000,
      env: { NODE_EXTRA_CA_CERTS: path.join(tmp, 'test.crt') },
    });
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
}

async function listen(server, host = '127.0.0.1') {
  await new Promise((resolve, reject) => {
    server.once('error', reject);
    server.listen(0, host, resolve);
  });
  return server.address().port;
}

function readBytes(socket, size, then) {
  let pending = Buffer.alloc(0);
  function onData(buf) {
    pending = Buffer.concat([pending, buf]);
    if (pending.length < size) return;
    socket.off('data', onData);
    assert.equal(pending.length, size);
    then(pending);
  }
  socket.on('data', onData);
}

async function fixture() {
  assert.equal(typeof http.setGlobalProxyFromEnv, 'function', 'Use the Node 24 runtime from the rootfs build');
  const keys = { cert: fs.readFileSync('test.crt'), key: fs.readFileSync('test.key') };
  let direct = 0;
  const trap = https.createServer(keys, (_req, res) => res.end('direct'));
  trap.on('connection', () => direct++);
  const targetPort = await listen(trap, '127.0.0.2');
  const target = '127.0.0.2:' + targetPort;
  const prefix = 'https://' + target;
  let requests = 0;
  const expected = Buffer.concat([Buffer.alloc(100000, 1), Buffer.alloc(60000, 2)]);
  const origin = https.createServer(keys, (req, res) => {
    requests++;
    assert.equal(req.headers['proxy-authorization'], undefined, 'proxy auth reached the origin');
    switch (req.url) {
      case '/json':
        res.writeHead(200, { 'content-type': 'application/json' });
        res.write('{"ok":');
        setTimeout(() => res.end('true}'), 40);
        break;
      case '/redirect':
        res.writeHead(302, { location: '/json' });
        res.end();
        break;
      case '/large':
        res.writeHead(200, { 'content-length': expected.length });
        res.write(expected.subarray(0, 100000));
        setTimeout(() => res.end(expected.subarray(100000)), 60);
        break;
      case '/broken':
      case '/stall':
        res.writeHead(200, { 'content-length': 10 });
        res.write('hi');
        if (req.url === '/broken') setTimeout(() => res.destroy(), 150);
        break;
      case '/empty':
        res.writeHead(204);
        res.end();
        break;
      default: assert.fail('unexpected path ' + req.url);
    }
  });

  function makeProxy(scheme) {
    if (scheme.startsWith('socks')) {
      return net.createServer(socket => {
        readBytes(socket, 3, greeting => {
          assert.deepEqual([...greeting], [5, 1, 0]);
          socket.write(Buffer.from([5, 0]));
          readBytes(socket, 10, connect => {
            assert.deepEqual([...connect.subarray(0, 8)], [5, 1, 0, 1, 127, 0, 0, 2]);
            assert.equal(connect.readUInt16BE(8), targetPort);
            socket.write(Buffer.from([5, 0, 0, 1, 127, 0, 0, 1, 1, 187]));
            origin.emit('connection', socket);
          });
        });
      });
    }
    const proxy = scheme === 'https' ? https.createServer(keys) : http.createServer();
    proxy.on('connect', (req, socket, head) => {
      assert.equal(req.url, target);
      assert.equal(req.headers['proxy-authorization'], 'Basic ' + Buffer.from('user:p@ss').toString('base64'));
      socket.write('HTTP/1.1 200 OK\r\n\r\n');
      if (head.length) socket.unshift(head);
      origin.emit('connection', socket);
    });
    return proxy;
  }

  async function exercise(scheme) {
    const proxy = makeProxy(scheme);
    const sockets = new Set();
    proxy.on('connection', socket => {
      sockets.add(socket);
      socket.on('close', () => sockets.delete(socket));
    });
    const port = await listen(proxy);
    const url = scheme + '://' + (scheme.startsWith('http') ? 'user:p%40ss@' : '') + '127.0.0.1:' + port;
    assert.equal(safeProxyName(url), scheme + '://127.0.0.1:' + port);
    const start = requests;
    async function test(name, check) {
      const ac = new AbortController();
      const deadline = setTimeout(() => ac.abort(), 5000);
      let response;
      try {
        response = await fetchRouted(prefix + '/' + name, { signal: ac.signal }, { url });
        assert.equal(response.status, name === 'empty' ? 204 : 200);
        await check(response, ac);
      } finally {
        clearTimeout(deadline);
        response?.dispose();
      }
    }
    try {
      await test('redirect', async r => {
        assert.equal(r.url, prefix + '/json');
        assert.deepEqual(await r.json(), { ok: true });
      });
      await test('large', async r => {
        // Deliberately leave the headers/body handoff idle. An unref'ed worker used to exit here.
        await delay(160);
        const chunks = [];
        for await (const bytes of r.body) chunks.push(bytes);
        assert.deepEqual(Buffer.concat(chunks), expected);
      });
      await test('broken', async r => {
        const reader = r.body.getReader();
        assert.equal((await reader.read()).done, false);
        await assert.rejects(reader.read(), /未切换直连/);
      });
      await test('stall', async (r, ac) => {
        const reader = r.body.getReader();
        assert.equal((await reader.read()).done, false);
        const pending = reader.read();
        ac.abort();
        await assert.rejects(pending, { name: 'AbortError' });
      });
      await test('stall', r => r.body.cancel());
      await test('empty', r => assert.equal(r.body, null));
      assert.equal(requests - start, 7);
      if (scheme === 'http') {
        const beforeRedirect = requests;
        // npm metadata and tarballs are fixed official URLs; a tunneled 302 is not even followed
        // to another path on the same origin, and must not cause a direct retry.
        await assert.rejects(fetchRouted(prefix + '/redirect',
          { exactUrl: true, signal: AbortSignal.timeout(5000) }, { url }),
        err => /未切换直连/.test(err.message));
        assert.equal(requests - beforeRedirect, 1, 'exact-url mode contacted the redirect destination');
        assert.equal(direct, 0, 'exact-url mode retried the destination outside its proxy');
        console.log('OK exact official URL in a configured proxy rejects 302 before contacting the destination');
      }
      for (let i = 0; sockets.size && i < 100; i++) await delay(10);
      assert.equal(sockets.size, 0, 'leftover proxy sockets');
    } finally {
      for (const s of sockets) s.destroy();
      await new Promise(resolve => proxy.close(resolve));
    }
    await assert.rejects(fetchRouted(prefix + '/json', { signal: AbortSignal.timeout(5000) }, { url }),
      err => /未切换直连/.test(err.message) && !/user|p%40ss|p@ss/.test(err.message));
    assert.equal(direct, 0, 'proxy failure bypassed the intended route');
    console.log('OK ' + scheme + ': tunnel, redirect, delayed stream, truncation, abort, cancel, empty, no fallback');
  }
  try {
    for (const scheme of ['http', 'https', 'socks5', 'socks5h']) await exercise(scheme);
    const bad = 'http://user:p%40ss@127.0.0.1:7890/sub?token=local-only';
    await assert.rejects(fetchRouted(prefix, {}, { url: bad }),
      err => /订阅链接/.test(err.message) && !/user|p%40ss|local-only/.test(err.message));
    assert.equal(direct, 0);
    console.log('OK invalid route rejected without direct fallback');
  } finally {
    trap.close();
    origin.close();
  }
}

if (process.argv[2] === '--fixture') fixture().catch(err => { console.error(err); process.exitCode = 1; });
else runWithTemporaryCA();
