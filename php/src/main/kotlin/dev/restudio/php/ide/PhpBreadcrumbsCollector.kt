package dev.restudio.php.ide

import dev.restudio.core.ide.BraceBreadcrumbsCollector
import dev.restudio.core.ide.BraceScopes
import dev.restudio.core.ide.BraceSyntax

/**
 * Gives the breadcrumbs and the sticky lines of a PHP file from its blocks.
 *
 * For example, a Slim route shows `$app->group(...)` and `$app->post(...)` above the code.
 */
class PhpBreadcrumbsCollector : BraceBreadcrumbsCollector(mapOf("php" to PhpBraceSyntax))

/**
 * PHP: the scanner skips the text outside `<?php ... ?>`, the `#` comments and the heredocs. A PHP string can have
 * more than one line.
 */
object PhpBraceSyntax : BraceSyntax(lineComments = listOf("//", "#"), quotes = "\"'`", lineQuotes = false) {
  override fun codeStart(text: CharSequence): Int = codeAfter(text, 0)

  override fun skip(text: CharSequence, offset: Int): Int = when {
    // `#[` starts an attribute, not a comment.
    text.startsWith("#[", offset) -> offset + 2
    text.startsWith("?>", offset) -> codeAfter(text, offset + 2).let { if (it < 0) text.length else it }
    text.startsWith("<<<", offset) -> heredocEnd(text, offset + 3)
    else -> -1
  }

  /** A line comment ends at the line end or at `?>`. */
  override fun lineCommentEnd(text: CharSequence, from: Int): Int {
    var i = from
    while (i < text.length && text[i] != '\n') {
      if (text[i] == '?' && i + 1 < text.length && text[i + 1] == '>') return i
      i++
    }
    return i
  }

  /** Returns the offset after the next `<?php`, `<?=` or `<?` at [from] or later, or -1. */
  private fun codeAfter(text: CharSequence, from: Int): Int {
    val start = BraceScopes.indexOf(text, "<?", from)
    if (start < 0) return -1
    var i = start + 2
    if (text.startsWith("php", i, ignoreCase = true)) i += 3 else if (i < text.length && text[i] == '=') i++
    return i
  }

  /** Skips a heredoc or a nowdoc. [from] is after `<<<`. */
  private fun heredocEnd(text: CharSequence, from: Int): Int {
    var i = from
    while (i < text.length && (text[i] == ' ' || text[i] == '\t')) i++
    if (i < text.length && (text[i] == '\'' || text[i] == '"')) i++
    val start = i
    while (i < text.length && (text[i].isLetterOrDigit() || text[i] == '_')) i++
    val label = text.subSequence(start, i).toString()
    if (label.isEmpty()) return from
    // The closing label is the first text on a line, and no letter, digit or underscore comes after it.
    var line = BraceScopes.lineEnd(text, i) + 1
    while (line < text.length) {
      val first = BraceScopes.firstNonBlank(text, line)
      val after = first + label.length
      if (text.startsWith(label, first) && (after >= text.length || !(text[after].isLetterOrDigit() || text[after] == '_'))) {
        return after
      }
      line = BraceScopes.lineEnd(text, line) + 1
    }
    return text.length
  }
}
