package dev.restudio.core.dap

import org.eclipse.lsp4j.debug.SetBreakpointsArguments
import org.eclipse.lsp4j.debug.SetBreakpointsResponse
import org.eclipse.lsp4j.debug.services.IDebugProtocolServer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Keeps the program in its place until the adapter has the new breakpoints.
 *
 * php-debug answers `setBreakpoints` at once, and gives the breakpoints to Xdebug after that. When the program went on before,
 * Xdebug got them only at the next stop. So "Run to Cursor" ran to the end of the script. The adapter tells each breakpoint
 * that is ready with a `breakpoint` event.
 */
internal class LateBreakpoints(server: IDebugProtocolServer) {
  private val waiting = ConcurrentHashMap.newKeySet<Int>()

  @Volatile
  private var ready: CompletableFuture<Void?> = CompletableFuture.completedFuture(null)

  val proxy: IDebugProtocolServer = server.intercept { method, argument ->
    if (method == "setBreakpoints") server.setBreakpoints(argument as SetBreakpointsArguments).thenApply { it.also(::answered) } else null
  }

  /** The adapter told the state of a breakpoint. */
  fun changed(id: Int?) {
    if (id != null && waiting.remove(id) && waiting.isEmpty()) ready.complete(null)
  }

  private fun answered(response: SetBreakpointsResponse?) {
    val late = response?.breakpoints.orEmpty().filter { !it.isVerified }.mapNotNull { it.id }
    waiting.clear()
    ready.complete(null)
    if (late.isEmpty()) return
    waiting.addAll(late)
    // A breakpoint in a file that the program did not load gets no event.
    ready = CompletableFuture<Void?>().completeOnTimeout(null, TIMEOUT, TimeUnit.MILLISECONDS)
  }

  /** Sends a [request] that lets the program go on. */
  fun <T> whenReady(request: () -> CompletableFuture<T>): CompletableFuture<T> = if (ready.isDone) request() else ready.thenCompose { request() }

  private companion object {
    const val TIMEOUT = 500L
  }
}
