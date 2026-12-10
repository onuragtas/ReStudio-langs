#!/usr/bin/env node
// Runs the same list of checks against one PHP language server in a real project and prints a JSON result.
// It records: the time until the server answers a definition in vendor/ (first index), the peak and the final
// memory of the server process tree, and for each check the answer and if it agrees with the expected answer.
// All traffic goes to <trace-dir>/<server>.jsonl.
//
// Usage: node php-compare.mjs <cases.json> <server> <project-root> <trace-dir>
// The environment variable INTELEPHENSE gives the path of the intelephense executable (default: from the PATH).
// <server> is a key of "servers" in the cases file.
import { spawn, execFileSync } from 'node:child_process';
import { readFileSync, writeFileSync, appendFileSync, mkdirSync, rmSync } from 'node:fs';
import { resolve, join } from 'node:path';
import { pathToFileURL, fileURLToPath } from 'node:url';

const [casesPath, serverName, rootArg, traceDir] = process.argv.slice(2);
const spec = JSON.parse(readFileSync(casesPath, 'utf8'));
const root = resolve(rootArg);
const rootUri = pathToFileURL(root).href;
const server = spec.servers[serverName];
if (!server) throw new Error(`unknown server ${serverName}`);
mkdirSync(traceDir, { recursive: true });
const tracePath = join(traceDir, `${serverName}${process.env.WARM === '1' ? '-warm' : ''}.jsonl`);
writeFileSync(tracePath, '');
const trace = (dir, msg) => appendFileSync(tracePath, JSON.stringify({ t: Date.now(), dir, msg }) + '\n');

// Each server gets an empty cache directory, so that the first index is a cold index.
// With WARM=1 the cache of the last run stays, to measure a restart.
const cache = join(traceDir, `${serverName}-cache`);
if (process.env.WARM !== '1') rmSync(cache, { recursive: true, force: true });
mkdirSync(cache, { recursive: true });
const subst = v => JSON.parse(JSON.stringify(v ?? null)
  .replaceAll('${rootUri}', rootUri).replaceAll('${root}', root).replaceAll('${cache}', cache).replaceAll('${home}', process.env.HOME).replaceAll('${INTELEPHENSE}', process.env.INTELEPHENSE ?? 'intelephense'));
const cmd = subst(server.command);
const env = { ...process.env, ...subst(server.env ?? {}) };

const sleep = ms => new Promise(r => setTimeout(r, ms));
const started = Date.now();
const proc = spawn(cmd[0], cmd.slice(1), { cwd: root, env, stdio: ['pipe', 'pipe', 'pipe'] });
let stderr = '';
proc.stderr.on('data', d => { stderr += d; if (stderr.length > 20000) stderr = stderr.slice(-20000); });
let exited = null;
proc.on('exit', (code, signal) => { exited = { code, signal }; });

// Memory: the RSS sum of the server process and all its child processes.
function treeRssKb() {
  try {
    const rows = execFileSync('ps', ['-A', '-o', 'pid=,ppid=,rss='], { encoding: 'utf8' }).trim().split('\n')
      .map(l => l.trim().split(/\s+/).map(Number));
    const ids = new Set([proc.pid]);
    let grew = true;
    while (grew) { grew = false; for (const [p, pp] of rows) if (ids.has(pp) && !ids.has(p)) { ids.add(p); grew = true; } }
    return rows.filter(([p]) => ids.has(p)).reduce((s, [, , r]) => s + r, 0);
  } catch { return 0; }
}
let peakKb = 0;
const memTimer = setInterval(() => { peakKb = Math.max(peakKb, treeRssKb()); }, 250);

