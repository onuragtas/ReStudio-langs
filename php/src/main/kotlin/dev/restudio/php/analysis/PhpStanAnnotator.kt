package dev.restudio.php.analysis

import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.ExternalAnnotator
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.util.text.StringUtil
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import dev.restudio.php.PhpBundle

/**
 * Shows the errors that [PhpStan] found in a PHP file.
 *
 * The annotator does not start PHPStan. It reads the stored errors of the current document text.
 * The severity is a warning, so that a PHPStan error is different from a syntax error of the language server.
 */
class PhpStanAnnotator : ExternalAnnotator<List<PhpStanProblem>, List<PhpStanProblem>>() {
  override fun collectInformation(file: PsiFile): List<PhpStanProblem>? {
    val virtualFile = file.virtualFile ?: return null
    if (!PhpStan.isAnalysable(virtualFile)) return null
    val document = PsiDocumentManager.getInstance(file.project).getDocument(file) ?: return null
    return PhpStan.getInstance(file.project).problems(virtualFile, document.modificationStamp).ifEmpty { null }
  }

  override fun doAnnotate(collectedInfo: List<PhpStanProblem>): List<PhpStanProblem> = collectedInfo

  override fun apply(file: PsiFile, annotationResult: List<PhpStanProblem>, holder: AnnotationHolder) {
    val document = PsiDocumentManager.getInstance(file.project).getDocument(file) ?: return
    val text = document.charsSequence
    for (problem in annotationResult) {
      val line = problem.line.coerceAtLeast(1)
      if (line > document.lineCount) continue
      val range = lineRange(text, document.getLineStartOffset(line - 1), document.getLineEndOffset(line - 1))
      val message = message(problem)
      holder.newAnnotation(HighlightSeverity.WARNING, message)
        .range(range)
        .tooltip(tooltip(problem))
        .create()
    }
  }

  companion object {
    /** The text of the annotation: the message and the error identifier. */
    fun message(problem: PhpStanProblem): String =
      if (problem.identifier != null) PhpBundle.message("phpstan.annotation.identifier", problem.message, problem.identifier)
      else PhpBundle.message("phpstan.annotation", problem.message)

    /** The range of the line from [start] to [end] without the indent. An empty line gives the full line. */
    fun lineRange(text: CharSequence, start: Int, end: Int): TextRange {
      var first = start
      while (first < end && text[first].isWhitespace()) first++
      var last = end
      while (last > first && text[last - 1].isWhitespace()) last--
      return if (first < last) TextRange(first, last) else TextRange(start, end)
    }

    private fun tooltip(problem: PhpStanProblem): String {
      val body = StringUtil.escapeXmlEntities(message(problem))
      val tip = problem.tip?.let { "<br>" + StringUtil.escapeXmlEntities(it) }.orEmpty()
      return "<html>$body$tip</html>"
    }
  }
}
