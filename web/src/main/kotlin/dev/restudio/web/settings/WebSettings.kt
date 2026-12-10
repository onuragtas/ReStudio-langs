package dev.restudio.web.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.BaseState
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.SimplePersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.panel
import dev.restudio.web.WebBundle
import dev.restudio.web.lsp.VtslsLanguageClient

/** The application settings of the web plugin. */
@Service(Service.Level.APP)
@State(name = "ReStudioWebSettings", storages = [Storage("restudio-web.xml")])
class WebSettings : SimplePersistentStateComponent<WebSettings.Options>(Options()) {
  class Options : BaseState() {
    /**
     * Sends `typescript.tsserver.experimental.enableProjectDiagnostics` to vtsls. vtsls then reports the errors of all
     * the files of the TypeScript project, also of the files that are not open (LSP probe, cases vtsls-closed and
     * vtsls-closed-project). The check of all the files needs time and memory in a large project, so it is off by default.
     */
    var projectDiagnostics by property(false)
  }

  var projectDiagnostics: Boolean
    get() = state.projectDiagnostics
    set(value) {
      state.projectDiagnostics = value
    }

  companion object {
    /** Returns `null` when no application runs, for example in a plain unit test. */
    fun getInstanceOrNull(): WebSettings? = ApplicationManager.getApplication()?.service()
  }
}

/** Settings > Languages & Frameworks > ReStudio Web. */
class WebSettingsConfigurable : BoundConfigurable(WebBundle.message("settings.display.name")) {
  private val settings = service<WebSettings>()

  override fun createPanel(): DialogPanel = panel {
    group(WebBundle.message("settings.diagnostics.group")) {
      row {
        checkBox(WebBundle.message("settings.diagnostics.project"))
          .bindSelected(settings::projectDiagnostics)
          .comment(WebBundle.message("settings.diagnostics.project.comment"))
      }
    }
  }

  override fun apply() {
    val before = settings.projectDiagnostics
    super.apply()
    if (settings.projectDiagnostics != before) VtslsLanguageClient.settingsChanged()
  }
}
