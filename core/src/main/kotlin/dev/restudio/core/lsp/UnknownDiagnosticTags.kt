package dev.restudio.core.lsp

import org.eclipse.lsp4j.CodeActionParams
import org.eclipse.lsp4j.jsonrpc.messages.Message
import org.eclipse.lsp4j.jsonrpc.messages.RequestMessage

/**
 * Removes the diagnostic tags that lsp4j does not know from the code action requests.
 *
 * A server can give a tag of its own to a diagnostic. lsp4j reads such a tag as `null`, and the next code action request
 * has the diagnostic with this `null`. Roslyn LS then rejects the request, so the user gets an error and no quick fix.
 */
object UnknownDiagnosticTags {
  fun removeFrom(message: Message) {
    val params = (message as? RequestMessage)?.params as? CodeActionParams ?: return
    for (diagnostic in params.context?.diagnostics.orEmpty()) {
      val tags = diagnostic.tags ?: continue
      @Suppress("SENSELESS_COMPARISON") // A Java list can have null.
      if (tags.any { it == null }) diagnostic.tags = tags.filter { it != null }
    }
  }
}
