package dev.restudio.dotnet.ide

import com.intellij.codeInsight.navigation.actions.GotoDeclarationHandler
import com.intellij.openapi.editor.Editor
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiManager
import dev.restudio.core.navigation.FilePathReferenceProvider

/**
 * Opens the file that a text literal of C# names, for example `File.ReadAllText("data/cities.json")`. The language server
 * answers with the class `String` for each text literal, so [FilePathReferenceProvider] alone comes too late.
 */
class CSharpFilePathHandler : GotoDeclarationHandler {
  override fun getGotoDeclarationTargets(sourceElement: PsiElement?, offset: Int, editor: Editor?): Array<PsiElement>? {
    val file = sourceElement?.containingFile ?: return null
    if (!file.name.endsWith(".cs", ignoreCase = true)) return null
    val (_, target) = FilePathReferenceProvider.fileAt(file, offset) ?: return null
    val manager = PsiManager.getInstance(file.project)
    return (if (target.isDirectory) manager.findDirectory(target) else manager.findFile(target))?.let { arrayOf(it) }
  }
}
