import fs from 'node:fs';
import crypto from 'node:crypto';

export const REQUIRED_VIEWPORTS = ['360x800', '390x844', '768x1024', '1440x900'];
export const hash = (bytes) => crypto.createHash('sha256').update(bytes).digest('hex');
const isObject = (value) => value && typeof value === 'object' && !Array.isArray(value);
const string = (value, length) => typeof value === 'string' && value.trim().length > 0 && value.length <= length;
const permittedKeys = (value, allowed) => isObject(value) && Object.keys(value).every((key) => allowed.includes(key));

/** Deliberately data-only: not a Playwright script, no JavaScript eval, no navigation. */
export function readProof(file) {
  const raw = fs.readFileSync(file);
  if (raw.length > 16384) throw new Error('proof JSON must be at most 16 KiB');
  const proof = JSON.parse(raw.toString('utf8'));
  if (!permittedKeys(proof, ['label', 'action', 'expect', 'before']) || !string(proof.label, 120)) {
    throw new Error('proof must include a short label, action, expect and optional before');
  }
  const { action, expect, before } = proof;
  if (!permittedKeys(action, ['type', 'selector', 'key']) || !string(action.selector, 500)
      || !['click', 'press'].includes(action.type)
      || (action.type === 'press' ? !string(action.key, 40) : 'key' in action)) {
    throw new Error('proof action must be click or press with selector, and key only for press');
  }
  if (!permittedKeys(expect, ['selector', 'state', 'name', 'value'])
      || !string(expect.selector, 500) || !['visible', 'hidden', 'text', 'attribute'].includes(expect.state)
      || ('value' in expect) !== ['text', 'attribute'].includes(expect.state)
      || ('value' in expect && typeof expect.value !== 'string')
      || ('name' in expect) !== (expect.state === 'attribute')
      || ('name' in expect && !/^[a-z][\w:-]*$/i.test(expect.name))) {
    throw new Error('proof expect must specify a selector and state: visible, hidden, text, or attribute');
  }
  if (before !== undefined && (typeof before !== 'string' || !['text', 'attribute'].includes(expect.state)
      || (expect.state === 'text' ? before.trim() === expect.value.trim() : before === expect.value))) {
    throw new Error('optional before must be a different string for a text or attribute assertion');
  }
  return { ...proof, sha: hash(raw) };
}

export function previewFailure(stamp, sha, proofSha) {
  if (!stamp) return 'never previewed in a browser';
  if (stamp.sha !== sha) return 'edited after the last preview';
  if (stamp.schema !== 2 || !REQUIRED_VIEWPORTS.every((v) => stamp.viewportSizes?.includes(v)
      && stamp.reducedMotionChecked?.includes(v))) {
    return 'preview and reduced-motion checks must cover 360x800,390x844,768x1024,1440x900';
  }
  if (stamp.errors !== 0) return 'last preview did not pass';
  if (!REQUIRED_VIEWPORTS.every((v) => stamp.screenshotViewports?.includes(v))) {
    return 'preview must include screenshots at all four sizes — open and inspect them';
  }
  if ((stamp.proof?.sha ?? undefined) !== proofSha) return 'interaction proof is new, changed or missing; rerun QA';
  if (proofSha && !REQUIRED_VIEWPORTS.every((v) => ['normal', 'reduce'].every((motion) =>
      stamp.proof.results?.some((r) => r.viewport === v && r.motion === motion && r.ok && r.screenshot)))) {
    return 'interaction proof did not pass with screenshots at every size and motion setting';
  }
  return null;
}

export async function runProof(page, proof, viewport, motion, screenshot) {
  const { action, expect, before, label } = proof;
  const result = { label, viewport, motion, action, expect, ok: false };
  const control = page.locator(action.selector);
  const target = page.locator(expect.selector);
  const timeout = 3000;
  const observe = async () => {
    if (expect.state === 'visible' || expect.state === 'hidden') {
      return (await target.isVisible()) ? 'visible' : 'hidden';
    }
    if (!(await target.isVisible())) throw new Error('assertion target is not visible');
    if (expect.state === 'text') return (await target.innerText({ timeout })).trim();
    return target.getAttribute(expect.name, { timeout });
  };
  try {
    if (await control.count() !== 1) throw new Error('action selector must match exactly one element');
    if (!await control.isVisible()) throw new Error('action control is not visible');
    const wanted = expect.state === 'text' ? expect.value.trim() : (expect.value ?? expect.state);
    if (['visible', 'hidden'].includes(expect.state)) {
      result.before = await observe();
      if (result.before === wanted) throw new Error('expected visibility was already present before the action');
    } else if (before !== undefined) {
      result.before = await observe();
      if (result.before !== (expect.state === 'text' ? before.trim() : before)) throw new Error('initial state did not match before');
    } else if (await target.isVisible()) {
      result.before = await observe();
      if (result.before === wanted) throw new Error('expected state was already present before the action');
    }
    if (action.type === 'click') await control.click({ timeout });
    else await control.press(action.key, { timeout });
    if (expect.state === 'visible' || expect.state === 'hidden') {
      await target.waitFor({ state: expect.state, timeout });
      result.observed = await observe();
    } else {
      await target.waitFor({ state: 'visible', timeout });
      const deadline = Date.now() + timeout;
      do {
        result.observed = await observe();
        if (result.observed === wanted) break;
        await new Promise((resolve) => setTimeout(resolve, 50));
      } while (Date.now() < deadline);
    }
    if (result.observed !== wanted) {
      throw new Error('resulting state did not match expect');
    }
    if (screenshot) result.screenshot = await screenshot();
    result.ok = true;
  } catch (error) { result.error = String(error.message).split('\n')[0]; }
  return result;
}
