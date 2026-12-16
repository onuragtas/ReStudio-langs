package dev.restudio.php.run

import dev.restudio.core.dap.DapLaunch
import dev.restudio.core.dap.jsonObject
import dev.restudio.core.sdk.SdkTools
import dev.restudio.core.sdk.Tool
import dev.restudio.php.debug.PathMapping
import dev.restudio.php.debug.PhpDebugDescriptorFactory
import dev.restudio.php.debug.PhpDebugSessions
import dev.restudio.php.sdk.PhpSdk
import dev.restudio.php.sdk.PhpTools

/**
 * Builds the vscode-php-debug launches.
 *
 * php-debug listens for Xdebug and starts PHP. The port is a free one, because the IDE itself can
 * listen on the ports of the settings ([dev.restudio.php.debug.XdebugListener]). It does not turn Xdebug on by itself, so the launch
 * gives the Xdebug settings as PHP arguments (recorded with the DAP probe, case php-debug).
 * The adapter speaks DAP on its standard streams, so the launch has no ready pattern.
 */
object PhpLaunches {
  /** The tools that a launch needs. */
  val TOOLS: Array<Tool> = arrayOf(PhpTools.PHP_DEBUG, SdkTools.NODE, SdkTools.PHP)

  val LISTEN_TOOLS: Array<Tool> = arrayOf(PhpTools.PHP_DEBUG, SdkTools.NODE)

  /**
   * Debugs `php [phpArgs] [program] [args]` in [workingDirectory]. [file] is the source file of the configuration.
   *
   * php-debug accepts a launch without a program. It puts the runtime arguments first, then the program, then the
   * program arguments (read in `phpDebug.js` of version 1.40.2). Thus the built-in web server gives `-S` in [phpArgs].
   */
  fun debug(program: String?, args: List<String>, workingDirectory: String, file: String, name: String, phpArgs: List<String> = emptyList()): DapLaunch? {
    val adapter = PhpSdk.phpDebugAdapter() ?: return null
    val node = PhpSdk.node() ?: return null
    val php = PhpSdk.php() ?: return null
    val port = PhpDebugSessions.freePort()
    return DapLaunch(
      adapterName = ADAPTER_NAME,
      command = "$node $adapter",
      readyPattern = null,
      workingDirectory = workingDirectory,
      file = file,
      launch = jsonObject(
        *listOfNotNull(
          "type" to "php",
          "name" to name,
          "request" to "launch",
          program?.let { "program" to it },
          "args" to args,
          "cwd" to workingDirectory,
          "hostname" to LOOPBACK,
          "port" to port,
          "runtimeExecutable" to php.toString(),
          "runtimeArgs" to listOf("-dxdebug.mode=debug", "-dxdebug.start_with_request=yes", "-dxdebug.client_host=$LOOPBACK", "-dxdebug.client_port=$port") + phpArgs,
          "externalConsole" to false,
          "xdebugSettings" to XDEBUG_SETTINGS,
        ).toTypedArray()
      ),
      environment = PhpSdk.environment(),
      serverId = PhpDebugDescriptorFactory.SERVER_ID,
    )
  }

  /** Waits for the connections that the IDE gives on [port]. It starts no PHP, so it needs none on this computer. */
  fun listen(port: Int, mappings: List<PathMapping>, workingDirectory: String, name: String): DapLaunch? {
    val adapter = PhpSdk.phpDebugAdapter() ?: return null
    val node = PhpSdk.node() ?: return null
    return DapLaunch(
      adapterName = ADAPTER_NAME,
      command = "$node $adapter",
      readyPattern = null,
      workingDirectory = workingDirectory,
      file = workingDirectory,
      launch = jsonObject(
        "type" to "php",
        "name" to name,
        "request" to "launch",
        "hostname" to LOOPBACK,
        "port" to port,
        "pathMappings" to mappings.associate { it.remote to it.local },
        "xdebugSettings" to XDEBUG_SETTINGS,
      ),
      environment = PhpSdk.environment(),
      serverId = PhpDebugDescriptorFactory.SERVER_ID,
    )
  }

  /** Without this, a step stops a second time on each `return`, and "Step Over" and "Step Out" stay on the line. */
  private val XDEBUG_SETTINGS = mapOf("breakpoint_include_return_value" to 0)

  private const val LOOPBACK = "127.0.0.1"
  private const val ADAPTER_NAME = "php-debug"
}
