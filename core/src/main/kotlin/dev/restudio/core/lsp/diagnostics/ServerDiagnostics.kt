package dev.restudio.core.lsp.diagnostics

import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.PreviousResultId
import org.eclipse.lsp4j.WorkspaceDiagnosticReport

/**
 * Keeps the diagnostics of one language server for each file URI.
 *
 * The diagnostics come from two sources:
 * - `textDocument/publishDiagnostics` (push). gopls pushes the errors of all the packages of the workspace, also of
 *   the files that are not open. vtsls does this only with `typescript.tsserver.experimental.enableProjectDiagnostics`.
 * - `workspace/diagnostic` (pull). Roslyn LS gives the files of the solution with the scope `fullSolution`.
 *   Each provider has an identifier, and the client keeps the result IDs for each identifier.
 *
 * A pull report of the kind `unchanged` keeps the diagnostics of the last report. The class is thread-safe.
 */
class ServerDiagnostics {
  private val pushed = HashMap<String, List<Diagnostic>>()
  private val pulled = HashMap<String?, MutableMap<String, List<Diagnostic>>>()
  private val resultIds = HashMap<String?, MutableMap<String, String>>()

  /** Keeps the pushed [diagnostics] of [uri]. Returns the URIs that changed. */
  @Synchronized
  fun publish(uri: String, diagnostics: List<Diagnostic>): Set<String> {
    if (diagnostics.isEmpty()) pushed.remove(uri) else pushed[uri] = diagnostics.toList()
    return setOf(uri)
  }

  /** Keeps the documents of a `workspace/diagnostic` [report] of the provider [identifier]. Returns the URIs that changed. */
  @Synchronized
  fun applyReport(identifier: String?, report: WorkspaceDiagnosticReport): Set<String> {
    val changed = LinkedHashSet<String>()
    val documents = pulled.getOrPut(identifier) { HashMap() }
    val ids = resultIds.getOrPut(identifier) { HashMap() }
    for (item in report.items.orEmpty()) {
      if (item.isLeft) {
        val full = item.left
        val uri = full.uri ?: continue
        val items = full.items.orEmpty()
        if (items.isEmpty()) documents.remove(uri) else documents[uri] = items.toList()
        full.resultId?.let { ids[uri] = it } ?: ids.remove(uri)
        changed += uri
      }
      else {
        val unchanged = item.right
        val uri = unchanged.uri ?: continue
        unchanged.resultId?.let { ids[uri] = it }
      }
    }
    return changed
  }

  /** The result IDs of the last reports of the provider [identifier], for the next `workspace/diagnostic` request. */
  @Synchronized
  fun previousResultIds(identifier: String?): List<PreviousResultId> =
    resultIds[identifier].orEmpty().map { (uri, id) -> PreviousResultId(uri, id) }

  /** All the diagnostics of [uri]: the pushed ones and the ones of each pull provider. */
  @Synchronized
  fun diagnostics(uri: String): List<Diagnostic> =
    pushed[uri].orEmpty() + pulled.values.flatMap { it[uri].orEmpty() }

  /** Removes all the diagnostics and result IDs. Returns the URIs that had diagnostics. */
  @Synchronized
  fun clear(): Set<String> {
    val uris = pushed.keys + pulled.values.flatMap { it.keys }
    pushed.clear()
    pulled.clear()
    resultIds.clear()
    return uris
  }
}
