#!/usr/bin/env node
// Starts one language server over stdio, runs a fixed set of LSP requests
// against one file, and prints a JSON result. All traffic goes to a JSONL trace.
//
// Usage: node probe.mjs <cases.json> <case-name> <trace-dir>
import { spawn } from 'node:child_process';
import { readFileSync, writeFileSync, appendFileSync, mkdirSync, unlinkSync } from 'node:fs';
import { resolve, dirname, join } from 'node:path';
import { pathToFileURL, fileURLToPath } from 'node:url';

const [casesPath, caseName, traceDir] = process.argv.slice(2);
const cases = JSON.parse(readFileSync(casesPath, 'utf8'));
const c = cases[caseName];
if (!c) throw new Error(`unknown case ${caseName}`);

const testdata = resolve(dirname(casesPath), c.testdataRoot ?? '../../testdata');
const root = resolve(testdata, c.root);
const rootUri = pathToFileURL(root).href;
const filePath = resolve(root, c.file);
const fileUri = pathToFileURL(filePath).href;
// writeFiles: files that the probe writes before the server starts and removes at the end. Use them for a
// closed file with diagnostics, so that testdata stays without errors.
const written = [];
for (const [rel, content] of Object.entries(c.writeFiles ?? {})) {
  const p = resolve(root, rel);
  mkdirSync(dirname(p), { recursive: true });
  writeFileSync(p, Array.isArray(content) ? content.join('\n') + '\n' : content);
  written.push(p);
}
process.on('exit', () => { for (const p of written) try { unlinkSync(p); } catch {} });
const text = readFileSync(filePath, 'utf8');
mkdirSync(traceDir, { recursive: true });
const tracePath = join(traceDir, `${caseName}.jsonl`);
writeFileSync(tracePath, '');
const trace = (dir, msg) => appendFileSync(tracePath, JSON.stringify({ t: Date.now(), dir, msg }) + '\n');

function positionOf(find, occurrence = 1, offset = 0) {
  let idx = -1;
  for (let i = 0; i < occurrence; i++) {
    idx = text.indexOf(find, idx + 1);
    if (idx < 0) throw new Error(`"${find}" not found in ${c.file}`);
  }
  idx += offset;
  const before = text.slice(0, idx).split('\n');
  return { line: before.length - 1, character: before[before.length - 1].length };
}

// Replace ${root}, ${rootUri} and ${home} in every string of the case.
const subst = v => JSON.parse(JSON.stringify(v ?? null)
  .replaceAll('${rootUri}', rootUri).replaceAll('${root}', root).replaceAll('${home}', process.env.HOME));
for (const k of ['command', 'initializationOptions', 'afterInit', 'settings', 'env']) if (c[k] !== undefined) c[k] = subst(c[k]);
const env = { ...process.env, ...(c.env ?? {}) };
const cmd = c.command;
const started = Date.now();
const proc = spawn(cmd[0], cmd.slice(1), { cwd: root, env, stdio: ['pipe', 'pipe', 'pipe'] });
let stderr = '';
proc.stderr.on('data', d => { stderr += d; if (stderr.length > 20000) stderr = stderr.slice(-20000); });
let exited = null;
proc.on('exit', (code, signal) => { exited = { code, signal }; });
proc.on('error', e => { exited = { error: e.message }; });

let nextId = 1;
const pending = new Map();
const diagnostics = new Map();
const progress = new Set();
const logs = [];
const registrations = [];
let diagnosticRefresh = 0;
let buf = Buffer.alloc(0);

function send(msg) {
  msg.jsonrpc = '2.0';
  trace('out', msg);
  const body = Buffer.from(JSON.stringify(msg), 'utf8');
  proc.stdin.write(`Content-Length: ${body.length}\r\n\r\n`);
  proc.stdin.write(body);
}
function request(method, params, timeoutMs = c.timeoutMs ?? 30000) {
  const id = nextId++;
  send({ id, method, params });
  return new Promise(res => {
    const timer = setTimeout(() => { pending.delete(id); res({ timeout: true }); }, timeoutMs);
    pending.set(id, msg => { clearTimeout(timer); res(msg); });
  });
}
const notify = (method, params) => send({ method, params });

