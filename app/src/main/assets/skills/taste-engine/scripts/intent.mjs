#!/usr/bin/env node
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const dataPath = path.join(__dirname, '..', 'data', 'plain-talk.json');
const db = JSON.parse(fs.readFileSync(dataPath, 'utf-8'));

const args = process.argv.slice(2);
const cmd = args[0] || 'list';

function getArg(flag) {
  const idx = args.indexOf(flag);
  return idx !== -1 && args[idx + 1] ? args[idx + 1] : '';
}

function scoreEntry(entry, query) {
  const q = query.toLowerCase();
  let score = 0;
  const matchedTriggers = [];

  for (const t of entry.triggers) {
    const tl = t.toLowerCase();
    if (q.includes(tl)) {
      score += 10 + tl.length;
      matchedTriggers.push(t);
    } else {
      // partial 2-char n-gram overlap for Chinese / token overlap for English
      const tokens = tl.split(/\s+/).filter(Boolean);
      for (const tok of tokens) {
        if (tok.length >= 2 && q.includes(tok)) {
          score += 3;
          matchedTriggers.push(t);
        }
      }
      if (/[\u4e00-\u9fa5]/.test(tl) && tl.length >= 2) {
        let hits = 0;
        for (let i = 0; i < tl.length - 1; i++) {
          const bg = tl.slice(i, i + 2);
          if (q.includes(bg)) hits++;
        }
        if (hits > 0) {
          score += Math.min(hits, 3) * 2;   // fuzzy hint only — must never outrank an exact trigger
          if (!matchedTriggers.includes(t)) matchedTriggers.push(t);
        }
      }
    }
  }

  if (q.includes(entry.id.replace(/-/g, ' ')) || q.includes(entry.term.toLowerCase())) {
    score += 8;
  }
  return { score, matchedTriggers: [...new Set(matchedTriggers)] };
}

if (cmd === 'list') {
  console.log(`Taste Engine Plain-Talk Dictionary (${db.entries.length} entries):\n`);
  for (const e of db.entries) {
    console.log(`- [${e.id}] ${e.term} (${e.en}) -> ${e.load_ref}`);
  }
  process.exit(0);
}

if (cmd === 'find' || !cmd.startsWith('-')) {
  const q = getArg('--q') || args.slice(cmd === 'find' ? 1 : 0).join(' ');
  if (!q) {
    console.error('Usage: node scripts/intent.mjs find --q "看着有点土，切页面太生硬"');
    process.exit(1);
  }
  const ranked = db.entries
    .map((entry) => ({ entry, ...scoreEntry(entry, q) }))
    .filter((r) => r.score >= 8)   // one exact trigger scores ≥ 12; fuzzy-only noise scores < 8
    .sort((a, b) => b.score - a.score)
    .slice(0, 4);

  if (ranked.length === 0) {
    console.log(JSON.stringify({ query: q, matches: [], hint: 'No direct plain-talk trigger matched; load references/01-claude-aesthetic.md and references/02-bigtech-layouts.md by default.' }, null, 2));
    process.exit(0);
  }

  const out = {
    query: q,
    matches: ranked.map(({ entry, score, matchedTriggers }) => ({
      id: entry.id,
      term: entry.term,
      en: entry.en,
      score,
      matchedTriggers,
      say: entry.say,
      trap: entry.trap,
      pairs: entry.pairs,
      load_ref: entry.load_ref,
    })),
    recommended_refs: [...new Set(ranked.map((r) => r.entry.load_ref))],
  };
  console.log(JSON.stringify(out, null, 2));
  process.exit(0);
}

console.error(`Unknown command: ${cmd}. Use "find --q <text>" or "list".`);
process.exit(1);
