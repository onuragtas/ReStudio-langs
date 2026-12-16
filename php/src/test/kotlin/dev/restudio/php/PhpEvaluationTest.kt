package dev.restudio.php

import dev.restudio.php.debug.PhpEvaluation
import dev.restudio.php.debug.PhpStatements
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class PhpEvaluationTest {
  @Test
  fun `one expression stays as it is`() {
    for (text in listOf("\$a = 3", "\$a;", "throw new Exception('x; y')", "fn(\$x) => \$x * 2", "function (\$x) { return 1; }", "\$functions", "iffy()", "match (1) { 1 => 2 }", "doIt()")) {
      assertEquals(text, PhpEvaluation.prepare(text))
    }
  }

  @Test
  fun `the last statement gives the value`() {
    assertEquals("\$f = function () { return 1; };\nreturn \$f();", code("\$f = function () { return 1; }; \$f()"))
    assertEquals("\nforeach (\$a as \$b) { echo \$b; }", code("foreach (\$a as \$b) { echo \$b; }"))
    assertEquals("if (\$a) { \$b = 1; } else { \$b = 2; }\nreturn \$b;", code("if (\$a) { \$b = 1; } else { \$b = 2; } \$b"))
    assertEquals("\$a = 'x;';\nreturn 5;", code("\$a = 'x;'; return 5;"))
  }

  @Test
  fun `a new function gets an own name`() {
    val text = code("function twice(\$twice) { return \$twice * 2; } \$o->twice(1) + twice(4)")
    val name = checkNotNull(Regex("""^function (twice__\w+)\(""").find(text)).groupValues[1]
    assertEquals("function $name(\$twice) { return \$twice * 2; }\nreturn \$o->twice(1) + $name(4);", text)
  }

  @Test
  fun `the end of a statement is outside of texts and brackets`() {
    assertEquals(listOf("do { \$a++; } while (\$a < 3);", "\$a;"), PhpStatements.split("do { \$a++; } while (\$a < 3); \$a"))
    assertEquals(listOf("for (\$i = 0; \$i < 3; \$i++) \$a++;", "\$a;"), PhpStatements.split("for (\$i = 0; \$i < 3; \$i++) \$a++; \$a"))
    assertEquals(listOf("\$a = \"}; {\";", "/* ; */ \$a;"), PhpStatements.split("\$a = \"}; {\"; /* ; */ \$a"))
    assertTrue(PhpStatements.split(" ; ").isEmpty())
  }

  private fun code(text: String): String {
    val prepared = PhpEvaluation.prepare(text)
    val encoded = checkNotNull(Regex("""^eval\(base64_decode\('(.+)'\)\)$""").find(prepared)) { prepared }.groupValues[1]
    return String(Base64.getDecoder().decode(encoded))
  }
}
