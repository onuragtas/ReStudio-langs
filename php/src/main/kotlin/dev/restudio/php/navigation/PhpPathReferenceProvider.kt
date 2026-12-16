package dev.restudio.php.navigation

import com.intellij.model.psi.ImplicitReferenceProvider
import com.intellij.model.psi.PsiSymbolReference
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import dev.restudio.core.navigation.FilePaths
import dev.restudio.core.navigation.FileReference
import dev.restudio.php.include.IndexedPhpFiles
import dev.restudio.php.include.PhpIncludeIndex
import dev.restudio.php.include.PhpIncludePaths
import dev.restudio.php.include.PhpPathPattern
import dev.restudio.php.include.PhpSourceFile

/**
 * Gives a Cmd+click to the path in `include __DIR__ . '/config.php'`, and to the other texts that are a part of a path, for
 * example in `file_get_contents(ROOT . '/data/cities.json')`. Phpactor and Intelephense have no navigation for them.
 */
class PhpPathReferenceProvider : ImplicitReferenceProvider {
  override fun getImplicitReference(element: PsiElement, offsetInElement: Int): PsiSymbolReference? {
    val file = element as? PsiFile ?: return null
    if (offsetInElement < 0 || !file.name.endsWith(".php", ignoreCase = true)) return null
    val virtualFile = file.originalFile.virtualFile ?: return null
    val text = file.viewProvider.contents
    if (text.length > PhpIncludeIndex.MAX_LENGTH) return null
    val project = file.project
    val source = PhpSourceFile(virtualFile.path, text)
    val constants = if (DumbService.isDumb(project)) null else IndexedPhpFiles(project)
    val (token, patterns) = PhpIncludePaths { constants?.constant(it) }.at(source, offsetInElement) ?: return null
    val targets = patterns.flatMap { find(it, virtualFile.parent, project) }.distinct().take(MAX_TARGETS)
    return if (targets.isEmpty()) null else FileReference(file, TextRange(token.start + 1, token.end - 1), targets)
  }

  private fun find(pattern: PhpPathPattern, directory: VirtualFile, project: Project): List<VirtualFile> {
    if (pattern.isExact) return listOfNotNull(LocalFileSystem.getInstance().findFileByPath(pattern.text)?.takeIf { !it.isDirectory })
    val name = pattern.text.substringAfterLast('/').takeIf { pattern.fileName != null } ?: return emptyList()
    if (pattern.text.none { it == PhpPathPattern.ANY || it == PhpPathPattern.STAR }) FilePaths.find(pattern.text, directory, null)?.let { return listOf(it) }
    if (DumbService.isDumb(project)) return emptyList()
    return FilenameIndex.getVirtualFilesByName(name, GlobalSearchScope.allScope(project)).filter { pattern.matches(it.path) }.sortedBy { it.path }
  }

  private companion object {
    const val MAX_TARGETS = 20
  }
}
