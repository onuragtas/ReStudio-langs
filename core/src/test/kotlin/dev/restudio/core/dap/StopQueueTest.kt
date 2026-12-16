package dev.restudio.core.dap

import org.junit.Assert.assertEquals
import org.junit.Test

class StopQueueTest {
  private val queue = StopQueue<String>()
  private val shown = ArrayList<String>()

  private fun stop(process: String, place: String) = queue.stopped(process) { shown += place }

  @Test
  fun `the second process shows after the first one goes on`() {
    stop("a", "a1")
    stop("b", "b1")
    stop("a", "a2")
    assertEquals(listOf("a1", "a2"), shown)
    queue.goesOn("a")
    assertEquals(listOf("a1", "a2", "b1"), shown)
    stop("a", "a3")
    queue.goesOn("b")
    assertEquals(listOf("a1", "a2", "b1", "a3"), shown)
  }

  @Test
  fun `a process that ended does not show`() {
    stop("a", "a1")
    stop("b", "b1")
    queue.goesOn("b")
    queue.goesOn("a")
    assertEquals(listOf("a1"), shown)
    stop("c", "c1")
    assertEquals(listOf("a1", "c1"), shown)
  }
}