let nextId = 1;
const pending = new Map();
const diagnostics = new Map();
const progress = new Map();
const progressLog = [];
let buf = Buffer.alloc(0);
function send(msg) {
  msg.jsonrpc = '2.0';
  trace('out', msg);
  const body = Buffer.from(JSON.stringify(msg), 'utf8');
  proc.stdin.write(`Content-Length: ${body.length}\r\n\r\n`);
  proc.stdin.write(body);
}
function request(method, params, timeoutMs = 30000) {
  const id = nextId++;
  send({ id, method, params });
  return new Promise(res => {
    const timer = setTimeout(() => { pending.delete(id); res({ timeout: true }); }, timeoutMs);
    pending.set(id, msg => { clearTimeout(timer); res(msg); });
  });
}
const notify = (method, params) => send({ method, params });
function configFor(item) {
  const s = server.settings ?? {};
  if (!item.section) return s;
  return item.section.split('.').reduce((o, k) => (o == null ? null : o[k]), s) ?? null;
}
function onMessage(msg) {
  trace('in', msg);
  if (msg.id !== undefined && msg.method === undefined) { pending.get(msg.id)?.(msg); pending.delete(msg.id); return; }
  if (msg.id !== undefined) {
    let result = null;
    if (msg.method === 'workspace/configuration') result = msg.params.items.map(configFor);
    else if (msg.method === 'workspace/workspaceFolders') result = [{ uri: rootUri, name: 'root' }];
    send({ id: msg.id, result });
    return;
  }
  if (msg.method === 'textDocument/publishDiagnostics') diagnostics.set(msg.params.uri, msg.params.diagnostics);
  if (msg.method === '$/progress') {
    const v = msg.params.value;
    const t = Date.now() - started;
    if (v?.kind === 'begin') { progress.set(msg.params.token, { title: v.title, t }); }
    if (v?.kind === 'end') {
      const b = progress.get(msg.params.token);
      progress.delete(msg.params.token);
      progressLog.push({ title: b?.title ?? String(msg.params.token), beginMs: b?.t ?? null, endMs: t });
    }
  }
}
proc.stdout.on('data', chunk => {
  buf = Buffer.concat([buf, chunk]);
  for (;;) {
    const sep = buf.indexOf('\r\n\r\n');
    if (sep < 0) return;
    const m = /Content-Length: (\d+)/i.exec(buf.slice(0, sep).toString());
    if (!m) { buf = buf.slice(sep + 4); continue; }
    const len = Number(m[1]);
    if (buf.length < sep + 4 + len) return;
    const body = buf.slice(sep + 4, sep + 4 + len).toString('utf8');
    buf = buf.slice(sep + 4 + len);
    try { onMessage(JSON.parse(body)); } catch { /* skip a bad message */ }
  }
});

const texts = new Map();
const versions = new Map();
const uriOf = f => pathToFileURL(resolve(root, f)).href;
const textOf = f => { if (!texts.has(f)) texts.set(f, readFileSync(resolve(root, f), 'utf8')); return texts.get(f); };
function open(f) {
  if (versions.has(f)) return;
  versions.set(f, 1);
  notify('textDocument/didOpen', { textDocument: { uri: uriOf(f), languageId: 'php', version: 1, text: textOf(f) } });
}
function offsetOf(text, find, occurrence = 1, offset = 0, file = '') {
  let idx = -1;
  for (let i = 0; i < occurrence; i++) { idx = text.indexOf(find, idx + 1); if (idx < 0) throw new Error(`"${find}" not found in ${file}`); }
  return idx + offset;
}
function posOf(text, idx) {
  const before = text.slice(0, idx).split('\n');
  return { line: before.length - 1, character: before[before.length - 1].length };
}
const rel = uri => { try { const p = fileURLToPath(uri); return p.startsWith(root) ? p.slice(root.length + 1) : p; } catch { return uri; } };
const locs = r => (r == null ? [] : Array.isArray(r) ? r : [r]).map(l => {
  const uri = l.uri ?? l.targetUri;
  const line = (l.targetSelectionRange ?? l.range)?.start?.line;
  let text = '';
  try { text = readFileSync(fileURLToPath(uri), 'utf8').split('\n')[line]?.trim().slice(0, 100) ?? ''; } catch { /* no file */ }
  return { file: rel(uri), line, text };
});
const labelOf = i => i.label?.label ?? i.label;

