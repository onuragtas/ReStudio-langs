package dev.restudio.php.debug

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.util.PathUtil
import com.intellij.util.xmlb.XmlSerializerUtil
import com.intellij.util.xmlb.annotations.Attribute
import com.intellij.util.xmlb.annotations.Tag
import com.intellij.util.xmlb.annotations.XCollection

/** A web server that runs the PHP code of the project, and the places of the project files on it. */
@Tag("server")
data class PhpServer(
  @Attribute var name: String = "",
  @Attribute var host: String = "",
  @Attribute var port: Int = DEFAULT_PORT,
  @Attribute var useMappings: Boolean = false,
  @Attribute var shared: Boolean = false,
  @XCollection(propertyElementName = "mappings") var mappings: MutableList<PathMapping> = mutableListOf(),
) {
  /** The mappings that work. The table can have a row without a server path. */
  val activeMappings: List<PathMapping>
    get() = if (useMappings) mappings.filter { it.local.isNotBlank() && it.remote.isNotBlank() } else emptyList()

  /** Returns the local path of [remote], or null when no mapping has it. The longest mapping wins, as in the debug adapter. */
  fun toLocal(remote: String): String? {
    val mapping = activeMappings.filter { isUnder(remote, it.remote) }.maxByOrNull { it.remote.length } ?: return null
    return mapping.local.trimEnd('/') + remote.substring(mapping.remote.trimEnd('/').length)
  }

  fun copyOf(): PhpServer = copy(mappings = mappings.map { it.copy() }.toMutableList())

  companion object {
    const val DEFAULT_PORT: Int = 80

    fun isUnder(path: String, directory: String): Boolean {
      val parent = directory.trimEnd('/')
      return path == parent || path.startsWith("$parent/")
    }
  }
}

/** [local] is the absolute path on this computer, and [remote] the absolute path of the same file on the server. */
@Tag("mapping")
data class PathMapping(@Attribute var local: String = "", @Attribute var remote: String = "")

/**
 * The servers of the project. The shared servers are in `.idea/php-servers.xml`, and the other ones in the workspace file.
 * A path in the project is stored with `$PROJECT_DIR$`, so a shared server works for each member of the team.
 */
@Service(Service.Level.PROJECT)
class PhpServers(private val project: Project) {
  var all: List<PhpServer>
    get() = (project.service<SharedPhpServers>().state.servers + project.service<LocalPhpServers>().state.servers).sortedBy { it.name.lowercase() }
    set(value) {
      project.service<SharedPhpServers>().loadState(PhpServerList(value.filter { it.shared }.toMutableList()))
      project.service<LocalPhpServers>().loadState(PhpServerList(value.filter { !it.shared }.toMutableList()))
    }

  companion object {
    fun getInstance(project: Project): PhpServers = project.service()
  }
}

class PhpServerList(@XCollection(style = XCollection.Style.v2) var servers: MutableList<PhpServer> = mutableListOf())

abstract class PhpServerStorage : PersistentStateComponent<PhpServerList> {
  private val list = PhpServerList()

  override fun getState(): PhpServerList = list

  override fun loadState(state: PhpServerList) = XmlSerializerUtil.copyBean(state, list)
}

@Service(Service.Level.PROJECT)
@State(name = "RestudioPhpServers", storages = [Storage("php-servers.xml")])
class SharedPhpServers : PhpServerStorage()

@Service(Service.Level.PROJECT)
@State(name = "RestudioPhpLocalServers", storages = [Storage(StoragePathMacros.WORKSPACE_FILE)])
class LocalPhpServers : PhpServerStorage()

/** Finds the server of a request, and proposes a mapping for a new one. */
object PhpServerMatch {
  /**
   * Returns the server for [request], or null.
   *
   * `PHP_IDE_CONFIG=serverName=...` names a server of the settings. Without it, the host and the port decide. Behind a
   * container or a proxy, PHP sees a different port than the browser. So a server with only the same host is also good.
   * A command line script has no host. Then a server whose mapping has the script is the right one.
   */
  fun find(servers: List<PhpServer>, request: XdebugRequest, exists: (String) -> Boolean): PhpServer? {
    request.configuredServer?.let { name -> return servers.firstOrNull { it.name == name } }
    val hosts = listOfNotNull(request.serverName, request.host?.substringBefore(':')).filter { it.isNotBlank() }
    val ports = listOfNotNull(request.serverPort, request.host?.substringAfter(':', "")?.toIntOrNull())
    val sameHost = servers.filter { server -> hosts.any { it.equals(server.host, ignoreCase = true) } }
    sameHost.firstOrNull { it.port in ports }?.let { return it }
    sameHost.firstOrNull()?.let { return it }
    if (hosts.isNotEmpty()) return null
    return servers.filter { server -> server.toLocal(request.script)?.let(exists) == true }.singleOrNull()
  }

  /**
   * Proposes the mapping for [script] on the server. It looks for the project file with the longest common end:
   * `/var/www/html/public/index.php` and `<project>/public/index.php` give `<project>` and `/var/www/html`.
   */
  fun propose(root: String, script: String, exists: (String) -> Boolean): PathMapping? {
    var end = script.trimStart('/')
    while (end.isNotEmpty()) {
      if (exists("$root/$end")) return PathMapping(root, script.removeSuffix("/$end").ifEmpty { "/" })
      end = end.substringAfter('/', "")
    }
    return null
  }

  fun parentOf(script: String): String = PathUtil.getParentPath(script)
}
