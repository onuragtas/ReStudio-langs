package dev.restudio.data.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.ui.ColorUtil
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import dev.restudio.data.DataBundle
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.ConnectionType
import dev.restudio.data.model.DangerousStatements
import dev.restudio.data.model.DataConnections
import dev.restudio.data.model.WriteDecision
import dev.restudio.data.model.WriteGuard
import dev.restudio.data.model.effectiveColor
import java.awt.BorderLayout
import java.awt.Color
import javax.swing.JComponent
import javax.swing.JPanel

/** The colors and the write checks of a connection in the UI. */
object ConnectionDecor {
  /** The color of [config], or null when the connection has no color. */
  fun color(config: ConnectionConfig?): Color? =
    config?.effectiveColor?.takeIf { it.isNotEmpty() }?.let { runCatching { ColorUtil.fromHex(it) }.getOrNull() }

  /** The short name of [type] for the tree and the banner, for example `PROD`. */
  fun typeName(type: ConnectionType): String = DataBundle.message("connection.type." + type.name.lowercase())

  /**
   * Wraps [content] in a frame with the color of the connection [connectionId]. A connection with a color gets a colored
   * border and a banner with its name and type. The frame follows the changes of the connection.
   */
  fun frame(content: JComponent, connectionId: String, parent: Disposable): JComponent {
    val frame = JPanel(BorderLayout())
    val banner = JBLabel().apply {
      isOpaque = true
      foreground = Color.WHITE
      border = JBUI.Borders.empty(2, 8)
      font = JBUI.Fonts.smallFont().asBold()
    }
    frame.add(banner, BorderLayout.NORTH)
    frame.add(content, BorderLayout.CENTER)
    fun update() {
      val config = DataConnections.getInstance().find(connectionId)
      val color = color(config)
      banner.isVisible = color != null
      frame.border = if (color == null) null else JBUI.Borders.customLine(color, 2)
      if (config != null && color != null) {
        banner.background = color
        banner.text = if (config.connectionType == ConnectionType.NONE) config.name
                      else DataBundle.message("connection.banner", typeName(config.connectionType), config.name)
        banner.toolTipText = when {
          config.readOnly -> DataBundle.message("connection.banner.readonly")
          config.confirmWrites -> DataBundle.message("connection.banner.confirm")
          else -> null
        }
      }
      frame.revalidate()
      frame.repaint()
    }
    update()
    DataConnections.getInstance().addListener({ update() }, parent)
    return frame
  }

  /**
   * Checks a change on the connection [connectionId] and asks the user when the connection wants it. Gives true when
   * the change can run. With [confirmed], the caller already asked the user, so only a read-only connection stops the
   * change. Call it on the EDT.
   */
  fun allowWrite(project: Project, connectionId: String, confirmed: Boolean = false): Boolean {
    val config = DataConnections.getInstance().find(connectionId)
    return allow(project, config, WriteGuard.decide(config, write = true), confirmed)
  }

  /**
   * Like [allowWrite], for the console [text] of a console with the file [extension]. A dangerous statement, such as a
   * `DELETE` without `WHERE`, asks on each connection that is not read-only. One question covers both checks.
   */
  fun allowStatement(project: Project, connectionId: String, extension: String, text: String): Boolean {
    val config = DataConnections.getInstance().find(connectionId)
    val decision = WriteGuard.decide(config, extension, text)
    val dangers = if (decision == WriteDecision.DENY) emptyList() else DangerousStatements.find(extension, text)
    if (dangers.isEmpty()) return allow(project, config, decision, confirmed = false)
    val shown = dangers.take(MAX_DANGERS) + listOfNotNull(DataBundle.message("danger.more", dangers.size - MAX_DANGERS).takeIf { dangers.size > MAX_DANGERS })
    val environment = config?.takeIf { decision == WriteDecision.CONFIRM }
      ?.let { "\n\n" + DataBundle.message("connection.write.confirm", it.name, typeName(it.connectionType)) }.orEmpty()
    return Messages.showYesNoDialog(
      project,
      DataBundle.message("danger.confirm", shown.joinToString("\n")) + environment,
      DataBundle.message("danger.title"),
      Messages.getWarningIcon(),
    ) == Messages.YES
  }

  private const val MAX_DANGERS = 5

  private fun allow(project: Project, config: ConnectionConfig?, decision: WriteDecision, confirmed: Boolean): Boolean = when (decision) {
    WriteDecision.ALLOW -> true
    WriteDecision.DENY -> {
      Messages.showErrorDialog(project, DataBundle.message("connection.write.denied", config?.name.orEmpty()), DataBundle.message("connection.write.title"))
      false
    }
    WriteDecision.CONFIRM -> confirmed || Messages.showYesNoDialog(
      project,
      DataBundle.message("connection.write.confirm", config?.name.orEmpty(), config?.let { typeName(it.connectionType) }.orEmpty()),
      DataBundle.message("connection.write.title"),
      Messages.getWarningIcon(),
    ) == Messages.YES
  }

  /** The text color for the type tag in the tree. A light theme gets the color itself; a dark theme gets a lighter one. */
  fun tagColor(color: Color): Color = JBColor(color, ColorUtil.brighter(color, 2))
}
