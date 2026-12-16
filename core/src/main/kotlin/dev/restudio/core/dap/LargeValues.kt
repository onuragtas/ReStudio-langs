package dev.restudio.core.dap

import com.intellij.openapi.diagnostic.logger
import org.eclipse.lsp4j.debug.Variable
import org.eclipse.lsp4j.debug.VariablesArguments
import org.eclipse.lsp4j.debug.VariablesResponse
import org.eclipse.lsp4j.debug.services.IDebugProtocolServer
import org.eclipse.lsp4j.jsonrpc.Endpoint
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletableFuture.completedFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Shows a big array in parts: its first [PAGE] elements, then a group for each next part.
 *
 * LSP4IJ asks for all elements at once. Delve then gives only 64 and Xdebug only 100, without a hint that there are more.
 * The other adapters send all of them, and the tree is slow.
 *
 * [read] sends a `variables` request with these arguments.
 */
internal class LargeValues(
  private val server: IDebugProtocolServer,
  private val read: (Map<String, Any>) -> CompletableFuture<VariablesResponse> = { arguments ->
    // LSP4J makes lower case with the language of the system. In Turkish, its enum writes the filter "ındexed". So this is no enum.
    (server as Endpoint).request("variables", arguments).thenApply { it as VariablesResponse }
  },
) {
  private class Part(val reference: Int, val start: Int, val count: Int)

  private class Size(val elements: Int, val named: Int)

  private val sizes = ConcurrentHashMap<Int, Size>()
  private val parts = ConcurrentHashMap<Int, Part>()
  private val nextReference = AtomicInteger(FIRST_REFERENCE)

  val proxy: IDebugProtocolServer = server.intercept { method, argument ->
    if (method == "variables" && argument is VariablesArguments && argument.start == null && argument.count == null) variables(argument) else null
  }

  fun stopped() {
    sizes.clear()
    parts.clear()
  }

  /** Remembers the size of a value that did not come as a variable, for example the result of an evaluation. */
  fun remember(reference: Int?, elements: Int?, named: Int?) {
    if (reference != null && reference > 0 && elements != null && elements > PAGE) sizes[reference] = Size(elements, named ?: 0)
  }

  /** The reference that the adapter knows for [reference]. They are different only for a part of a big array. */
  fun adapterReference(reference: Int): Int = parts[reference]?.reference ?: reference

  private fun variables(arguments: VariablesArguments): CompletableFuture<VariablesResponse> {
    val reference = arguments.variablesReference
    parts[reference]?.let { return show(it) }
    val size = sizes[reference] ?: return server.variables(arguments).thenApply { answer(it.variables.toList()) }
    val elements = show(Part(reference, 0, size.elements))
    if (size.named == 0) return elements
    return elements.thenCombine(read(mapOf("variablesReference" to reference, "filter" to "named")).exceptionally { failure ->
      logger<LargeValues>().info("The adapter does not give the named values", failure)
      answer(emptyList())
    }) { first, last -> answer(first.variables.toList() + last.variables) }
  }

  private fun show(part: Part): CompletableFuture<VariablesResponse> =
    elements(part).thenApply { response ->
      // With a filter, js-debug also gives the prototype.
      answer(response.variables.filter { !it.name.startsWith("[[") }.take(part.count) + groups(part))
    }

  private fun elements(part: Part) =
    read(mapOf("variablesReference" to part.reference, "filter" to "indexed", "start" to part.start, "count" to minOf(PAGE, part.count)))

  private fun groups(part: Part): List<Variable> = split(part.start, part.count).map { (start, count) ->
    Variable().apply {
      name = "[$start…${start + count - 1}]"
      value = ""
      variablesReference = nextReference.getAndIncrement().also { parts[it] = Part(part.reference, start, count) }
    }
  }

  private fun answer(shown: List<Variable>): VariablesResponse {
    for (variable in shown) {
      remember(variable.variablesReference, variable.indexedVariables, variable.namedVariables)
      // A getter of JavaScript. The adapter runs it only when the user opens it, and shows the source text until then.
      if (variable.presentationHint?.lazy == true && variable.variablesReference > 0) variable.value = "(...)"
    }
    return VariablesResponse().apply { variables = shown.toTypedArray() }
  }

  companion object {
    /** Xdebug has pages of this size too. */
    const val PAGE: Int = 100

    /** The adapters count up from 1 or from 1000, so they do not get here. */
    private const val FIRST_REFERENCE = 1_500_000_000

    /** The parts after the first [PAGE] elements, as pairs of start and count. There are [PAGE] at most. */
    internal fun split(start: Int, count: Int): List<Pair<Int, Int>> {
      if (count <= PAGE) return emptyList()
      var size = PAGE.toLong()
      while (count > size * PAGE) size *= PAGE
      val end = start.toLong() + count
      val starts = listOf(start.toLong() + PAGE) + generateSequence(start + size) { it + size }.takeWhile { it < end }.filter { it > start + PAGE }
      return starts.mapIndexed { i, from -> from.toInt() to ((starts.getOrNull(i + 1) ?: end) - from).toInt() }
    }
  }
}
