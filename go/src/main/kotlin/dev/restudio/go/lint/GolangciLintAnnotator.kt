package dev.restudio.go.lint

import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.ExternalAnnotator
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.editor.Document
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile

/**
 * Shows the issues that [GolangciLint] found in a Go file.
 *
 * The annotator does not start golangci-lint. It reads the stored issues of the current document text.
 */
class GolangciLintAnnotator : ExternalAnnotator<GolangciLintAnnotator.Info, List<GolangciLint.Issue>>() {
  class Info(val document: Document, val issues: List<GolangciLint.Issue>)

  override fun collectInformation(file: PsiFile): Info? {
    val virtualFile = file.virtualFile ?: return null
    if (virtualFile.extension != "go") return null
    val document = PsiDocumentManager.getInstance(file.project).getDocument(file) ?: return null
    val issues = GolangciLint.getInstance(file.project).issues(virtualFile, document.modificationStamp)
    return if (issues.isEmpty()) null else Info(document, issues)
  }

  override fun doAnnotate(collectedInfo: Info): List<GolangciLint.Issue> = collectedInfo.issues

  override fun apply(file: PsiFile, annotationResult: List<GolangciLint.Issue>, holder: AnnotationHolder) {
    val document = PsiDocumentManager.getInstance(file.project).getDocument(file) ?: return
    for (issue in annotationResult) {
      val range = rangeOf(document.text, document.lineCount, issue.line, issue.column) { document.getLineStartOffset(it) to document.getLineEndOffset(it) }
        ?: continue
      holder.newAnnotation(severityOf(issue.severity), "${issue.text} (${issue.linter})")
        .range(range)
        .create()
    }
  }

  companion object {
    /** golangci-lint gives an empty severity unless the configuration sets one. */
    fun severityOf(severity: String): HighlightSeverity = when (severity.lowercase()) {
      "error" -> HighlightSeverity.ERROR
      "info" -> HighlightSeverity.WEAK_WARNING
      else -> HighlightSeverity.WARNING
    }

    /**
     * Returns the range of an issue at [line] and [column] (both start at 1). The range covers the identifier or the
     * character at the column. Without a column, it covers the line without its indent. The result is `null` when the
     * line is not in the text.
     */
    fun rangeOf(text: CharSequence, lineCount: Int, line: Int, column: Int, bounds: (Int) -> Pair<Int, Int>): TextRange? {
      if (line < 1 || line > lineCount) return null
      val (lineStart, lineEnd) = bounds(line - 1)
      if (column < 1) {
        var start = lineStart
        while (start < lineEnd && text[start].isWhitespace()) start++
        return if (start < lineEnd) TextRange(start, lineEnd) else TextRange(lineStart, lineEnd)
      }
      val start = (lineStart + column - 1).coerceAtMost(lineEnd)
      var end = start
      while (end < lineEnd && (text[end].isLetterOrDigit() || text[end] == '_')) end++
      if (end == start && end < lineEnd) end++
      return TextRange(start, end)
    }
  }
}
