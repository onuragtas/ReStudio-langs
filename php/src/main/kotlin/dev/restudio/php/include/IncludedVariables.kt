package dev.restudio.php.include

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.util.concurrency.AppExecutorUtil
import org.eclipse.lsp4j.DidChangeTextDocumentParams
import org.eclipse.lsp4j.jsonrpc.messages.Message
import org.eclipse.lsp4j.jsonrpc.messages.RequestMessage
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Keeps the variables of the included files correct for one start of the language server ([IncludedVariablesBridge]).
 *
 * The search runs in the background after a PHP file opens or changes, also outside the IDE. The server first
 * gets the known variables, and then a new text when the search finds a difference. [send] sends that text.
 */
class IncludedVariables(
  private val project: Project,
  serverUri: (path: String) -> String,
  private val send: (DidChangeTextDocumentParams) -> Unit,
) : Disposable {
  private val bridge = IncludedVariablesBridge(serverUri)
  private val scheduled = AtomicBoolean(false)

  @Volatile
  private var disposed = false

  init {
    Disposer.register(project.service<IncludedVariablesScope>(), this)
    project.messageBus.connect(this).subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
      override fun after(events: List<VFileEvent>) {
        if (events.any { it.path.endsWith(".php", ignoreCase = true) }) schedule()
      }
    })
  }

  /** Reads and changes a message between the IDE and the server. A message to the server must have the host URIs. */
  fun onMessage(message: Message) {
    if (message is RequestMessage) bridge.request(message)
    if (bridge.observe(message)) schedule()
    bridge.answer(message)
  }

  private fun schedule() {
    if (disposed || !scheduled.compareAndSet(false, true)) return
    AppExecutorUtil.getAppScheduledExecutorService().schedule(::search, DELAY_MS, TimeUnit.MILLISECONDS)
  }

  private fun search() {
    scheduled.set(false)
    if (disposed || project.isDisposed) return
    val paths = bridge.openPaths()
    if (paths.isEmpty()) return
    ReadAction.nonBlocking<Map<String, IncludedScope>> {
      val variables = PhpIncludedVariables(IndexedPhpFiles(project))
      paths.associateWith(variables::availableIn)
    }.inSmartMode(project).expireWith(this).coalesceBy(this).submit(AppExecutorUtil.getAppExecutorService())
      .onSuccess { scopes -> scopes.forEach { (path, scope) -> bridge.update(path, scope)?.let(send) } }
  }

  override fun dispose() {
    disposed = true
  }

  companion object {
    private const val DELAY_MS = 400L
  }
}

/** The parent of [IncludedVariables]: it ends with the project or with the plugin. */
@Service(Service.Level.PROJECT)
class IncludedVariablesScope : Disposable {
  override fun dispose() = Unit
}
