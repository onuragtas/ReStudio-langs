package dev.restudio.dotnet.lsp

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import com.redhat.devtools.lsp4ij.LSPIJUtils
import com.redhat.devtools.lsp4ij.LanguageServerItem
import com.redhat.devtools.lsp4ij.commands.LSPCommand
import com.redhat.devtools.lsp4ij.commands.LSPCommandAction
import org.eclipse.lsp4j.CodeAction
import org.eclipse.lsp4j.jsonrpc.json.MessageJsonHandler

/**
 * Runs the Roslyn LS command `roslyn.client.nestedCodeAction`.
 *
 * Roslyn LS gives some quick fixes as one code action with a list of choices, for example "Suppress or configure
 * issues". The code action has no edit. Its command is a client command with the argument
 * `{UniqueIdentifier, CodeActionPath, NestedCodeActions: [CodeAction]}` (LSP probe, case roslyn-closed-default).
 * Each nested code action has a `data.CodeActionPath` such as `["Suppress or configure issues", "Suppress CS0219",
 * "In Source"]` and no edit. `codeAction/resolve` gives the edit.
 *
 * The action shows the choices in a popup, resolves the chosen one and applies its edit. The "Fix All" choices have the
 * client command `roslyn.client.fixAllCodeAction`, which needs a scope. The action does not show them.
 */
class RoslynNestedCodeActionCommandAction : LSPCommandAction() {
  override fun commandPerformed(command: LSPCommand, e: AnActionEvent) {
    val project = e.project ?: return
    val server = getLanguageServer(e) ?: return
    val argument = command.getArgumentAt(0, JsonObject::class.java) ?: return
    val choices = NestedCodeAction.parse(argument)
    if (choices.isEmpty()) return
    val dataContext = e.dataContext
    ApplicationManager.getApplication().invokeLater({
      JBPopupFactory.getInstance().createPopupChooserBuilder(choices)
        .setTitle(command.title)
        .setRenderer(textListCellRenderer { it?.label })
        .setNamerForFiltering { it.label }
        .setItemChosenCallback { choice -> resolveAndApply(server, choice) }
        .createPopup()
        .showInBestPositionFor(dataContext)
    }, project.disposed)
  }

  private fun resolveAndApply(server: LanguageServerItem, choice: NestedCodeAction) {
    server.textDocumentService.resolveCodeAction(choice.action).whenComplete { resolved, error ->
      val edit = resolved?.edit
      if (edit == null) {
        LOG.warn("Roslyn LS gave no edit for \"${choice.label}\"", error)
        return@whenComplete
      }
      ApplicationManager.getApplication().invokeLater { LSPIJUtils.applyWorkspaceEdit(edit, choice.label) }
    }
  }

  private companion object {
    val LOG = logger<RoslynNestedCodeActionCommandAction>()
  }
}

/** One choice of a nested Roslyn LS code action. [label] is the path without its first part, for example "Suppress CS0219 › In Source". */
data class NestedCodeAction(val label: String, val action: CodeAction) {
  companion object {
    private val GSON = MessageJsonHandler(emptyMap()).gson

    /** The choices of the argument of `roslyn.client.nestedCodeAction`, without the "Fix All" choices. */
    fun parse(argument: JsonObject): List<NestedCodeAction> {
      val nested = argument.get("NestedCodeActions")?.takeIf(JsonElement::isJsonArray)?.asJsonArray ?: return emptyList()
      return nested.mapNotNull { element ->
        if (!element.isJsonObject) return@mapNotNull null
        val action = GSON.fromJson(element, CodeAction::class.java) ?: return@mapNotNull null
        if (action.command != null) return@mapNotNull null
        val path = element.asJsonObject.getAsJsonObject("data")?.getAsJsonArray("CodeActionPath")
          ?.mapNotNull { it.takeIf(JsonElement::isJsonPrimitive)?.asString }.orEmpty()
        val label = path.drop(1).joinToString(" › ").ifEmpty { action.title }
        NestedCodeAction(label, action)
      }
    }
  }
}
