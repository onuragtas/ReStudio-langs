package dev.restudio.go.debug

import dev.restudio.core.dap.FileDebugAdapterDescriptor.Traits
import dev.restudio.core.dap.FileDebugAdapterFactory

/**
 * Registers Delve as the LSP4IJ debug adapter for Go files. The Go launches set [SERVER_ID].
 *
 * Delve listens on a port, and the program reads the standard input of Delve.
 */
class DelveDescriptorFactory : FileDebugAdapterFactory(setOf("go"), Traits(evaluation = { DelveEvaluation })) {
  companion object {
    /** The `id` of the `debugAdapterServer` entry in `plugin.xml`. */
    const val SERVER_ID: String = "restudio.delve"
  }
}