function configFor(item) {
  const s = c.settings ?? {};
  if (!item.section) return s[''] ?? s;
  return item.section.split('.').reduce((o, k) => (o == null ? null : o[k]), s) ?? null;
}

function onMessage(msg) {
  trace('in', msg);
  if (msg.id !== undefined && msg.method === undefined) {
    pending.get(msg.id)?.(msg);
    pending.delete(msg.id);
    return;
  }
  if (msg.id !== undefined) {
    let result = null;
    if (msg.method === 'workspace/configuration') result = msg.params.items.map(configFor);
    else if (msg.method === 'workspace/workspaceFolders') result = [{ uri: rootUri, name: 'root' }];
    else if (msg.method === 'client/registerCapability') registrations.push(...msg.params.registrations);
    else if (msg.method === 'workspace/diagnostic/refresh') diagnosticRefresh++;
    send({ id: msg.id, result });
    return;
  }
  if (msg.method === 'textDocument/publishDiagnostics') diagnostics.set(msg.params.uri, msg.params.diagnostics);
  if (msg.method === '$/progress') {
    const v = msg.params.value;
    if (v?.kind === 'begin') progress.add(msg.params.token);
    if (v?.kind === 'end') progress.delete(msg.params.token);
  }
  if (msg.method === 'window/logMessage' || msg.method === 'window/showMessage') logs.push(msg.params.message.slice(0, 300));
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
    try { onMessage(JSON.parse(body)); } catch (e) { logs.push(`bad message: ${e.message}`); }
  }
});

const sleep = ms => new Promise(r => setTimeout(r, ms));
const rel = uri => {
  if (!uri) return null;
  try { const p = fileURLToPath(uri); return p.startsWith(root) ? p.slice(root.length + 1) : p.replace(process.env.HOME, '~'); }
  catch { return uri; }
};
const locs = r => (r == null ? [] : Array.isArray(r) ? r : [r]).map(l => ({ file: rel(l.uri ?? l.targetUri), line: (l.range ?? l.targetSelectionRange)?.start?.line }));
const countEdits = we => {
  if (!we) return 0;
  let n = 0;
  for (const e of Object.values(we.changes ?? {})) n += e.length;
  for (const d of we.documentChanges ?? []) n += d.edits?.length ?? 0;
  return n;
};
const filesOf = we => [...new Set([...Object.keys(we?.changes ?? {}), ...(we?.documentChanges ?? []).map(d => d.textDocument?.uri)].filter(Boolean).map(rel))];

const out = { case: caseName, server: cmd.join(' '), file: c.file };
// navigationOnly: run only initialize and navigation. The case then needs no symbol.
async function run(name, fn) {
  if (c.navigationOnly && name !== 'initialize' && name !== 'navigation') return;
  const t = Date.now();
  try { out[name] = await fn(); } catch (e) { out[name] = { error: e.message }; }
  if (out[name] && typeof out[name] === 'object') out[name].ms = Date.now() - t;
}
const ok = r => {
  if (r.timeout) throw new Error('timeout');
  if (r.error) throw new Error(`${r.error.code}: ${r.error.message}`.slice(0, 300));
  return r.result;
};

