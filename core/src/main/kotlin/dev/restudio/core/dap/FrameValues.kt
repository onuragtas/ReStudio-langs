package dev.restudio.core.dap

import com.redhat.devtools.lsp4ij.dap.client.DAPStackFrame
import org.eclipse.lsp4j.debug.EvaluateArguments
import org.eclipse.lsp4j.debug.EvaluateArgumentsContext
import org.eclipse.lsp4j.debug.ScopesArguments
import org.eclipse.lsp4j.debug.Variable
import org.eclipse.lsp4j.debug.VariablesArguments
import org.eclipse.lsp4j.debug.services.IDebugProtocolServer
import java.util.concurrent.CompletableFuture

/** Reads the names that the debugger itself knows at a frame. They are there also when no language server helps. */
object FrameValues {
  private val RECEIVER = Regex("""([$\p{L}_][$\p{L}\p{N}_]*(?:(?:\.|->)[\p{L}_][\p{L}\p{N}_]*)*)(?:\.|->)$""")

  /** netcoredbg shows an indexer as the property `Item`, with this error as its value. */
  private const val INDEXER = "System.Reflection.TargetParameterCountException"
  private val NAME = Regex("""[$\p{L}_][$\p{L}\p{N}_]*""")

  /**
   * Returns the value whose member stands before the caret: `order.Customer` for `order.Customer.Na`. It is null when
   * the receiver is more than names, because the evaluation of a call can change the program.
   */
  fun receiver(beforeWord: String): String? {
    val names = RECEIVER.find(beforeWord)?.groups?.get(1) ?: return null
    // After one of these, the names are the end of a longer receiver, for example of a call.
    return names.value.takeIf { beforeWord.getOrNull(names.range.first - 1)?.let { it in ".>)]:" } != true }
  }

  /** The variables of [frame], or the fields of the value before the word when there is one. [beforeWord] is the text before the word. */
  fun names(frame: DAPStackFrame, beforeWord: String): CompletableFuture<List<Variable>> {
    val server = frame.client.debugProtocolServer ?: return CompletableFuture.completedFuture(emptyList())
    val member = beforeWord.endsWith(".") || beforeWord.endsWith("->")
    val values = when {
      member -> receiver(beforeWord)?.let { fields(server, frame, it) } ?: CompletableFuture.completedFuture(emptyList())
      beforeWord.endsWith(":") -> CompletableFuture.completedFuture(emptyList())
      else -> variables(server, frame)
    }
    return values.thenApply { all -> all.filter { it.name != null && NAME.matches(it.name) && it.type != INDEXER }.distinctBy { it.name } }
  }

  private fun variables(server: IDebugProtocolServer, frame: DAPStackFrame): CompletableFuture<List<Variable>> =
    server.scopes(ScopesArguments().apply { frameId = frame.frameId }).thenCompose { response ->
      val parts = response.scopes.filter { !it.isExpensive }.map { children(server, it.variablesReference) }
      CompletableFuture.allOf(*parts.toTypedArray()).thenApply { parts.flatMap { it.join() } }
    }

  private fun fields(server: IDebugProtocolServer, frame: DAPStackFrame, receiver: String): CompletableFuture<List<Variable>> =
    server.evaluate(EvaluateArguments().apply {
      expression = receiver
      frameId = frame.frameId
      context = EvaluateArgumentsContext.WATCH
    }).thenCompose { value -> children(server, value.variablesReference) }

  private fun children(server: IDebugProtocolServer, reference: Int): CompletableFuture<List<Variable>> =
    if (reference == 0) CompletableFuture.completedFuture(emptyList())
    else server.variables(VariablesArguments().apply { variablesReference = reference }).thenApply { it.variables.toList() }
}
