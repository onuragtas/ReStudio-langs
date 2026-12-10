#!/usr/bin/env node
// Runs one quality suite: starts one language server on a real project, runs each case,
// compares the answer with the expected result, and measures the timings.
// The runner does not change files on the disk. A case that edits a document sends
// didChange and then sends the original text again.
//
// Usage: node run.mjs <suite.json> [out-dir] [--only id,id]
// Output: <out-dir>/<suite>.json (results), <out-dir>/<suite>.trace.jsonl (LSP traffic)
// and <out-dir>/<suite>.stderr.log (the last 20 kB of the server stderr).
import { readFileSync, mkdirSync, writeFileSync, existsSync } from 'node:fs';
import { resolve, dirname, join, basename, extname } from 'node:path';
import { pathToFileURL, fileURLToPath } from 'node:url';
import { LspClient, ok, sleep, clientCapabilities } from './lsp-client.mjs';
import { PhpactorRelint } from './phpactor-relint.mjs';

const args = process.argv.slice(2);
const onlyIdx = args.indexOf('--only');
const only = onlyIdx >= 0 ? new Set(args.splice(onlyIdx, 2)[1].split(',')) : null;
const [suitePath, outArg] = args;
const here = dirname(fileURLToPath(import.meta.url));
const suite = JSON.parse(readFileSync(suitePath, 'utf8'));
const outDir = resolve(outArg ?? join(here, '../../.quality'));
mkdirSync(outDir, { recursive: true });
const real = resolve(here, '../../testdata/real');
const root = resolve(real, suite.root);
if (!existsSync(root)) {
  console.error(`missing project ${root}: run tools/quality/fetch.sh first`);
  process.exit(2);
}
const rootUri = pathToFileURL(root).href;

const subst = v => JSON.parse(JSON.stringify(v ?? null)
  .replaceAll('${rootUri}', rootUri).replaceAll('${root}', root).replaceAll('${home}', process.env.HOME));
for (const k of ['command', 'initializationOptions', 'afterInit', 'settings', 'env']) if (suite[k] !== undefined) suite[k] = subst(suite[k]);

// ---------- documents ----------
const docs = new Map(); // rel path -> { uri, text, version, open }
function doc(rel) {
  let d = docs.get(rel);
  if (!d) {
    const path = resolve(root, rel);
    // An editor does not put the byte order mark in the document text. Remove it as the IDE does.
    d = { rel, path, uri: pathToFileURL(path).href, text: readFileSync(path, 'utf8').replace(/^\uFEFF/, ''), version: 0, open: false };
    docs.set(rel, d);
  }
  return d;
}
function languageId(rel) {
  const ext = extname(rel).slice(1);
  return suite.languageIds?.[ext] ?? suite.languageId;
}
function positionIn(text, at, rel) {
  if (at.line !== undefined) return { line: at.line - 1, character: at.character ?? 0 };
  let idx = -1;
  for (let i = 0; i < (at.occurrence ?? 1); i++) {
    idx = text.indexOf(at.find, idx + 1);
    if (idx < 0) throw new Error(`case error: "${at.find}" (occurrence ${at.occurrence ?? 1}) not found in ${rel}`);
  }
  idx += at.offset ?? 0;
  const before = text.slice(0, idx).split('\n');
  return { line: before.length - 1, character: before[before.length - 1].length };
}
function lineText(uriOrPath, line) {
  try {
    const p = uriOrPath.startsWith('file:') ? fileURLToPath(uriOrPath) : uriOrPath;
    return readFileSync(p, 'utf8').split('\n')[line] ?? '';
  } catch { return ''; }
}
const rel = uri => {
  if (!uri) return null;
  try {
    const p = fileURLToPath(uri);
    return p.startsWith(root + '/') ? p.slice(root.length + 1) : p.replace(process.env.HOME, '~');
  } catch { return uri; }
};

// ---------- server ----------
const env = { ...process.env, ...(suite.env ?? {}) };
const tracePath = join(outDir, `${suite.name}.trace.jsonl`);
// clientRelint: the runner does what the PHP plugin does for Phpactor (PhpactorRelint): it sends didSave for the open
// documents whose lint the server discarded.
const relint = suite.clientRelint ? new PhpactorRelint() : null;
const client = new LspClient({ command: suite.command, cwd: root, env, tracePath, settings: suite.settings, rootUri, observer: relint && (m => relint.observe(m)) });
const relintTimer = relint && setInterval(() => {
  const uri = relint.next();
  if (uri && !client.exited) client.notify('textDocument/didSave', { textDocument: { uri } });
}, 500);

