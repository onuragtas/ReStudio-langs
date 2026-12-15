package dev.restudio.core.dap

import com.intellij.execution.ExecutionException
import com.intellij.execution.configuration.EnvironmentVariablesData
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.redhat.devtools.lsp4ij.dap.DebugMode
import com.redhat.devtools.lsp4ij.dap.DebugServerWaitStrategy
import com.redhat.devtools.lsp4ij.dap.configurations.DAPRunConfiguration
import dev.restudio.core.CoreBundle
import dev.restudio.core.sdk.Tool
import dev.restudio.core.sdk.ToolLocator
import dev.restudio.core.sdk.install.ToolInstaller

/**
 * The parts of an LSP4IJ debug adapter run configuration that a language plugin fills in.
 *
 * [readyPattern] is the adapter output that tells LSP4IJ the address and the port.
 * When it is `null`, the adapter speaks DAP on its standard input and output.
 * [launch] is the JSON of the DAP `launch` request.
 * [serverId] is the ID of a registered LSP4IJ debug adapter. LSP4IJ asks it which files take breakpoints.
 * When it is `null`, LSP4IJ sends no breakpoint to the adapter.
 */
data class DapLaunch(
  val adapterName: String,
  val command: String,
  val readyPattern: String?,
  val workingDirectory: String,
  val file: String,
  val launch: String,
  val environment: Map<String, String> = emptyMap(),
  val serverId: String? = null,
) {
  fun applyTo(configuration: DAPRunConfiguration) {
    configuration.serverId = serverId
    configuration.serverName = adapterName
    configuration.command = command
    if (readyPattern != null) {
      configuration.debugServerWaitStrategy = DebugServerWaitStrategy.TRACE
      configuration.debugServerReadyPattern = readyPattern
    }
    else {
      // With TIMEOUT and no address, LSP4IJ uses the standard streams of the adapter process.
      configuration.debugServerWaitStrategy = DebugServerWaitStrategy.TIMEOUT
      configuration.connectTimeout = 0
      configuration.debugServerReadyPattern = ""
    }
    configuration.debugMode = DebugMode.LAUNCH
    configuration.workingDirectory = workingDirectory
    configuration.file = file
    configuration.launchConfiguration = launch
    configuration.envData = EnvironmentVariablesData.create(environment, true)
  }

  /** Returns `true` when [configuration] already starts this launch. */
  fun matches(configuration: DAPRunConfiguration): Boolean =
    configuration.command == command && configuration.launchConfiguration == launch && configuration.serverId == serverId

  companion object {
    /** The ID of the LSP4IJ "Debug Adapter Protocol" run configuration type. */
    private const val DAP_CONFIGURATION_TYPE_ID = "DAPConfiguration"

    fun configurationFactory(): ConfigurationFactory =
      ConfigurationTypeUtil.findConfigurationType(DAP_CONFIGURATION_TYPE_ID)!!.configurationFactories.single()
  }
}

/**
 * Returns this launch, or stops the start of the debug session with a message that names the missing part of [tools].
 * The message is there because the IDE installs a missing tool in the background.
 */
fun DapLaunch?.orStop(vararg tools: Tool): DapLaunch {
  if (this != null) return this
  val missing = tools.firstOrNull { ToolLocator.find(it) == null } ?: throw ExecutionException(CoreBundle.message("debugger.no.launch"))
  val key = if (ToolInstaller.installerOf(missing) != null) "debugger.installing" else "debugger.missing"
  throw ExecutionException(CoreBundle.message(key, missing.displayName))
}

/**
 * Writes the [launch] when this configuration has none. The IDE can make a configuration before the debugger is installed.
 * Without this, the configuration keeps its empty debugger command after the install.
 */
fun DAPRunConfiguration.ensureLaunch(vararg tools: Tool, launch: () -> DapLaunch?) {
  if (command.isNullOrBlank()) launch().orStop(*tools).applyTo(this)
}
