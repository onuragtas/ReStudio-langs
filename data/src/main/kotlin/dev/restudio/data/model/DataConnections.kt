package dev.restudio.data.model

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.Credentials
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.util.EventDispatcher
import com.intellij.util.xmlb.annotations.XCollection
import java.util.EventListener
import java.util.UUID

/** The saved connections. They are application-wide, so each project sees the same list. */
@Service(Service.Level.APP)
@State(name = "ReStudioDataConnections", storages = [Storage("restudio-data.xml")])
class DataConnections : PersistentStateComponent<DataConnections.State> {
  class State {
    @XCollection
    var connections: MutableList<ConnectionConfig> = mutableListOf()
  }

  fun interface Listener : EventListener {
    fun connectionsChanged()
  }

  private var state = State()
  private val dispatcher = EventDispatcher.create(Listener::class.java)

  override fun getState(): State = state

  override fun loadState(state: State) {
    this.state = state
  }

  val all: List<ConnectionConfig> get() = state.connections.map { it.copy() }

  fun find(id: String): ConnectionConfig? = state.connections.firstOrNull { it.id == id }?.copy()

  /** Adds [config], or replaces the connection with the same id. A new connection gets an id. */
  fun save(config: ConnectionConfig) {
    if (config.id.isEmpty()) config.id = UUID.randomUUID().toString()
    val index = state.connections.indexOfFirst { it.id == config.id }
    if (index >= 0) state.connections[index] = config.copy() else state.connections.add(config.copy())
    dispatcher.multicaster.connectionsChanged()
    flush()
  }

  fun remove(id: String) {
    state.connections.removeIf { it.id == id }
    DataPasswords.set(id, null)
    DataPasswords.setSsh(id, null)
    DataPasswords.setProxy(id, null)
    ConsoleStore.delete(id)
    dev.restudio.data.console.QueryHistory.clear(id)
    dispatcher.multicaster.connectionsChanged()
    flush()
  }

  /** Writes the settings to disk at once, so a crash of the IDE does not lose a changed connection. */
  private fun flush() {
    val application = com.intellij.openapi.application.ApplicationManager.getApplication()
    if (application.isUnitTestMode) return
    application.invokeLater { application.saveSettings() }
  }

  fun addListener(listener: Listener, parent: com.intellij.openapi.Disposable) {
    dispatcher.addListener(listener, parent)
  }

  companion object {
    fun getInstance(): DataConnections = service()
  }
}

/** The passwords of the connections, in the IDE password safe. Each connection id has one entry. */
object DataPasswords {
  private fun attributes(id: String) = CredentialAttributes(generateServiceName("ReStudio Data", id))
  private fun sshAttributes(id: String) = CredentialAttributes(generateServiceName("ReStudio Data SSH", id))

  private fun proxyAttributes(id: String) = CredentialAttributes(generateServiceName("ReStudio Data Proxy", id))

  /** Blocks on the password safe, so do not call it on the EDT. */
  fun get(id: String): String? = PasswordSafe.instance.getPassword(attributes(id))

  fun set(id: String, password: String?) {
    PasswordSafe.instance.set(attributes(id), password?.let { Credentials(null, it) })
  }

  /** The SSH password, or the passphrase of the SSH key file. */
  fun getSsh(id: String): String? = PasswordSafe.instance.getPassword(sshAttributes(id))

  fun setSsh(id: String, secret: String?) {
    PasswordSafe.instance.set(sshAttributes(id), secret?.let { Credentials(null, it) })
  }

  fun getProxy(id: String): String? = PasswordSafe.instance.getPassword(proxyAttributes(id))

  fun setProxy(id: String, secret: String?) {
    PasswordSafe.instance.set(proxyAttributes(id), secret?.let { Credentials(null, it) })
  }
}