async function open(rel) {
  const d = doc(rel);
  if (d.open) return d;
  d.version = 1;
  client.notify('textDocument/didOpen', { textDocument: { uri: d.uri, languageId: languageId(rel), version: 1, text: d.text } });
  d.open = true;
  d.changedAt = Date.now();
  return d;
}
// Sends the new text of an open document. When the server accepts incremental changes, the runner sends one range
// change, as the IDE (LSP4IJ) does. Otherwise it sends the full text.
function change(d, text) {
  const sync = typeof caps.textDocumentSync === 'number' ? caps.textDocumentSync : caps.textDocumentSync?.change;
  const old = d.current ?? d.text;
  let change = { text };
  if (sync === 2) {
    let a = 0;
    while (a < old.length && a < text.length && old[a] === text[a]) a++;
    let b = 0;
    while (b < old.length - a && b < text.length - a && old[old.length - 1 - b] === text[text.length - 1 - b]) b++;
    change = { range: { start: positionAt(old, a), end: positionAt(old, old.length - b) }, text: text.slice(a, text.length - b) };
  }
  client.notify('textDocument/didChange', { textDocument: { uri: d.uri, version: ++d.version }, contentChanges: [change] });
  d.current = text;
  d.changedAt = Date.now();
}
function positionAt(text, offset) {
  const before = text.slice(0, offset).split('\n');
  return { line: before.length - 1, character: before[before.length - 1].length };
}
// Returns the text with `insert` put at the position of `at`, and the position at the end of the inserted text.
function edited(d, at, insert, replace = 0) {
  const p = positionIn(d.text, at, d.rel);
  const lines = d.text.split('\n');
  const line = lines[p.line];
  lines[p.line] = line.slice(0, p.character) + insert + line.slice(p.character + replace);
  const typed = insert.split('\n');
  const end = { line: p.line + typed.length - 1, character: (typed.length === 1 ? p.character : 0) + typed[typed.length - 1].length };
  return { text: lines.join('\n'), end };
}

const locs = r => (r == null ? [] : Array.isArray(r) ? r : [r]).map(l => {
  const uri = l.uri ?? l.targetUri;
  const range = l.targetSelectionRange ?? l.range ?? l.targetRange;
  return { file: rel(uri), uri, line: range?.start?.line };
});
const editsOf = we => {
  const out = new Map();
  for (const [uri, e] of Object.entries(we?.changes ?? {})) out.set(rel(uri), (out.get(rel(uri)) ?? 0) + e.length);
  for (const dc of we?.documentChanges ?? []) {
    if (dc.textDocument) out.set(rel(dc.textDocument.uri), (out.get(rel(dc.textDocument.uri)) ?? 0) + (dc.edits?.length ?? 0));
    else if (dc.kind === 'rename') out.set(`${rel(dc.oldUri)} -> ${rel(dc.newUri)}`, 1);
  }
  return out;
};
const fileMatches = (actual, want) => actual != null && (want.startsWith('re:') ? new RegExp(want.slice(3)).test(actual) : actual === want || actual.endsWith('/' + want));

// Waits for diagnostics of the document after its last change. Pull servers get a textDocument/diagnostic request.
async function diagnosticsOf(d, { timeoutMs = 60000, quietMs = suite.diagnosticsQuietMs ?? 1500 } = {}) {
  const t = Date.now();
  if (caps.diagnosticProvider) {
    const until = Date.now() + timeoutMs;
    let r;
    // A pull server can answer with an empty report while it loads the project. Ask again until the answer is stable.
    do {
      r = ok(await client.request('textDocument/diagnostic', { textDocument: { uri: d.uri } }, timeoutMs));
      if (r?.kind !== 'unchanged') break;
      await sleep(500);
    } while (Date.now() < until);
    return { mode: 'pull', ms: Date.now() - t, items: r?.items ?? [] };
  }
  const until = Date.now() + timeoutMs;
  while (Date.now() < until) {
    const p = client.diagnostics.get(d.uri);
    if (p && p.at >= d.changedAt && (p.version == null || p.version >= d.version)) break;
    await sleep(50);
  }
  const first = client.diagnostics.get(d.uri);
  if (!first || first.at < d.changedAt) return { mode: 'push', ms: null, items: [], timeout: true };
  const firstMs = first.at - d.changedAt;
  // Some servers publish twice (type check, then analyzers). Wait for a quiet period.
  let last = first.at;
  while (Date.now() - last < quietMs && Date.now() < until) {
    await sleep(100);
    last = client.diagnostics.get(d.uri).at;
  }
  return { mode: 'push', ms: firstMs, items: client.diagnostics.get(d.uri).items };
}

