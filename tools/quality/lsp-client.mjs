// A small LSP client over stdio for the quality runner.
// It records all traffic to a JSONL trace and keeps the state that the cases need:
// diagnostics per document, open progress tokens and log messages.
import { spawn } from 'node:child_process';
import { appendFileSync, writeFileSync } from 'node:fs';

export const sleep = ms => new Promise(r => setTimeout(r, ms));

export class LspClient {
  constructor({ command, cwd, env, tracePath, settings, rootUri, observer }) {
    // observer(msg) sees each notification in both directions, as the message filter of a plugin.
    this.observer = observer;
    this.settings = settings ?? {};
    this.rootUri = rootUri;
    this.tracePath = tracePath;
    writeFileSync(tracePath, '');
    this.nextId = 1;
    this.pending = new Map();
    this.diagnostics = new Map(); // uri -> { at, version, items }
    this.progress = new Set();
    this.logs = [];
    this.stderr = '';
    this.exited = null;
    this.buf = Buffer.alloc(0);
    this.startedAt = Date.now();
    this.proc = spawn(command[0], command.slice(1), { cwd, env, stdio: ['pipe', 'pipe', 'pipe'] });
    this.proc.stderr.on('data', d => { this.stderr += d; if (this.stderr.length > 20000) this.stderr = this.stderr.slice(-20000); });
    this.proc.on('exit', (code, signal) => { this.exited = { code, signal }; });
    this.proc.on('error', e => { this.exited = { error: e.message }; });
    this.proc.stdout.on('data', chunk => this.onData(chunk));
    this.proc.stdin.on('error', () => {});
  }

  trace(dir, msg) {
    appendFileSync(this.tracePath, JSON.stringify({ t: Date.now(), dir, msg }) + '\n');
  }

  send(msg) {
    msg.jsonrpc = '2.0';
    this.trace('out', msg);
    if (msg.id === undefined) this.observer?.(msg);
    const body = Buffer.from(JSON.stringify(msg), 'utf8');
    this.proc.stdin.write(`Content-Length: ${body.length}\r\n\r\n`);
    this.proc.stdin.write(body);
  }

  // Resolves with the raw response, or with { timeout: true }.
  request(method, params, timeoutMs = 30000) {
    const id = this.nextId++;
    this.send({ id, method, params });
    return new Promise(res => {
      const timer = setTimeout(() => { this.pending.delete(id); res({ timeout: true }); }, timeoutMs);
      this.pending.set(id, msg => { clearTimeout(timer); res(msg); });
    });
  }

  notify(method, params) { this.send({ method, params }); }

  configFor(item) {
    const s = this.settings;
    if (!item.section) return s[''] ?? s;
    return item.section.split('.').reduce((o, k) => (o == null ? null : o[k]), s) ?? null;
  }

  onMessage(msg) {
    this.trace('in', msg);
    if (msg.id !== undefined && msg.method === undefined) {
      this.pending.get(msg.id)?.(msg);
      this.pending.delete(msg.id);
      return;
    }
    if (msg.id !== undefined) {
      let result = null;
      if (msg.method === 'workspace/configuration') result = msg.params.items.map(i => this.configFor(i));
      else if (msg.method === 'workspace/workspaceFolders') result = [{ uri: this.rootUri, name: 'root' }];
      this.send({ id: msg.id, result });
      return;
    }
    this.observer?.(msg);
    if (msg.method === 'textDocument/publishDiagnostics') {
      this.diagnostics.set(msg.params.uri, { at: Date.now(), version: msg.params.version, items: msg.params.diagnostics });
    }
    if (msg.method === '$/progress') {
      const v = msg.params.value;
      if (v?.kind === 'begin') this.progress.add(msg.params.token);
      if (v?.kind === 'end') this.progress.delete(msg.params.token);
    }
    if (msg.method === 'window/logMessage' || msg.method === 'window/showMessage') this.logs.push(String(msg.params.message).slice(0, 300));
  }

  onData(chunk) {
    this.buf = Buffer.concat([this.buf, chunk]);
    for (;;) {
      const sep = this.buf.indexOf('\r\n\r\n');
      if (sep < 0) return;
      const m = /Content-Length: (\d+)/i.exec(this.buf.slice(0, sep).toString());
      if (!m) { this.buf = this.buf.slice(sep + 4); continue; }
      const len = Number(m[1]);
      if (this.buf.length < sep + 4 + len) return;
      const body = this.buf.slice(sep + 4, sep + 4 + len).toString('utf8');
      this.buf = this.buf.slice(sep + 4 + len);
      try { this.onMessage(JSON.parse(body)); } catch (e) { this.logs.push(`bad message: ${e.message}`); }
    }
  }

  async stop() {
    if (!this.exited) {
      await this.request('shutdown', null, 5000);
      this.notify('exit', null);
      await sleep(500);
    }
    if (!this.exited) this.proc.kill();
  }
}

// Returns the result of a response, or throws for a timeout or an error.
export function ok(r) {
  if (r.timeout) throw new Error('timeout');
  if (r.error) throw new Error(`${r.error.code}: ${r.error.message}`.slice(0, 300));
  return r.result;
}

export const clientCapabilities = {
  workspace: {
    configuration: true, workspaceFolders: true, applyEdit: false,
    didChangeConfiguration: { dynamicRegistration: true },
    symbol: {}, workspaceEdit: { documentChanges: true, resourceOperations: ['create', 'rename', 'delete'] },
  },
  textDocument: {
    synchronization: { didSave: true, dynamicRegistration: true },
    hover: { contentFormat: ['markdown', 'plaintext'] },
    completion: {
      completionItem: {
        snippetSupport: true, labelDetailsSupport: true, insertReplaceSupport: true,
        resolveSupport: { properties: ['documentation', 'detail', 'additionalTextEdits', 'command'] },
      },
    },
    signatureHelp: { signatureInformation: { parameterInformation: { labelOffsetSupport: true } } },
    definition: { linkSupport: true }, typeDefinition: { linkSupport: true }, implementation: { linkSupport: true },
    references: {}, documentHighlight: {}, documentSymbol: { hierarchicalDocumentSymbolSupport: true },
    rename: { prepareSupport: true }, formatting: {},
    publishDiagnostics: { relatedInformation: true, versionSupport: true }, diagnostic: {},
  },
  window: { workDoneProgress: true, showMessage: {} },
};
