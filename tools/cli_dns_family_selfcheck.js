#!/usr/bin/env node
// Family-split DNS: AAAA refusal must not hide a working A answer. Offline UDP fixtures only.
'use strict';
const assert = require('node:assert/strict');
const dgram = require('node:dgram');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { pathToFileURL } = require('node:url');

const ROOT = path.join(__dirname, '../app/src/main/assets/cli/bothive-dns.mjs');

function readName(buf, offset) {
  const labels = [];
  let i = offset;
  while (i < buf.length) {
    const n = buf[i];
    if (n === 0) return { name: labels.join('.'), next: i + 1 };
    labels.push(buf.slice(i + 1, i + 1 + n).toString());
    i += n + 1;
  }
  return { name: labels.join('.'), next: i };
}

function reply(query, { rcode = 0, address = null, family = 4 } = {}) {
  const parsed = readName(query, 12);
  const qtype = query.readUInt16BE(parsed.next);
  const question = query.subarray(12, parsed.next + 4);
  const answer = address && ((family === 4 && qtype === 1) || (family === 6 && qtype === 28));
  const out = Buffer.alloc(12 + question.length + (answer ? 16 : 0));
  query.copy(out, 0, 0, 2);
  out[2] = 0x80 | (query[2] & 0x79);
  out[3] = 0x80 | rcode;
  out.writeUInt16BE(1, 4);
  out.writeUInt16BE(answer ? 1 : 0, 6);
  question.copy(out, 12);
  if (answer) {
    let n = 12 + question.length;
    out[n++] = 0xc0; out[n++] = 0x0c;
    out.writeUInt16BE(qtype, n); n += 2;
    out.writeUInt16BE(1, n); n += 2;
    out.writeUInt32BE(30, n); n += 4;
    out.writeUInt16BE(4, n); n += 2;
    address.split('.').forEach((p) => { out[n++] = Number(p); });
  }
  return out;
}

function serve(handler) {
  const sock = dgram.createSocket('udp4');
  return new Promise((resolve) => {
    sock.on('message', (msg, rinfo) => {
      const buf = handler(msg);
      if (buf) sock.send(buf, rinfo.port, rinfo.address);
    });
    sock.bind(0, '127.0.0.1', () => resolve(sock));
  });
}

async function main() {
  assert.equal(process.versions.node.split('.')[0], '24');
  const dns = await import(pathToFileURL(ROOT).href);
  const refuse = await serve((msg) => reply(msg, { rcode: 5 }));
  const answer = await serve((msg) => {
    const parsed = readName(msg, 12);
    const qtype = msg.readUInt16BE(parsed.next);
    if (qtype === 28) return reply(msg, { rcode: 5 });
    return reply(msg, { address: '203.0.113.10', family: 4 });
  });
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'bothive-dns-'));
  const resolv = path.join(dir, 'resolv.conf');
  fs.writeFileSync(resolv, `nameserver 127.0.0.1\n`);
  // Point both fixtures at the answering server by rewriting after we know ports:
  refuse.close();
  const lookup = dns.createLookup({ resolvConf: resolv, hostsFile: path.join(dir, 'hosts'), watch: false });
  // The answering socket is bound; rewrite resolv to that port via a custom Resolver.
  const port = answer.address().port;
  class PortResolver {
    constructor() { this.inner = new (require('node:dns').Resolver)({ timeout: 2000, tries: 2 }); }
    setServers() { this.inner.setServers([`127.0.0.1:${port}`]); }
    resolve4(name, cb) { this.inner.resolve4(name, cb); }
    resolve6(name, cb) { this.inner.resolve6(name, cb); }
  }
  lookup.close();
  const split = dns.createLookup({ resolvConf: resolv, hostsFile: path.join(dir, 'hosts'), watch: false, Resolver: PortResolver });
  const v4 = await split.resolve('api.openai.com', { family: 4, all: true });
  assert.equal(v4[0].address, '203.0.113.10');
  const both = await split.resolve('api.openai.com', { family: 0, all: true });
  assert.ok(both.some((row) => row.family === 4 && row.address === '203.0.113.10'), JSON.stringify(both));
  split.close();
  answer.close();

  const first = await serve((msg) => reply(msg, { rcode: 5 }));
  const second = await serve((msg) => reply(msg, { address: '198.51.100.20', family: 4 }));
  fs.writeFileSync(resolv, 'nameserver 127.0.0.1\nnameserver 127.0.0.2\n');
  class FallbackResolver {
    constructor() {
      this.inner = new (require('node:dns').Resolver)({ timeout: 2000, tries: 2 });
      this.servers = [];
    }
    setServers(list) {
      this.servers = list;
      this.inner.setServers(list.map((s) => `127.0.0.1:${s === '127.0.0.2' ? second.address().port : first.address().port}`));
    }
    resolve4(name, cb) { this.inner.resolve4(name, cb); }
    resolve6(name, cb) { this.inner.resolve6(name, cb); }
  }
  const refused = dns.createLookup({ resolvConf: resolv, hostsFile: path.join(dir, 'missing-hosts'), watch: false, Resolver: FallbackResolver });
  const recovered = await refused.resolve('chatgpt.com', { family: 4, all: true });
  assert.equal(recovered[0].address, '198.51.100.20');
  refused.close();
  first.close();
  second.close();
  fs.rmSync(dir, { recursive: true, force: true });
  console.log('family-split DNS AAAA refusal and EREFUSED fallback OK');
}
main().catch((e) => { console.error(e); process.exit(1); });
