package dev.restudio.dotnet.lsp

import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.WritingAccessProvider
import com.intellij.ui.EditorNotificationPanel
import com.intellij.ui.EditorNotificationProvider
import dev.restudio.dotnet.DotnetBundle
import java.util.function.Function
import javax.swing.JComponent

/**
 * The C# files that Roslyn LS makes for the types of a compiled library.
 *
 * A definition request on a NuGet or BCL type gives a `file:` URI in the temporary directory of the server:
 * `$TMPDIR/MetadataAsSource/<guid>/DecompilationMetadataAsSourceFileProvider/<guid>/BackgroundService.cs`.
 * The file has the source that ICSharpCode.Decompiler made, or only the signatures for a reference assembly
 * (LSP probe, case roslyn-library). The server makes the file again for each session. A change to it has no effect,
 * so the IDE opens it read-only.
 */
object DecompiledSources {
  private const val DIRECTORY = "MetadataAsSource"

  /** True when [path] is in a `MetadataAsSource` directory of Roslyn LS. */
  fun isDecompiled(path: String): Boolean {
    val segments = path.replace('\\', '/').split('/')
    val index = segments.indexOf(DIRECTORY)
    return index >= 0 && index < segments.size - 2 && path.endsWith(".cs", ignoreCase = true)
  }

  fun isDecompiled(file: VirtualFile): Boolean = file.isInLocalFileSystem && isDecompiled(file.path)
}

/** Makes the editor of a [DecompiledSources] file read-only. */
class DecompiledSourceWritingAccessProvider : WritingAccessProvider() {
  override fun requestWriting(files: Collection<VirtualFile>): Collection<VirtualFile> = files.filter(DecompiledSources::isDecompiled)

  override fun isPotentiallyWritable(file: VirtualFile): Boolean = !DecompiledSources.isDecompiled(file)

  override fun getReadOnlyMessage(): String = DotnetBundle.message("decompiled.read.only")
}

/** Tells the user that the open file is decompiled from a library and is read-only. */
class DecompiledSourceNotificationProvider : EditorNotificationProvider, DumbAware {
  override fun collectNotificationData(project: Project, file: VirtualFile): Function<in FileEditor, out JComponent?>? {
    if (!DecompiledSources.isDecompiled(file)) return null
    return Function { editor ->
      EditorNotificationPanel(editor, EditorNotificationPanel.Status.Info).text(DotnetBundle.message("decompiled.banner"))
    }
  }
}
