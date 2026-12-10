package dev.restudio.go.settings

import com.intellij.openapi.components.BaseState
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.SimplePersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project

/** The Go settings of a project. */
@Service(Service.Level.PROJECT)
@State(name = "RestudioGoSettings", storages = [Storage("restudio-go.xml")])
class GoSettings : SimplePersistentStateComponent<GoSettings.Options>(Options()) {
  class Options : BaseState() {
    /** When `true`, a save organizes the imports with gopls, as `goimports` does. */
    var organizeImportsOnSave by property(true)

    /** When `true`, gopls runs all the staticcheck analyzers. When `false`, gopls runs none of them. */
    var staticcheck by property(true)

    /** The gopls analyzers that the settings page shows, with the value for each one. See [GoplsAnalysis]. */
    var unusedparams by property(true)
    var shadow by property(false)
    var nilness by property(true)
    var unusedwrite by property(true)

    /**
     * When `true`, a save runs golangci-lint in the background for a project with a golangci-lint configuration file.
     * It is off by default. On a large package (hugolib in Hugo) a run after an edit takes 4 to 7 s, also with a warm
     * cache. On a small package it takes approximately 1 s.
     */
    var golangciLintOnSave by property(false)
  }

  var organizeImportsOnSave: Boolean
    get() = state.organizeImportsOnSave
    set(value) {
      state.organizeImportsOnSave = value
    }

  var staticcheck: Boolean
    get() = state.staticcheck
    set(value) {
      state.staticcheck = value
    }

  var golangciLintOnSave: Boolean
    get() = state.golangciLintOnSave
    set(value) {
      state.golangciLintOnSave = value
    }

  fun isEnabled(analysis: GoplsAnalysis): Boolean = when (analysis) {
    GoplsAnalysis.UNUSEDPARAMS -> state.unusedparams
    GoplsAnalysis.SHADOW -> state.shadow
    GoplsAnalysis.NILNESS -> state.nilness
    GoplsAnalysis.UNUSEDWRITE -> state.unusedwrite
  }

  fun setEnabled(analysis: GoplsAnalysis, value: Boolean) {
    when (analysis) {
      GoplsAnalysis.UNUSEDPARAMS -> state.unusedparams = value
      GoplsAnalysis.SHADOW -> state.shadow = value
      GoplsAnalysis.NILNESS -> state.nilness = value
      GoplsAnalysis.UNUSEDWRITE -> state.unusedwrite = value
    }
  }

  /**
   * Returns the `gopls` section of the settings that the client sends in the answer to `workspace/configuration`.
   *
   * gopls v0.24.0 enables `unusedparams`, `nilness` and `unusedwrite` by default and disables `shadow`. The client
   * sends each value, so that the user can also disable a default analyzer.
   */
  fun goplsSettings(): Map<String, Any> = mapOf(
    "staticcheck" to staticcheck,
    "analyses" to GoplsAnalysis.entries.associate { it.id to isEnabled(it) },
  )

  companion object {
    fun getInstance(project: Project): GoSettings = project.service()
  }
}

/** A gopls analyzer that the Go settings page shows. [id] is the key in the `analyses` setting of gopls. */
enum class GoplsAnalysis(val id: String) {
  UNUSEDPARAMS("unusedparams"),
  SHADOW("shadow"),
  NILNESS("nilness"),
  UNUSEDWRITE("unusedwrite"),
}
