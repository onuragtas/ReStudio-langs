package dev.restudio.dotnet.ide

import com.intellij.openapi.vfs.VirtualFile
import dev.restudio.core.ide.LibraryWritingAccess

/**
 * Protects the decompiled sources of Roslyn LS from accidental edits.
 *
 * For a symbol of a compiled library, Roslyn LS decompiles the type into
 * `<temp>/MetadataAsSource/<id>/DecompilationMetadataAsSourceFileProvider/<id>/List.cs` and gives this file as the
 * definition (LSP probe, case `roslyn-library-navigation`). The platform lets the user edit a file in the temporary directory
 * without a question, so this rule is necessary. The NuGet cache is outside the project, and the platform protects it.
 */
class DotnetLibraryWritingAccess : LibraryWritingAccess() {
  override fun isLibraryDirectory(directory: VirtualFile): Boolean = directory.name == METADATA_AS_SOURCE

  companion object {
    /** The directory of Roslyn LS for the decompiled sources. */
    const val METADATA_AS_SOURCE: String = "MetadataAsSource"
  }
}
