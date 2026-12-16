package dev.restudio.php.debug

import com.intellij.execution.ExecutionException
import com.intellij.execution.ExecutionListener
import com.intellij.execution.ExecutionManager
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.ExecutionEnvironmentBuilder
import com.intellij.notification.Notification
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.util.net.NetUtils
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.breakpoints.XLineBreakpoint
import dev.restudio.php.PhpBundle
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Listens for Xdebug on the ports of the settings, for all open projects that listen.
 *
 * The debug adapter could listen itself, but it has one set of path mappings. Here the IDE first asks each PHP process for
 * its server, finds the server in the settings, and gives the connection to a debug session with the mappings of this
 * server. So the code of two servers can be in one project, and two projects can use the same port.
 */
@Service(Service.Level.APP)
class XdebugListener : Disposable {
  private class Port(val socket: ServerSocket, val external: Boolean) {
    val projects: MutableSet<Project> = ConcurrentHashMap.newKeySet()
  }

  private val ports = HashMap<Int, Port>()

  /** Listens on the ports of [project]. It throws when an other program has a port. */
  @Synchronized
  @Throws(IOException::class)
  fun start(project: Project) {
    stop(project)
    val settings = PhpDebugSettings.getInstance(project)
    try {
      for (number in settings.ports) {
        val known = ports[number]
        if (known != null && (known.external || !settings.acceptExternal)) {
          known.projects += project
          continue
        }
        known?.socket?.close()
        val port = Port(open(number, settings.acceptExternal), settings.acceptExternal)
        known?.let { port.projects += it.projects }
        port.projects += project
        ports[number] = port
        ApplicationManager.getApplication().executeOnPooledThread { accept(port) }
      }
    }
    catch (e: IOException) {
      stop(project)
      throw e
    }
  }

  @Synchronized
  fun stop(project: Project) {
    ports.values.forEach { it.projects -= project }
    ports.entries.removeIf { (_, port) -> port.projects.isEmpty().also { if (it) port.socket.close() } }
  }

  @Synchronized
  fun isListening(project: Project): Boolean = ports.values.any { project in it.projects }

  @Synchronized
  override fun dispose() {
    ports.values.forEach { it.socket.close() }
    ports.clear()
  }

  private fun open(port: Int, external: Boolean): ServerSocket {
    val socket = ServerSocket()
    try {
      socket.reuseAddress = true
      socket.bind(if (external) InetSocketAddress(port) else InetSocketAddress(InetAddress.getLoopbackAddress(), port))
      return socket
    }
    catch (e: IOException) {
      socket.close()
      throw IOException(PhpBundle.message("debug.listen.port.busy", port.toString(), e.message.orEmpty()), e)
    }
  }

  private fun accept(port: Port) {
    while (!port.socket.isClosed) {
      val socket = try {
        port.socket.accept()
      }
      catch (_: IOException) {
        return
      }
      ApplicationManager.getApplication().executeOnPooledThread { serve(port, XdebugConnection(socket)) }
    }
  }

  private fun serve(port: Port, connection: XdebugConnection) {
    try {
      val request = connection.readRequest()
      val projects = port.projects.filter { !it.isDisposed }
      val project = projects.firstOrNull { PhpDebugSessions.getInstance(it).server(request) != null }
                    ?: projects.firstOrNull { project -> project.basePath?.let { PhpServer.isUnder(request.script, it) } == true }
                    ?: projects.firstOrNull()
      if (project == null) connection.detach() else PhpDebugSessions.getInstance(project).debug(connection, request)
    }
    catch (e: IOException) {
      LOG.info("A connection on an Xdebug port failed: ${e.message}")
      connection.close()
    }
    catch (e: Exception) {
      LOG.warn("Cannot debug a PHP request", e)
      connection.close()
    }
  }

  companion object {
    private val LOG = logger<XdebugListener>()

    fun getInstance(): XdebugListener = service()
  }
}

/**
 * The debug sessions of the PHP servers of one project.
 *
 * A session has one request at a time, so each of two simultaneous requests has its own tab, as in PhpStorm. A session
 * stays after its request and takes the next one, because a new debug adapter needs a second to start.
 */
@Service(Service.Level.PROJECT)
class PhpDebugSessions(private val project: Project) : Disposable {
  private class Session(val server: String, val number: Int) {
    /** The port where the debug adapter of the session listens. It completes when the session starts. */
    val port = CompletableFuture<Int>()
    var hasRequest = false
  }

