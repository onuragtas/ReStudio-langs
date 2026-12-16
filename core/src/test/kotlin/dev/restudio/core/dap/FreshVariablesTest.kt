package dev.restudio.core.dap

import org.eclipse.lsp4j.debug.EvaluateArguments
import org.eclipse.lsp4j.debug.EvaluateResponse
import org.eclipse.lsp4j.debug.Scope
import org.eclipse.lsp4j.debug.ScopesArguments
import org.eclipse.lsp4j.debug.ScopesResponse
import org.eclipse.lsp4j.debug.Variable
import org.eclipse.lsp4j.debug.VariablesArguments
import org.eclipse.lsp4j.debug.VariablesResponse
import org.eclipse.lsp4j.debug.services.IDebugProtocolServer
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.CompletableFuture

class FreshVariablesTest {
  private val present = mapOf("count" to "5", "name" to "'b'")
  private val scopes = listOf(
    listOf("count" to "1", "this" to "undefined"),
    listOf("count" to "0", "name" to "'a'", "later" to "undefined"),
  )

  private val server = object : IDebugProtocolServer {
    override fun scopes(args: ScopesArguments): CompletableFuture<ScopesResponse> = CompletableFuture.completedFuture(ScopesResponse().apply {
      scopes = Array(2) { Scope().apply { name = "Scope $it"; variablesReference = it + 1 } }
    })

    override fun variables(args: VariablesArguments): CompletableFuture<VariablesResponse> = CompletableFuture.completedFuture(VariablesResponse().apply {
      variables = this@FreshVariablesTest.scopes[args.variablesReference - 1].map { (key, text) -> Variable().apply { name = key; value = text } }.toTypedArray()
    })

    override fun evaluate(args: EvaluateArguments): CompletableFuture<EvaluateResponse> =
      present[args.expression]?.let { CompletableFuture.completedFuture(EvaluateResponse().apply { result = it }) }
        ?: CompletableFuture.failedFuture(IllegalStateException("no ${args.expression}"))
  }

  @Test
  fun `the values are new after a change`() {
    val fresh = FreshVariables(server)
    assertEquals(listOf("count=1", "this=undefined"), fresh.show(0))
    fresh.changed()
    assertEquals(listOf("count=5", "this=undefined"), fresh.show(0))
    // The other `count` is hidden, and `later` has no value yet.
    assertEquals(listOf("count=0", "name='b'", "later=undefined"), fresh.show(1))
    fresh.stopped()
    assertEquals(listOf("count=1", "this=undefined"), fresh.show(0))
  }

  private fun FreshVariables.show(scope: Int): List<String> {
    val reference = proxy.scopes(ScopesArguments()).join().scopes[scope].variablesReference
    return proxy.variables(VariablesArguments().apply { variablesReference = reference }).join().variables.map { "${it.name}=${it.value}" }
  }
}
