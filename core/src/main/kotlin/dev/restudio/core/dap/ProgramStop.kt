package dev.restudio.core.dap

import com.intellij.codeInsight.hint.HintManager
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.ui.MessageType
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.xdebugger.XDebugSessionListener
import com.intellij.xdebugger.XSourcePosition
import com.intellij.xdebugger.breakpoints.SuspendPolicy
import com.intellij.xdebugger.breakpoints.XLineBreakpoint
import com.intellij.xdebugger.frame.XExecutionStack
import com.intellij.xdebugger.frame.XStackFrame
import com.redhat.devtools.lsp4ij.dap.DAPDebugProcess
import com.redhat.devtools.lsp4ij.dap.client.DAPStackFrame
import com.redhat.devtools.lsp4ij.dap.client.DAPSuspendContext
import dev.restudio.core.CoreBundle
import org.eclipse.lsp4j.debug.EvaluateArgumentsContext
import org.eclipse.lsp4j.debug.StackFrame
import org.eclipse.lsp4j.debug.StackTraceArguments
import org.eclipse.lsp4j.debug.StoppedEventArguments
import org.eclipse.lsp4j.debug.Thread
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** A step of the user: it started in a frame with [depth] frames, on [line]. */
internal class Step(val kind: Kind, val threadId: Int, val depth: Int, val line: Int) {
  enum class Kind { INTO, OVER, OUT }

  enum class Next { SHOW, STEP_OUT, STEP_OVER }

  /**
   * What to do after a silent breakpoint interrupted this step, or after the request that followed it. The program is now
   * in a frame with [depth] frames, on [line]. The adapter forgot the step, so this finishes it.
   */
  fun next(depth: Int, line: Int, returned: Boolean): Next = when (kind) {
    Kind.INTO -> Next.SHOW
    Kind.OUT -> if (depth >= this.depth) Next.STEP_OUT else Next.SHOW
    Kind.OVER -> when {
      depth > this.depth -> Next.STEP_OUT
      // The program came back into the middle of the line.
      returned && depth == this.depth && line == this.line -> Next.STEP_OVER
      else -> Next.SHOW
    }
  }
}

/**
 * Decides what a `stopped` event of the adapter means for the user.
 *
 * LSP4IJ always stops the session. So a breakpoint that must only log also stopped the program, and the IDE did not show it as
 * paused. The log expression had no effect at all.
 */
internal class ProgramStop(private val client: ExpressionClient, private val process: DAPDebugProcess) {
  private val session get() = process.session

  /** The depth and the line of the last place that the user saw, for each thread. */
  private val places = HashMap<Int, Pair<Int, Int>>()

  @Volatile
  private var step: Step? = null

  /** This asked for the step that runs now, and not the user. */
  @Volatile
  private var returned = false

  /** netcoredbg stops when it cannot evaluate a condition. It tells this only with a text, before the stop. */
  @Volatile
  var failedCondition: String? = null

  /** The user starts a step. Null is "Resume". */
  fun started(kind: Step.Kind?, threadId: Int) {
    val place = synchronized(places) { places[threadId] }
    returned = false
    step = if (kind != null && place != null) Step(kind, threadId, place.first, place.second) else null
  }

  fun handle(args: StoppedEventArguments) {
    val threadId = args.threadId ?: return stopWithoutThread(args)
    val failure = (failedCondition ?: args.text?.takeIf { args.reason == "exception" && it.startsWith(DELVE_CONDITION) }).also { failedCondition = null }
    if (returned && args.text?.contains(DELVE_INTERRUPTED) == true) {
      // This Delve keeps the step of the user. "Continue" finishes it.
      client.resumeSilently(threadId)
      return
    }
    val server = client.debugProtocolServer ?: return
    val isPause = args.reason == "pause"
    client.getThreads(true).thenCombineAsync(server.stackTrace(StackTraceArguments().apply { this.threadId = threadId }), { threads, trace ->
      val frames = trace.stackFrames?.toList().orEmpty()
      // "Pause" stops all threads, and the adapter names any of them.
      if (isPause && frames.none(::isOwnCode)) stopWithoutThread(args) else stopped(args, threads, frames, failure)
    }, AppExecutorUtil.getAppExecutorService()).exceptionally { logger<ProgramStop>().warn("Cannot show the stop of the program", it) }
  }

  /**
   * The program stopped, and the adapter names no thread, or one without own code. Delve does this after "Pause" when each
   * goroutine waits. This shows the first thread that runs the own code.
   */
  private fun stopWithoutThread(args: StoppedEventArguments) {
    val server = client.debugProtocolServer ?: return
    client.getThreads(true).thenAcceptAsync({ threads ->
      val known = threads.filter { it.id > 0 }.ifEmpty { threads.toList() }
      val stacks = known.asSequence().take(MAX_THREADS).map { thread ->
        val trace = server.stackTrace(StackTraceArguments().apply { threadId = thread.id }).orTimeout(TIMEOUT, TimeUnit.SECONDS)
        thread.id to runCatching { trace.join().stackFrames?.toList() }.getOrNull().orEmpty()
      }
      val (id, frames) = stacks.firstOrNull { (_, frames) -> frames.any(::isOwnCode) } ?: stacks.firstOrNull { it.first == args.threadId } ?: stacks.firstOrNull()
                         ?: return@thenAcceptAsync
      args.threadId = id
      stopped(args, threads, frames, null)
    }, AppExecutorUtil.getAppExecutorService()).exceptionally { logger<ProgramStop>().warn("Cannot show the stop of the program", it); null }
  }

