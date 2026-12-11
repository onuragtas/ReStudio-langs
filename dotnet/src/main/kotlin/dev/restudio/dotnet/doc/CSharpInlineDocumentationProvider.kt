package dev.restudio.dotnet.doc

import com.intellij.openapi.util.TextRange
import com.intellij.platform.backend.documentation.DocumentationTarget
import com.intellij.platform.backend.documentation.InlineDocumentation
import com.intellij.platform.backend.documentation.InlineDocumentationProvider
import com.intellij.psi.PsiFile

/**
 * Gives the `///` comments of a C# file to the rendered view of the editor ("Render documentation comments").
 *
 * The platform finds doc comments through the PSI. A C# file has no PSI here, so this provider reads the file text.
 */
class CSharpInlineDocumentationProvider : InlineDocumentationProvider {
  override fun inlineDocumentationItems(file: PsiFile): Collection<InlineDocumentation> {
    if (!isCSharp(file)) return emptyList()
    return CSharpDocComments.blocks(file.viewProvider.contents).map(::CSharpInlineDocumentation)
  }

  override fun findInlineDocumentation(file: PsiFile, textRange: TextRange): InlineDocumentation? =
    inlineDocumentationItems(file).firstOrNull {
      it.documentationRange == textRange || it.documentationOwnerRange?.contains(textRange) == true
    }

  private fun isCSharp(file: PsiFile): Boolean = file.name.endsWith(".cs", ignoreCase = true)
}

private class CSharpInlineDocumentation(private val block: CSharpDocComments.Block) : InlineDocumentation {
  override fun getDocumentationRange(): TextRange = block.range

  override fun getDocumentationOwnerRange(): TextRange? = block.ownerRange

  override fun renderText(): String = CSharpDocComments.render(block.xml)

  override fun getOwnerTarget(): DocumentationTarget? = null
}