  /** The lock of this list also guards [Session.hasRequest]. */
  private val sessions = mutableListOf<Session>()
  private val connections = AtomicInteger()
  private val offered = ConcurrentHashMap.newKeySet<String>()

  /** The toolbar shows the button only in a project with PHP files. */
  @Volatile
  var isPhpProject: Boolean = false

  private val settings get() = PhpDebugSettings.getInstance(project)

  init {
    project.messageBus.connect(this).subscribe(ExecutionManager.EXECUTION_TOPIC, object : ExecutionListener {
      override fun processTerminated(executorId: String, env: ExecutionEnvironment, handler: ProcessHandler, exitCode: Int) {
        (env.runProfile as? PhpRemoteDebugConfiguration)?.let { ended ->
          synchronized(sessions) { sessions.removeIf { it.port.getNow(0) == ended.adapterPort } }
        }
      }
    })
  }

  /** Starts or stops to listen. A failure goes to the user. */
  fun listen(on: Boolean) {
    settings.listening = on
    if (!on) return XdebugListener.getInstance().stop(project)
    offered.clear()
    try {
      XdebugListener.getInstance().start(project)
    }
    catch (e: IOException) {
      settings.listening = false
      notify(e.message.orEmpty(), NotificationType.ERROR)
    }
  }

  fun server(request: XdebugRequest): PhpServer? = PhpServerMatch.find(PhpServers.getInstance(project).all, request, ::exists)

  /** Debugs the process of [connection]. It blocks until the process ends. */
  fun debug(connection: XdebugConnection, request: XdebugRequest) {
    val server = server(request)
    val script = if (server != null && server.activeMappings.isNotEmpty()) server.toLocal(request.script) else request.script
    val isLocal = script != null && exists(script)
    when {
      // A script of this computer that is not in the project can be the target of a symbolic link. It needs a mapping too.
      server == null && !(isLocal && isInProject(request.script)) -> {
        detach(connection, request, "its server is not in the settings")
        if (!settings.ignoreUnregistered) offerServer(request)
        return
      }
      script != null && settings.skippedPaths.any { PhpServer.isUnder(script, it) } -> return detach(connection, request, "its path is skipped")
      // Nothing can stop here. The request must not wait for a debug session.
      !settings.breakAtFirstLine && !hasBreakpoints() -> return detach(connection, request, "the project has no PHP breakpoint")
    }
    if (server != null && !isLocal) warnMapping(server, request)
    if (connections.incrementAndGet() > settings.maxConnections) {
      connections.decrementAndGet()
      return detach(connection, request, "too many requests are open")
    }
    val session = take(server?.name ?: request.displayName)
    try {
      val adapter = connect(session)
      if (adapter == null) detach(connection, request, "the debug session did not start")
      else connection.relay(adapter, settings.breakAtFirstLine) { task -> ApplicationManager.getApplication().executeOnPooledThread(task) }
    }
    finally {
      synchronized(sessions) { session.hasRequest = false }
      connections.decrementAndGet()
    }
  }

  /** Lets the request run. The log has the [reason], because the user sees only that the program does not stop. */
  private fun detach(connection: XdebugConnection, request: XdebugRequest, reason: String) {
    LOG.info("The request of ${request.displayName} runs without the debugger: $reason")
    connection.detach()
  }

  /** The configuration [started] has a debug adapter on [port]. The user can start a configuration without a request. */
  fun started(started: PhpRemoteDebugConfiguration, port: Int) {
    synchronized(sessions) {
      val waiting = sessions.firstOrNull { it.server == started.server && it.number == started.sessionNumber && !it.port.isDone }
      (waiting ?: Session(started.server, freeNumber(started.server)).also(sessions::add)).port.complete(port)
    }
  }

  /** Returns a session of [server] without a request, or starts a new one. */
  private fun take(server: String): Session {
    val session = synchronized(sessions) {
      val free = sessions.firstOrNull { it.server == server && !it.hasRequest }
      if (free != null) {
        free.hasRequest = true
        return free
      }
      Session(server, freeNumber(server)).also {
        it.hasRequest = true
        sessions += it
      }
    }
    start(session)
    return session
  }

  private fun freeNumber(server: String): Int = generateSequence(1) { it + 1 }.first { number -> sessions.none { it.server == server && it.number == number } }

