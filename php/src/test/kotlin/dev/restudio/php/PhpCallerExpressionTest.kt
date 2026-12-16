package dev.restudio.php

import dev.restudio.php.debug.PhpCallerExpression
import org.eclipse.lsp4j.debug.EvaluateResponse
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException

class PhpCallerExpressionTest {
  private val values = mapOf(
    "\$n" to "3", "\$name" to "\"it's \\\"", "\$list" to "array(5)", "\$list[(3)]" to "9", "\$order->total" to "1.5",
    "\$order" to "Order", "\$flag" to "true", "\$map['a b']" to "null", "\$map" to "array(1)",
  )

  private fun response(text: String) = CompletableFuture.completedFuture(EvaluateResponse().apply { result = text })

  /** Returns what Xdebug runs in the top frame, or `read` and the place. */
  private fun run(expression: String): String {
    var code: String? = null
    var place = ""
    PhpCallerExpression { place = it; response(values[it] ?: "no result") }.evaluate(expression) { code = it; response(it) }.join()
    return code ?: "read $place"
  }

  private fun error(expression: String): String {
    val failure = assertThrows(CompletionException::class.java) { run(expression) }
    assertTrue(failure.cause is ResponseErrorException)
    return failure.cause!!.message!!
  }

  @Test
  fun `the values of the caller go into the expression`() {
    assertEquals("(3) + (1.5) * 2", run("\$n + \$order->total * 2"))
    assertEquals("strlen('it\\'s \\\\')", run("strlen(\$name)"))
    assertEquals("(9) > 1 && (true)", run("\$list[\$n] > 1 && \$flag"))
    assertEquals("(null) ?? '\$n'", run("\$map['a b'] ?? '\$n'"))
  }

  @Test
  fun `a place needs no code`() {
    assertEquals("read \$order", run(" \$order "))
    assertEquals("read \$order->total", run("\$order->total"))
  }

  @Test
  fun `a value that has no text gives an error`() {
    assertTrue("\$list" in error("count(\$list)"))
    assertTrue("\$order" in error("\$order->total()"))
    assertTrue("\$nope" in error("\$nope + 1"))
    assertTrue("\"a \$n\"" in error("\"a \$n\" . 'b'"))
  }
}