const severity = { error: 1, warning: 2, information: 3, hint: 4 };

// ---------- cases ----------
async function runCase(c) {
  const d = await open(c.file);
  const td = { uri: d.uri };
  const pos = c.at ? positionIn(d.text, c.at, c.file) : null;
  const e = c.expect ?? {};
  const fail = [];
  let actual;
  switch (c.kind) {
    case 'definition':
    case 'typeDefinition':
    case 'implementation': {
      const l = locs(ok(await client.request(`textDocument/${c.kind}`, { textDocument: td, position: pos })));
      actual = l.slice(0, 5).map(x => ({ file: x.file, line: x.line + 1, text: lineText(x.uri, x.line).trim().slice(0, 100) }));
      if (!l.length) fail.push('no target');
      if (e.count !== undefined && l.length !== e.count) fail.push(`count ${l.length} != ${e.count}`);
      if (e.minCount !== undefined && l.length < e.minCount) fail.push(`count ${l.length} < ${e.minCount}`);
      if (e.file) {
        const hit = l.find(x => fileMatches(x.file, e.file) && (!e.lineContains || lineText(x.uri, x.line).includes(e.lineContains)));
        if (!hit) fail.push(`no target in ${e.file}${e.lineContains ? ` at a line with "${e.lineContains}"` : ''}`);
      }
      for (const f of e.files ?? []) if (!l.some(x => fileMatches(x.file, f))) fail.push(`no target in ${f}`);
      break;
    }
    case 'references': {
      const l = locs(ok(await client.request('textDocument/references', { textDocument: td, position: pos, context: { includeDeclaration: e.includeDeclaration ?? true } })));
      const files = [...new Set(l.map(x => x.file))];
      actual = { count: l.length, files: files.slice(0, 12) };
      if (e.minCount !== undefined && l.length < e.minCount) fail.push(`count ${l.length} < ${e.minCount}`);
      if (e.count !== undefined && l.length !== e.count) fail.push(`count ${l.length} != ${e.count}`);
      for (const f of e.files ?? []) if (!files.some(x => fileMatches(x, f))) fail.push(`missing ${f}`);
      break;
    }
    case 'rename': {
      const r = ok(await client.request('textDocument/rename', { textDocument: td, position: pos, newName: c.newName }));
      const m = editsOf(r);
      const files = [...m.keys()];
      const total = [...m.values()].reduce((a, b) => a + b, 0);
      actual = { edits: total, files };
      if (!r) fail.push('no edit');
      for (const f of e.files ?? []) if (!files.some(x => fileMatches(x, f))) fail.push(`missing ${f}`);
      if (e.exactFiles && files.length !== e.files.length) fail.push(`${files.length} files, want ${e.files.length}`);
      if (e.minEdits !== undefined && total < e.minEdits) fail.push(`edits ${total} < ${e.minEdits}`);
      if (e.edits !== undefined && total !== e.edits) fail.push(`edits ${total} != ${e.edits}`);
      const outside = files.filter(f => f.startsWith('/') || f.startsWith('~') || /(^|\/)(vendor|node_modules)\//.test(f));
      if (outside.length) fail.push(`edits outside the project sources: ${outside.slice(0, 3).join(', ')}`);
      break;
    }
    case 'renameRejected': {
      // The server must refuse: prepareRename gives null or an error, or rename gives no edit.
      const prep = await client.request('textDocument/prepareRename', { textDocument: td, position: pos });
      const ren = await client.request('textDocument/rename', { textDocument: td, position: pos, newName: c.newName ?? 'Renamed' });
      const files = ren.result ? [...editsOf(ren.result).keys()] : [];
      actual = { prepareRename: prep.error ? { error: prep.error.message?.slice(0, 120) } : prep.timeout ? 'timeout' : prep.result, rename: ren.error ? { error: ren.error.message?.slice(0, 120) } : { files } };
      const prepRejects = prep.error || prep.result == null;
      const renRejects = ren.error || !files.length;
      if (!prepRejects && !renRejects) fail.push('server accepts the rename');
      else if (!renRejects) fail.push(`prepareRename rejects, but rename edits ${files.length} files`);
      break;
    }
    case 'hover': {
      const r = ok(await client.request('textDocument/hover', { textDocument: td, position: pos }));
      const v = r?.contents;
      const s = typeof v === 'string' ? v : Array.isArray(v) ? v.map(x => x.value ?? x).join('\n') : v?.value ?? '';
      actual = s.replace(/\s+/g, ' ').slice(0, 200);
      if (!s) fail.push('empty hover');
      for (const w of e.contains ?? []) if (!s.includes(w)) fail.push(`no "${w}"`);
      break;
    }
    case 'signatureHelp': {
      let p = pos, restore = false;
      if (c.type) { const x = edited(d, c.at, c.type); change(d, x.text); p = x.end; restore = true; }
      try {
        const r = ok(await client.request('textDocument/signatureHelp', { textDocument: td, position: p, context: { triggerKind: 1, isRetrigger: false } }));
        const sig = r?.signatures?.[r.activeSignature ?? 0];
        actual = { label: sig?.label?.slice(0, 160), activeParameter: r?.activeParameter ?? sig?.activeParameter };
        if (!sig) fail.push('no signature');
        for (const w of e.contains ?? []) if (!sig?.label?.includes(w)) fail.push(`no "${w}"`);
      } finally { if (restore) change(d, d.text); }
      break;
    }
    case 'completion': {
      let p = pos, restore = false;
      if (c.type) { const x = edited(d, c.at, c.type); change(d, x.text); p = x.end; restore = true; }
      // cursorBack moves the cursor back from the end of the typed text, for example into a pair of quotes.
      if (c.cursorBack) p = { line: p.line, character: p.character - c.cursorBack };
      try {
        let items = [], attempts = 0;
        for (; attempts < (c.retries ?? 3); attempts++) {
          if (attempts) await sleep(1500);
          const r = ok(await client.request('textDocument/completion', { textDocument: td, position: p, context: { triggerKind: 1 } }));
          items = Array.isArray(r) ? r : r?.items ?? [];
          const labels = items.map(i => i.label?.label ?? i.label);
          if ((e.labels ?? []).every(w => labels.includes(w)) && items.length) break;
        }
        const labels = items.map(i => i.label?.label ?? i.label);
        actual = { count: items.length, attempts: attempts + 1, sample: labels.slice(0, 8) };
        if (!items.length) fail.push('empty list');
        for (const w of e.labels ?? []) if (!labels.includes(w)) fail.push(`no "${w}"`);
        for (const w of e.notLabels ?? []) if (labels.includes(w)) fail.push(`unexpected "${w}"`);
        // additionalEdit: the item with this label adds an import, as the IDE applies it after the user selects the item.
        if (e.additionalEdit) {
          const item = items.find(i => (i.label?.label ?? i.label) === e.additionalEdit.label);
          const edits = (item?.additionalTextEdits ?? []).map(x => x.newText).join('');
          if (item && !edits.includes(e.additionalEdit.contains)) fail.push(`no additional edit with "${e.additionalEdit.contains}"`);
        }
      } finally { if (restore) change(d, d.text); }
      break;
    }
    case 'documentSymbol': {
      const r = ok(await client.request('textDocument/documentSymbol', { textDocument: td })) ?? [];
      const names = [];
      const walk = l => { for (const s of l) { names.push(s.name); walk(s.children ?? []); } };
      walk(r);
      actual = { count: names.length, sample: names.slice(0, 10) };
      for (const w of e.names ?? []) if (!names.some(n => n === w || n.startsWith(w + '(') || n.startsWith(w + ' :'))) fail.push(`no "${w}"`);
      if (e.minCount !== undefined && names.length < e.minCount) fail.push(`count ${names.length} < ${e.minCount}`);
      break;
    }
    case 'workspaceSymbol': {
      const r = ok(await client.request('workspace/symbol', { query: c.query })) ?? [];
      const hits = r.map(s => ({ name: s.name, file: rel(s.location?.uri) }));
      actual = { count: hits.length, sample: hits.slice(0, 6) };
      const want = hits.find(h => h.name === e.name && (!e.file || fileMatches(h.file, e.file)));
      if (!want) fail.push(`no ${e.name}${e.file ? ` in ${e.file}` : ''}`);
      break;
    }
    case 'diagnostics': {
      let restore = false;
      if (c.edit) { change(d, edited(d, c.edit.at, c.edit.insert, c.edit.replace ?? 0).text); restore = true; }
      try {
        const r = await diagnosticsOf(d, { timeoutMs: c.timeoutMs ?? 60000 });
        const sev = e.severity ? severity[e.severity] : 1;
        const items = r.items.filter(x => (x.severity ?? 1) <= sev);
        actual = { mode: r.mode, ms: r.ms, count: items.length, messages: items.slice(0, 4).map(x => `${x.range.start.line + 1}: ${x.code ? `[${x.code?.value ?? x.code}] ` : ''}${String(x.message).replace(/\s+/g, ' ').slice(0, 110)}`) };
        // Some servers (vtsls) publish nothing for a file without problems. The suite says so with publishesEmpty: false.
        if (r.timeout && (suite.publishesEmpty ?? true)) fail.push('no diagnostics published');
        else if (r.timeout && (e.minCount || e.messages || e.codes || e.line !== undefined)) fail.push('no diagnostics published');
        if (e.count !== undefined && items.length !== e.count) fail.push(`count ${items.length} != ${e.count}`);
        if (e.minCount !== undefined && items.length < e.minCount) fail.push(`count ${items.length} < ${e.minCount}`);
        for (const w of e.messages ?? []) if (!items.some(x => String(x.message).includes(w))) fail.push(`no message with "${w}"`);
        for (const w of e.codes ?? []) if (!items.some(x => String(x.code?.value ?? x.code) === w)) fail.push(`no code ${w}`);
        if (e.line !== undefined && !items.some(x => x.range.start.line + 1 === e.line)) fail.push(`nothing on line ${e.line}`);
      } finally {
        if (restore) { change(d, d.text); }
      }
      break;
    }
    case 'formatting': {
      let restore = false;
      if (c.edit) { change(d, edited(d, c.edit.at, c.edit.insert, c.edit.replace ?? 0).text); restore = true; }
      try {
        const r = ok(await client.request('textDocument/formatting', { textDocument: td, options: { tabSize: c.tabSize ?? 4, insertSpaces: c.insertSpaces ?? true } }));
        const n = Array.isArray(r) ? r.length : 0;
        actual = { edits: n, sample: (r ?? []).slice(0, 2).map(x => ({ line: x.range.start.line + 1, newText: x.newText.slice(0, 40) })) };
        if (e.edits !== undefined && n !== e.edits) fail.push(`edits ${n} != ${e.edits}`);
        if (e.minEdits !== undefined && n < e.minEdits) fail.push(`edits ${n} < ${e.minEdits}`);
      } finally { if (restore) change(d, d.text); }
      break;
    }
    default:
      throw new Error(`case error: unknown kind ${c.kind}`);
  }
  return { pass: fail.length === 0, fail, actual };
}

// ---------- timings ----------
const pct = (a, p) => { if (!a.length) return null; const s = [...a].sort((x, y) => x - y); return s[Math.min(s.length - 1, Math.ceil(p / 100 * s.length) - 1)]; };

async function measureCompletion(spec) {
  const samples = [];
  for (let i = 0; i < (spec.runs ?? 20); i++) {
    for (const pt of spec.points) {
      const d = await open(pt.file);
      const x = edited(d, pt.at, pt.type ?? '');
      change(d, x.text);
      const t = Date.now();
      const r = await client.request('textDocument/completion', { textDocument: { uri: d.uri }, position: x.end, context: { triggerKind: 1 } }, 30000);
      if (!r.timeout && !r.error) samples.push(Date.now() - t);
      change(d, d.text);
      await sleep(100);
    }
  }
  return { n: samples.length, p50: pct(samples, 50), p95: pct(samples, 95), max: Math.max(...samples) };
}

async function measureLargeFile(spec) {
  const d = await open(spec.file);
  const lines = d.text.split('\n').length;
  const first = await diagnosticsOf(d, { timeoutMs: (suite.publishesEmpty ?? true) ? 120000 : 15000, quietMs: 0 });
  // Put an error in the file and measure until the error shows.
  const x = edited(d, spec.errorAt, spec.errorInsert);
  change(d, x.text);
  const t = Date.now();
  let afterEdit = null;
  if (caps.diagnosticProvider) {
    const until = Date.now() + 120000;
    while (Date.now() < until) {
      const r = await client.request('textDocument/diagnostic', { textDocument: { uri: d.uri } }, 120000);
      if ((r.result?.items ?? []).some(i => (i.severity ?? 1) === 1)) { afterEdit = Date.now() - t; break; }
      await sleep(100);
    }
  } else {
    const until = Date.now() + 120000;
    while (Date.now() < until) {
      const p = client.diagnostics.get(d.uri);
      if (p && p.at >= t && p.items.some(i => (i.severity ?? 1) === 1)) { afterEdit = p.at - t; break; }
      await sleep(25);
    }
  }
  change(d, d.text);
  return { file: spec.file, lines, openMs: first.ms, errorAfterEditMs: afterEdit };
}

// ---------- main ----------
let caps = {};
const out = { suite: suite.name, project: suite.project, server: suite.command.join(' ').replace(process.env.HOME, '~'), startedAt: new Date().toISOString(), timings: {}, cases: [] };
try {
  const t0 = Date.now();
  const init = ok(await client.request('initialize', {
    processId: process.pid, rootUri, rootPath: root, locale: suite.locale ?? 'en',
    workspaceFolders: [{ uri: rootUri, name: basename(root) }],
    initializationOptions: suite.initializationOptions ?? {},
    capabilities: clientCapabilities,
  }, suite.initTimeoutMs ?? 120000));
  caps = init.capabilities ?? {};
  out.serverInfo = init.serverInfo ?? null;
  out.timings.initializeMs = Date.now() - t0;
  client.notify('initialized', {});
  if (suite.settings) client.notify('workspace/didChangeConfiguration', { settings: suite.settings });
  for (const n of suite.afterInit ?? []) client.notify(n.method, n.params);

  // First open: open one file and ask for a definition until the server answers with a target.
  const rp = suite.ready;
  const d = await open(rp.file);
  const pos = positionIn(d.text, rp.at, rp.file);
  const until = Date.now() + (suite.readyTimeoutMs ?? 180000);
  let ready = false;
  while (Date.now() < until) {
    const r = await client.request('textDocument/definition', { textDocument: { uri: d.uri }, position: pos }, 30000);
    if (!r.error && !r.timeout && locs(r.result).length) { ready = true; break; }
    await sleep(500);
  }
  out.timings.firstOpenMs = ready ? Date.now() - t0 : null;
  if (!ready) out.fatal = 'the server did not answer the ready definition';
  // A server can still index after the first answer. Wait for its progress to end before the cases.
  const settle = Date.now() + (suite.settleMs ?? 30000);
  while (Date.now() < settle && client.progress.size > 0) await sleep(250);
  out.timings.settledMs = Date.now() - t0;

  let silent = 0;
  for (const c of suite.cases) {
    if (only && !only.has(c.id)) continue;
    const t = Date.now();
    let r;
    if (client.exited || silent >= 2) {
      // The server exited or stopped answering. Record the remaining cases as failed without a wait.
      out.fatal ??= client.exited ? `the server exited: ${JSON.stringify(client.exited)}` : 'the server stopped answering';
      r = { pass: false, fail: ['not run: ' + out.fatal], actual: null };
    } else {
      try { r = await runCase(c); } catch (err) { r = { pass: false, fail: [String(err.message)], actual: null }; }
      silent = r.fail.some(f => f === 'timeout') ? silent + 1 : 0;
    }
    out.cases.push({ id: c.id, kind: c.kind, feature: c.feature ?? c.kind, note: c.note, ms: Date.now() - t, ...r });
    process.stderr.write(`${r.pass ? 'PASS' : 'FAIL'} ${c.id} (${Date.now() - t} ms)${r.pass ? '' : ': ' + r.fail.join('; ')}\n`);
  }
  if (!only && !out.fatal && suite.perf?.completion) out.timings.completion = await measureCompletion(suite.perf.completion);
  if (!only && !out.fatal && suite.perf?.largeFile) out.timings.largeFile = await measureLargeFile(suite.perf.largeFile);
  await client.stop();
} catch (err) {
  out.fatal = String(err.message);
  await client.stop().catch(() => {});
}
if (relintTimer) clearInterval(relintTimer);
out.exited = client.exited;
out.stderrTail = client.stderr.trim().split('\n').slice(-5).map(s => s.slice(0, 200));
out.summary = { pass: out.cases.filter(c => c.pass).length, total: out.cases.length };
writeFileSync(join(outDir, `${suite.name}.stderr.log`), client.stderr);
writeFileSync(join(outDir, `${suite.name}.json`), JSON.stringify(out, null, 2));
console.log(JSON.stringify({ suite: suite.name, ...out.summary, timings: out.timings, fatal: out.fatal }));
process.exit(0);
