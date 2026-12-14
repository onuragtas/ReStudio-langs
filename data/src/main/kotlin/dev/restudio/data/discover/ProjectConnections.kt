package dev.restudio.data.discover

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.impl.LoadTextUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.EditorNotifications
import com.intellij.util.concurrency.annotations.RequiresReadLock
import com.intellij.util.io.DigestUtil
import dev.restudio.data.model.DataConnections
import java.nio.file.Files
import java.nio.file.Path

/** A connection of the project and the file that names it. */
class ProjectConnection(val found: FoundConnection, val file: VirtualFile, /** The path in the project with the line. */ val place: String, val isExample: Boolean)

/** Finds the connections in the files of the project and keeps the ones that the user does not want to see. */
@Service(Service.Level.PROJECT)
class ProjectConnections(private val project: Project) : Disposable {
  init {
    // A saved connection is not a suggestion any more, so the open editors must read their files again.
    DataConnections.getInstance().addListener({
      if (!project.isDisposed) {
        DaemonCodeAnalyzer.getInstance(project).restart("ReStudio data connections changed")
        EditorNotifications.getInstance(project).updateAllNotifications()
      }
    }, this)
  }

  override fun dispose() = Unit

  /** True when the scan reads [file]: a text file of the project, not of a library. */
  @RequiresReadLock
  fun accepts(file: VirtualFile): Boolean =
    file.isValid && !file.isDirectory && file.length <= ConnectionScanner.MAX_SIZE && ConnectionScanner.reads(file.name) &&
    ProjectFileIndex.getInstance(project).isInContent(file) && !hasRealFile(file)

  /** `.env.example` next to `.env` has no own connection. */
  private fun hasRealFile(file: VirtualFile): Boolean =
    ConnectionScanner.isTemplate(file.name) && file.parent?.findChild(file.name.replace(TEMPLATE, ""))?.isValid == true

  @RequiresReadLock
  fun scan(file: VirtualFile, text: String): List<FoundConnection> = ConnectionScanner.scan(file.name, text, context(file))

  /** The connections of [all] that Databases does not have. */
  fun unsaved(all: List<FoundConnection>): List<FoundConnection> {
    if (all.isEmpty()) return all
    val saved = DataConnections.getInstance().all
    val ids = saved.mapTo(HashSet()) { it.id }
    val added = added()
    return all.filter { found -> saved.none { FoundConnection.sameTarget(it, found.config) } && added[hash(found)] !in ids }
  }

  /**
   * Remembers that the connection [id] comes from [found]. The user can change the address in the dialog, for example to
   * a tunnel. The text in the file then names another address, but it must not come back as a suggestion.
   */
  fun rememberAdded(found: FoundConnection, id: String) {
    PropertiesComponent.getInstance(project).setList(ADDED, (added() + (hash(found) to id)).map { "${it.key}=${it.value}" })
  }

  private fun added(): Map<String, String> =
    PropertiesComponent.getInstance(project).getList(ADDED).orEmpty().associate { it.substringBefore('=') to it.substringAfter('=') }

  /** The `.env` and Docker Compose files in the folder of [file] or above it, up to the project folder. */
  private fun context(file: VirtualFile): ScanContext {
    var environment: String? = null
    var compose: List<String> = emptyList()
    val folders = folders(file)
    for (folder in folders) {
      if (environment == null) environment = folder.findChild(".env")?.takeIf { !it.isDirectory && it != file }?.let(::text)
      if (compose.isEmpty()) compose = folder.children.filter { !it.isDirectory && ComposeFile.isCompose(it.name) }.map(::text)
    }
    val inProject = if (folders.lastOrNull() == ProjectFileIndex.getInstance(project).getContentRootForFile(file)) folders.dropLast(1) else folders
    return ScanContext.of(environment, compose, inProject.map { it.name }) { path -> sqliteFile(path, folders) }
  }

  private fun folders(file: VirtualFile): List<VirtualFile> {
    val root = ProjectFileIndex.getInstance(project).getContentRootForFile(file)
    val result = ArrayList<VirtualFile>()
    var folder = file.parent
    while (folder != null) {
      result += folder
      if (folder == root) break
      folder = folder.parent
    }
    return result
  }

