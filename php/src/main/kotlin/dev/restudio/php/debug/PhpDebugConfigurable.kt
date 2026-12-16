package dev.restudio.php.debug

import com.intellij.ide.DataManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.options.ex.Settings
import com.intellij.openapi.project.DumbAwareToggleAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogPanel
import com.intellij.openapi.util.IconLoader
import com.intellij.ui.components.ActionLink
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.bindIntValue
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.columns
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.builder.rows
import dev.restudio.php.PhpBundle

/** Settings > ReStudio > PHP > Debug: how the IDE takes the connections of Xdebug. */
class PhpDebugConfigurable(private val project: Project) : BoundConfigurable(PhpBundle.message("debug.settings.display.name")) {
  private val settings = PhpDebugSettings.getInstance(project)

  override fun createPanel(): DialogPanel = panel {
    group(PhpBundle.message("debug.settings.steps")) {
      row { text(PhpBundle.message("debug.settings.step.install")) }
      row { text(PhpBundle.message("debug.settings.step.browser")) }
      row {
        text(PhpBundle.message("debug.settings.step.listen"))
        cell(ActionLink(listenText()) { event ->
          // The ports of this page must be in use, not the ones of the last time.
          apply()
          PhpDebugSessions.getInstance(project).listen(!XdebugListener.getInstance().isListening(project))
          (event.source as ActionLink).text = listenText()
        })
      }.visible(!project.isDefault)
      row {
        text(PhpBundle.message("debug.settings.step.servers"))
        link(PhpBundle.message("servers.settings.display.name")) { event ->
          val all = Settings.KEY.getData(DataManager.getInstance().getDataContext(event.source as java.awt.Component))
          all?.find(PhpServersConfigurable.ID)?.let(all::select)
        }
      }
    }
    group(PhpBundle.message("debug.settings.external")) {
      row { checkBox(PhpBundle.message("debug.settings.ignore.unregistered")).bindSelected(settings::ignoreUnregistered) }
      row { checkBox(PhpBundle.message("debug.settings.first.line")).bindSelected(settings::breakAtFirstLine) }
      row(PhpBundle.message("debug.settings.max.connections")) { spinner(1..100).bindIntValue(settings::maxConnections) }
    }
    group("Xdebug") {
      row(PhpBundle.message("debug.settings.port")) {
        textField().columns(12).bindText(settings::portText)
          .validationOnInput { if (PhpDebugSettings.parsePorts(it.text) == null) error(PhpBundle.message("debug.settings.bad.port")) else null }
          .validationOnApply { if (PhpDebugSettings.parsePorts(it.text) == null) error(PhpBundle.message("debug.settings.bad.port")) else null }
          .comment(PhpBundle.message("debug.settings.port.comment"))
        checkBox(PhpBundle.message("debug.settings.accept.external")).bindSelected(settings::acceptExternal)
      }
    }
    group(PhpBundle.message("debug.settings.skipped")) {
      row {
        textArea().rows(4).align(AlignX.FILL).bindText(settings::skippedPathText)
          .comment(PhpBundle.message("debug.settings.skipped.comment"))
      }
    }
  }

  override fun apply() {
    val before = settings.ports to settings.acceptExternal
    super.apply()
    if (before != settings.ports to settings.acceptExternal && XdebugListener.getInstance().isListening(project)) PhpDebugSessions.getInstance(project).listen(true)
  }

  private fun listenText() = PhpBundle.message(if (XdebugListener.getInstance().isListening(project)) "debug.listen.stop" else "debug.listen.start")
}

/** The telephone button of PhpStorm. It starts and stops to listen for Xdebug. */
class ListenForXdebugAction : DumbAwareToggleAction() {
  override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

  override fun isSelected(e: AnActionEvent): Boolean = e.project?.let { XdebugListener.getInstance().isListening(it) } == true

  override fun setSelected(e: AnActionEvent, state: Boolean) {
    e.project?.let { PhpDebugSessions.getInstance(it).listen(state) }
  }

  override fun update(e: AnActionEvent) {
    super.update(e)
    val project = e.project
    e.presentation.isEnabledAndVisible = project != null && (isSelected(e) || PhpDebugSessions.getInstance(project).isPhpProject)
    e.presentation.text = PhpBundle.message(if (isSelected(e)) "debug.listen.stop.action" else "debug.listen.start.action")
    e.presentation.icon = if (isSelected(e)) LISTENING else LISTEN
  }

  private companion object {
    val LISTEN = IconLoader.getIcon("/icons/listen.svg", ListenForXdebugAction::class.java.classLoader)
    val LISTENING = IconLoader.getIcon("/icons/listening.svg", ListenForXdebugAction::class.java.classLoader)
  }
}
