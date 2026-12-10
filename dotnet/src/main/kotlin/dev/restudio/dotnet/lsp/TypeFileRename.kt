package dev.restudio.dotnet.lsp

import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.RenameFile
import org.eclipse.lsp4j.RenameFileOptions
import org.eclipse.lsp4j.ResourceOperation
import org.eclipse.lsp4j.SnippetTextEdit
import org.eclipse.lsp4j.TextDocumentEdit
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier
import org.eclipse.lsp4j.WorkspaceEdit
import org.eclipse.lsp4j.jsonrpc.messages.Either

/**
 * Renames the file `Foo.cs` when a rename changes the name of the type `Foo` that the file declares.
 *
 * The C# convention is one type in a file with the same name. Roslyn LS changes only the text: the `textDocument/rename`
 * result has no `RenameFile` operation (LSP probe, case roslyn-rename-type). This class adds the operation to the
 * result. LSP4IJ applies the text edits first and then renames the file with `VirtualFile.rename`, in the same command.
 * The editor of the file stays open.
 *
 * The class renames the file only when all these conditions are true:
 * - The new name is a C# identifier.
 * - An edit in `Foo.cs` replaces the text `Foo` after the keyword of a type declaration (`class`, `struct`,
 *   `interface`, `enum`, `record` or `delegate`).
 * - No file with the new name is in the same directory.
 */
object TypeFileRename {
  private val IDENTIFIER = Regex("[\\p{L}_][\\p{L}\\p{Nd}_]*")
  private val TYPE_KEYWORD = Regex("\\b(class|struct|interface|enum|record)\\s+$")
  private val DELEGATE = Regex("\\bdelegate\\s+[\\w<>\\[\\],.?\\s]+?\\s+$")

  /**
   * Adds the file renames to [edit] in place and returns them.
   *
   * [textOf] gives the text of a file before the edit, by URI. [exists] tells if a file URI is on the disk.
   */
  fun addFileRenames(edit: WorkspaceEdit, newName: String, textOf: (String) -> String?, exists: (String) -> Boolean): List<RenameFile> {
    if (!IDENTIFIER.matches(newName)) return emptyList()
    val renames = textEdits(edit).mapNotNull { (uri, edits) -> fileRename(uri, edits, newName, textOf, exists) }
    if (renames.isEmpty()) return renames
    val changes = edit.documentChanges ?: edit.changes.orEmpty().map { (uri, edits) ->
      Either.forLeft<TextDocumentEdit, ResourceOperation>(TextDocumentEdit(VersionedTextDocumentIdentifier(uri, null), edits.map { Either.forLeft<TextEdit, SnippetTextEdit>(it) }))
    }
    edit.documentChanges = changes + renames.map { Either.forRight<TextDocumentEdit, ResourceOperation>(it) }
    edit.changes = null
    return renames
  }

  private fun textEdits(edit: WorkspaceEdit): List<Pair<String, List<TextEdit>>> =
    edit.documentChanges?.filter { it.isLeft }?.map { it.left.textDocument.uri to it.left.edits.mapNotNull { e -> e.left } }
      ?: edit.changes.orEmpty().map { (uri, edits) -> uri to edits }

  private fun fileRename(uri: String, edits: List<TextEdit>, newName: String, textOf: (String) -> String?, exists: (String) -> Boolean): RenameFile? {
    val slash = uri.lastIndexOf('/')
    val fileName = uri.substring(slash + 1)
    if (!fileName.endsWith(".cs")) return null
    val typeName = fileName.removeSuffix(".cs")
    if (typeName == newName) return null
    val text = textOf(uri) ?: return null
    val declares = edits.any { it.newText == newName && renamesDeclaration(text, it, typeName) }
    if (!declares) return null
    val newUri = uri.substring(0, slash + 1) + newName + ".cs"
    if (exists(newUri)) return null
    return RenameFile(uri, newUri, RenameFileOptions(false, true))
  }

  private fun renamesDeclaration(text: String, edit: TextEdit, typeName: String): Boolean {
    val start = offset(text, edit.range.start) ?: return false
    val end = offset(text, edit.range.end) ?: return false
    if (text.substring(start, end) != typeName) return false
    val before = text.substring(maxOf(0, start - 200), start)
    return TYPE_KEYWORD.containsMatchIn(before) || DELEGATE.containsMatchIn(before)
  }

  /** The offset of an LSP position. The character is in UTF-16 code units, as a Kotlin string index. */
  private fun offset(text: String, position: Position): Int? {
    var lineStart = 0
    repeat(position.line) {
      val next = text.indexOf('\n', lineStart)
      if (next < 0) return null
      lineStart = next + 1
    }
    val offset = lineStart + position.character
    return offset.takeIf { it <= text.length }
  }
}
