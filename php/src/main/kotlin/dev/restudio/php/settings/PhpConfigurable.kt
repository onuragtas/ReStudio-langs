package dev.restudio.php.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.components.JBPasswordField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.bind
import com.intellij.ui.dsl.builder.bindIntValue
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel
import com.redhat.devtools.lsp4ij.LanguageServerManager
import dev.restudio.php.PhpBundle
import dev.restudio.php.analysis.PhpStan
import dev.restudio.php.analysis.PhpStanCommand
import dev.restudio.php.lsp.PhpServerFactory

/** Settings > Languages & Frameworks > PHP: the language server, the Intelephense licence, PHPStan and the ignored diagnostics. */
class PhpConfigurable : BoundConfigurable(PhpBundle.message("settings.display.name")) {
  private val settings = PhpSettings.getInstance()
  private val licenceField = JBPasswordField()

  /** The stored licence key. It is `null` until the background read of the password store ends. */
  @Volatile
  private var storedLicence: String? = null

  @Volatile
  private var licenceLoaded = false

  override fun createPanel(): DialogPanel = panel {
    buttonsGroup(PhpBundle.message("settings.server")) {
      row {
        radioButton(PhpBundle.message("settings.server.phpactor"), PhpLanguageServer.PHPACTOR)
          .comment(PhpBundle.message("settings.server.phpactor.comment"))
      }
      row {
        radioButton(PhpBundle.message("settings.server.intelephense"), PhpLanguageServer.INTELEPHENSE)
          .comment(PhpBundle.message("settings.server.intelephense.comment"))
      }
      indent {
        row(PhpBundle.message("settings.intelephense.licence")) {
          cell(licenceField).align(AlignX.FILL)
            .comment(PhpBundle.message("settings.intelephense.licence.comment"))
        }
      }
    }.bind(settings::languageServer)
    group(PhpBundle.message("settings.phpstan")) {
      row {
        checkBox(PhpBundle.message("settings.phpstan.on.save")).bindSelected(settings::phpstanOnSave)
          .comment(PhpBundle.message("settings.phpstan.on.save.comment"))
      }
      row(PhpBundle.message("settings.phpstan.level")) {
        spinner(0..PhpStanCommand.MAX_LEVEL).bindIntValue(settings::phpstanLevel)
          .comment(PhpBundle.message("settings.phpstan.level.comment"))
      }
    }
    group(PhpBundle.message("settings.diagnostics.group")) {
      row(PhpBundle.message("settings.diagnostics.ignored")) {
        textField()
          .align(AlignX.FILL)
          .bindText({ settings.ignoredDiagnosticCodes.joinToString(", ") }, { text -> settings.ignoredDiagnosticCodes = text.split(',', ' ').filter(String::isNotBlank) })
          .comment(PhpBundle.message("settings.diagnostics.ignored.comment"))
      }
      row {
        checkBox(PhpBundle.message("settings.diagnostics.laravel.missing.member")).bindSelected(settings::laravelIgnoreMissingMember)
          .comment(PhpBundle.message("settings.diagnostics.laravel.missing.member.comment"))
      }
    }
  }

  override fun reset() {
    super.reset()
    licenceLoaded = false
    licenceField.text = ""
    licenceField.isEnabled = false
    // The password store can be slow, so the read occurs in a background thread.
    ApplicationManager.getApplication().executeOnPooledThread {
      val key = IntelephenseLicence.get()
      ApplicationManager.getApplication().invokeLater({
        storedLicence = key
        licenceLoaded = true
        licenceField.text = key.orEmpty()
        licenceField.isEnabled = true
      }, ModalityState.any())
    }
  }

  override fun isModified(): Boolean = super.isModified() || licenceChanged()

  override fun apply() {
    val server = settings.languageServer
    val ignored = settings.ignoredDiagnosticCodes
    val laravelMissingMember = settings.laravelIgnoreMissingMember
    val onSave = settings.phpstanOnSave
    val level = settings.phpstanLevel
    super.apply()
    val licenceChanged = licenceChanged()
    if (licenceChanged) {
      val key = String(licenceField.password).trim().ifEmpty { null }
      storedLicence = key
      ApplicationManager.getApplication().executeOnPooledThread {
        IntelephenseLicence.set(key)
        if (settings.languageServer == PhpLanguageServer.INTELEPHENSE) ApplicationManager.getApplication().invokeLater { restartServers() }
      }
    }
    // The factory reads the setting when the server starts. Thus a restart applies the new choice.
    // Phpactor reads the ignored codes only from the initialization options, so a change also needs a restart.
    if (
      settings.languageServer != server || settings.ignoredDiagnosticCodes != ignored ||
      settings.laravelIgnoreMissingMember != laravelMissingMember
    ) restartServers()
    if (onSave != settings.phpstanOnSave || level != settings.phpstanLevel) {
      for (project in ProjectManager.getInstance().openProjects) PhpStan.getInstance(project).clear()
    }
  }

  private fun licenceChanged(): Boolean = licenceLoaded && String(licenceField.password).trim().ifEmpty { null } != storedLicence

  private fun restartServers() {
    for (project in ProjectManager.getInstance().openProjects) {
      val manager = LanguageServerManager.getInstance(project)
      manager.stop(PhpServerFactory.SERVER_ID)
      manager.start(PhpServerFactory.SERVER_ID)
    }
  }
}
