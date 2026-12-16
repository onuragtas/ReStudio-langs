package dev.restudio.core.dap

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.intellij.execution.process.AnsiEscapeDecoder
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.ui.AppUIUtil
import com.redhat.devtools.lsp4ij.dap.DAPDebugProcess
import com.redhat.devtools.lsp4ij.dap.DebugMode
import com.redhat.devtools.lsp4ij.dap.client.DAPClient
import com.redhat.devtools.lsp4ij.dap.client.DAPStackFrame
import com.redhat.devtools.lsp4ij.settings.ServerTrace
import dev.restudio.core.CoreBundle
import org.eclipse.lsp4j.debug.BreakpointEventArguments
import org.eclipse.lsp4j.debug.ContinueResponse
import org.eclipse.lsp4j.debug.EvaluateArgumentsContext
import org.eclipse.lsp4j.debug.EvaluateResponse
import org.eclipse.lsp4j.debug.ExitedEventArguments
import org.eclipse.lsp4j.debug.ModuleEventArguments
import org.eclipse.lsp4j.debug.OutputEventArguments
import org.eclipse.lsp4j.debug.OutputEventArgumentsCategory
import org.eclipse.lsp4j.debug.PauseArguments
import org.eclipse.lsp4j.debug.SetExpressionArguments
import org.eclipse.lsp4j.debug.SetExpressionResponse
import org.eclipse.lsp4j.debug.SetVariableResponse
import org.eclipse.lsp4j.debug.SteppingGranularity
import org.eclipse.lsp4j.debug.StoppedEventArguments
import org.eclipse.lsp4j.debug.TerminatedEventArguments
import org.eclipse.lsp4j.debug.services.IDebugProtocolServer
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.eclipse.lsp4j.jsonrpc.messages.ResponseError
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Helps a debug adapter with an expression that it cannot evaluate, for example a function call in Delve.
 * One object belongs to one debug session.
 */
interface ExpressionEvaluation {
  /** Changes an expression before the adapter gets it. The text of the mouse over the code does not come here. */
  fun prepare(expression: String): String = expression

  /**
   * Evaluates [expression] in the frame [frameId] below the top frame. Null when the adapter can do this itself.
   * The mouse over the code never calls this.
   */
  fun evaluateInCaller(client: ExpressionClient, expression: String, frameId: Int, context: String): CompletableFuture<EvaluateResponse>? = null

  /**
   * The adapter did not evaluate [expression] and gave [error]. Returns an other evaluation, or null to show [error].
   * The mouse over the code never calls this, because an evaluation here can change the program.
   */
  fun retry(client: ExpressionClient, expression: String, frameId: Int?, context: String, error: ResponseErrorException): CompletableFuture<EvaluateResponse>? = null
}

/**
 * The DAP client of all adapters that the plugins register.
 *
 * It gives a failed expression to [evaluation], and it shows the reason of the adapter. LSP4IJ shows only the short
 * message, and for Delve this is always "Unable to evaluate expression". The reason is in the body of the response.
 */
