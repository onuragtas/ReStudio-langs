package dev.restudio.dotnet.debug

import dev.restudio.core.dap.FileDebugAdapterDescriptor.Traits
import dev.restudio.core.dap.FileDebugAdapterFactory
import dev.restudio.core.dap.ProgramInput

/** Registers netcoredbg as the LSP4IJ debug adapter for C# files. The .NET launches set [SERVER_ID]. */
class NetcoredbgDescriptorFactory : FileDebugAdapterFactory(EXTENSIONS, TRAITS) {
  companion object {
    /** The `id` of the `debugAdapterServer` entry in `plugin.xml`. */
    const val SERVER_ID: String = "restudio.netcoredbg"

    internal val EXTENSIONS: Set<String> = setOf("cs")

    internal val TRAITS: Traits = Traits(
      evaluation = { CSharpEvaluation() },
      readInput = { launch, input ->
        launch + mapOf("program" to ProgramInput.SHELL, "args" to input.shellArguments + launch["program"] + (launch["args"] as? List<*>).orEmpty())
      },
    )
  }
}
