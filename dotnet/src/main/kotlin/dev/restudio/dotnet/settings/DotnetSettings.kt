package dev.restudio.dotnet.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.BaseState
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.SimplePersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.panel
import dev.restudio.dotnet.DotnetBundle
import dev.restudio.dotnet.lsp.RoslynLanguageClient

/** The C# language server that the plugin starts. */
enum class CSharpServer {
  /** Roslyn LS when it is installed, else csharp-ls. */
  AUTO,
  ROSLYN,
  CSHARP_LS,
}

/**
 * The files for which Roslyn LS reports diagnostics (`dotnet_compiler_diagnostics_scope` and
 * `dotnet_analyzer_diagnostics_scope`). [value] is the value of the setting.
 */
enum class DiagnosticsScope(val value: String) {
  OPEN_FILES("openFiles"),
  FULL_SOLUTION("fullSolution"),
  NONE("none"),
}

/** Keeps the .NET settings of the user. */
@Service(Service.Level.APP)
@State(name = "ReStudioDotnet", storages = [Storage("restudio-dotnet.xml")])
class DotnetSettings : SimplePersistentStateComponent<DotnetSettings.Options>(Options()) {
  class Options : BaseState() {
    var server by enum(CSharpServer.AUTO)

    /**
     * `fullSolution` makes Roslyn LS report the compiler errors of the files that are not open. The client then
     * shows them in the Problems tool window (LSP probe, case roslyn-closed-full). The default of the server is
     * `openFiles` (case roslyn-closed-default).
     */
    var compilerDiagnosticsScope by enum(DiagnosticsScope.FULL_SOLUTION)

    /** The analyzers (IDExxxx, CAxxxx and the NuGet analyzers) need more time, so they run only for the open files by default. */
    var analyzerDiagnosticsScope by enum(DiagnosticsScope.OPEN_FILES)
  }

  var server: CSharpServer
    get() = state.server
    set(value) {
      state.server = value
    }

  var compilerDiagnosticsScope: DiagnosticsScope
    get() = state.compilerDiagnosticsScope
    set(value) {
      state.compilerDiagnosticsScope = value
    }

  var analyzerDiagnosticsScope: DiagnosticsScope
    get() = state.analyzerDiagnosticsScope
    set(value) {
      state.analyzerDiagnosticsScope = value
    }

  companion object {
    /** Returns `null` when no application runs, for example in a plain unit test. */
    fun getInstanceOrNull(): DotnetSettings? = ApplicationManager.getApplication()?.service()
  }
}

/** The settings page Tools > ReStudio .NET. */
class DotnetSettingsConfigurable : BoundConfigurable(DotnetBundle.message("settings.display.name")) {
  override fun createPanel(): DialogPanel {
    val settings = service<DotnetSettings>()
    return panel {
      row(DotnetBundle.message("settings.server.label")) {
        comboBox(CSharpServer.entries, textListCellRenderer { it?.let(::serverName) })
          .bindItem({ settings.server }, { settings.server = it ?: CSharpServer.AUTO })
          .comment(DotnetBundle.message("settings.server.comment"))
      }
      group(DotnetBundle.message("settings.diagnostics.group")) {
        row(DotnetBundle.message("settings.diagnostics.compiler")) {
          comboBox(DiagnosticsScope.entries, textListCellRenderer { it?.let(::scopeName) })
            .bindItem({ settings.compilerDiagnosticsScope }, { settings.compilerDiagnosticsScope = it ?: DiagnosticsScope.FULL_SOLUTION })
            .comment(DotnetBundle.message("settings.diagnostics.compiler.comment"))
        }
        row(DotnetBundle.message("settings.diagnostics.analyzers")) {
          comboBox(DiagnosticsScope.entries, textListCellRenderer { it?.let(::scopeName) })
            .bindItem({ settings.analyzerDiagnosticsScope }, { settings.analyzerDiagnosticsScope = it ?: DiagnosticsScope.OPEN_FILES })
            .comment(DotnetBundle.message("settings.diagnostics.analyzers.comment"))
        }
      }
    }
  }

  override fun apply() {
    val settings = service<DotnetSettings>()
    val before = settings.compilerDiagnosticsScope to settings.analyzerDiagnosticsScope
    super.apply()
    if (settings.compilerDiagnosticsScope to settings.analyzerDiagnosticsScope != before) RoslynLanguageClient.settingsChanged()
  }

  private companion object {
    fun serverName(server: CSharpServer): String = when (server) {
      CSharpServer.AUTO -> DotnetBundle.message("settings.server.auto")
      CSharpServer.ROSLYN -> DotnetBundle.message("settings.server.roslyn")
      CSharpServer.CSHARP_LS -> DotnetBundle.message("settings.server.csharp.ls")
    }

    fun scopeName(scope: DiagnosticsScope): String = when (scope) {
      DiagnosticsScope.OPEN_FILES -> DotnetBundle.message("settings.diagnostics.scope.open")
      DiagnosticsScope.FULL_SOLUTION -> DotnetBundle.message("settings.diagnostics.scope.solution")
      DiagnosticsScope.NONE -> DotnetBundle.message("settings.diagnostics.scope.none")
    }
  }
}
