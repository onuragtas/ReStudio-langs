package dev.restudio.php.ide

import com.intellij.openapi.vfs.VirtualFile
import dev.restudio.core.ide.LibraryWritingAccess

/**
 * Protects the `vendor/` directory of Composer from accidental edits. Composer writes the packages there, next to
 * `composer.json`.
 *
 * Phpactor gives the `vendor/` file as the definition of a library symbol, for example `Route::get` (LSP probe, case
 * `phpactor-library`).
 */
class PhpLibraryWritingAccess : LibraryWritingAccess() {
  override fun isLibraryDirectory(directory: VirtualFile): Boolean =
    directory.name == "vendor" && directory.parent?.findChild("composer.json") != null
}
