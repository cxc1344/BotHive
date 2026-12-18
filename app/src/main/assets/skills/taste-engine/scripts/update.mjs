#!/usr/bin/env node
/**
 * Taste Engine v3.5 — Official GitHub Auto-Updater (`update.mjs`)
 * Checks `cxc1344/taste-engine` on GitHub for newer releases/commits and updates automatically.
 *
 * Usage:
 *   node scripts/update.mjs              # Check & auto-update if a newer version exists
 *   node scripts/update.mjs --check      # Check only (no file changes)
 *   node scripts/update.mjs --resync     # Also re-run scripts/install.mjs --all after update
 *   node scripts/update.mjs --self-test  # Offline SemVer self-test for CI / npm test
 */
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { execSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const REPO = 'cxc1344/taste-engine';
const RAW_PKG_URL = `https://raw.githubusercontent.com/${REPO}/main/package.json`;
const RELEASE_API_URL = `https://api.github.com/repos/${REPO}/releases/latest`;
const TARBALL_URL = `https://codeload.github.com/${REPO}/tar.gz/refs/heads/main`;

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const repoRoot = path.resolve(__dirname, '../../..');
const repositoryPackage = path.join(repoRoot, 'package.json');
const inSourceTree = path.basename(path.dirname(__dirname)) === 'taste-engine'
  && path.basename(path.resolve(__dirname, '../..')) === 'skills'
  && fs.existsSync(repositoryPackage)
  && /^(?:@[^/]+\/)?taste-engine$/.test(JSON.parse(fs.readFileSync(repositoryPackage, 'utf8')).name);
const localPkgPath = inSourceTree ? repositoryPackage : path.resolve(__dirname, '../data/styles.json');
const cacheFile = path.join(os.homedir(), '.taste-engine-update-check.json');

const args = process.argv.slice(2);
const checkOnly = !inSourceTree || args.includes('--check');
const resync = args.includes('--resync');
const quiet = args.includes('--quiet');
const selfTest = args.includes('--self-test');

function cmpSemver(a, b) {
  const pa = String(a).replace(/^v/i, '').split('.').map((n) => parseInt(n, 10) || 0);
  const pb = String(b).replace(/^v/i, '').split('.').map((n) => parseInt(n, 10) || 0);
  for (let i = 0; i < 3; i++) {
    if ((pa[i] || 0) !== (pb[i] || 0)) return (pa[i] || 0) > (pb[i] || 0) ? 1 : -1;
  }
  return 0;
}

if (selfTest) {
  if (cmpSemver('3.5.0', '3.0.0') !== 1 || cmpSemver('3.5.0', '3.5.0') !== 0 || cmpSemver('2.9.1', '3.5.0') !== -1) {
    console.error('SemVer comparison failed!');
    process.exit(1);
  }
  const localVer = fs.existsSync(localPkgPath) ? JSON.parse(fs.readFileSync(localPkgPath, 'utf-8')).version : 'unknown';
  console.log(`Taste Engine Auto-Updater: OK (local v${localVer}, remote origin https://github.com/${REPO}).`);
  process.exit(0);
}

const localVersion = fs.existsSync(localPkgPath)
  ? JSON.parse(fs.readFileSync(localPkgPath, 'utf-8')).version
  : '0.0.0';

async function fetchRemoteVersion() {
  const headers = { 'User-Agent': `TasteEngine/${localVersion}`, 'Accept': 'application/vnd.github+json' };
  try {
    const rel = await fetch(RELEASE_API_URL, { headers, signal: AbortSignal.timeout(8000) });
    if (rel.ok) {
      const data = await rel.json();
      if (data.tag_name) return { version: data.tag_name.replace(/^v/i, ''), source: 'github-release', url: data.html_url };
    }
  } catch {}
  const raw = await fetch(RAW_PKG_URL, { headers, signal: AbortSignal.timeout(8000) });
  if (!raw.ok) throw new Error(`Unable to reach GitHub (${raw.status})`);
  const pkg = await raw.json();
  return { version: pkg.version, source: 'main-branch', url: `https://github.com/${REPO}` };
}

try {
  const remote = await fetchRemoteVersion();
  try {
    fs.writeFileSync(cacheFile, JSON.stringify({ checkedAt: Date.now(), localVersion, remoteVersion: remote.version }), 'utf-8');
  } catch {}

  const cmp = cmpSemver(remote.version, localVersion);
  if (cmp <= 0) {
    if (!quiet) console.log(`✓ Taste Engine is up to date (v${localVersion}).`);
    process.exit(0);
  }

  console.log(`↑ New Taste Engine release detected: v${localVersion} -> v${remote.version} (${remote.url})`);
  if (checkOnly) {
    console.log(inSourceTree ? 'Run node skills/taste-engine/scripts/update.mjs --resync to update.' : 'Standalone package: download the new release and replace this skill explicitly.');
    process.exit(0);
  }

  // Strategy A: Fast-forward git pull if inside a git repo
  if (fs.existsSync(path.join(repoRoot, '.git'))) {
    console.log('  Pulling latest official commits via git...');
    execSync('git pull --ff-only origin main', { cwd: repoRoot, stdio: 'inherit' });
  } else {
    // Strategy B: Download official GitHub main tarball & overwrite files
    console.log('  Downloading official tarball from GitHub...');
    const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'taste-update-'));
    const tgz = path.join(tmpDir, 'taste.tar.gz');
    const res = await fetch(TARBALL_URL, { signal: AbortSignal.timeout(20000) });
    if (!res.ok) throw new Error(`Tarball download failed: HTTP ${res.status}`);
    fs.writeFileSync(tgz, Buffer.from(await res.arrayBuffer()));
    execSync(`tar -xzf "${tgz}" --strip-components=1 -C "${repoRoot}"`, { stdio: 'inherit' });
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }

  if (resync && fs.existsSync(path.join(repoRoot, 'scripts/install.mjs'))) {
    console.log('  Re-syncing installed agent skill directories...');
    execSync('node scripts/install.mjs --all', { cwd: repoRoot, stdio: 'inherit' });
  }
  console.log(`\n✓ Successfully updated Taste Engine to v${remote.version}!`);
} catch (err) {
  if (!quiet) console.error(`Auto-update check skipped (${err.message}).`);
  process.exit(checkOnly ? 0 : 1);
}
