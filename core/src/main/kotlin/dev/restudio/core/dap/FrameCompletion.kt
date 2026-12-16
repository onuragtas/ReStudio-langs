package dev.restudio.core.dap

import com.intellij.codeInsight.AutoPopupController
import com.intellij.codeInsight.completion.CompletionContributor
import com.intellij.codeInsight.completion.CompletionParameters
import com.intellij.codeInsight.completion.CompletionResultSet
import com.intellij.codeInsight.completion.InsertHandler
import com.intellij.codeInsight.completion.PrioritizedLookupElement
import com.intellij.codeInsight.editorActions.TypedHandlerDelegate
import com.intellij.codeInsight.lookup.LookupElement
import com.intellij.codeInsight.lookup.LookupElementBuilder
import com.intellij.codeInsight.lookup.LookupElementPresentation
import com.intellij.codeInsight.lookup.LookupElementRenderer
import com.intellij.icons.AllIcons
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.util.ProgressIndicatorUtils
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.redhat.devtools.lsp4ij.LSPIJUtils
import com.redhat.devtools.lsp4ij.dap.client.DAPStackFrame
import com.redhat.devtools.lsp4ij.dap.evaluation.DAPExpressionCodeFragment
import org.eclipse.lsp4j.CompletionItemKind
import org.eclipse.lsp4j.debug.Variable
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Completes an expression of the debugger: in the Evaluate window, in a watch and in a breakpoint condition.
 *
 * LSP4IJ completes it only when the debug adapter has completion, and of our adapters only js-debug has it. For the other
 * adapters, the items come from the language server ([ServerExpressionCompletion]) and from the values of the frame
 * ([FrameValues]).
 */
class FrameCompletionContributor : CompletionContributor() {
  override fun fillCompletionVariants(parameters: CompletionParameters, result: CompletionResultSet) {
    val frame = (parameters.originalFile as? DAPExpressionCodeFragment)?.currentDapStackFrame ?: return
    if (frame.client.isSupportsCompletionsRequest) return
    val expression = parameters.editor.document.text
    val caret = parameters.offset
    val word = ExpressionCompletionItem.wordBefore(expression, caret)
    // A number has no completion, and the point in "1." is not a member access.
    if (word.firstOrNull()?.isDigit() == true || (word.isEmpty() && parameters.invocationCount == 0 && !isMemberAccess(expression, caret))) return

    val values = FrameValues.names(frame, expression.substring(0, caret - word.length))
    val added = HashSet<String>()
    for (answer in answers(parameters, frame, expression, caret)) addItems(answer, expression, caret, result, added)
    // The server gives the members that the code can use. The debugger also has the private ones, so these go to the end.
    val priority = if (isMemberAccess(expression, caret - word.length)) 0.0 else VALUE_PRIORITY
    for (value in await(values).orEmpty()) {
      if (added.add(value.name)) result.withPrefixMatcher(word).caseInsensitive().addElement(PrioritizedLookupElement.withPriority(element(value), priority))
    }
    // The words of the expression itself are not useful here.
    result.stopHere()
  }

  private fun answers(parameters: CompletionParameters, frame: DAPStackFrame, expression: String, caret: Int): List<ServerExpressionCompletion.Answer> {
    val position = frame.sourcePosition ?: return emptyList()
    val source = position.file
    val project = parameters.originalFile.project
    val file = PsiManager.getInstance(project).findFile(source) ?: return emptyList()
    val document = LSPIJUtils.getDocument(source) ?: return emptyList()
    val servers = await(ServerExpressionCompletion.servers(file)).orEmpty()
    return servers.map { server ->
      await(ServerExpressionCompletion.flush(server, source))
      ServerExpressionCompletion.complete(server, source, document, position.line, expression, caret)
    }.mapNotNull { await(it) }
  }

  private fun addItems(answer: ServerExpressionCompletion.Answer, expression: String, caret: Int, result: CompletionResultSet, added: MutableSet<String>) {
    val feature = answer.server.clientFeatures.completionFeature
    val items = answer.items.sortedBy { it.sortText ?: it.label }
    items.forEachIndexed { index, item ->
      val inExpression = ExpressionCompletionItem.of(item, expression, caret, answer.start) ?: return@forEachIndexed
      if (!added.add(inExpression.name)) return@forEachIndexed
      val element = LookupElementBuilder.create(inExpression.name)
        .withRenderer(object : LookupElementRenderer<LookupElement>() {
          override fun renderElement(element: LookupElement, presentation: LookupElementPresentation) = feature.renderLookupElement(presentation, item)
        })
        .withInsertHandler(parentheses(inExpression.call))
      val priority = (items.size - index).toDouble() + if (item.kind in VALUE_KINDS) LOCAL_PRIORITY else 0.0
      result.withPrefixMatcher(inExpression.prefix).caseInsensitive().addElement(PrioritizedLookupElement.withPriority(element, priority))
    }
  }

  private fun element(value: Variable): LookupElement =
    LookupElementBuilder.create(value.name).withIcon(AllIcons.Nodes.Variable).withTypeText(value.type ?: value.value?.take(MAX_VALUE))

  /** Waits for [future] while the user does not type. A server that is not ready must not block the list. */
  private fun <T> await(future: CompletableFuture<T>): T? {
    val limited = future.copy().orTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS).exceptionally { error ->
      LOG.debug("No completion for the debugger expression", error)
      null
    }
    return try {
      ProgressIndicatorUtils.awaitWithCheckCanceled(limited)
    }
    catch (e: ProcessCanceledException) {
      throw e
    }
    catch (_: CancellationException) {
      null
    }
  }

  companion object {
    private val LOG = logger<FrameCompletionContributor>()
    private const val TIMEOUT_SECONDS = 5L
    private const val MAX_VALUE = 40
    private const val LOCAL_PRIORITY = 100_000.0
    private const val VALUE_PRIORITY = 200_000.0

    /** Returns `true` when a member comes next: after `.`, `?.`, `->` and `::`. */
    internal fun isMemberAccess(expression: String, caret: Int): Boolean {
      val before = expression.substring(0, caret)
      return (before.endsWith(".") && before.dropLast(1).lastOrNull()?.isWhitespace() != true) || before.endsWith("->") || before.endsWith("::")
    }

    /** The values stand before the functions and the types. A list of Roslyn starts with the extension methods of LINQ. */
    private val VALUE_KINDS = setOf(CompletionItemKind.Variable, CompletionItemKind.Field, CompletionItemKind.Property)

    private fun parentheses(call: ExpressionCompletionItem.Call): InsertHandler<LookupElement>? {
      if (call == ExpressionCompletionItem.Call.NONE) return null
      return InsertHandler { context, _ ->
        val end = context.tailOffset
        if (context.document.charsSequence.getOrNull(end) == '(') return@InsertHandler
        context.document.insertString(end, "()")
        context.editor.caretModel.moveToOffset(if (call == ExpressionCompletionItem.Call.WITH_ARGUMENTS) end + 1 else end + 2)
      }
    }
  }
}

/** Opens the completion after `.`, `->` and `::` in an expression of the debugger. The platform does it only for a letter. */
class FrameCompletionTypedHandler : TypedHandlerDelegate() {
  override fun charTyped(c: Char, project: Project, editor: Editor, file: PsiFile): Result {
    if (file is DAPExpressionCodeFragment && (c == '.' || c == '>' || c == ':') &&
        FrameCompletionContributor.isMemberAccess(editor.document.text, editor.caretModel.offset)) {
      AutoPopupController.getInstance(project).scheduleAutoPopup(editor)
    }
    return Result.CONTINUE
  }
}
