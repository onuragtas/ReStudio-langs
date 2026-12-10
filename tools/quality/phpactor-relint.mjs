// A copy of php/src/main/kotlin/dev/restudio/php/lsp/PhpactorRelint.kt for the quality runner.
// Phpactor lints only the last document of the documents that open or change in a short time. This class finds the
// open documents whose lint is lost and gives them one at a time. The runner sends didSave for each, as the plugin does.
// Keep the two copies the same.
export const QUIET_MS = 1500, SETTLE_MS = 3000, MAX_WAIT_MS = 20000, MAX_ATTEMPTS = 2;

export class PhpactorRelint {
  constructor(now = Date.now) {
    this.now = now;
    this.documents = new Map(); // uri -> { emptyAt, reported, attempts }
    this.queue = new Set();
    this.ownSaves = new Set();
    this.last = null;
    this.lastAt = 0;
  }

  // Reads a message: didOpen, didChange, didSave, didClose of the client and publishDiagnostics of the server.
  observe(msg) {
    const p = msg.params;
    switch (msg.method) {
      case 'textDocument/didOpen': this.documents.set(p.textDocument.uri, { emptyAt: null, reported: false, attempts: 0 }); this.changed(p.textDocument.uri, true); break;
      case 'textDocument/didChange': this.changed(p.textDocument.uri, true); break;
      case 'textDocument/didSave': if (!this.ownSaves.delete(p.textDocument.uri)) this.changed(p.textDocument.uri, true); break;
      case 'textDocument/didClose': this.documents.delete(p.textDocument.uri); this.queue.delete(p.textDocument.uri); this.ownSaves.delete(p.textDocument.uri); if (this.last === p.textDocument.uri) this.last = null; break;
      case 'textDocument/publishDiagnostics': {
        const d = this.documents.get(p.uri);
        if (d) { if (p.diagnostics?.length) d.reported = true; else d.emptyAt = this.now(); }
        break;
      }
    }
  }

  // Returns the URI to save now, or null.
  next() {
    const t = this.now();
    if (!this.queue.size || t - this.lastAt < QUIET_MS) return null;
    const ld = this.last && this.documents.get(this.last);
    if (ld && !this.settled(ld, t) && t - this.lastAt < MAX_WAIT_MS) return null;
    for (const uri of this.queue) {
      this.queue.delete(uri);
      const d = this.documents.get(uri);
      if (!d || d.attempts >= MAX_ATTEMPTS) continue;
      d.attempts++;
      this.ownSaves.add(uri);
      this.changed(uri, false);
      return uri;
    }
    return null;
  }

  changed(uri, userChange) {
    const t = this.now();
    for (const [other, d] of this.documents) if (other !== uri && !this.settled(d, t)) this.queue.add(other);
    this.queue.delete(uri);
    const d = this.documents.get(uri);
    if (d) { d.emptyAt = null; d.reported = false; if (userChange) d.attempts = 0; }
    this.last = uri;
    this.lastAt = t;
  }

  settled(d, t) { return d.reported || (d.emptyAt != null && t - d.emptyAt >= SETTLE_MS); }
}