  private fun stopped(args: StoppedEventArguments, threads: Array<Thread>, frames: List<StackFrame>, failure: String?) {
    val top = frames.firstOrNull()
    val handler = process.breakpointHandler
    val atCursor = (handler as? FileBreakpointHandler)?.isCursor(top) == true
    val breakpoint = top?.let(handler::findBreakpoint) as? XLineBreakpoint<*>
    val interrupted = step?.takeIf { it.threadId == args.threadId }
    // php-debug calls each stop after a step request a step, also the stop at a breakpoint in a called function.
    val inCalledFunction = interrupted != null && !returned && interrupted.kind == Step.Kind.OVER && frames.size > interrupted.depth
    val isStep = args.reason in STEP_REASONS && !(args.reason == "step" && inCalledFunction)

    if (interrupted != null && returned && isStep && top != null) {
      when (interrupted.next(frames.size, top.line, returned = true)) {
        Step.Next.STEP_OUT -> return client.stepOutSilently(args.threadId)
        Step.Next.STEP_OVER -> return client.nextSilently(args.threadId)
        Step.Next.SHOW -> Unit
      }
    }

    val frame = top?.let { DAPStackFrame(client, it) }
    val isBreakpoint = breakpoint != null && frame != null && !isStep && !atCursor
    if (isBreakpoint && failure != null) {
      when (val holds = holds(breakpoint, frame)) {
        null -> process.print(failure, ConsoleViewContentType.LOG_ERROR_OUTPUT)
        else -> if (!holds) return goOn(args, frames, interrupted) { show(args, threads, frames, null, null) }
      }
    }
    if (!isBreakpoint || breakpoint.suspendPolicy != SuspendPolicy.NONE) {
      return show(args, threads, frames, breakpoint?.takeIf { it.suspendPolicy != SuspendPolicy.NONE && !atCursor }, frame.takeIf { isBreakpoint })
    }
    // This does not suspend the session. It only writes what the breakpoint logs.
    session.breakpointReached(breakpoint, logText(breakpoint, frame), context(threads, args.threadId, frames, DAPSuspendContext(client)))
    goOn(args, frames, interrupted) { show(args, threads, frames, null, null) }
  }

  /** The breakpoint does not stop the program. But it interrupted the step of the user, and this finishes the step. */
  private fun goOn(args: StoppedEventArguments, frames: List<StackFrame>, interrupted: Step?, show: () -> Unit) {
    if (interrupted == null) return client.resumeSilently(args.threadId)
    val next = interrupted.next(frames.size, frames[0].line, returned = false)
    returned = true
    when (next) {
      Step.Next.STEP_OUT -> client.stepOutSilently(args.threadId)
      Step.Next.STEP_OVER -> client.nextSilently(args.threadId)
      Step.Next.SHOW -> show()
    }
  }

  private fun show(args: StoppedEventArguments, threads: Array<Thread>, frames: List<StackFrame>, breakpoint: XLineBreakpoint<*>?, logFrame: DAPStackFrame?) {
    val show = { showNow(args, threads, frames, breakpoint, logFrame) }
    client.descriptor?.stops?.stopped(client, show) ?: show()
  }

  private fun showNow(args: StoppedEventArguments, threads: Array<Thread>, frames: List<StackFrame>, breakpoint: XLineBreakpoint<*>?, logFrame: DAPStackFrame?) {
    step = null
    (process.breakpointHandler as? FileBreakpointHandler)?.stopped()
    frames.firstOrNull()?.let { synchronized(places) { places[args.threadId] = frames.size to it.line } }
    val context = context(threads, args.threadId, frames, session.suspendContext as? DAPSuspendContext ?: DAPSuspendContext(client))
    if (breakpoint != null) {
      session.breakpointReached(breakpoint, logFrame?.let { logText(breakpoint, it) }, context)
      return
    }
    session.positionReached(context)
    if (args.reason != "exception" && args.reason != "pause") return
    val stack = context.activeExecutionStack ?: return
    val shown = projectFrame(stack, frames) ?: stack.topFrame ?: return
    if (shown != stack.topFrame) select(stack, shown)
    if (args.reason == "exception") shown.sourcePosition?.let { showException(args, it) }
  }