const out = { server: serverName, warm: process.env.WARM === '1', command: cmd.join(' '), project: root };
try {
  const init = await request('initialize', {
    processId: process.pid, rootUri, rootPath: root, workspaceFolders: [{ uri: rootUri, name: 'root' }],
    initializationOptions: subst(server.initializationOptions ?? {}),
    capabilities: {
      workspace: { configuration: true, workspaceFolders: true, didChangeConfiguration: { dynamicRegistration: true } },
      textDocument: {
        synchronization: { didSave: true },
        hover: { contentFormat: ['markdown', 'plaintext'] },
        completion: { completionItem: { snippetSupport: true, labelDetailsSupport: true, resolveSupport: { properties: ['documentation', 'detail', 'additionalTextEdits'] } } },
        definition: { linkSupport: true }, publishDiagnostics: { relatedInformation: true },
      },
      window: { workDoneProgress: true },
    },
  }, 120000);
  if (init.error || init.timeout) throw new Error(`initialize: ${JSON.stringify(init.error ?? 'timeout')}`);
  out.serverInfo = init.result.serverInfo ?? null;
  out.initializeMs = Date.now() - started;
  notify('initialized', {});
  if (server.settings) notify('workspace/didChangeConfiguration', { settings: server.settings });

  // First index: ask for a definition in vendor/ every second until the answer points into vendor/.
  const probe = spec.readyProbe;
  open(probe.file);
  const pp = posOf(textOf(probe.file), offsetOf(textOf(probe.file), probe.find, probe.occurrence, probe.offset, probe.file));
  const readyUntil = Date.now() + (spec.readyTimeoutMs ?? 600000);
  out.ready = null;
  while (Date.now() < readyUntil && !exited) {
    const r = await request('textDocument/definition', { textDocument: { uri: uriOf(probe.file) }, position: pp }, 60000);
    if (!r.error && !r.timeout && locs(r.result).some(l => l.file.includes(probe.expectFile))) { out.ready = Date.now() - started; break; }
    await sleep(1000);
  }
  // Wait also until each progress report ends, but not longer than the timeout.
  while (Date.now() < readyUntil && progress.size > 0) await sleep(250);
  out.indexEndMs = Date.now() - started;
  out.progress = progressLog.slice(0, 10);
  out.rssAfterIndexMb = Math.round(treeRssKb() / 1024);

  out.cases = [];
  for (const c of spec.cases) {
    const res = { id: c.id, group: c.group, kind: c.kind, title: c.title };
    const t = Date.now();
    try {
      open(c.file);
      const base = textOf(c.file);
      let text = base;
      let idx;
      if (c.insert) {
        // Put the text at the start of the line that contains "at". "|" in the text marks the caret.
        const lineStart = base.lastIndexOf('\n', offsetOf(base, c.at, c.occurrence, 0, c.file)) + 1;
        const caret = c.insert.indexOf('|');
        const ins = c.insert.replace('|', '');
        text = base.slice(0, lineStart) + ins + base.slice(lineStart);
        idx = lineStart + caret;
        const v = versions.get(c.file) + 1;
        versions.set(c.file, v);
        notify('textDocument/didChange', { textDocument: { uri: uriOf(c.file), version: v }, contentChanges: [{ text }] });
      } else {
        idx = offsetOf(base, c.find, c.occurrence, c.offset ?? 0, c.file);
      }
      const position = posOf(text, idx);
      const td = { uri: uriOf(c.file) };
      try {
        if (c.kind === 'definition') {
          const r = await request('textDocument/definition', { textDocument: td, position });
          if (r.error || r.timeout) throw new Error(JSON.stringify(r.error ?? 'timeout').slice(0, 200));
          const l = locs(r.result);
          res.targets = l.slice(0, 3);
          res.pass = l.some(x => x.file.includes(c.expectFile) && (!c.expectText || x.text.includes(c.expectText)));
        } else if (c.kind === 'hover') {
          const r = await request('textDocument/hover', { textDocument: td, position });
          if (r.error || r.timeout) throw new Error(JSON.stringify(r.error ?? 'timeout').slice(0, 200));
          const v = r.result?.contents;
          const s = typeof v === 'string' ? v : Array.isArray(v) ? v.map(x => x.value ?? x).join('\n') : v?.value ?? '';
          res.text = s.replace(/\s+/g, ' ').slice(0, 200);
          res.pass = c.expectText.every(e => s.includes(e));
        } else if (c.kind === 'completion') {
          const r = await request('textDocument/completion', { textDocument: td, position, context: { triggerKind: 1 } });
          if (r.error || r.timeout) throw new Error(JSON.stringify(r.error ?? 'timeout').slice(0, 200));
          const items = Array.isArray(r.result) ? r.result : r.result?.items ?? [];
          const labels = new Set(items.map(labelOf).map(s => String(s).replace(/^\$/, '').replace(/\(.*$/, '')));
          res.count = items.length;
          res.incomplete = !Array.isArray(r.result) && !!r.result?.isIncomplete;
          res.missing = c.expect.filter(e => !labels.has(e));
          res.sample = items.slice(0, 6).map(labelOf);
          res.pass = res.missing.length === 0;
        }
      } finally {
        if (c.insert) {
          const v = versions.get(c.file) + 1;
          versions.set(c.file, v);
          notify('textDocument/didChange', { textDocument: { uri: uriOf(c.file), version: v }, contentChanges: [{ text: base }] });
        }
      }
    } catch (e) {
      res.error = e.message;
      res.pass = false;
    }
    res.ms = Date.now() - t;
    out.cases.push(res);
  }

  // Diagnostics: open each file of the list and keep what the server publishes after the wait.
  for (const f of spec.diagnostics.files) open(f);
  await sleep(Number(process.env.DIAG_WAIT_MS ?? spec.diagnostics.waitMs ?? 15000));
  out.diagnostics = spec.diagnostics.files.map(f => {
    const d = diagnostics.get(uriOf(f)) ?? [];
    return {
      file: f,
      count: d.length,
      bySeverity: d.reduce((m, x) => { const k = ['?', 'error', 'warning', 'info', 'hint'][x.severity ?? 0]; m[k] = (m[k] ?? 0) + 1; return m; }, {}),
      items: d.map(x => ({ line: x.range.start.line, severity: x.severity, source: x.source, code: x.code, message: x.message.replace(/\s+/g, ' ').slice(0, 160) })),
    };
  });
  out.rssFinalMb = Math.round(treeRssKb() / 1024);
  await request('shutdown', null, 10000);
  notify('exit', null);
} catch (e) {
  out.fatal = e.message;
}
clearInterval(memTimer);
out.peakRssMb = Math.round(peakKb / 1024);
await sleep(500);
if (!exited) proc.kill();
out.totalMs = Date.now() - started;
out.stderrTail = stderr.trim().split('\n').slice(-5).map(s => s.slice(0, 200));
console.log(JSON.stringify(out));
process.exit(0);
