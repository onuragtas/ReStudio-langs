package dev.restudio.core.dap

import org.eclipse.lsp4j.debug.Variable
import org.eclipse.lsp4j.debug.VariablePresentationHint
import org.eclipse.lsp4j.debug.VariablesArguments
import org.eclipse.lsp4j.debug.VariablesResponse
import org.eclipse.lsp4j.debug.services.IDebugProtocolServer
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletableFuture.completedFuture

class LargeValuesTest {
  private fun answer(vararg shown: Variable) = completedFuture(VariablesResponse().apply { variables = arrayOf(*shown) })

  private fun variable(name: String, value: String, change: Variable.() -> Unit = {}) = Variable().apply { this.name = name; this.value = value; change() }

  /** An adapter with the array 7 that has [size] elements and the value `length`. */
  private fun values(size: Int): LargeValues {
    val server = object : IDebugProtocolServer {
      override fun variables(args: VariablesArguments): CompletableFuture<VariablesResponse> = answer(
        variable("list", "list") { variablesReference = 7; indexedVariables = size; namedVariables = 1 },
        variable("title", "get title() { … }") { variablesReference = 8; presentationHint = VariablePresentationHint().apply { lazy = true } },
      )
    }
    return LargeValues(server) { request ->
      assertEquals(7, request["variablesReference"])
      if (request["filter"] == "named") answer(variable("length", "$size"))
      else {
        val start = request["start"] as Int
        // Xdebug gives a full page, also when the IDE asks for less.
        answer(*(start until minOf(start + 100, size)).map { variable("$it", "${it * 2}") }.toTypedArray(), variable("[[Prototype]]", "Array"))
      }
    }
  }

  private fun LargeValues.children(reference: Int) =
    proxy.variables(VariablesArguments().apply { variablesReference = reference }).join().variables.toList()

  @Test
  fun `a big array shows its start and groups`() {
    val values = values(250)
    val frame = values.children(1)
    assertEquals(listOf("list=list", "title=(...)"), frame.map { "${it.name}=${it.value}" })
    val list = values.children(7)
    assertEquals(100 + 2 + 1, list.size)
    assertEquals("99=198", list[99].let { "${it.name}=${it.value}" })
    assertEquals(listOf("[100…199]", "[200…249]", "length"), list.drop(100).map { it.name })
    val last = values.children(list[101].variablesReference)
    assertEquals(50, last.size)
    assertEquals("249=498", last.last().let { "${it.name}=${it.value}" })
    // A new value goes to the array itself.
    assertEquals(7, values.adapterReference(list[101].variablesReference))
    assertEquals(7, values.adapterReference(7))
  }

  @Test
  fun `the groups cover all elements`() {
    assertEquals(emptyList<Pair<Int, Int>>(), LargeValues.split(0, 100))
    assertEquals(listOf(100 to 1), LargeValues.split(0, 101))
    assertEquals(listOf(100 to 9_900, 10_000 to 10_000, 20_000 to 1), LargeValues.split(0, 20_001))
    for (count in listOf(9_999, 10_000, 10_001, 1_000_000, Int.MAX_VALUE)) {
      val groups = LargeValues.split(0, count)
      assertEquals(count.toLong(), 100 + groups.sumOf { it.second.toLong() })
      assertEquals("$count", true, groups.size <= 100)
      groups.zipWithNext { a, b -> assertEquals(b.first, a.first + a.second) }
    }
    assertEquals(listOf(10_100 to 100, 10_200 to 100), LargeValues.split(10_000, 300))
  }
}
