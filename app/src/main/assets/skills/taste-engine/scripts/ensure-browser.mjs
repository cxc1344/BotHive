#!/usr/bin/env node
/** Makes sure Playwright + Chromium exist (installs into ~/.cache/taste-engine if missing). Exit 0 = ready.
 *  node ensure-browser.mjs            install if needed
 *  node ensure-browser.mjs --path     print the directory to add to NODE_PATH */
import fs from 'node:fs'; import os from 'node:os'; import path from 'node:path';
import { createRequire } from 'node:module'; import { execFileSync, execSync } from 'node:child_process';
export const CACHE = path.join(os.homedir(), '.cache', 'taste-engine');
export function resolvePlaywright() {
  const req = createRequire(import.meta.url);
  const roots = ['', path.join(CACHE, 'node_modules') + path.sep];
  try { roots.push(execSync('npm root -g', { encoding: 'utf8', stdio: ['ignore', 'pipe', 'ignore'] }).trim() + path.sep); } catch {}
  for (const r of roots) for (const m of ['playwright', 'playwright-core']) { try { return req(r + m); } catch {} }
  return null;
}
export function launchChromium(pw, options = {}) {
  const executablePath = process.env.TASTE_CHROMIUM;
  return pw.chromium.launch(executablePath ? { ...options, executablePath } : options);
}
async function canLaunch(pw) { try { const b = await launchChromium(pw); await b.close(); return true; } catch { return false; } }
export async function ensure({ quiet = false } = {}) {
  const log = (m) => { if (!quiet) console.error('[taste-engine] ' + m); };
  let pw = resolvePlaywright();
  if (!pw) {
    log('Playwright missing — installing into ' + CACHE + ' (one-off, ~1 min)…');
    fs.mkdirSync(CACHE, { recursive: true });
    if (!fs.existsSync(path.join(CACHE, 'package.json'))) fs.writeFileSync(path.join(CACHE, 'package.json'), '{"private":true}');
    execFileSync(process.platform === 'win32' ? 'npm.cmd' : 'npm', ['i', '--prefix', CACHE, 'playwright', '--no-audit', '--no-fund'], { stdio: quiet ? 'ignore' : 'inherit' });
    pw = resolvePlaywright();
  }
  if (!pw) throw new Error('could not install playwright (offline? install it manually: npm i -D playwright)');
  if (!(await canLaunch(pw))) {
    if (process.env.TASTE_CHROMIUM) throw new Error('Cannot launch the browser at TASTE_CHROMIUM. Check its path and runtime dependencies.');
    log('Chromium missing — downloading (one-off)…');
    const cli = path.join(CACHE, 'node_modules', '.bin', process.platform === 'win32' ? 'playwright.cmd' : 'playwright');
    try { execFileSync(fs.existsSync(cli) ? cli : (process.platform === 'win32' ? 'npx.cmd' : 'npx'), fs.existsSync(cli) ? ['install', 'chromium'] : ['playwright', 'install', 'chromium'], { stdio: quiet ? 'ignore' : 'inherit' }); } catch {}
    if (!(await canLaunch(pw))) throw new Error('Chromium still cannot launch. If the sandbox lacks it, run `npx playwright install --with-deps chromium`.');
  }
  return pw;
}
if (import.meta.url === 'file://' + process.argv[1] || process.argv[1]?.endsWith('ensure-browser.mjs')) {
  if (process.argv.includes('--path')) { console.log(path.join(CACHE, 'node_modules')); process.exit(0); }
  ensure().then(() => { console.log('ensure-browser: OK'); }).catch((e) => { console.error('ensure-browser: ' + e.message); process.exit(1); });
}