try {
  await run('initialize', async () => {
    const r = ok(await request('initialize', {
      processId: process.pid, rootUri, rootPath: root,
      ...(c.locale ? { locale: c.locale } : {}),
      workspaceFolders: [{ uri: rootUri, name: 'root' }],
      initializationOptions: c.initializationOptions ?? {},
      capabilities: {
        workspace: { configuration: true, workspaceFolders: true, applyEdit: false, didChangeConfiguration: { dynamicRegistration: true }, diagnostics: { refreshSupport: true } },
        textDocument: {
          synchronization: { didSave: true, dynamicRegistration: true },
          hover: { contentFormat: ['markdown', 'plaintext'] },
          completion: { completionItem: { snippetSupport: true, resolveSupport: { properties: ['documentation', 'detail', 'additionalTextEdits', 'command'] }, labelDetailsSupport: true, insertReplaceSupport: true } },
          definition: { linkSupport: true }, typeDefinition: { linkSupport: true }, references: {}, rename: { prepareSupport: true },
          documentHighlight: {},
          signatureHelp: { contextSupport: true, signatureInformation: { documentationFormat: ['markdown', 'plaintext'], parameterInformation: { labelOffsetSupport: true }, activeParameterSupport: true } },
          formatting: {}, rangeFormatting: { rangesSupport: true }, publishDiagnostics: { relatedInformation: true, codeDescriptionSupport: true, dataSupport: true },
          diagnostic: { dynamicRegistration: true, relatedDocumentSupport: true },
          codeAction: { dynamicRegistration: true, isPreferredSupport: true, dataSupport: true, resolveSupport: { properties: ['edit'] },
            codeActionLiteralSupport: { codeActionKind: { valueSet: ['', 'quickfix', 'refactor', 'refactor.extract', 'refactor.inline', 'refactor.rewrite', 'source', 'source.organizeImports'] } } },
        },
        window: { workDoneProgress: true, showMessage: {} },
        // experimentalCapabilities: client capabilities of one server, for example csharp-ls `csharp.metadataUris`.
        experimental: c.experimentalCapabilities ?? {},
      },
    }, c.initTimeoutMs ?? 60000));
    const caps = r.capabilities ?? {};
    return {
      serverInfo: r.serverInfo ? { name: r.serverInfo.name, version: String(r.serverInfo.version ?? '').slice(0, 60) } : null,
      resolveProvider: !!caps.completionProvider?.resolveProvider,
      // The raw value: true, or the options with "rangesSupport" (LSP 3.18 textDocument/rangesFormatting).
      documentRangeFormattingProvider: caps.documentRangeFormattingProvider ?? null,
      signatureHelpTriggers: caps.signatureHelpProvider ? { trigger: caps.signatureHelpProvider.triggerCharacters ?? [], retrigger: caps.signatureHelpProvider.retriggerCharacters ?? [] } : null,
      capabilities: ['hoverProvider', 'completionProvider', 'definitionProvider', 'referencesProvider', 'renameProvider', 'documentFormattingProvider', 'diagnosticProvider']
        .concat(['documentHighlightProvider', 'signatureHelpProvider', 'typeDefinitionProvider'])
        .filter(k => caps[k]),
      diagnosticProvider: caps.diagnosticProvider ?? null,
    };
  });
  if (out.initialize.error) throw new Error('initialize failed');
  notify('initialized', {});
  if (c.settings) notify('workspace/didChangeConfiguration', { settings: c.settings });
  for (const n of c.afterInit ?? []) notify(n.method, n.params);
  notify('textDocument/didOpen', { textDocument: { uri: fileUri, languageId: c.languageId, version: 1, text } });

  // Let the server load the project. Wait until progress ends, but never longer than settleMs.
  const settleUntil = Date.now() + (c.settleMs ?? 5000);
  await sleep(Math.min(1500, c.settleMs ?? 5000));
  while (Date.now() < settleUntil && progress.size > 0) await sleep(250);

  const td = { uri: fileUri };
  const sym = c.symbol ? positionOf(c.symbol.find, c.symbol.occurrence, c.symbol.offset) : null;

  // A cold server can answer definition with nothing. Retry until it answers or the warm-up ends.
  await run('definition', async () => {
    const until = Date.now() + (c.warmupMs ?? 30000);
    let r;
    do {
      r = ok(await request('textDocument/definition', { textDocument: td, position: sym }));
      if (locs(r).length) break;
      await sleep(1000);
    } while (Date.now() < until);
    return { targets: locs(r).slice(0, 3) };
  });
  await run('hover', async () => {
    const r = ok(await request('textDocument/hover', { textDocument: td, position: sym }));
    const v = r?.contents;
    const s = typeof v === 'string' ? v : Array.isArray(v) ? v.map(x => x.value ?? x).join('\n') : v?.value ?? '';
    return { text: s.replace(/\s+/g, ' ').slice(0, 160) };
  });
  if (c.completion) await run('completion', async () => {
    const p = positionOf(c.completion.find, c.completion.occurrence, c.completion.offset);
    const r = ok(await request('textDocument/completion', { textDocument: td, position: p }));
    const items = Array.isArray(r) ? r : r?.items ?? [];
    return { count: items.length, sample: items.slice(0, 5).map(i => i.label?.label ?? i.label) };
  });
  // completions: type a text into the open file, ask for completion at its end, and record the size and time of the list.
  // With "expect", find the item with this label, resolve it when it has no import edit, and record the edits that
  // the item adds on accept. The file on the disk does not change. The probe restores the text after each entry.
  // "after" is the text after the caret.
  // With "burst", the probe restores the text right after the request and does not wait for the answer. A debugger
  // completion does this, so that no other change comes between. "diagnostics" counts the diagnostics that the server
  // pushes for the open file in the next 2 seconds.
  let version = 1;
  for (const [i, e] of (c.completions ?? []).entries()) await run(`completion:${e.name ?? i}`, async () => {
    const at = positionOf(e.insertAt.find, e.insertAt.occurrence, e.insertAt.offset);
    const lines = text.split('\n');
    const line = lines[at.line];
    lines[at.line] = line.slice(0, at.character) + e.text + (e.after ?? '') + line.slice(at.character);
    const edited = lines.join('\n');
    const typed = e.text.split('\n');
    const p = { line: at.line + typed.length - 1, character: (typed.length === 1 ? at.character : 0) + typed[typed.length - 1].length };
    notify('textDocument/didChange', { textDocument: { uri: fileUri, version: e.burst ? 1 : ++version }, contentChanges: [{ text: edited }] });
    const attempts = [];
    let items = [], item = null, raw = 0;
    try {
      for (let a = 0; a < (e.retries ?? 1); a++) {
        if (a > 0) await sleep(e.retryMs ?? 2000);
        const t = Date.now();
        if (e.burst && a > 0) notify('textDocument/didChange', { textDocument: { uri: fileUri, version: e.burst ? 1 : ++version }, contentChanges: [{ text: edited }] });
        const answer = request('textDocument/completion', { textDocument: td, position: p, context: { triggerKind: 1 } });
        if (e.burst) notify('textDocument/didChange', { textDocument: { uri: fileUri, version: 1 }, contentChanges: [{ text }] });
        const result = ok(await answer);
        raw = JSON.stringify(result ?? null).length;
        items = Array.isArray(result) ? result : result?.items ?? [];
        item = e.expect ? items.find(x => (x.label?.label ?? x.label) === e.expect && (!e.expectDetail || JSON.stringify(x).includes(e.expectDetail))) : null;
        attempts.push({ ms: Date.now() - t, count: items.length, incomplete: !Array.isArray(result) && !!result?.isIncomplete, found: !!item });
        if (!e.expect || item) break;
      }
      const res = { position: p, attempts, count: items.length, bytes: raw, sample: items.slice(0, 5).map(x => x.label?.label ?? x.label) };
      if (e.burst) {
        diagnostics.delete(fileUri);
        await sleep(2000);
        res.diagnostics = diagnostics.get(fileUri)?.length ?? null;
      }
      if (e.expect) {
        res.matches = items.filter(x => (x.label?.label ?? x.label) === e.expect).slice(0, 5)
          .map(x => ({ detail: x.detail, labelDetails: x.labelDetails, hasEdits: !!x.additionalTextEdits?.length, data: !!x.data }));
        if (item) {
          res.item = { label: item.label, detail: item.detail, labelDetails: item.labelDetails, additionalTextEdits: item.additionalTextEdits ?? null, command: item.command ?? null };
          if (!item.additionalTextEdits?.length && out.initialize.resolveProvider) {
            const t = Date.now();
            const full = ok(await request('completionItem/resolve', item));
            res.resolved = { ms: Date.now() - t, additionalTextEdits: full?.additionalTextEdits ?? null, command: full?.command ?? null, detail: full?.detail };
          }
        }
      }
      if (e.resolveAll) {
        // Resolve the first N items one after another, as a client that resolves each item it shows.
        const t = Date.now();
        for (const x of items.slice(0, e.resolveAll)) ok(await request('completionItem/resolve', x));
        res.resolveAll = { n: Math.min(e.resolveAll, items.length), ms: Date.now() - t };
      }
      return res;
    } finally {
      notify('textDocument/didChange', { textDocument: { uri: fileUri, version: ++version }, contentChanges: [{ text }] });
    }
  });
  // definitions: send definition at each position and keep the raw target URI and range.
  // Use it to see where a server sends a definition in a library (decompiled file, metadata URI, or nothing).
  if (c.definitions) await run('definitions', async () => {
    const res = [];
    for (const d of c.definitions) {
      const position = positionOf(d.find, d.occurrence, d.offset);
      const r = await request('textDocument/definition', { textDocument: td, position });
      const raw = r.timeout ? null : r.result;
      const targets = (raw == null ? [] : Array.isArray(raw) ? raw : [raw]).slice(0, 3).map(l => {
        const uri = l.uri ?? l.targetUri;
        let head = null;
        try { head = readFileSync(fileURLToPath(uri), 'utf8').split('\n').slice(0, d.headLines ?? 0); } catch {}
        return { uri, range: l.range ?? l.targetSelectionRange, head };
      });
      res.push({ label: d.label ?? d.find, position, error: r.error ?? (r.timeout ? 'timeout' : undefined), targets });
    }
    return { items: res };
  });

  // navigation: for each position, record the raw definition targets (URI scheme, path, range), the document
  // highlight kinds, the raw hover Markdown and the signature help. Use it to see where a library symbol goes.
  // Each entry: { label, find, occurrence, offset, signatureAt?: { find, occurrence, offset, trigger } }.
  if (c.navigation) await run('navigation', async () => {
    const res = [];
    const raw = r => r.timeout ? { timeout: true } : r.error ? { error: r.error } : { result: r.result };
    const target = l => {
      const uri = l.targetUri ?? l.uri;
      const range = l.targetSelectionRange ?? l.range;
      let scheme = uri.split(':')[0], path = null;
      if (scheme === 'file') path = rel(uri);
      return { scheme, uri: scheme === 'file' ? undefined : uri, path, line: range?.start?.line, character: range?.start?.character };
    };
    for (const n of c.navigation) {
      const position = positionOf(n.find, n.occurrence, n.offset);
      const e = { label: n.label ?? n.find, position };
      const until = Date.now() + (n.warmupMs ?? 0);
      let def;
      do {
        def = raw(await request('textDocument/definition', { textDocument: td, position }));
        if (def.result && (!Array.isArray(def.result) || def.result.length)) break;
        await sleep(1000);
      } while (Date.now() < until);
      e.definition = def.result === undefined ? def : (def.result == null ? [] : Array.isArray(def.result) ? def.result : [def.result]).map(target);
      // Read the content of a non-file target the way a client must: csharp-ls has the csharp/metadata request.
      for (const t of Array.isArray(e.definition) ? e.definition : []) {
        if (t.scheme === 'csharp') {
          const m = raw(await request('csharp/metadata', { textDocument: { uri: t.uri } }));
          t.metadata = m.result ? { projectName: m.result.projectName, assemblyName: m.result.assemblyName, symbolName: m.result.symbolName, source: (m.result.source ?? '').slice(0, 300) } : m;
        }
      }
      const hl = raw(await request('textDocument/documentHighlight', { textDocument: td, position }));
      e.documentHighlight = hl.result ? hl.result.map(h => ({ line: h.range.start.line, character: h.range.start.character, kind: h.kind ?? null })) : hl;
      const hov = raw(await request('textDocument/hover', { textDocument: td, position }));
      e.hover = hov.result ? { contents: hov.result.contents } : hov;
      if (n.signatureAt) {
        const sp = positionOf(n.signatureAt.find, n.signatureAt.occurrence, n.signatureAt.offset);
        const context = { triggerKind: 2, triggerCharacter: n.signatureAt.trigger ?? '(', isRetrigger: false };
        const sig = raw(await request('textDocument/signatureHelp', { textDocument: td, position: sp, context }));
        e.signatureHelp = { position: sp, context, ...(sig.result !== undefined ? { result: sig.result } : sig) };
      }
      res.push(e);
    }
    return { items: res };
  });
  await run('references', async () => {
    const r = ok(await request('textDocument/references', { textDocument: td, position: sym, context: { includeDeclaration: true } }));
    const l = locs(r);
    return { count: l.length, files: [...new Set(l.map(x => x.file))].slice(0, 5) };
  });
  await run('rename', async () => {
    const r = ok(await request('textDocument/rename', { textDocument: td, position: sym, newName: c.renameTo ?? 'RenamedSymbol' }));
    return { edits: countEdits(r), files: filesOf(r).slice(0, 5) };
  });
  // prepareRename: for each position, send prepareRename and rename, and keep the raw result or error.
  // Use it to see how a server rejects a position that cannot be renamed.
  if (c.prepareRename) await run('prepareRename', async () => {
    const res = [];
    for (const p of c.prepareRename) {
      const position = positionOf(p.find, p.occurrence, p.offset);
      const raw = r => r.timeout ? { timeout: true } : r.error ? { error: r.error } : { result: r.result };
      const prep = raw(await request('textDocument/prepareRename', { textDocument: td, position }));
      const ren = raw(await request('textDocument/rename', { textDocument: td, position, newName: c.renameTo ?? 'RenamedSymbol' }));
      if (ren.result) ren.result = { edits: countEdits(ren.result), files: filesOf(ren.result).slice(0, 5) };
      res.push({ label: p.label ?? p.find, position, prepareRename: prep, rename: ren });
    }
    return { items: res };
  });
  await run('formatting', async () => {
    const r = ok(await request('textDocument/formatting', { textDocument: td, options: { tabSize: 4, insertSpaces: true } }));
    return { edits: Array.isArray(r) ? r.length : 0 };
  });
  // rangeFormatting: remove the indent of all the lines in the open file, then ask the server to format one range.
  // Record the lines that the edits touch. A server that obeys the range changes only the lines in the range.
  // Then ask for the whole file, to see how many lines the server would change. The probe restores the text.
  if (c.rangeFormatting) await run('rangeFormatting', async () => {
    const flatLines = text.split('\n').map(l => l.trimStart());
    const flat = flatLines.join('\n');
    // The IDE sends a changed hunk from the start of its first line to the end of its last line.
    const end = c.rangeFormatting.endLine;
    const range = { start: { line: c.rangeFormatting.startLine, character: 0 }, end: { line: end, character: flatLines[end].length } };
    const options = { tabSize: 4, insertSpaces: true };
    const linesOf = edits => [...new Set((edits ?? []).flatMap(e => {
      const n = []; for (let l = e.range.start.line; l <= e.range.end.line; l++) n.push(l); return n;
    }))].sort((a, b) => a - b);
    notify('textDocument/didChange', { textDocument: { uri: fileUri, version: ++version }, contentChanges: [{ text: flat }] });
    try {
      await sleep(c.rangeFormatting.waitMs ?? 1000);
      const r = await request('textDocument/rangeFormatting', { textDocument: td, range, options });
      const whole = await request('textDocument/formatting', { textDocument: td, options });
      const res = r.error || r.timeout ? { error: r.error ?? 'timeout' } : { edits: (r.result ?? []).length, lines: linesOf(r.result) };
      res.range = [c.rangeFormatting.startLine, c.rangeFormatting.endLine];
      res.wholeFile = whole.error || whole.timeout ? { error: whole.error ?? 'timeout' } : { edits: (whole.result ?? []).length, lines: linesOf(whole.result) };
      res.sample = (r.result ?? []).slice(0, 3);
      return res;
    } finally {
      notify('textDocument/didChange', { textDocument: { uri: fileUri, version: ++version }, contentChanges: [{ text }] });
    }
  });
  // codeLens: list the code lens commands of the file with their arguments. Resolve a lens without a command.
  if (c.codeLens) await run('codeLens', async () => {
    const lenses = ok(await request('textDocument/codeLens', { textDocument: td })) ?? [];
    const commands = [];
    for (const lens of lenses.slice(0, 6)) {
      const full = lens.command ? lens : ok(await request('codeLens/resolve', lens));
      commands.push({ line: lens.range?.start?.line, title: full?.command?.title, command: full?.command?.command, arguments: full?.command?.arguments });
    }
    return { count: lenses.length, commands };
  });
  // Pulls the diagnostics of the open file from the static provider and from each registered provider (Roslyn LS
  // registers one provider for each identifier).
  const pullDocument = async () => {
    const ids = [];
    if (out.initialize.capabilities.includes('diagnosticProvider')) ids.push(out.initialize.diagnosticProvider?.identifier ?? null);
    for (const r of registrations) if (r.method === 'textDocument/diagnostic' && !r.registerOptions?.documentSelector) ids.push(r.registerOptions?.identifier ?? null);
    if (!ids.length) return null;
    const all = [];
    for (const identifier of ids) {
      const r = await request('textDocument/diagnostic', identifier ? { textDocument: td, identifier } : { textDocument: td });
      if (!r.error && !r.timeout) all.push(...(r.result?.items ?? []));
    }
    return all;
  };
  await run('diagnostics', async () => {
    // A server can publish the diagnostics of its analyzers some seconds after the type check, for example gopls.
    if (c.diagnosticsWaitMs) await sleep(c.diagnosticsWaitMs);
    const pull = await pullDocument();
    const push = diagnostics.get(fileUri) ?? null;
    const all = pull ?? push ?? [];
    const shown = c.diagnosticsAll ? all : all.slice(0, 3);
    return { mode: pull ? 'pull' : push ? 'push' : 'none', count: all.length, messages: shown.map(d => (c.diagnosticsAll ? `${d.code ?? ''} ${d.severity ?? ''} ` : '') + d.message.slice(0, 120)) };
  });
  // closedFiles: the files that the probe does not open. Record what the server pushes for them, and the answer of
  // workspace/diagnostic for each provider (static or registered) with workspaceDiagnostics.
  if (c.closedFiles) await run('closedFiles', async () => {
    if (c.closedWaitMs) await sleep(c.closedWaitMs);
    const uris = c.closedFiles.map(f => pathToFileURL(resolve(root, f)).href);
    const pushed = {};
    for (const [u, d] of diagnostics) if (u !== fileUri) pushed[rel(u)] = d.length;
    const push = Object.fromEntries(uris.map(u => [rel(u), (diagnostics.get(u) ?? null)?.map(d => ({ line: d.range.start.line, severity: d.severity, code: d.code, source: d.source, message: d.message.slice(0, 120) })) ?? null]));
    const providers = [];
    if (out.initialize.diagnosticProvider?.workspaceDiagnostics) providers.push({ identifier: out.initialize.diagnosticProvider.identifier ?? null });
    for (const r of registrations) if (r.method === 'textDocument/diagnostic' && r.registerOptions?.workspaceDiagnostics) providers.push({ identifier: r.registerOptions.identifier ?? null });
    // The IDE sends no partialResultToken, so the server must give all the documents in the response.
    // A second round sends the result ids of the first round. It shows if the server waits for a change (long poll).
    const pull = [];
    for (const p of providers) {
      const previous = [];
      for (let round = 1; round <= (c.workspaceDiagnosticRounds ?? 1); round++) {
        const t = Date.now();
        const params = { previousResultIds: [...previous] };
        if (p.identifier) params.identifier = p.identifier;
        const r = await request('workspace/diagnostic', params, c.workspaceDiagnosticMs ?? 20000);
        const items = r.result?.items ?? [];
        previous.length = 0;
        for (const i of items) if (i.resultId) previous.push({ uri: i.uri, value: i.resultId });
        const mine = items.filter(i => uris.includes(i.uri));
        pull.push({ identifier: p.identifier, round, ms: Date.now() - t, timeout: !!r.timeout, error: r.error ?? null, documents: items.length,
          kinds: [...new Set(items.map(i => i.kind))],
          withItems: items.filter(i => i.items?.length).map(i => `${rel(i.uri)}:${i.items.length}`).slice(0, 10),
          closed: mine.map(i => ({ file: rel(i.uri), kind: i.kind, items: (i.items ?? []).map(d => ({ line: d.range.start.line, severity: d.severity, code: d.code, message: d.message.slice(0, 120) })) })) });
        if (r.timeout) break;
      }
    }
    return { pushedUris: pushed, push, registrations: registrations.filter(r => r.method === 'textDocument/diagnostic').map(r => r.registerOptions), pull, diagnosticRefresh };
  });
  // codeActions: for each diagnostic of the open file (or of the given lines), list the code actions that the
  // server offers with this diagnostic in the context. It shows if the server has "suppress" quick fixes.
  if (c.codeActions) await run('codeActions', async () => {
    const diags = (await pullDocument()) ?? diagnostics.get(fileUri) ?? [];
    const res = [];
    for (const d of diags.slice(0, c.codeActions.max ?? 3)) {
      const r = await request('textDocument/codeAction', { textDocument: td, range: d.range, context: { diagnostics: [d], triggerKind: 1 } });
      const list = r.result ?? [];
      // resolveNested: resolve the first nested action of a client command (Roslyn LS "Suppress or configure issues")
      // that has no command of its own, and record the edit.
      let resolved;
      const nested = list.flatMap(a => a.command?.arguments?.[0]?.NestedCodeActions ?? []).find(n => !n.command);
      if (c.codeActions.resolveNested && nested && !res.some(x => x.resolved)) {
        const rr = await request('codeAction/resolve', nested);
        const we = rr.result?.edit;
        resolved = { title: nested.title, path: nested.data?.CodeActionPath, error: rr.error ?? null, edits: countEdits(we), files: filesOf(we),
          texts: [...Object.values(we?.changes ?? {}).flat(), ...(we?.documentChanges ?? []).flatMap(x => x.edits ?? [])].map(e => e.newText.slice(0, 120)).slice(0, 3) };
      }
      res.push({ diagnostic: `${d.code ?? ''} ${d.message.slice(0, 80)}`, line: d.range.start.line, error: r.error ?? null, resolved,
        actions: list.map(a => ({ title: a.title, kind: a.kind ?? null, command: a.command?.command ?? (typeof a.command === 'string' ? a.command : null), nested: a.data?.NestedCodeActions?.map(n => n.title) ?? undefined })) });
    }
    return { items: res };
  });
  await request('shutdown', null, 5000);
  notify('exit', null);
} catch (e) {
  out.fatal = e.message;
}
await sleep(300);
if (!exited) proc.kill();
out.totalMs = Date.now() - started;
out.exited = exited;
out.logs = logs.slice(-5);
out.stderrTail = stderr.trim().split('\n').slice(-5).map(s => s.slice(0, 200));
console.log(JSON.stringify(out));
process.exit(0);
