package dev.restudio.core.dap

import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataSink
import com.intellij.openapi.actionSystem.DataSnapshot
import com.intellij.openapi.actionSystem.UiDataRule
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.platform.debugger.impl.shared.proxy.XDebugManagerProxy
import com.intellij.platform.debugger.impl.shared.proxy.XDebugSessionProxy
import com.intellij.platform.debugger.impl.ui.XDebuggerEntityConverter
import com.intellij.xdebugger.frame.XFullValueEvaluator
import com.intellij.xdebugger.impl.collection.visualizer.XDebuggerNodeLinkActionProvider
import com.intellij.xdebugger.impl.evaluate.XDebuggerEvaluationDialog
import com.intellij.xdebugger.impl.ui.DebuggerUIUtil
import com.intellij.xdebugger.frame.XDebuggerTreeNodeHyperlink
import com.intellij.xdebugger.impl.ui.tree.nodes.XValueNodeImpl
import com.intellij.xdebugger.impl.ui.visualizedtext.VisualizedTextPopupUtil
import com.redhat.devtools.lsp4ij.dap.client.variables.DAPValue
import dev.restudio.core.CoreBundle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.eclipse.lsp4j.debug.EvaluateArgumentsContext
import org.eclipse.lsp4j.debug.Variable
import org.eclipse.lsp4j.debug.VariablesResponse
import org.eclipse.lsp4j.jsonrpc.Endpoint
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletableFuture.completedFuture
import kotlin.time.Duration.Companion.milliseconds

/**
 * Puts the link "View" next to a byte array and next to a string that does not fit in one line.
 *
 * The link opens the text window of the platform. This window also formats JSON, XML and HTML. LSP4IJ itself shows only
 * the one line of the adapter, for example `{byte[73]}`.
 */
class ValueViewLink : XDebuggerNodeLinkActionProvider {
  override suspend fun CoroutineScope.provideHyperlink(project: Project, node: XValueNodeImpl): XDebuggerTreeNodeHyperlink? {
    // The tree has the value of the frontend. The value of LSP4IJ is in the backend, which is the same process here.
    val value = (node.valueContainer.let { shown ->
      shown as? DAPValue ?: XDebugManagerProxy.getInstance().getXValueId(shown)?.let(XDebuggerEntityConverter::getValue)
    } as? DAPValue) ?: return null
    val client = value.client as? ExpressionClient ?: return null
    val reader = ValueReader(client, value.variable)
    if (!reader.isWorthALink()) return null
    val evaluator = object : XFullValueEvaluator(CoreBundle.message("value.view")) {
      override fun startEvaluation(callback: XFullValueEvaluationCallback) {
        reader.read().whenComplete { text, failure ->
          if (failure != null) logger<ValueViewLink>().info("Cannot read the value of ${value.variable}", failure)
          if (failure == null) callback.evaluated(text) else callback.errorOccurred((failure.cause ?: failure).message ?: CoreBundle.message("value.view.failed"))
        }
      }
    }
    val link = object : XDebuggerTreeNodeHyperlink(evaluator.linkText) {
      override fun onClick(event: java.awt.event.MouseEvent) {
        DebuggerUIUtil.showValuePopup(evaluator, event, project, null)
        event.consume()
      }
    }
    // The platform shows the value, asks for this link, and then removes the links that the value itself does not have.
    launch {
      repeat(CHECKS) {
        delay(CHECK_PAUSE)
        if (!node.isObsolete && !node.hasLinks()) node.addAdditionalHyperlink(link)
      }
    }
    return link
  }

  private companion object {
    const val CHECKS = 5
    val CHECK_PAUSE = 200.milliseconds
  }
}

/**
 * Gives the debug session to the Evaluate window. The platform gives it only in the Debug tool window, and asks no
 * [XDebuggerNodeLinkActionProvider] without it.
 */
class EvaluateWindowSession : UiDataRule {
  override fun uiDataSnapshot(sink: DataSink, snapshot: DataSnapshot) {
    if (snapshot[XDebuggerEvaluationDialog.KEY] == null || snapshot[XDebugSessionProxy.DEBUG_SESSION_PROXY_KEY] != null) return
    val project = snapshot[CommonDataKeys.PROJECT] ?: return
    sink[XDebugSessionProxy.DEBUG_SESSION_PROXY_KEY] = XDebugManagerProxy.getInstance().getCurrentSessionProxy(project)
  }
}

