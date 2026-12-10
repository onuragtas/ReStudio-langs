package dev.restudio.core.ide

import com.intellij.openapi.fileEditor.impl.NonProjectFileWritingAccessExtension
import com.intellij.openapi.vfs.VirtualFile

/**
 * Protects the library files in the project from accidental edits, for example `vendor/` or `node_modules/`.
 *
 * Definition and references go into the library sources. The platform protects a file outside the project, for example
 * in the Go module cache or the NuGet cache: the first edit asks "Do you want to edit this file?". A library
 * directory in the project is a content root of the project, so the platform does not protect it. A language plugin
 * gives the rule of its library directories in [isLibraryDirectory], and the platform then asks the same question.
 */
abstract class LibraryWritingAccess : NonProjectFileWritingAccessExtension {
  /** True when [directory] holds library files of the language. */
  abstract fun isLibraryDirectory(directory: VirtualFile): Boolean

  override fun isNotWritable(file: VirtualFile): Boolean {
    var directory = file.parent
    while (directory != null) {
      if (isLibraryDirectory(directory)) return true
      directory = directory.parent
    }
    return false
  }
}