class ExpressionClient(
  private val process: DAPDebugProcess,
  dapParameters: Map<String, Any>,
  isDebug: Boolean,
  debugMode: DebugMode,
  serverTrace: ServerTrace,
  private val parent: DAPClient?,
  private val evaluation: ExpressionEvaluation?,
  /** The adapter prints a line break in a string as `\n`. It is false for PHP, which prints the line break itself. */
  val escapesText: Boolean = true,
  /** The adapter shows the variables from the moment of the stop. See [FreshVariables]. */
  private val copiesVariables: Boolean = false,
) : DAPClient(process, dapParameters, isDebug, debugMode, serverTrace, parent) {
  private val modules = CopyOnWriteArraySet<String>()

  private val stop = ProgramStop(this, process)
  internal val descriptor get() = process.serverDescriptor as? FileDebugAdapterDescriptor

  @Volatile
  private var fresh: FreshVariables? = null

  @Volatile
  private var large: LargeValues? = null

  @Volatile
  private var late: LateBreakpoints? = null

  /** The frame of a breakpoint while the IDE evaluates its condition. The session has no frame at this time. */
  @Volatile
  internal var stopFrame: DAPStackFrame? = null

  override fun getDebugProtocolServer(): IDebugProtocolServer? {
    val adapter = super.getDebugProtocolServer() ?: return null
    return (large ?: synchronized(modules) {
      large ?: run {
        val server = LateBreakpoints(adapter).also { late = it }.proxy
        LargeValues(if (copiesVariables) FreshVariables(server).also { fresh = it }.proxy else server).also { large = it }
      }
    }).proxy
  }

  override fun breakpoint(args: BreakpointEventArguments) {
    late?.changed(args.breakpoint?.id)
    super.breakpoint(args)
  }

  override fun stopped(args: StoppedEventArguments) {
    fresh?.stopped()
    large?.stopped()
    stop.handle(args)
  }

  override fun continue_(threadId: Int): CompletableFuture<ContinueResponse> {
    stop.started(null, threadId)
    return goOn { super.continue_(threadId) }.also { descriptor?.stops?.goesOn(this) }
  }

  override fun next(threadId: Int, granularity: SteppingGranularity?) {
    stop.started(Step.Kind.OVER, threadId)
    step { super.next(threadId, granularity) }
  }

  override fun stepIn(threadId: Int, targetId: Int?, granularity: SteppingGranularity?) {
    stop.started(Step.Kind.INTO, threadId)
    step { super.stepIn(threadId, targetId, granularity) }
  }

  override fun stepOut(threadId: Int, granularity: SteppingGranularity?) {
    stop.started(Step.Kind.OUT, threadId)
    step { super.stepOut(threadId, granularity) }
  }

  // The requests of the IDE itself. They keep the step of the user.
  internal fun resumeSilently(threadId: Int) {
    goOn { super.continue_(threadId) }
  }

  internal fun nextSilently(threadId: Int): Unit = step { super.next(threadId, null) }

  internal fun stepOutSilently(threadId: Int): Unit = step { super.stepOut(threadId, null) }

  private fun <T> goOn(request: () -> CompletableFuture<T>): CompletableFuture<T> = late?.whenReady(request) ?: request()

  private fun step(request: () -> Unit) {
    goOn {
      request()
      CompletableFuture.completedFuture(null)
    }
  }

  /** Stops the running program. It is false for a process without a thread, for example the parent session of js-debug. */
  internal fun pause(): CompletableFuture<Boolean> =
    getThreads(true).thenCompose { threads ->
      val thread = threads.firstOrNull() ?: return@thenCompose CompletableFuture.completedFuture(false)
      debugProtocolServer!!.pause(PauseArguments().apply { threadId = thread.id }).thenApply { true }
    }.recover { CompletableFuture.failedFuture(withReason(it)) }

  override fun setVariable(name: String, variablesReference: Int, value: String): CompletableFuture<SetVariableResponse> {
    fresh?.changed()
    return super.setVariable(name, large?.adapterReference(variablesReference) ?: variablesReference, value)
      .whenComplete { value, _ -> large?.remember(value?.variablesReference, value?.indexedVariables, value?.namedVariables) }
  }

  /** The paths of the modules that the adapter reported, for example the assemblies of a .NET program. */
  val modulePaths: Set<String> get() = modules

  /** The frame that the user looks at. */
  val currentFrame: DAPStackFrame? get() = stopFrame ?: process.currentDapStackFrame

  override fun module(args: ModuleEventArguments) {
    args.module?.path?.let(modules::add)
  }

  private val colors = AnsiEscapeDecoder()

  /** js-debug also sends its telemetry as output. This is not a text of the program. */
  override fun output(args: OutputEventArguments) {
    val text = args.output.orEmpty()
    when {
      args.category == OutputEventArgumentsCategory.TELEMETRY || text.isEmpty() -> Unit
      text.startsWith(NETCOREDBG_CONDITION) -> stop.failedCondition = text
      else -> {
        val shown = descriptor?.input?.shellText?.let { text.replace(it, "") } ?: text
        val isError = args.category == OutputEventArgumentsCategory.STDERR
        val type = if (isError) ConsoleViewContentType.LOG_ERROR_OUTPUT else ConsoleViewContentType.LOG_INFO_OUTPUT
        val stream = if (isError) ProcessOutputTypes.STDERR else ProcessOutputTypes.STDOUT
        // LSP4IJ puts a line break after each text, and it leaves out an empty line. It also shows the codes of a color.
        synchronized(colors) {
          colors.escapeText(shown, stream) { part, key ->
            val partType = if (key == stream) type else ConsoleViewContentType.getConsoleViewType(key)
            AppUIUtil.invokeOnEdt { process.session.consoleView?.print(part, partType) }
          }
        }
      }
    }
  }

  override fun exited(args: ExitedEventArguments) = exited(args.exitCode)

  private fun exited(code: Int) {
    descriptor?.exitCode = code
    process.print(CoreBundle.message("debugger.exit.code", code), ConsoleViewContentType.SYSTEM_OUTPUT)
  }

  /** LSP4IJ ends the session with the first process that ends. js-debug has a client for each process, for example a test worker. */
  override fun terminated(args: TerminatedEventArguments?) {
    descriptor?.clients?.remove(this)
    descriptor?.stops?.goesOn(this)
    if (parent != null) return
    if (descriptor?.exitCode == null) descriptor?.input?.exitCode?.let(::exited)
    super.terminated(args)
  }

  override fun evaluate(expression: String, frameId: Int?, context: String): CompletableFuture<EvaluateResponse> =
    if (evaluation == null || context == EvaluateArgumentsContext.HOVER) ask(expression, frameId, context)
    else callerOf(frameId)?.let { evaluation.evaluateInCaller(this, expression, it, context) } ?: ask(evaluation.prepare(expression), frameId, context).recover { error ->
      evaluation.retry(this, expression, frameId, context, error) ?: CompletableFuture.failedFuture(error)
    }

  /** Returns [frameId] when an other frame is the top one. */
  private fun callerOf(frameId: Int?): Int? {
    val top = process.session.suspendContext?.activeExecutionStack?.topFrame as? DAPStackFrame ?: return null
    return frameId?.takeIf { stopFrame == null && it != top.frameId }
  }

  /** Asks only the adapter. A failure is a [ResponseErrorException] with the reason of the adapter when it gives one. */
  fun ask(expression: String, frameId: Int?, context: String): CompletableFuture<EvaluateResponse> =
    super.evaluate(expression, frameId, context)
      .also { if (context != EvaluateArgumentsContext.HOVER) fresh?.changed() }
      .whenComplete { value, _ -> large?.remember(value?.variablesReference, value?.indexedVariables, value?.namedVariables) }
      .recover { CompletableFuture.failedFuture(withReason(it)) }

  /** Gives the variable [target] the value of the expression [value]. */
  fun assign(target: String, value: String, frameId: Int?): CompletableFuture<SetExpressionResponse> {
    val arguments = SetExpressionArguments().apply {
      expression = target
      this.value = value
      this.frameId = frameId
    }
    return super.getDebugProtocolServer().setExpression(arguments).recover { CompletableFuture.failedFuture(withReason(it)) }
  }

  companion object {
    private const val NETCOREDBG_CONDITION = "Breakpoint error: The condition"

    /** Calls [next] when this fails with an answer of the adapter. An other failure stays as it is. */
    fun <T> CompletableFuture<T>.recover(next: (ResponseErrorException) -> CompletableFuture<T>): CompletableFuture<T> =
      handle { result, failure ->
        when (val error = (failure as? CompletionException)?.cause ?: failure) {
          null -> CompletableFuture.completedFuture(result)
          is ResponseErrorException -> next(error)
          else -> CompletableFuture.failedFuture(error)
        }
      }.thenCompose { it }

    fun error(message: String): ResponseErrorException = ResponseErrorException(ResponseError(0, message, null))

    private fun withReason(error: ResponseErrorException): ResponseErrorException =
      reason(error.responseError?.data)?.let(::error) ?: error

    /** Reads `body.error.format` of the response and puts its variables in. */
    internal fun reason(data: Any?): String? {
      val json = data as? JsonElement ?: data?.let { runCatching { Gson().toJsonTree(it) }.getOrNull() }
      val error = (json as? JsonObject)?.get("error") as? JsonObject ?: return null
      val format = error.get("format")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() } ?: return null
      val variables = error.get("variables") as? JsonObject
      return variables?.entrySet()?.fold(format) { text, (name, value) -> text.replace("{$name}", if (value.isJsonPrimitive) value.asString else value.toString()) } ?: format
    }
  }
}
