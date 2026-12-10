package dev.restudio.go.settings

import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.panel
import dev.restudio.go.GoBundle
import dev.restudio.go.lint.GolangciLint
import dev.restudio.go.lsp.GoplsLanguageClient

/** Settings > Languages & Frameworks > Go. */
class GoSettingsConfigurable(private val project: Project) : BoundConfigurable(GoBundle.message("settings.name")) {
  private val settings = GoSettings.getInstance(project)

  override fun createPanel(): DialogPanel = panel {
    row {
      checkBox(GoBundle.message("settings.organize.imports.on.save"))
        .bindSelected(settings::organizeImportsOnSave)
        .comment(GoBundle.message("settings.organize.imports.comment"))
    }
    group(GoBundle.message("settings.analyses.group")) {
      row {
        checkBox(GoBundle.message("settings.staticcheck"))
          .bindSelected(settings::staticcheck)
          .comment(GoBundle.message("settings.staticcheck.comment"))
      }
      for (analysis in GoplsAnalysis.entries) {
        row {
          checkBox(analysis.id)
            .bindSelected({ settings.isEnabled(analysis) }, { settings.setEnabled(analysis, it) })
            .comment(GoBundle.message("settings.analysis.${analysis.id}"))
        }
      }
    }
    group(GoBundle.message("settings.golangci.group")) {
      row {
        checkBox(GoBundle.message("settings.golangci.on.save"))
          .bindSelected(settings::golangciLintOnSave)
          .comment(GoBundle.message("settings.golangci.comment", GolangciLint.CONFIG_FILES.joinToString(", ")))
      }
    }
  }

  override fun apply() {
    val before = settings.goplsSettings()
    super.apply()
    if (settings.goplsSettings() != before) GoplsLanguageClient.settingsChanged(project)
    if (!settings.golangciLintOnSave) GolangciLint.getInstance(project).clear()
  }
}
