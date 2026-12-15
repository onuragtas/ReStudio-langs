package dev.restudio.core.lsp

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileCopyEvent
import com.intellij.openapi.vfs.newvfs.events.VFileCreateEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.vfs.newvfs.events.VFileMoveEvent
import com.intellij.util.concurrency.AppExecutorUtil
import com.redhat.devtools.lsp4ij.JSONUtils
import com.redhat.devtools.lsp4ij.LanguageServerManager
import com.redhat.devtools.lsp4ij.ServerStatus
import com.redhat.devtools.lsp4ij.features.files.watcher.FileSystemWatcherManager
import org.eclipse.lsp4j.DidChangeWatchedFilesParams
import org.eclipse.lsp4j.DidChangeWatchedFilesRegistrationOptions
import org.eclipse.lsp4j.FileChangeType
import org.eclipse.lsp4j.FileEvent
import org.eclipse.lsp4j.FileSystemWatcher
import org.eclipse.lsp4j.Registration
import org.eclipse.lsp4j.RegistrationParams
import org.eclipse.lsp4j.UnregistrationParams
import org.eclipse.lsp4j.WatchKind
import org.eclipse.lsp4j.jsonrpc.messages.Message
import org.eclipse.lsp4j.jsonrpc.messages.NotificationMessage
import org.eclipse.lsp4j.jsonrpc.messages.RequestMessage
import java.io.IOException
import java.net.URI
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ConcurrentHashMap

/**
 * Tells the language servers about the files in a new folder.
 *
 * When an other program makes a folder with files, the IDE gives only one event, for the folder. LSP4IJ then sends
 * `workspace/didChangeWatchedFiles` for the folder and not for its files. So a server does not know the files: a
 * new Go package or C# folder of `git checkout`, or `obj/project.assets.json` of `dotnet restore`, without which
 * Roslyn LS reports each type of a NuGet package as an error.
 */
@Service(Service.Level.PROJECT)
class CreatedFolders(private val project: Project) {
  private val servers = ConcurrentHashMap<String, WatchedFiles>()

  /** Reads a message between the IDE and the server [serverId]. It runs on the threads of the connection. */
  fun onMessage(serverId: String, message: Message) {
    when {
      message is RequestMessage && message.method == "client/registerCapability" -> {
        val watches = (message.params as? RegistrationParams)?.registrations.orEmpty().filter { it.method == WATCHED_FILES }
        if (watches.isEmpty()) return
        val files = servers.computeIfAbsent(serverId) { WatchedFiles(FileSystemWatcherManager(project)) }
        watches.forEach { files.register(it) }
        loadFolders(watches.flatMap { WatchedFiles.baseFolders(it) })
      }
      message is RequestMessage && message.method == "client/unregisterCapability" ->
        (message.params as? UnregistrationParams)?.unregisterations.orEmpty().forEach { servers[serverId]?.unregister(it.id) }
      message is NotificationMessage && message.method == "exit" -> servers.remove(serverId)
    }
  }

  /** Sends the files in [folders] to each server that watches them. */
  fun created(folders: List<Path>) {
    if (servers.isEmpty()) return
    AppExecutorUtil.getAppExecutorService().execute {
      val files = folders.flatMap(::filesIn)
      for ((id, watched) in servers) send(id, files.filter(watched::isCreateWatched))
    }
  }

  private fun send(serverId: String, files: List<URI>) {
    if (files.isEmpty() || project.isDisposed) return
    val manager = LanguageServerManager.getInstance(project)
    if (manager.getServerStatus(serverId) != ServerStatus.started) return
    val params = DidChangeWatchedFilesParams(files.map { FileEvent(it.toString(), FileChangeType.Created) })
    manager.getLanguageServer(serverId).thenAccept { it?.workspaceService?.didChangeWatchedFiles(params) }
  }

  /**
   * Loads the files of the watched [folders] of the project. The IDE gives no event for a new file in a folder that it
   * never listed, for example the excluded folder `obj`.
   */
  private fun loadFolders(folders: List<Path>) {
    val root = project.basePath?.let(Path::of) ?: return
    val own = folders.filter { it.startsWith(root) }.ifEmpty { return }
    AppExecutorUtil.getAppExecutorService().execute {
      for (folder in own) LocalFileSystem.getInstance().refreshAndFindFileByNioFile(folder)?.takeIf { it.isDirectory }?.children
    }
  }

  companion object {
    private const val WATCHED_FILES = "workspace/didChangeWatchedFiles"

    /** A larger folder is a package cache and not a source folder. */
    private const val MAX_FILES = 20_000

    fun getInstance(project: Project): CreatedFolders = project.service()

    /** Returns true for the messages that [onMessage] reads. */
    fun isWatchMessage(message: Message): Boolean = when (message) {
      is RequestMessage -> message.method == "client/registerCapability" || message.method == "client/unregisterCapability"
      is NotificationMessage -> message.method == "exit"
      else -> false
    }

    /** The files under [folder], without the folder `.git`. */
    internal fun filesIn(folder: Path): List<URI> {
      val files = mutableListOf<URI>()
      Files.walkFileTree(folder, object : SimpleFileVisitor<Path>() {
        override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult =
          if (dir.fileName?.toString() == ".git") FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE

        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
          files += file.toUri()
          return if (files.size < MAX_FILES) FileVisitResult.CONTINUE else FileVisitResult.TERMINATE
        }

        override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult = FileVisitResult.CONTINUE
      })
      return files
    }
  }
}

/** The file patterns that one language server watches. */
internal class WatchedFiles(private val patterns: FileSystemWatcherManager) {
  fun register(registration: Registration) = patterns.registerFileSystemWatchers(registration.id, watchers(registration))

  fun unregister(id: String) = patterns.unregisterFileSystemWatchers(id)

  fun isCreateWatched(file: URI): Boolean = patterns.hasFilePatternsFor(WatchKind.Create) && patterns.isMatchFilePattern(file, WatchKind.Create)

  companion object {
    private val LOG = logger<WatchedFiles>()

    private fun watchers(registration: Registration): List<FileSystemWatcher> = try {
      val gson = JSONUtils.getLsp4jGson()
      gson.fromJson(gson.toJsonTree(registration.registerOptions), DidChangeWatchedFilesRegistrationOptions::class.java)?.watchers.orEmpty()
    }
    catch (e: RuntimeException) {
      LOG.warn("Cannot read the file watchers of ${registration.id}", e)
      emptyList()
    }

    /** The folders of the patterns that have their own base folder. */
    fun baseFolders(registration: Registration): List<Path> = watchers(registration).mapNotNull { watcher ->
      val base = watcher.globPattern?.takeIf { it.isRight }?.right?.baseUri ?: return@mapNotNull null
      runCatching { Path.of(URI(if (base.isRight) base.right else base.left.uri)) }.getOrNull()
    }
  }
}

/** Finds the new folders in the file events. */
class CreatedFolderListener(private val project: Project) : BulkFileListener {
  override fun after(events: List<VFileEvent>) {
    val folders = events.mapNotNull { event ->
      val file = when (event) {
        is VFileCreateEvent -> if (event.isDirectory) event.file else null
        is VFileCopyEvent -> event.findCreatedFile()
        is VFileMoveEvent -> event.file
        else -> null
      }
      file?.takeIf { it.isValid && it.isDirectory }?.let { it.fileSystem.getNioPath(it) }
    }
    if (folders.isNotEmpty()) CreatedFolders.getInstance(project).created(folders)
  }
}
