package dev.restudio.core.editor

import com.intellij.codeInsight.editorActions.ExtendWordSelectionHandler
import com.intellij.codeInsight.editorActions.SelectWordUtil
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.redhat.devtools.lsp4ij.LanguageServersRegistry

/**
 * Gives the word at the caret to a double click and to "Extend Selection".
 *
 * LSP4IJ 0.21.0 turns off the word selection of the platform when the language server has `textDocument/selectionRange`.
 * Then only the ranges of the server stay. Many servers start with an expression, a declaration or nothing. Thus a
 * double click selected a whole class. In a comment it selected the whole file, because the platform falls back to it.
 *
 * The platform takes the smallest range that contains the selection. Thus the ranges of the server still come after
 * the word when the user extends the selection.
 */
class WordAtCaretSelectioner : ExtendWordSelectionHandler {
  override fun canSelect(element: PsiElement): Boolean {
    val file = element.containingFile ?: return false
    return file.isTextMate || file.virtualFile != null && LanguageServersRegistry.getInstance().isFileSupported(file)
  }

  override fun select(element: PsiElement, editorText: CharSequence, cursorOffset: Int, editor: Editor): List<TextRange> {
    val ranges = ArrayList<TextRange>()
    SelectWordUtil.addWordOrLexemeSelection(editor.settings.isCamelWords, editor, cursorOffset, ranges)
    ranges.lastOrNull()?.let { word -> ranges[ranges.lastIndex] = withDollar(word, editorText) }
    // The PSI of a TextMate file has no structure. The line is the step between a word and the whole file.
    if (element.containingFile?.isTextMate == true) lineWithText(editorText, cursorOffset)?.let(ranges::add)
    return ranges
  }

  /** A TextMate grammar can make `$` a token of its own. The sign is a part of a PHP variable and of a JavaScript name. */
  private fun withDollar(word: TextRange, text: CharSequence): TextRange {
    var start = word.startOffset
    var end = word.endOffset
    if (start > 0 && text[start - 1] == '$') start--
    // The caret is on the sign: take the name after it.
    if (end - start == 1 && text[start] == '$') while (end < text.length && text[end].isJavaIdentifierPart()) end++
    return TextRange(start, end)
  }

  /** The line without the blanks around it. A line of brackets only gives `null`, so that its block wins. */
  private fun lineWithText(text: CharSequence, offset: Int): TextRange? {
    var start = offset
    while (start > 0 && text[start - 1] != '\n') start--
    var end = offset
    while (end < text.length && text[end] != '\n') end++
    while (start < end && text[start].isWhitespace()) start++
    while (end > start && text[end - 1].isWhitespace()) end--
    return TextRange(start, end).takeIf { (start until end).any { text[it].isLetterOrDigit() } }
  }

  /** Core does not depend on the TextMate plugin, so this check reads the ID of the language. */
  private val PsiFile.isTextMate: Boolean get() = language.id == "textmate"
}
