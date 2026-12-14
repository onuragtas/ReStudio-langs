package dev.restudio.core.doc

import com.intellij.openapi.util.TextRange
import com.intellij.platform.backend.documentation.DocumentationTarget
import com.intellij.platform.backend.documentation.InlineDocumentation
import com.intellij.platform.backend.documentation.InlineDocumentationProvider
import com.intellij.psi.PsiFile

/** Gives the PHPDoc, JSDoc and Go comments to the rendered view of the editor ("Render documentation comments"). */
class CommentInlineDocumentationProvider : InlineDocumentationProvider {
  override fun inlineDocumentationItems(file: PsiFile): Collection<InlineDocumentation> {
    val style = CommentStyle.of(file.name) ?: return emptyList()
    return CommentBlocks.find(file.viewProvider.contents, style).map { CommentInlineDocumentation(file, style, it) }
  }

  override fun findInlineDocumentation(file: PsiFile, textRange: TextRange): InlineDocumentation? =
    inlineDocumentationItems(file).firstOrNull {
      it.documentationRange == textRange || it.documentationOwnerRange?.contains(textRange) == true
    }
}

private class CommentInlineDocumentation(
  private val file: PsiFile,
  private val style: CommentStyle,
  private val block: CommentBlock,
) : InlineDocumentation {
  override fun getDocumentationRange(): TextRange = block.range

  override fun getDocumentationOwnerRange(): TextRange? = block.ownerRange

  override fun renderText(): String = CommentHtml(file.project, style).render(block.text)

  override fun getOwnerTarget(): DocumentationTarget? = null
}
