package dev.restudio.data.logs.ui

import com.intellij.codeInsight.completion.CompletionParameters
import com.intellij.codeInsight.lookup.LookupManager
import com.intellij.openapi.project.Project
import com.intellij.ui.TextFieldWithAutoCompletion
import com.intellij.ui.TextFieldWithAutoCompletionListProvider
import com.intellij.util.ui.JBUI
import dev.restudio.data.DataBundle
import dev.restudio.data.logs.QueryLanguage
import java.util.concurrent.ConcurrentHashMap

/**
 * The query field. It completes the field names, and after `field:` the most frequent values of the field. [values]
 * runs in a background thread and can block.
 */
class LogQueryField(project: Project, private val fields: () -> Collection<String>, private val values: (String) -> List<String>) {
  private val cache = ConcurrentHashMap<String, List<String>>()

  private val provider = object : TextFieldWithAutoCompletionListProvider<String>(emptyList()) {
    override fun getLookupString(item: String) = item

    override fun getPrefix(text: String, offset: Int): String = token(text, offset).let { it.substringAfter(':', it).trimStart('"') }

    override fun getItems(prefix: String?, cached: Boolean, parameters: CompletionParameters): Collection<String> {
      if (prefix == null) return emptyList()
      val text = parameters.originalFile.text
      val token = token(text, parameters.offset)
      if (':' in token) {
        val field = token.substringBefore(':')
        if (cached) return cache[field].orEmpty().map(::quote)
        return cache.getOrPut(field) { runCatching { values(field) }.getOrDefault(emptyList()) }.map(::quote)
      }
      return if (cached) fields().sorted() else emptyList()
    }

    override fun compare(item1: String, item2: String) = 0
  }

  val component = TextFieldWithAutoCompletion(project, provider, false, "").apply {
    setPlaceholder(DataBundle.message("logs.query.placeholder"))
    setShowPlaceholderWhenFocused(true)
    getAccessibleContext().accessibleName = DataBundle.message("logs.query.name")
    border = JBUI.Borders.empty()
  }

  var text: String
    get() = component.text
    set(value) {
      component.text = value
    }

  /** True while the completion popup is open. Then Enter picks a value and does not start the search. */
  val completing: Boolean get() = component.editor?.let { LookupManager.getActiveLookup(it) } != null

  /** Shows the example of [language] in the empty field. */
  fun setLanguage(language: QueryLanguage) {
    component.setPlaceholder(DataBundle.message(if (language == QueryLanguage.LOGQL) "logs.query.placeholder.logql" else "logs.query.placeholder"))
  }

  /** Forgets the cached values, for example after a change of the stream. */
  fun clearCache() = cache.clear()

  companion object {
    /** The word before [offset]: the characters after the last space, parenthesis or operator. */
    fun token(text: String, offset: Int): String {
      var start = offset.coerceAtMost(text.length)
      var quoted = text.substring(0, start).count { it == '"' } % 2 == 1
      while (start > 0) {
        val c = text[start - 1]
        if (c == '"') quoted = !quoted
        if (!quoted && (c.isWhitespace() || c == '(' || c == ')')) break
        start--
      }
      return text.substring(start, offset.coerceAtMost(text.length))
    }

    /**
     * [query] with one more condition: [field] has [value], or does not have it when [negate] is true. The condition joins
     * the query with AND, so the result finds fewer records. A query with an OR keeps its meaning, because it goes into
     * parentheses.
     */
    fun withTerm(query: String, field: String, value: String, negate: Boolean, language: QueryLanguage): String {
      // LogQL has no AND: a condition is one more step of the pipeline.
      if (language == QueryLanguage.LOGQL) {
        return (query.trim() + " | " + field + (if (negate) "!=" else "=") + "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"").trim()
      }
      val kql = language == QueryLanguage.KQL
      val term = field + ":" + "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
      val condition = if (negate) (if (kql) "not " else "NOT ") + term else term
      val current = query.trim()
      if (current.isEmpty() || current == "*") return condition
      val and = if (kql) " and " else " AND "
      val grouped = if (Regex("\\s(or|OR)\\s").containsMatchIn(current) && !(current.startsWith("(") && current.endsWith(")"))) "($current)" else current
      return grouped + and + condition
    }

    private fun quote(value: String) = if (value.any { it.isWhitespace() || it in ":()\"" }) "\"" + value.replace("\"", "\\\"") + "\"" else value
  }
}