/** Reads the full value of [variable]. A request goes to the adapter only after the click. */
internal class ValueReader(private val client: ExpressionClient, private val variable: Variable) {
  private val isBytes = ValueText.isBytes(variable.type) && variable.variablesReference > 0

  fun isWorthALink(): Boolean {
    val value = variable.value.orEmpty()
    if (isBytes) return !ValueText.isEmptyBytes(value)
    if (variable.variablesReference > 0) return false
    val quoted = ValueText.unquote(value, client.escapesText)
    // An adapter can cut the text and its last quote.
    if (quoted == null) return value.length > LONG && value[0] in "\"'`"
    return quoted.omitted > 0 || quoted.bytes.size > LONG || VisualizedTextPopupUtil.isVisualizable(quoted.text)
  }

  fun read(): CompletableFuture<String> = if (isBytes) readBytes() else readText()

  private fun readBytes(): CompletableFuture<String> {
    val server = client.debugProtocolServer ?: return CompletableFuture.failedFuture(IllegalStateException(CoreBundle.message("value.view.failed")))
    val count = variable.indexedVariables?.takeIf { it > 0 } ?: MAX_BYTES
    // LSP4J makes lower case with the language of the system. In Turkish, its enum writes the filter "ındexed". So this is no enum.
    val arguments = buildMap {
      put("variablesReference", variable.variablesReference)
      put("start", 0)
      put("count", minOf(count, MAX_BYTES))
      if (count != MAX_BYTES) put("filter", "indexed")
    }
    return (server as Endpoint).request("variables", arguments).thenApply { answer ->
      val response = answer as VariablesResponse
      val elements = response.variables.mapNotNull { ValueText.element(it.name, it.value) }.sortedBy { it.first }
      // Without this check, a cut answer would look like the full value.
      if (elements.isEmpty() || elements.last().first != elements.size - 1) error(CoreBundle.message("value.view.failed"))
      val text = ValueText.show(ByteArray(elements.size) { elements[it].second })
      if (elements.size < MAX_BYTES) text else text + "\n" + CoreBundle.message("value.view.cut", MAX_BYTES)
    }
  }

  private fun readText(): CompletableFuture<String> {
    val shown = ValueText.unquote(variable.value.orEmpty(), client.escapesText)
    // An expression of the user can change the program, so only a variable is read again.
    val expression = variable.evaluateName?.ifEmpty { null }
                     ?: return completedFuture(shown?.text ?: variable.value.orEmpty())
    val frame = client.currentFrame?.frameId
    if (!client.escapesText) {
      return client.ask(expression, frame, RAW_TEXT).thenApply { it.result }.exceptionally { shown?.text ?: variable.value }
    }
    return client.ask(expression, frame, EvaluateArgumentsContext.CLIPBOARD)
      .thenApply { ValueText.unquote(it.result, true) ?: shown }
      .exceptionally { shown }
      .thenCompose { if (it == null) completedFuture(variable.value) else readRest(expression, frame, it) }
  }

  /** Delve gives 4096 bytes of a string at most. A slice gives the next part. */
  private fun readRest(expression: String, frame: Int?, part: ValueText.Quoted): CompletableFuture<String> {
    if (part.omitted == 0 || part.bytes.isEmpty()) return completedFuture(part.text)
    if (part.bytes.size >= MAX_BYTES) return completedFuture(part.text + "\n" + CoreBundle.message("value.view.cut", part.bytes.size))
    val size = part.bytes.size + part.omitted
    val slice = "($expression)[${part.bytes.size}:$size]"
    return client.ask(slice, frame, EvaluateArgumentsContext.CLIPBOARD).thenCompose { response ->
      val next = ValueText.unquote(response.result, true)?.takeIf { it.bytes.isNotEmpty() } ?: return@thenCompose completedFuture(part.text)
      readRest(expression, frame, ValueText.Quoted(part.bytes + next.bytes, next.omitted))
    }
  }

  private companion object {
    const val LONG = 100
    const val MAX_BYTES = 100_000

    /** The context of vscode-php-debug for a string without quotes and escapes. */
    const val RAW_TEXT = "clipboard-raw"
  }
}
