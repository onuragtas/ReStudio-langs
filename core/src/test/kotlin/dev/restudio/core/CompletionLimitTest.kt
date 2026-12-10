package dev.restudio.core

import dev.restudio.core.lsp.CompletionLimit
import dev.restudio.core.lsp.CompletionLimit.Decision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class CompletionLimitTest {
  @Test
  fun `a short list keeps all the items`() {
    val limit = CompletionLimit(total = 984, maxItems = 1000)
    assertFalse(limit.active)
    assertEquals(Decision.ADD, limit.decide(false))
  }

  @Test
  fun `a long list keeps the first matched items and then asks again on a prefix change`() {
    val limit = CompletionLimit(total = 23632, maxItems = 2)
    assertEquals(Decision.SKIP, limit.decide(false))
    assertEquals(Decision.ADD, limit.decide(true))
    assertEquals(Decision.ADD, limit.decide(true))
    assertEquals(Decision.SKIP_FIRST_OVER_LIMIT, limit.decide(true))
    assertEquals(Decision.SKIP, limit.decide(true))
    assertEquals(Decision.SKIP, limit.decide(false))
  }
}