  private fun context(threads: Array<Thread>, threadId: Int, frames: List<StackFrame>, context: DAPSuspendContext): DAPSuspendContext {
    // The thread can be missing in the list, for example when it ends just now.
    val known = if (threads.any { it.id == threadId }) threads.toList() else threads.toList() + Thread().apply { id = threadId; name = "" }
    for (thread in known) context.addToExecutionStack(thread, frames.toTypedArray().takeIf { thread.id == threadId })
    return context
  }

  /** Null when the condition has no value. Then the user must see the stop. */
  private fun holds(breakpoint: XLineBreakpoint<*>, frame: DAPStackFrame): Boolean? {
    val condition = breakpoint.conditionExpression?.expression?.takeIf { it.isNotBlank() } ?: return null
    return evaluate(condition, frame).handle { value, error ->
      if (error != null) logger<ProgramStop>().info("Cannot evaluate the condition $condition", error)
      value?.lowercase()?.toBooleanStrictOrNull()
    }.get(TIMEOUT, TimeUnit.SECONDS)
  }

  private fun logText(breakpoint: XLineBreakpoint<*>, frame: DAPStackFrame): String? {
    val expression = breakpoint.logExpressionObject?.expression?.takeIf { it.isNotBlank() } ?: return null
    return evaluate(expression, frame).exceptionally { failure ->
      CoreBundle.message("debugger.log.failed", expression, (failure.cause ?: failure).message.orEmpty())
    }.get(TIMEOUT, TimeUnit.SECONDS)
  }

  private fun evaluate(expression: String, frame: DAPStackFrame): CompletableFuture<String> {
    client.stopFrame = frame
    return client.evaluate(expression, frame.frameId, EvaluateArgumentsContext.WATCH)
      .orTimeout(TIMEOUT - 1, TimeUnit.SECONDS)
      .whenComplete { _, _ -> client.stopFrame = null }
      .thenApply { it.result }
  }

  /** The program stopped in a library, for example where Go throws a panic. The user wants to see the own code. */
  private fun projectFrame(stack: XExecutionStack, frames: List<StackFrame>): XStackFrame? {
    val index = frames.indexOfFirst { isOwnCode(it) }
    if (index <= 0) return null
    var shown: XStackFrame? = null
    stack.computeStackFrames(0, object : XExecutionStack.XStackFrameContainer {
      override fun addStackFrames(stackFrames: List<XStackFrame>, last: Boolean) {
        shown = stackFrames.getOrNull(index)
      }

      override fun errorOccurred(errorMessage: String) = Unit
    })
    return shown
  }

  /** Shows [frame]. The list of the frames selects its first frame when it opens, so this selects [frame] one more time. */
  private fun select(stack: XExecutionStack, frame: XStackFrame) {
    val context = session.suspendContext
    val listener = object : XDebugSessionListener {
      private val done = AtomicBoolean()

      override fun stackFrameChanged() {
        if (session.currentStackFrame === frame || session.suspendContext !== context || !done.compareAndSet(false, true)) return
        ApplicationManager.getApplication().invokeLater({
          if (session.suspendContext === context) session.setCurrentStackFrame(stack, frame, false)
        }, process.project.disposed)
      }
    }
    session.addSessionListener(listener)
    // After this time, the user selected the frame.
    AppExecutorUtil.getAppScheduledExecutorService().schedule({ session.removeSessionListener(listener) }, 3, TimeUnit.SECONDS)
    session.setCurrentStackFrame(stack, frame, false)
  }

  private fun isOwnCode(frame: StackFrame): Boolean {
    val path = frame.source?.path ?: return false
    if (LIBRARIES.any { it in path }) return false
    val file = LocalFileSystem.getInstance().findFileByPath(path) ?: return false
    return runReadActionBlocking { ProjectFileIndex.getInstance(process.project).isInContent(file) }
  }

  private fun showException(args: StoppedEventArguments, position: XSourcePosition) {
    val text = listOfNotNull(CoreBundle.message("debugger.exception", args.text.orEmpty()), args.description?.takeIf { it.isNotBlank() && it != args.text }).joinToString("\n")
    // The platform opens the file first.
    AppExecutorUtil.getAppScheduledExecutorService().schedule({
      ApplicationManager.getApplication().invokeLater({
        val editor = FileEditorManager.getInstance(process.project).getEditors(position.file).firstNotNullOfOrNull { (it as? TextEditor)?.editor }
        if (editor != null && session.isSuspended) {
          HintManager.getInstance().showErrorHint(editor, text, position.offset, position.offset, HintManager.ABOVE, HintManager.HIDE_BY_ANY_KEY or HintManager.UPDATE_BY_SCROLLING, 0)
        }
      }, process.project.disposed)
    }, 1, TimeUnit.SECONDS)
  }

  private companion object {
    const val TIMEOUT = 30L
    const val MAX_THREADS = 100
    const val DELVE_CONDITION = "error evaluating expression"
    const val DELVE_INTERRUPTED = "previous step is interrupted by a breakpoint"
    val STEP_REASONS = setOf("step", "pause", "entry", "goto")
    val LIBRARIES = listOf("/node_modules/", "/vendor/")
  }
}
