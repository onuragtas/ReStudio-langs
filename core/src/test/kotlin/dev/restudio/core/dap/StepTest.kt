package dev.restudio.core.dap

import dev.restudio.core.dap.Step.Kind
import dev.restudio.core.dap.Step.Next
import org.junit.Assert.assertEquals
import org.junit.Test

/** A breakpoint that only logs interrupts a step of the user. The step must still end where the user expects it. */
class StepTest {
  @Test
  fun `step over goes back to the function`() {
    val step = Step(Kind.OVER, 1, depth = 3, line = 10)
    assertEquals(Next.STEP_OUT, step.next(depth = 5, line = 40, returned = false))
    assertEquals(Next.STEP_OUT, step.next(depth = 4, line = 30, returned = true))
    assertEquals(Next.STEP_OVER, step.next(depth = 3, line = 10, returned = true))
    assertEquals(Next.SHOW, step.next(depth = 3, line = 11, returned = true))
    // The breakpoint is on the next line. A loop can also come back to the same line.
    assertEquals(Next.SHOW, step.next(depth = 3, line = 11, returned = false))
    assertEquals(Next.SHOW, step.next(depth = 3, line = 10, returned = false))
    assertEquals(Next.SHOW, step.next(depth = 2, line = 5, returned = false))
  }

  @Test
  fun `step out leaves the function`() {
    val step = Step(Kind.OUT, 1, depth = 3, line = 10)
    assertEquals(Next.STEP_OUT, step.next(depth = 4, line = 40, returned = false))
    assertEquals(Next.STEP_OUT, step.next(depth = 3, line = 11, returned = false))
    assertEquals(Next.SHOW, step.next(depth = 2, line = 5, returned = true))
  }

  @Test
  fun `step into ends at the first line`() {
    assertEquals(Next.SHOW, Step(Kind.INTO, 1, depth = 3, line = 10).next(depth = 4, line = 40, returned = false))
  }
}
