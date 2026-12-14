package dev.restudio.php.include

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.util.indexing.DataIndexer
import com.intellij.util.indexing.FileBasedIndex
import com.intellij.util.indexing.FileContent
import com.intellij.util.indexing.ID
import com.intellij.util.indexing.ScalarIndexExtension
import com.intellij.util.io.EnumeratorStringDescriptor
import dev.restudio.core.lsp.LibraryEdits

/**
 * Finds the PHP files that include a file, and the files that define a constant.
 *
 * The keys of a file are `i:<name>` for an include of a file with this name, [ANY_FILE] for an include that can name
 * more than one file, and `c:<name>` for a constant. The index skips the package directories: `vendor/` uses class loaders.
 */
class PhpIncludeIndex : ScalarIndexExtension<String>() {
  override fun getName(): ID<String, Void> = NAME
  override fun getVersion(): Int = 1
  override fun dependsOnFileContent(): Boolean = true
  override fun getKeyDescriptor(): EnumeratorStringDescriptor = EnumeratorStringDescriptor.INSTANCE

  override fun getInputFilter(): FileBasedIndex.InputFilter = FileBasedIndex.InputFilter { file ->
    file.extension.equals("php", ignoreCase = true) && file.length <= MAX_LENGTH && !LibraryEdits.isPackagePath(file.path)
  }

  override fun getIndexer(): DataIndexer<String, Void, FileContent> = DataIndexer { content ->
    val text = content.contentAsText
    if (KEYWORD.containsMatchIn(text)) keys(PhpSourceFile(content.file.path, text)).associateWith { null } else emptyMap()
  }

  companion object {
    val NAME: ID<String, Void> = ID.create("dev.restudio.php.includes")
    const val MAX_LENGTH: Long = 1_000_000
    private const val ANY_FILE = "i:*"
    private val KEYWORD = Regex("include|require|define|const", RegexOption.IGNORE_CASE)

    fun includers(path: String): List<String> = listOf("i:" + path.substringAfterLast('/').lowercase(), ANY_FILE)
    fun constant(name: String): String = "c:$name"

    fun keys(file: PhpSourceFile): Set<String> {
      val script = file.script
      val result = HashSet<String>()
      script.constants.keys.mapTo(result, ::constant)
      val paths = PhpIncludePaths()
      for (scope in script.scopes) for (include in scope.includes) for (pattern in paths.of(file, scope, include)) {
        val name = pattern.fileName
        // The index does not know the constants of the other files, so a pattern with an unknown part stays a candidate.
        if (name != null) result += "i:$name" else if (pattern != PhpPathPattern.UNKNOWN) result += ANY_FILE
      }
      return result
    }
  }
}

/** Reads the PHP files of [project] with [PhpIncludeIndex]. Use it in a read action, in smart mode. */
class IndexedPhpFiles(private val project: Project) : PhpProjectFiles {
  private val scope = GlobalSearchScope.projectScope(project)
  private val sources = HashMap<String, PhpSourceFile?>()
  private val includers = HashMap<String, List<PhpSourceFile>>()
  private val constants = HashMap<String, PhpSourceFile?>()

  override fun file(path: String): PhpSourceFile? =
    sources.getOrPut(path) { LocalFileSystem.getInstance().findFileByPath(path)?.takeIf { !it.isDirectory && it in scope }?.let(::read) }

  override fun possibleIncluders(path: String): Collection<PhpSourceFile> =
    includers.getOrPut(path.substringAfterLast('/').lowercase()) { PhpIncludeIndex.includers(path).flatMap(::containing).distinct() }

  override fun constant(name: String): PhpSourceFile? = constants.getOrPut(name) { containing(PhpIncludeIndex.constant(name)).minByOrNull { it.path } }

  private fun containing(key: String): List<PhpSourceFile> =
    FileBasedIndex.getInstance().getContainingFiles(PhpIncludeIndex.NAME, key, scope).mapNotNull { file -> sources.getOrPut(file.path) { read(file) } }

  private fun read(file: VirtualFile): PhpSourceFile? {
    ProgressManager.checkCanceled()
    if (file.length > PhpIncludeIndex.MAX_LENGTH) return null
    val text = FileDocumentManager.getInstance().getCachedDocument(file)?.immutableCharSequence ?: VfsUtilCore.loadText(file)
    return PhpSourceFile(file.path, text)
  }
}
