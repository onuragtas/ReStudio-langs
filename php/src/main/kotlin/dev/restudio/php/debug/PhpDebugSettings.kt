package dev.restudio.php.debug

import com.intellij.openapi.components.BaseState
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.SimplePersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project

/** Settings > ReStudio > PHP > Debug. They are in the workspace file, because the ports belong to the computer. */
@Service(Service.Level.PROJECT)
@State(name = "RestudioPhpDebug", storages = [Storage(StoragePathMacros.WORKSPACE_FILE)])
class PhpDebugSettings : SimplePersistentStateComponent<PhpDebugSettings.Options>(Options()) {
  class Options : BaseState() {
    var listening: Boolean by property(false)
    var ports: String? by string(DEFAULT_PORTS)
    var acceptExternal: Boolean by property(true)
    var ignoreUnregistered: Boolean by property(false)
    var breakAtFirstLine: Boolean by property(false)
    var maxConnections: Int by property(3)
    var skippedPaths: String? by string()
  }

  /** The IDE listened when the project closed, so it listens again when the project opens. */
  var listening: Boolean
    get() = state.listening
    set(value) {
      state.listening = value
    }

  var acceptExternal: Boolean
    get() = state.acceptExternal
    set(value) {
      state.acceptExternal = value
    }

  var ignoreUnregistered: Boolean
    get() = state.ignoreUnregistered
    set(value) {
      state.ignoreUnregistered = value
    }

  var breakAtFirstLine: Boolean
    get() = state.breakAtFirstLine
    set(value) {
      state.breakAtFirstLine = value
    }

  var maxConnections: Int
    get() = state.maxConnections
    set(value) {
      state.maxConnections = value
    }

  /** The ports as the user wrote them, for example `9000,9003`. */
  var portText: String
    get() = state.ports ?: DEFAULT_PORTS
    set(value) {
      state.ports = value.trim()
    }

  val ports: List<Int> get() = parsePorts(portText).orEmpty()

  /** The local files and directories, one in a line. A request that starts in one of them runs without the debugger. */
  var skippedPathText: String
    get() = state.skippedPaths.orEmpty()
    set(value) {
      state.skippedPaths = value.trim().ifEmpty { null }
    }

  val skippedPaths: List<String> get() = skippedPathText.lines().map { it.trim() }.filter { it.isNotEmpty() }

  companion object {
    /** Xdebug 3 uses 9003, and Xdebug 2 used 9000. */
    const val DEFAULT_PORTS: String = "9000,9003"

    /** Returns the ports of a text such as `9000, 9003`, or null when it is wrong. */
    fun parsePorts(text: String): List<Int>? {
      val ports = text.split(',').map { it.trim().toIntOrNull() ?: return null }
      return ports.distinct().takeIf { all -> all.all { it in 1..65535 } }
    }

    fun getInstance(project: Project): PhpDebugSettings = project.service()
  }
}
