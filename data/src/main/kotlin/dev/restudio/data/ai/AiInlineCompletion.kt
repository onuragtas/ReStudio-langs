package dev.restudio.data.ai

import com.intellij.codeInsight.inline.completion.DebouncedInlineCompletionProvider
import com.intellij.codeInsight.inline.completion.InlineCompletionEvent
import com.intellij.codeInsight.inline.completion.InlineCompletionProviderID
import com.intellij.codeInsight.inline.completion.InlineCompletionRequest
import com.intellij.codeInsight.inline.completion.elements.InlineCompletionGrayTextElement
import com.intellij.codeInsight.inline.completion.suggestion.InlineCompletionSingleSuggestion
import com.intellij.codeInsight.inline.completion.suggestion.InlineCompletionSuggestion
import com.intellij.openapi.application.readAction
import com.intellij.openapi.diagnostic.logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * Shows the completion of the local model as gray text at the caret. Tab inserts it. The setting "Complete the code
 * in the editor" turns it on.
 */
class AiInlineCompletionProvider : DebouncedInlineCompletionProvider() {
  override val id = InlineCompletionProviderID("dev.restudio.data.ai.AiInlineCompletionProvider")

  override suspend fun getDebounceDelay(request: InlineCompletionRequest): Duration = AiSettings.completionDelay.milliseconds

  override fun isEnabled(event: InlineCompletionEvent): Boolean =
    AiSettings.completionAvailable && (event is InlineCompletionEvent.DocumentChange || event is InlineCompletionEvent.DirectCall)

  override suspend fun getSuggestionDebounced(request: InlineCompletionRequest): InlineCompletionSuggestion {
    val context = readAction { AiCompletionClient.context(request.document.immutableCharSequence, request.endOffset) }
    // A caret in the middle of a word gets no completion: the user types a name.
    val rest = context.suffix.substringBefore('\n')
    if (rest.isNotEmpty() && rest.first().isLetterOrDigit()) return InlineCompletionSuggestion.Empty
    val text = withContext(Dispatchers.IO) {
      val future = AiSettings.completionClient().complete(context)
      try {
        future.await()
      }
      catch (e: kotlinx.coroutines.CancellationException) {
        future.cancel(true)
        throw e
      }
      catch (e: Exception) {
        LOG.debug("The AI completion failed", e)
        ""
      }
    }
    if (text.isEmpty()) return InlineCompletionSuggestion.Empty
    return InlineCompletionSingleSuggestion.build { emit(InlineCompletionGrayTextElement(text)) }
  }

  private companion object {
    val LOG = logger<AiInlineCompletionProvider>()
  }
}
