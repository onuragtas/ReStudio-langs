package dev.restudio.php.debug

import dev.restudio.core.dap.FileDebugAdapterDescriptor.Traits
import dev.restudio.core.dap.FileDebugAdapterFactory
import dev.restudio.core.dap.ProgramInput

/** Registers vscode-php-debug as the LSP4IJ debug adapter for PHP files. The PHP launches set [SERVER_ID]. */
class PhpDebugDescriptorFactory : FileDebugAdapterFactory(
  setOf("php"),
  Traits(
    evaluation = { PhpEvaluation },
    escapesText = false,
    pauses = false,
    readInput = { launch, input ->
      val php = launch["runtimeExecutable"]
      // A launch that only listens for Xdebug starts no PHP.
      if (php == null) launch
      else launch + mapOf("runtimeExecutable" to ProgramInput.SHELL, "runtimeArgs" to input.shellArguments + php + (launch["runtimeArgs"] as? List<*>).orEmpty())
    },
  ),
) {
  companion object {
    /** The `id` of the `debugAdapterServer` entry in `plugin.xml`. */
    const val SERVER_ID: String = "restudio.php-debug"
  }
}