  private fun connect(session: Session): Socket? {
    val port = try {
      session.port.get(START_SECONDS, TimeUnit.SECONDS)
    }
    catch (e: Exception) {
      LOG.warn("The PHP debug session of ${session.server} does not start", e)
      synchronized(sessions) { sessions -= session }
      return null
    }
    // The adapter listens a moment after its process starts.
    val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(START_SECONDS)
    while (System.nanoTime() < end && synchronized(sessions) { session in sessions }) {
      try {
        return Socket(InetAddress.getLoopbackAddress(), port)
      }
      catch (_: IOException) {
        Thread.sleep(100)
      }
    }
    return null
  }

  private fun start(session: Session) {
    ApplicationManager.getApplication().invokeLater({
      try {
        val configuration = PhpRemoteDebugConfiguration.create(project, session.server, session.number)
        val environment = ExecutionEnvironmentBuilder.create(project, DefaultDebugExecutor.getDebugExecutorInstance(), configuration).build()
        environment.runner.execute(environment)
      }
      catch (e: ExecutionException) {
        session.port.completeExceptionally(e)
        notify(e.message.orEmpty(), NotificationType.ERROR)
      }
    }, ModalityState.nonModal(), project.disposed)
  }

  private fun hasBreakpoints(): Boolean = runReadActionBlocking {
    XDebuggerManager.getInstance(project).breakpointManager.allBreakpoints.any { it.isEnabled && it is XLineBreakpoint<*> && it.fileUrl.endsWith(".php") }
  }

  /** PhpStorm shows a dialog here. A notification does not stop the work, and the request runs on. */
  private fun offerServer(request: XdebugRequest) {
    if (!offered.add(request.displayName + request.script)) return
    val mapping = project.basePath?.let { PhpServerMatch.propose(it, request.script, ::exists) }
    val server = PhpServer(
      name = request.displayName,
      host = request.host?.substringBefore(':') ?: request.serverName ?: request.configuredServer.orEmpty(),
      port = request.host?.substringAfter(':', "")?.toIntOrNull() ?: request.serverPort ?: PhpServer.DEFAULT_PORT,
      useMappings = true,
      mappings = mutableListOf(mapping ?: PathMapping(project.basePath.orEmpty(), PhpServerMatch.parentOf(request.script))),
    )
    val actions = buildList {
      if (mapping != null) add(NotificationAction.createSimpleExpiring(PhpBundle.message("debug.server.add", mapping.local, mapping.remote)) {
        PhpServers.getInstance(project).all += server
      })
      add(NotificationAction.createSimpleExpiring(PhpBundle.message("debug.server.configure")) { PhpServersConfigurable.show(project, server) })
    }
    notify(PhpBundle.message("debug.server.unknown", request.displayName, request.script), NotificationType.INFORMATION, actions)
  }

  private fun warnMapping(server: PhpServer, request: XdebugRequest) {
    if (!offered.add(server.name + request.script)) return
    notify(PhpBundle.message("debug.mapping.missing", request.script, server.name), NotificationType.WARNING, listOf(
      NotificationAction.createSimpleExpiring(PhpBundle.message("debug.server.configure")) { PhpServersConfigurable.show(project, server) }))
  }

  private fun notify(text: String, type: NotificationType, actions: List<NotificationAction> = emptyList()) {
    val notification: Notification = NotificationGroupManager.getInstance().getNotificationGroup("ReStudio PHP").createNotification(text, type)
    actions.forEach(notification::addAction)
    notification.notify(project)
  }

  private fun isInProject(path: String): Boolean {
    if (project.basePath?.let { PhpServer.isUnder(path, it) } == true) return true
    val file = LocalFileSystem.getInstance().findFileByPath(path) ?: return false
    return runReadActionBlocking { ProjectFileIndex.getInstance(project).isInContent(file) }
  }

  private fun exists(path: String): Boolean = runCatching { Files.isRegularFile(Path.of(path)) }.getOrDefault(false)

  override fun dispose() = XdebugListener.getInstance().stop(project)

  companion object {
    private val LOG = logger<PhpDebugSessions>()
    private const val START_SECONDS = 20L

    fun freePort(): Int = NetUtils.findAvailableSocketPort()

    fun getInstance(project: Project): PhpDebugSessions = project.service()
  }
}

/** Listens again when the project listened before. */
class XdebugListenerActivity : ProjectActivity {
  override suspend fun execute(project: Project) {
    if (ApplicationManager.getApplication().isUnitTestMode) return
    val sessions = PhpDebugSessions.getInstance(project)
    if (PhpDebugSettings.getInstance(project).listening) sessions.listen(true)
    sessions.isPhpProject = smartReadAction(project) { FilenameIndex.getAllFilesByExt(project, "php", GlobalSearchScope.projectScope(project)).isNotEmpty() }
  }
}
