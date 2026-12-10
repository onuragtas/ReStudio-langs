#!/usr/bin/env node
// Reads the results of run.mjs (<dir>/<suite>.json) and prints a Markdown report:
// the feature × language table, the timings and the failed cases.
//
// Usage: node report.mjs [--baseline file] [--write-baseline file] [dir] [suite...]
//        (default: .quality, suites go dotnet php web)
// With --baseline, the exit code is 1 when a case fails that the baseline does not list (a regression),
// or when a suite has no result. The baseline is the list of the known failures, by suite.
import { readFileSync, existsSync, writeFileSync } from 'node:fs';
import { join, resolve, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';

const here = dirname(fileURLToPath(import.meta.url));
const argv = process.argv.slice(2);
const option = name => { const i = argv.indexOf(name); return i < 0 ? null : argv.splice(i, 2)[1]; };
const baselinePath = option('--baseline');
const writeBaselinePath = option('--write-baseline');
const [dirArg, ...names] = argv;
const dir = resolve(dirArg ?? join(here, '../../.quality'));
const wanted = names.length ? names : ['go', 'dotnet', 'php', 'web'];
const missing = wanted.filter(n => !existsSync(join(dir, `${n}.json`)));
const suites = wanted
  .filter(n => existsSync(join(dir, `${n}.json`)))
  .map(n => JSON.parse(readFileSync(join(dir, `${n}.json`), 'utf8')));

const features = [];
for (const s of suites) for (const c of s.cases) if (!features.includes(c.feature)) features.push(c.feature);
const order = ['definition', 'definition (library)', 'references', 'rename', 'rename (rejected)', 'hover', 'signatureHelp', 'completion', 'documentSymbol', 'workspaceSymbol', 'diagnostics', 'formatting'];
features.sort((a, b) => (order.indexOf(a) + 1 || 99) - (order.indexOf(b) + 1 || 99));

const cell = (s, f) => {
  const cs = s.cases.filter(c => c.feature === f);
  if (!cs.length) return '—';
  const p = cs.filter(c => c.pass).length;
  return `${p === cs.length ? '✅' : p === 0 ? '❌' : '⚠️'} ${p}/${cs.length}`;
};
const lines = [];
lines.push(`| Feature | ${suites.map(s => s.suite).join(' | ')} |`);
lines.push(`| --- | ${suites.map(() => '---').join(' | ')} |`);
for (const f of features) lines.push(`| ${f} | ${suites.map(s => cell(s, f)).join(' | ')} |`);
lines.push(`| **All** | ${suites.map(s => `**${s.summary.pass}/${s.summary.total}**`).join(' | ')} |`);
lines.push('');

const ms = v => (v == null ? '—' : v >= 10000 ? `${(v / 1000).toFixed(1)} s` : `${v} ms`);
lines.push('| Suite | Server | initialize | First open (ready) | Completion p50 / p95 (n) | Large file: lines, first diagnostics, error after edit |');
lines.push('| --- | --- | --- | --- | --- | --- |');
for (const s of suites) {
  const t = s.timings;
  const c = t.completion;
  const l = t.largeFile;
  // gopls puts JSON in serverInfo.version and Roslyn LS a class name in serverInfo.name. Show the command and a short version.
  const version = String(s.serverInfo?.version ?? '');
  const server = `${s.server.split(' ').find(w => !/^(php|node)$/.test(w.split('/').pop())).split('/').pop()}${version && version.length <= 24 ? ' ' + version : ''}`;
  lines.push(`| ${s.suite} | ${server} | ${ms(t.initializeMs)} | ${ms(t.firstOpenMs)} | ${c ? `${ms(c.p50)} / ${ms(c.p95)} (${c.n})` : '—'} | ${l ? `\`${l.file}\` ${l.lines}, ${ms(l.openMs)}, ${ms(l.errorAfterEditMs)}` : '—'} |`);
}
lines.push('');

lines.push('| Suite | Case | Feature | Result | Note |');
lines.push('| --- | --- | --- | --- | --- |');
const esc = t => String(t ?? '').replaceAll('|', '\\|').replace(/\s+/g, ' ');
for (const s of suites) for (const c of s.cases.filter(c => !c.pass)) {
  lines.push(`| ${s.suite} | ${c.id} | ${c.feature} | ${esc(c.fail.join('; ')).slice(0, 160)} | ${esc(c.note)} |`);
}
for (const s of suites) if (s.fatal) lines.push(`\n${s.suite}: FATAL ${s.fatal}`);
console.log(lines.join('\n'));

if (writeBaselinePath) {
  const known = Object.fromEntries(suites.map(s => [s.suite, s.cases.filter(c => !c.pass).map(c => c.id)]));
  writeFileSync(writeBaselinePath, JSON.stringify(known, null, 2) + '\n');
}
if (baselinePath) {
  const known = JSON.parse(readFileSync(baselinePath, 'utf8'));
  const regressions = [];
  for (const s of suites) for (const c of s.cases) if (!c.pass && !(known[s.suite] ?? []).includes(c.id)) regressions.push(`${s.suite}/${c.id}: ${c.fail.join('; ')}`);
  const fixed = [];
  for (const s of suites) for (const id of known[s.suite] ?? []) if (s.cases.find(c => c.id === id)?.pass) fixed.push(`${s.suite}/${id}`);
  if (fixed.length) console.log(`\nFixed since the baseline (remove them from it): ${fixed.join(', ')}`);
  if (missing.length) console.log(`\nNo result for: ${missing.join(', ')}`);
  if (regressions.length) console.log(`\nRegressions:\n${regressions.join('\n')}`);
  process.exit(regressions.length || missing.length ? 1 : 0);
}
