package dev.restudio.core.lsp

import com.intellij.application.options.CodeStyle
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.editor.Editor
import com.intellij.psi.PsiFile
import com.intellij.psi.codeStyle.CommonCodeStyleSettings.IndentOptions
import com.redhat.devtools.lsp4ij.client.features.LSPFormattingFeature

/**
 * Gives the indent of the IntelliJ code style of the file to `textDocument/formatting` and
 * `textDocument/rangeFormatting`.
 *
 * LSP4IJ reads `tabSize` and `insertSpaces` only from an open editor. When no editor shows the file, for example in
 * Actions on Save or in Reformat Code on a directory, LSP4IJ sends `tabSize: 0` and `insertSpaces: false`. Then a
 * server can change the indent of all the lines of the file.
 *
 * The code style of the file includes the `.editorconfig` values and the detected indent. Thus the server gets the
 * same indent as the editor, also when no editor is open.
 */
open class CodeStyleFormattingFeature : LSPFormattingFeature() {
  override fun getTabSize(file: PsiFile, editor: Editor?): Int? = indentOptions(file)?.TAB_SIZE ?: super.getTabSize(file, editor)

  override fun getInsertSpaces(file: PsiFile, editor: Editor?): Boolean? =
    indentOptions(file)?.let { !it.USE_TAB_CHARACTER } ?: super.getInsertSpaces(file, editor)

  companion object {
    /** The indent options of [file], or null when the file is not valid. */
    fun indentOptions(file: PsiFile): IndentOptions? =
      runReadActionBlocking { if (file.isValid) CodeStyle.getIndentOptions(file) else null }
  }
}
