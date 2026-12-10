package dev.restudio.php.lsp

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vfs.VirtualFile
import dev.restudio.core.lsp.LibraryEdits
import dev.restudio.core.lsp.RenameWarnings
import dev.restudio.php.PhpBundle
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.RenameParams

/**
 * Finds the member calls in the Blade templates (`*.blade.php`) of the project for a PHP rename.
 *
 * Phpactor does not read Blade templates. A rename of `Thread::isSolved()` changes only `Thread.php`, and the calls
 * `$thread->isSolved()` in two templates break (quality case php/rename-method-used-in-blade). The IDE does not
 * change the templates: the old name can also be a member of another class. The rename preview shows the calls, and
 * the user changes them.
 *
 * [findFile] finds the file of a URI of the server (the PHP client can map Docker container URIs).
 */
class BladeUsages(
  private val project: Project,
  private val findFile: (uri: String) -> VirtualFile?,
) {
  /** Returns the Blade calls of the symbol at the position of [params], or `null` when there are none. */
  fun find(params: RenameParams): RenameWarnings? {
    // The rename check runs on a background thread. A write action can cancel and restart the read.
    return if (ApplicationManager.getApplication().isReadAccessAllowed) search(params)
    else ReadAction.nonBlocking<RenameWarnings?> { search(params) }.expireWith(project).executeSynchronously()
  }

  private fun search(params: RenameParams): RenameWarnings? {
    if (project.isDisposed) return null
    val name = oldName(params) ?: return null
    val pattern = memberPattern(name)
    val places = mutableListOf<Location>()
    // The content of the project, without the package directories. The search does not need the indexes, so it also
    // works while the IDE indexes the project.
    ProjectFileIndex.getInstance(project).iterateContent(
      { file ->
        if (file.name.endsWith(BLADE_SUFFIX)) {
          FileDocumentManager.getInstance().getDocument(file)?.let { document -> places += find(document, file, pattern) }
        }
        true
      },
      { file -> !LibraryEdits.isPackagePath(file.path + "/") },
    )
    if (places.isEmpty()) return null
    return RenameWarnings(PhpBundle.message("rename.blade.usages", name, places.size), places)
  }

  /** The identifier at the position of [params], without the `$` of a property. */
  private fun oldName(params: RenameParams): String? {
    val file = findFile(params.textDocument.uri) ?: return null
    val document = FileDocumentManager.getInstance().getDocument(file) ?: return null
    return identifierAt(document.charsSequence, offset(document, params.position))
  }

  private fun find(document: Document, file: VirtualFile, pattern: Regex): List<Location> =
    pattern.findAll(document.charsSequence).map { match ->
      val group = match.groups.drop(1).first { it != null }!!
      Location(file.url, Range(position(document, group.range.first), position(document, group.range.last + 1)))
    }.toList()

  companion object {
    private const val BLADE_SUFFIX = ".blade.php"

    /**
     * The member uses of [name]: `->name`, `?->name` (a method call or a property), `::name(` (a static call) and
     * `::$name` (a static property). The name must be a full word. The group 1 to 3 is the name.
     */
    fun memberPattern(name: String): Regex {
      val quoted = Regex.escape(name)
      return Regex("""\??->\s*($quoted)\b|::\s*($quoted)\s*\(|::\s*\$($quoted)\b""")
    }

    /** Returns the PHP identifier that contains [offset] or ends at [offset], or `null`. */
    fun identifierAt(text: CharSequence, offset: Int): String? {
      fun part(c: Char) = c == '_' || c.isLetterOrDigit()
      var start = offset.coerceIn(0, text.length)
      var end = start
      while (start > 0 && part(text[start - 1])) start--
      while (end < text.length && part(text[end])) end++
      if (start == end || text[start].isDigit()) return null
      return text.substring(start, end)
    }

    private fun offset(document: Document, position: Position): Int {
      if (document.lineCount == 0) return 0
      val line = position.line.coerceIn(0, document.lineCount - 1)
      return (document.getLineStartOffset(line) + position.character).coerceAtMost(document.getLineEndOffset(line))
    }

    private fun position(document: Document, offset: Int): Position {
      val line = document.getLineNumber(offset)
      return Position(line, offset - document.getLineStartOffset(line))
    }
  }
}
