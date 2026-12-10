package dev.restudio.go.lsp

import com.intellij.psi.PsiFile
import com.redhat.devtools.lsp4ij.client.features.LSPHoverFeature
import org.eclipse.lsp4j.MarkupContent
import org.eclipse.lsp4j.MarkupKind

/**
 * Changes the links to source files in the hover of gopls to the link format of LSP4IJ.
 *
 * gopls gives a link to a declaration as `file:///…/server.go#2660,5`: the line and the column, both from 1 (LSP probe,
 * case `gopls-library-workspace`, hover of `http.HandleFunc`). LSP4IJ 0.21.0 (`LSPIJUtils.openInEditor`) reads only
 * `#L<line>:<character>`, with the line from 1 and the character from 0. For a different format it opens the file at
 * the first line. Thus a click on a link in Quick Documentation went to the start of the file.
 */
class GoplsHoverFeature : LSPHoverFeature() {
  override fun getContent(content: MarkupContent, file: PsiFile): String? {
    if (content.kind != MarkupKind.MARKDOWN) return super.getContent(content, file)
    return super.getContent(MarkupContent(content.kind, rewriteLinks(content.value)), file)
  }

  companion object {
    private val LINK = Regex("""\((file:[^)\s#]+)#(\d+),(\d+)\)""")

    /** Changes each `(file:…#line,column)` link target in [markdown] to `(file:…#Lline:character)`. */
    fun rewriteLinks(markdown: String): String = LINK.replace(markdown) { match ->
      val (uri, line, column) = match.destructured
      "($uri#L$line:${(column.toInt() - 1).coerceAtLeast(0)})"
    }
  }
}
