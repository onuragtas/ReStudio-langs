package dev.restudio.dotnet.lsp

import com.intellij.openapi.application.runReadActionBlocking
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.redhat.devtools.lsp4ij.LSPIJUtils
import dev.restudio.core.lsp.TracingClientFeatures
import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.RenameParams
import org.eclipse.lsp4j.WorkspaceEdit
import org.eclipse.lsp4j.jsonrpc.messages.Message
import org.eclipse.lsp4j.jsonrpc.messages.RequestMessage
import org.eclipse.lsp4j.jsonrpc.messages.ResponseMessage
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/**
 * The client features of Roslyn LS.
 *
 * - The `initialize` request gives the language of the IDE ([RoslynLocale]).
 * - A rename of a type also renames the file of the type ([TypeFileRename]).
 * - The diagnostics of an open document come from all the providers of the server ([RoslynDiagnosticFeature]).
 */
class RoslynClientFeatures : TracingClientFeatures() {
  init {
    diagnosticFeature = RoslynDiagnosticFeature()
  }

  /** The new names of the `textDocument/rename` requests that wait for a response, by request ID. */
  private val renames = ConcurrentHashMap<String, String>()

  override fun initializeParams(initializeParams: InitializeParams) {
    super.initializeParams(initializeParams)
    initializeParams.locale = RoslynLocale.tag()
  }

  override fun filterMessage(message: Message): Message {
    when (message) {
      is RequestMessage -> if (message.method == RENAME) (message.params as? RenameParams)?.let { renames[message.id] = it.newName }
      is ResponseMessage -> {
        val newName = message.id?.let(renames::remove)
        val edit = message.result as? WorkspaceEdit
        if (newName != null && edit != null) TypeFileRename.addFileRenames(edit, newName, ::textOf, ::exists)
      }
    }
    return message
  }

  /** The text of the file in the IDE. It can have changes that are not on the disk. */
  private fun textOf(uri: String): String? = runReadActionBlocking {
    LSPIJUtils.findResourceFor(uri)?.let { FileDocumentManager.getInstance().getDocument(it)?.text }
  }

  private fun exists(uri: String): Boolean = runCatching { Files.exists(Path.of(URI(uri))) }.getOrDefault(false)

  private companion object {
    const val RENAME = "textDocument/rename"
  }
}
