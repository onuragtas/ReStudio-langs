package dev.restudio.core.lsp

import com.intellij.codeInsight.completion.CompletionResultSet
import com.intellij.codeInsight.completion.PrefixMatcher
import com.intellij.codeInsight.lookup.LookupElement
import com.redhat.devtools.lsp4ij.client.features.LSPCompletionFeature
import com.redhat.devtools.lsp4ij.client.features.LSPCompletionProposal
import com.redhat.devtools.lsp4ij.features.completion.CompletionPrefix
import org.eclipse.lsp4j.CompletionItem
import java.util.Collections
import java.util.WeakHashMap

/**
 * Shows at most [maxItems] items of a large completion list.
 *
 * The Tailwind CSS language server sends the full list of 23 632 items (5.4 MB) for each request, also for the prefix
 * `bg-red-` (LSP probe, case tailwind-large-list). With an empty prefix, for example after a space in `class="..."`,
 * IntelliJ needs about 0.5 to 1 s to add and arrange all the items. With 1000 items, it needs about 40 ms.
 *
 * LSP4IJ sorts the items by `sortText` and then calls [addLookupItem] for each item, in this order. When the list has
 * more than [maxItems] items, the feature adds only the items that match the prefix. IntelliJ does not show the other
 * items. After [maxItems] matched items, the feature adds no more items and tells IntelliJ to ask again when the prefix
 * changes. Thus an item that is not in the first [maxItems] items comes back when the user types more characters.
 */
open class LimitedCompletionFeature(private val maxItems: Int = DEFAULT_MAX_ITEMS) : LSPCompletionFeature() {
  private val limits: MutableMap<LSPCompletionContext, CompletionLimit> = Collections.synchronizedMap(WeakHashMap())

  override fun addLookupItem(
    context: LSPCompletionContext,
    completionPrefix: CompletionPrefix,
    result: CompletionResultSet,
    lookupItem: LookupElement,
    priority: Int,
    item: CompletionItem,
  ) {
    // LSP4IJ gives the first item the priority "number of items", and each next item one less.
    val limit = limits.getOrPut(context) { CompletionLimit(total = priority, maxItems = maxItems) }
    if (!limit.active) {
      super.addLookupItem(context, completionPrefix, result, lookupItem, priority, item)
      return
    }
    val matches = matcher(context, completionPrefix, result, lookupItem, item).prefixMatches(lookupItem)
    when (limit.decide(matches)) {
      CompletionLimit.Decision.ADD -> super.addLookupItem(context, completionPrefix, result, lookupItem, priority, item)
      CompletionLimit.Decision.SKIP -> {}
      CompletionLimit.Decision.SKIP_FIRST_OVER_LIMIT -> result.restartCompletionOnAnyPrefixChange()
    }
  }

  /** The matcher that IntelliJ uses for the item. It is the same as in [LSPCompletionFeature.addLookupItem]. */
  private fun matcher(
    context: LSPCompletionContext,
    completionPrefix: CompletionPrefix,
    result: CompletionResultSet,
    lookupItem: LookupElement,
    item: CompletionItem,
  ): PrefixMatcher {
    val range = (lookupItem as? LSPCompletionProposal)?.textEditRange
    val prefix = range?.let { completionPrefix.getPrefixFor(it, item) } ?: result.prefixMatcher.prefix
    val withPrefix = result.withPrefixMatcher(prefix)
    val caseSensitive = clientFeatures.isCaseSensitive(context.parameters.originalFile)
    return (if (caseSensitive) withPrefix else withPrefix.caseInsensitive()).prefixMatcher
  }

  companion object {
    const val DEFAULT_MAX_ITEMS: Int = 1000
  }
}

/**
 * Counts the items of one completion request. [total] is the number of items in the list.
 *
 * The limit is [active] only when the list has more than [maxItems] items.
 */
class CompletionLimit(total: Int, private val maxItems: Int) {
  enum class Decision { ADD, SKIP, SKIP_FIRST_OVER_LIMIT }

  val active: Boolean = total > maxItems
  private var added = 0
  private var overLimit = false

  /** Returns what to do with the next item. [matches] is `true` when the item matches the prefix. */
  fun decide(matches: Boolean): Decision = when {
    !active -> Decision.ADD
    !matches -> Decision.SKIP
    added < maxItems -> {
      added++
      Decision.ADD
    }
    !overLimit -> {
      overLimit = true
      Decision.SKIP_FIRST_OVER_LIMIT
    }
    else -> Decision.SKIP
  }
}
