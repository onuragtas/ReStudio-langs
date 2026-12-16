package dev.restudio.web.debug

import dev.restudio.core.dap.FileDebugAdapterDescriptor.Traits
import dev.restudio.core.dap.FileDebugAdapterFactory
import dev.restudio.core.dap.ProgramInput

/** Registers vscode-js-debug as the LSP4IJ debug adapter for JavaScript and TypeScript files. */
class JsDebugDescriptorFactory : FileDebugAdapterFactory(
  setOf("js", "jsx", "mjs", "cjs", "ts", "tsx", "mts", "cts", "vue"),
  Traits(
    evaluation = { JsEvaluation },
    copiesVariables = true,
    readInput = { launch, input ->
      if (launch["type"] != "pwa-node") launch
      else launch + mapOf("runtimeExecutable" to ProgramInput.SHELL, "runtimeArgs" to input.reportingShellArguments + (launch["runtimeExecutable"] ?: "node") + (launch["runtimeArgs"] as? List<*>).orEmpty())
    },
  ),
) {
  companion object {
    /** The `id` of the `debugAdapterServer` entry in `plugin.xml`. */
    const val SERVER_ID: String = "restudio.js-debug"
  }
}
