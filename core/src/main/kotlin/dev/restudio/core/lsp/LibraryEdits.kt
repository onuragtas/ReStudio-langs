package dev.restudio.core.lsp

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.vfs.VirtualFile
import org.eclipse.lsp4j.CreateFile
import org.eclipse.lsp4j.DeleteFile
import org.eclipse.lsp4j.RenameFile
import org.eclipse.lsp4j.ResourceOperation
import org.eclipse.lsp4j.TextDocumentEdit
import org.eclipse.lsp4j.WorkspaceEdit
import org.eclipse.lsp4j.jsonrpc.messages.Either
import java.net.URI

/**
 * Removes the edits of library files from a [WorkspaceEdit].
 *
 * A language server can edit files that the project does not own. The recorded traffic shows two cases:
 * - Phpactor renames a symbol also in the Composer packages in `vendor/`.
 * - gopls renames `http.HandleFunc` also in the Go installation (`GOROOT/src/net/http/server.go`).
 *
 * A file is a library file when its path is in a package directory ([isPackagePath]) or when it is not in the project
 * content ([ProjectLibraryCheck]).
 */
object LibraryEdits {
  /** The path parts of package directories. A package manager owns the files under them. */
  private val PACKAGE_DIRECTORIES = listOf(
    // Composer and `go mod vendor`.
    Regex("""/vendor/"""),
    // npm, pnpm and Yarn.
    Regex("""/node_modules/"""),
    // The Go module cache: GOMODCACHE is `<GOPATH>/pkg/mod`, and each module directory has `@<version>`.
    Regex("""/pkg/mod/(cache/|[^/]+(/[^/@]+)*@[^/]+/)"""),
    // The NuGet global packages folder.
    Regex("""/\.nuget/packages/""", RegexOption.IGNORE_CASE),
  )

  /** Returns `true` when [path] is in a package directory. [path] is a file path or a file URI. */
  fun isPackagePath(path: String): Boolean {
    val normalized = path.replace('\\', '/')
    return PACKAGE_DIRECTORIES.any { it.containsMatchIn(normalized) }
  }

  /**
   * Changes [edit] in place. It removes each change of a file for which [isLibrary] gives `true`.
   *
   * Returns the URIs of the files that it removed.
   */
  fun remove(edit: WorkspaceEdit, isLibrary: (uri: String) -> Boolean): Set<String> {
    val skipped = linkedSetOf<String>()
    val cache = HashMap<String, Boolean>()
    val library = { uri: String -> cache.getOrPut(uri) { isLibrary(uri) } }
    edit.changes?.let { changes ->
      val removed = changes.keys.filter(library)
      skipped += removed
      if (removed.isNotEmpty()) edit.changes = changes.filterKeys { it !in removed }
    }
    edit.documentChanges?.let { changes ->
      val kept = changes.filter { change ->
        val removed = uris(change).filter(library)
        skipped += removed
        removed.isEmpty()
      }
      if (kept.size != changes.size) edit.documentChanges = kept
    }
    return skipped
  }

  /** The URIs of the files that [change] edits. */
  fun uris(change: Either<TextDocumentEdit, ResourceOperation>): List<String> =
    if (change.isLeft) listOf(change.left.textDocument.uri)
    else when (val operation = change.right) {
      is CreateFile -> listOf(operation.uri)
      is DeleteFile -> listOf(operation.uri)
      is RenameFile -> listOf(operation.oldUri, operation.newUri)
      else -> emptyList()
    }

  /** The URIs of all the files that [edit] changes. */
  fun files(edit: WorkspaceEdit): Set<String> {
    val files = linkedSetOf<String>()
    edit.changes?.let { changes -> files += changes.filterValues { it.isNotEmpty() }.keys }
    edit.documentChanges?.forEach { change ->
      if (change.isRight || change.left.edits.isNotEmpty()) files += uris(change)
    }
    return files
  }

  /** Returns `true` when [edit] creates, renames or deletes a file. */
  fun hasResourceOperations(edit: WorkspaceEdit): Boolean = edit.documentChanges?.any { it.isRight } == true

  /** Returns the path of a `file:` URI, or [uri] when it is not a valid URI. */
  fun path(uri: String): String = runCatching { URI(uri).path }.getOrNull() ?: uri
}

/**
 * Tells if a file of a [WorkspaceEdit] is a library file for [project].
 *
 * [findFile] finds the file of a URI. A client can change the URIs, for example PHP in a Docker container.
 */
class ProjectLibraryCheck(
  private val project: Project,
  private val findFile: (uri: String) -> VirtualFile?,
) : (String) -> Boolean {
  override fun invoke(uri: String): Boolean {
    if (LibraryEdits.isPackagePath(uri)) return true
    if (ApplicationManager.getApplication().isReadAccessAllowed) return outsideContent(uri)
    // The check runs on a background thread (ServerEdits). A write action can cancel and restart the read.
    return ReadAction.nonBlocking<Boolean> { outsideContent(uri) }.expireWith(project).executeSynchronously()
  }

  private fun outsideContent(uri: String): Boolean {
    // Without content roots, the index does not know the project files. Then only the package directories apply.
    if (project.isDisposed || ProjectRootManager.getInstance(project).contentRoots.isEmpty()) return false
    // A new file (CreateFile, the new name of RenameFile) does not exist. Its directory decides.
    // A file that the IDE cannot find at all, for example a file in a Docker image, is not in the project.
    val file = findFile(uri) ?: findFile(uri.substringBeforeLast('/')) ?: return true
    return LibraryEdits.isPackagePath(file.path) || !ProjectFileIndex.getInstance(project).isInContent(file)
  }
}