  private fun sqliteFile(path: String, folders: List<VirtualFile>): String? {
    val expanded = runCatching { Path.of(if (path.startsWith("~/")) System.getProperty("user.home") + path.substring(1) else path) }.getOrNull() ?: return null
    if (expanded.isAbsolute) return expanded.takeIf(Files::isRegularFile)?.toString()
    return folders.firstNotNullOfOrNull { folder ->
      folder.fileSystem.getNioPath(folder)?.resolve(expanded)?.normalize()?.takeIf(Files::isRegularFile)?.toString()
    }
  }

  private fun text(file: VirtualFile): String {
    if (file.length > ConnectionScanner.MAX_SIZE) return ""
    return FileDocumentManager.getInstance().getCachedDocument(file)?.text ?: LoadTextUtil.loadText(file).toString()
  }

  /** Reads all files of the project. The result has each database one time and not the saved ones. */
  suspend fun scanProject(): List<ProjectConnection> {
    val files = readAction {
      val result = ArrayList<VirtualFile>()
      ProjectFileIndex.getInstance(project).iterateContent({ result += it; true }, { file ->
        if (file.isDirectory) file.name !in SKIPPED_FOLDERS else accepts(file)
      })
      result.filter { !it.isDirectory && it.parent.let { parent -> generateSequence(parent) { p -> p.parent }.none { p -> p.name in SKIPPED_FOLDERS && ProjectFileIndex.getInstance(project).isInContent(p) } } }
    }
    val result = ArrayList<ProjectConnection>()
    for (file in files) {
      readAction {
        if (!file.isValid) return@readAction emptyList()
        val text = text(file)
        unsaved(scan(file, text)).map { ProjectConnection(it, file, place(file, text, it.start), isExample(file)) }
      }.forEach { new ->
        val same = result.indexOfFirst { FoundConnection.sameTarget(it.found.config, new.found.config) }
        if (same < 0) result += new
        else if (rank(new) > rank(result[same])) result[same] = new
      }
    }
    return result.sortedWith(compareBy({ it.isExample }, { it.place }))
  }

  private fun rank(one: ProjectConnection) = ConnectionScanner.details(one.found) + if (one.isExample) 0 else 10

  private fun place(file: VirtualFile, text: String, offset: Int): String {
    val root = ProjectFileIndex.getInstance(project).getContentRootForFile(file)
    val path = root?.let { com.intellij.openapi.vfs.VfsUtilCore.getRelativePath(file, it) } ?: file.name
    return "$path:${text.substring(0, offset.coerceAtMost(text.length)).count { it == '\n' } + 1}"
  }

  /** True for the tests, the examples and the templates. Their databases are often not real. */
  @RequiresReadLock
  fun isExample(file: VirtualFile): Boolean {
    if (ConnectionScanner.isTemplate(file.name) || ProjectFileIndex.getInstance(project).isInTestSourceContent(file)) return true
    val name = file.nameWithoutExtension
    if (Regex("""(_test|[a-z]Tests?|\.test|\.spec)$|^test_""").containsMatchIn(name)) return true
    return folders(file).dropLast(1).any { it.name.lowercase() in EXAMPLE_FOLDERS }
  }

  fun isHidden(found: FoundConnection): Boolean = hash(found) in hidden()

  fun hide(all: List<FoundConnection>) {
    PropertiesComponent.getInstance(project).setList(HIDDEN, (hidden() + all.map(::hash)).distinct())
    EditorNotifications.getInstance(project).updateAllNotifications()
  }

  private fun hidden(): List<String> = PropertiesComponent.getInstance(project).getList(HIDDEN).orEmpty()

  /** The workspace file gets only a hash, not the address of a server. */
  private fun hash(found: FoundConnection): String = DigestUtil.sha256Hex(found.key.toByteArray()).take(16)

  companion object {
    private const val HIDDEN = "dev.restudio.data.discover.hidden"
    private const val ADDED = "dev.restudio.data.discover.added"
    private val TEMPLATE = Regex("""(?i)\.(example|sample|dist|template|tpl)(?=\.|$)""")
    private val SKIPPED_FOLDERS = setOf("node_modules", "vendor", ".venv", "venv", "site-packages", ".git", ".idea", ".claude", ".gradle", "dist", "build", "target", "out", "bin", "obj", "bower_components", "__pycache__")
    private val EXAMPLE_FOLDERS = setOf("test", "tests", "testdata", "fixtures", "__tests__", "examples", "example", "samples", "docs", "spec", "e2e")

    /** The unsaved connections that the last highlighting found in the file. */
    internal val IN_FILE: Key<List<FoundConnection>> = Key.create("dev.restudio.data.discover")

    fun getInstance(project: Project): ProjectConnections = project.service()
  }
}
