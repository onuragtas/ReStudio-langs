package dev.restudio.go.ide

import com.intellij.openapi.vfs.VirtualFile
import dev.restudio.core.ide.LibraryWritingAccess

/**
 * Protects the `vendor/` directory of a Go module from accidental edits. Only `go mod vendor` writes `vendor/modules.txt`.
 *
 * gopls gives the `vendor/` file as the definition of a library symbol when the module has this directory (LSP probe,
 * case `gopls-vendor`). Without it, the definition goes to the module cache or to GOROOT. These are outside the
 * project, so the platform protects them.
 */
class GoLibraryWritingAccess : LibraryWritingAccess() {
  override fun isLibraryDirectory(directory: VirtualFile): Boolean =
    directory.name == "vendor" && directory.findChild("modules.txt") != null
}
