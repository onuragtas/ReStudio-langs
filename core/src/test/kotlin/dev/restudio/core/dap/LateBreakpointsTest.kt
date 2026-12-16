package dev.restudio.core.dap

import org.eclipse.lsp4j.debug.Breakpoint
import org.eclipse.lsp4j.debug.ContinueArguments
import org.eclipse.lsp4j.debug.ContinueResponse
import org.eclipse.lsp4j.debug.SetBreakpointsArguments
import org.eclipse.lsp4j.debug.SetBreakpointsResponse
import org.eclipse.lsp4j.debug.services.IDebugProtocolServer
import org.junit.Assert.assertEquals
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** php-debug gives a new breakpoint to Xdebug after its answer. The program must wait for this. */
class LateBreakpointsTest {
  private val requests = ArrayList<String>()
  private var answer = emptyArray<Breakpoint>()

  private val server = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(IDebugProtocolServer::class.java)) { _, method, _ ->
    requests += method.name
    when (method.name) {
      "setBreakpoints" -> CompletableFuture.completedFuture(SetBreakpointsResponse().apply { breakpoints = answer })
      else -> CompletableFuture.completedFuture(ContinueResponse())
    }
  } as IDebugProtocolServer
  private val late = LateBreakpoints(server)

  private fun breakpoint(number: Int, ready: Boolean) = Breakpoint().apply { id = number; isVerified = ready }

  @Test
  fun `the program goes on after the last breakpoint is ready`() {
    answer = arrayOf(breakpoint(1, false), breakpoint(2, false))
    late.proxy.setBreakpoints(SetBreakpointsArguments()).join()
    late.changed(1)
    val run = late.whenReady { server.continue_(ContinueArguments()) }
    assertEquals(listOf("setBreakpoints"), requests)
    late.changed(2)
    run.get(10, TimeUnit.SECONDS)
    assertEquals(listOf("setBreakpoints", "continue_"), requests)
  }

  @Test
  fun `a ready breakpoint does not delay the program`() {
    answer = arrayOf(breakpoint(1, true))
    late.proxy.setBreakpoints(SetBreakpointsArguments()).join()
    late.whenReady { server.continue_(ContinueArguments()) }
    assertEquals(listOf("setBreakpoints", "continue_"), requests)
  }

  @Test
  fun `a breakpoint in a file that is not loaded delays the program only for a moment`() {
    answer = arrayOf(breakpoint(1, false))
    late.proxy.setBreakpoints(SetBreakpointsArguments()).join()
    late.whenReady { server.continue_(ContinueArguments()) }.get(10, TimeUnit.SECONDS)
    assertEquals(listOf("setBreakpoints", "continue_"), requests)
  }
}
