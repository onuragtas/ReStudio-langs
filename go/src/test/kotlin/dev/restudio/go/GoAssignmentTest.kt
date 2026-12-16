package dev.restudio.go

import dev.restudio.go.debug.GoArguments
import dev.restudio.go.debug.GoAssignment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GoAssignmentTest {
  @Test
  fun `an assignment has a target and a value`() {
    assertEquals(GoAssignment("count", "5"), GoAssignment.parse("count = 5;"))
    assertEquals(GoAssignment("prices[f(1, 2)]", "\"a=b;\""), GoAssignment.parse("prices[f(1, 2)] = \"a=b;\""))
    assertEquals(GoAssignment("m[\"a=b\"]", "1"), GoAssignment.parse("call m[\"a=b\"] = 1"))
    assertEquals(GoAssignment("ok", "a == b"), GoAssignment.parse("ok = a == b"))
  }

  @Test
  fun `an operator becomes a part of the value`() {
    assertEquals(GoAssignment("count", "count * (a + 1)"), GoAssignment.parse("count *= a + 1"))
    assertEquals(GoAssignment("count", "count << (2)"), GoAssignment.parse("count <<= 2"))
    assertEquals(GoAssignment("count", "count &^ (2)"), GoAssignment.parse("count &^= 2"))
    assertEquals(GoAssignment("count", "count + 1"), GoAssignment.parse("count++"))
    assertEquals(GoAssignment("b.count", "b.count - 1"), GoAssignment.parse("b.count--"))
  }

  @Test
  fun `other texts are no assignment`() {
    for (text in listOf("a == b", "a != b", "a <= b", "a >= b", "a := 1", "a, b = 1, 2", "a = 1; b = 2", "a +", "= 1", "\"a = b\"")) {
      assertNull(text, GoAssignment.parse(text))
    }
  }

  @Test
  fun `the arguments are in the outer brackets`() {
    fun arguments(text: String) = GoArguments.find(text).map(text::substring)
    assertEquals(listOf("a + \",)\"", "g(1, 2)", "3"), arguments("f(a + \",)\", g(1, 2)).h( 3 )"))
    assertEquals(listOf("name + \"x\"", "1"), arguments("&Item{Code: name + \"x\", Count: 1}"))
    assertEquals(emptyList<String>(), arguments("f() + prices[1 + 2]"))
  }

  @Test
  fun `a sum and a text conversion make a new value`() {
    assertTrue(GoArguments.isCalculated("a + b"))
    assertTrue(GoArguments.isCalculated("string(bytes)"))
    assertFalse(GoArguments.isCalculated("f(a + b)"))
    assertFalse(GoArguments.isCalculated("\"a + b\""))
  }
}
