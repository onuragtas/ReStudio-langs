package dev.restudio.core.navigation

import com.intellij.model.Pointer
import com.intellij.model.Symbol
import com.intellij.model.psi.ImplicitReferenceProvider
import com.intellij.model.psi.PsiSymbolReference
import com.intellij.navigation.NavigatableSymbol
import com.intellij.navigation.SymbolNavigationService
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.backend.navigation.NavigationTarget
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager

/** The text [range] of [file] names the [targets]. A Cmd+click goes there. */
class FileReference(private val file: PsiFile, private val range: TextRange, private val targets: List<VirtualFile>) : PsiSymbolReference {
  override fun getElement(): PsiElement = file

  override fun getRangeInElement(): TextRange = range

  override fun resolveReference(): Collection<Symbol> = targets.map(::FileSymbol)
}

/** A file or a directory. It supports only the navigation, so that a rename in the editor cannot rename the file. */
private data class FileSymbol(private val file: VirtualFile) : NavigatableSymbol {
  override fun createPointer(): Pointer<out Symbol> = Pointer { takeIf { file.isValid } }

  override fun getNavigationTargets(project: Project): Collection<NavigationTarget> {
    val manager = PsiManager.getInstance(project)
    val element = (if (file.isDirectory) manager.findDirectory(file) else manager.findFile(file)) ?: return emptyList()
    return listOf(SymbolNavigationService.getInstance().psiElementNavigationTarget(element))
  }
}

/** Gives a Cmd+click to each text that names a file of the project, in all languages. A better reference comes first. */
class FilePathReferenceProvider : ImplicitReferenceProvider {
  override fun getImplicitReference(element: PsiElement, offsetInElement: Int): PsiSymbolReference? {
    // The platform asks for each element around the caret, and the file is the last one.
    val file = element as? PsiFile ?: return null
    if (offsetInElement < 0) return null
    val (range, target) = fileAt(file, offsetInElement) ?: return null
    return FileReference(file, range, listOf(target))
  }

  companion object {
    /** Returns the file or the directory that the text at [offset] of [file] names, and the range of that text. */
    fun fileAt(file: PsiFile, offset: Int): Pair<TextRange, VirtualFile>? {
      val directory = file.originalFile.virtualFile?.parent ?: return null
      val path = FilePaths.at(file.viewProvider.contents, offset) ?: return null
      val root = ProjectFileIndex.getInstance(file.project).getContentRootForFile(directory) ?: file.project.guessProjectDir()
      val target = path.candidates.firstNotNullOfOrNull { FilePaths.find(it, directory, root) } ?: return null
      return TextRange(path.start, path.end) to target
    }
  }
}
