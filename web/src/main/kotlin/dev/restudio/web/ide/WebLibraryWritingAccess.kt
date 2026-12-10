package dev.restudio.web.ide

import com.intellij.openapi.vfs.VirtualFile
import dev.restudio.core.ide.LibraryWritingAccess

/**
 * Protects the `node_modules/` directory from accidental edits.
 *
 * vtsls gives the `node_modules/` file as the definition of a library symbol, for example `useState` goes to
 * `node_modules/@types/react/index.d.ts` (LSP probe, case `vtsls-library`).
 */
class WebLibraryWritingAccess : LibraryWritingAccess() {
  override fun isLibraryDirectory(directory: VirtualFile): Boolean = directory.name == "node_modules"
}
