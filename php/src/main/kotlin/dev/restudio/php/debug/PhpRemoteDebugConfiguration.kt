package dev.restudio.php.debug

import com.intellij.execution.Executor
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.execution.configurations.ConfigurationTypeBase
import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.configurations.RuntimeConfigurationError
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.icons.AllIcons
import com.intellij.openapi.components.BaseState
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import com.redhat.devtools.lsp4ij.dap.configurations.DAPRunConfiguration
import com.redhat.devtools.lsp4ij.dap.configurations.DAPRunConfigurationOptions
import dev.restudio.core.dap.orStop
import dev.restudio.php.PhpBundle
import dev.restudio.php.run.PhpLaunches
import javax.swing.DefaultComboBoxModel
import javax.swing.JComponent

/**
 * Debugs the requests of one server of Settings > PHP > Servers.
 *
 * The session has no PHP process. Its debug adapter waits on [adapterPort], and [PhpDebugSessions] gives it the
 * connections. The IDE makes such a session for each request of a server. The user can also start one before the request.
 */
class PhpRemoteDebugConfiguration(project: Project, factory: ConfigurationFactory, name: String) : DAPRunConfiguration(project, factory, name) {
  override fun getOptions(): PhpRemoteDebugOptions = super.getOptions() as PhpRemoteDebugOptions

  var server: String
    get() = options.server.orEmpty()
    set(value) {
      options.server = value
    }

  /** Two simultaneous requests of one server have two sessions. The first one has the number 1. */
  var sessionNumber: Int = 1
    private set

  /** The port of the last start. */
  @Volatile
  var adapterPort: Int = 0
    private set

  override fun canRun(executorId: String): Boolean = executorId == DefaultDebugExecutor.EXECUTOR_ID

  override fun checkConfiguration() {
    if (server.isEmpty()) throw RuntimeConfigurationError(PhpBundle.message("remote.configuration.no.server"))
  }

  override fun getState(executor: Executor, environment: ExecutionEnvironment): RunProfileState? {
    val mappings = PhpServers.getInstance(project).all.firstOrNull { it.name == server }?.activeMappings.orEmpty()
    val port = PhpDebugSessions.freePort()
    PhpLaunches.listen(port, mappings, project.basePath.orEmpty(), name).orStop(*PhpLaunches.LISTEN_TOOLS).applyTo(this)
    adapterPort = port
    val sessions = PhpDebugSessions.getInstance(project)
    sessions.started(this, port)
    if (!XdebugListener.getInstance().isListening(project)) sessions.listen(true)
    return super.getState(executor, environment)
  }

  override fun getConfigurationEditor(): SettingsEditor<out RunConfiguration> = PhpRemoteDebugEditor(project)

  companion object {
    fun create(project: Project, server: String, number: Int): PhpRemoteDebugConfiguration {
      val name = if (number == 1) server else PhpBundle.message("remote.configuration.session", server, number)
      return PhpRemoteDebugConfiguration(project, PhpRemoteDebugConfigurationType.getInstance().configurationFactories.single(), name).also {
        it.server = server
        it.sessionNumber = number
      }
    }
  }
}

class PhpRemoteDebugOptions : DAPRunConfigurationOptions() {
  var server: String? by string()
}

private class PhpRemoteDebugEditor(private val project: Project) : SettingsEditor<PhpRemoteDebugConfiguration>() {
  private val server = ComboBox<String>()

  override fun createEditor(): JComponent = panel {
    row(PhpBundle.message("remote.configuration.server")) {
      cell(server).align(AlignX.FILL).resizableColumn()
      button(PhpBundle.message("remote.configuration.servers")) {
        val selected = server.selectedItem
        PhpServersConfigurable.show(project, null)
        fill(selected as? String)
      }
    }
    row { comment(PhpBundle.message("remote.configuration.comment")) }
  }

  override fun resetEditorFrom(configuration: PhpRemoteDebugConfiguration) = fill(configuration.server)

  override fun applyEditorTo(configuration: PhpRemoteDebugConfiguration) {
    configuration.server = server.selectedItem as? String ?: ""
  }

  private fun fill(selected: String?) {
    val names = PhpServers.getInstance(project).all.map { it.name }
    server.model = DefaultComboBoxModel((names + listOfNotNull(selected?.takeIf { it.isNotEmpty() && it !in names })).toTypedArray())
    server.selectedItem = selected?.ifEmpty { null } ?: names.firstOrNull()
  }
}

class PhpRemoteDebugConfigurationType : ConfigurationTypeBase(
  ID,
  PhpBundle.message("remote.configuration.type.name"),
  PhpBundle.message("remote.configuration.type.description"),
  AllIcons.RunConfigurations.Remote,
) {
  init {
    addFactory(object : ConfigurationFactory(this) {
      override fun getId(): String = ID

      override fun createTemplateConfiguration(project: Project) = PhpRemoteDebugConfiguration(project, this, "")

      override fun getOptionsClass(): Class<out BaseState> = PhpRemoteDebugOptions::class.java
    })
  }

  companion object {
    const val ID: String = "RestudioPhpRemoteDebug"

    fun getInstance(): PhpRemoteDebugConfigurationType = ConfigurationTypeUtil.findConfigurationType(PhpRemoteDebugConfigurationType::class.java)
  }
}
