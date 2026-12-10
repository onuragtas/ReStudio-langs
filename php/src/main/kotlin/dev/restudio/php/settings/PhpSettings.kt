package dev.restudio.php.settings

import com.intellij.openapi.components.BaseState
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.SimplePersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import dev.restudio.php.analysis.PhpStanCommand

/** The PHP language servers that the plugin can start. */
enum class PhpLanguageServer { PHPACTOR, INTELEPHENSE }

/** The application settings of the PHP plugin. */
@Service(Service.Level.APP)
@State(name = "RestudioPhpSettings", storages = [Storage("restudio-php.xml")])
class PhpSettings : SimplePersistentStateComponent<PhpSettings.Options>(Options()) {
  class Options : BaseState() {
    var languageServer: PhpLanguageServer by enum(PhpLanguageServer.PHPACTOR)
    var phpstanOnSave: Boolean by property(true)
    var phpstanLevel: Int by property(PhpStanCommand.DEFAULT_LEVEL)

    /** The Phpactor diagnostic codes that the server does not report, separated by commas or spaces. */
    var ignoredDiagnosticCodes: String? by string("")
  }

  /** The codes of [Options.ignoredDiagnosticCodes] as a list. */
  var ignoredDiagnosticCodes: List<String>
    get() = state.ignoredDiagnosticCodes.orEmpty().split(',', ' ', '\n').map(String::trim).filter(String::isNotEmpty).distinct()
    set(value) {
      state.ignoredDiagnosticCodes = value.joinToString(", ")
    }

  var languageServer: PhpLanguageServer
    get() = state.languageServer
    set(value) {
      state.languageServer = value
    }

  /** `true` when a save of a PHP file starts PHPStan. */
  var phpstanOnSave: Boolean
    get() = state.phpstanOnSave
    set(value) {
      state.phpstanOnSave = value
    }

  /** The PHPStan level for a project without `phpstan.neon`. */
  var phpstanLevel: Int
    get() = state.phpstanLevel.coerceIn(0, PhpStanCommand.MAX_LEVEL)
    set(value) {
      state.phpstanLevel = value.coerceIn(0, PhpStanCommand.MAX_LEVEL)
    }

  companion object {
    fun getInstance(): PhpSettings = service()
  }
}
