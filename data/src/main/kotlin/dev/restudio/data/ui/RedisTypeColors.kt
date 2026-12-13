package dev.restudio.data.ui

import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import java.awt.Color
import java.awt.Component
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import javax.swing.Icon

/** One color for each Redis type, for the type badge of the key editor and the key icon of the tree. */
object RedisTypeColors {
  fun of(type: String): Color = when (type) {
    "string" -> JBColor(Color(0x3574F0), Color(0x3D7BEB))
    "hash" -> JBColor(Color(0x9254D6), Color(0x9E6BD9))
    "list" -> JBColor(Color(0x2B9A4B), Color(0x3E9E55))
    "set" -> JBColor(Color(0xC9781E), Color(0xC08036))
    "zset" -> JBColor(Color(0xD14A6E), Color(0xC9587A))
    "stream" -> JBColor(Color(0x188A8D), Color(0x2D9599))
    "ReJSON-RL" -> JBColor(Color(0x6B7280), Color(0x7C8492))
    else -> JBColor.GRAY
  }

  /** The letter of a type in the tree: S, H, L, E (set), Z, X (stream), J (JSON). */
  fun letter(type: String): String = when (type) {
    "string" -> "S"
    "hash" -> "H"
    "list" -> "L"
    "set" -> "E"
    "zset" -> "Z"
    "stream" -> "X"
    "ReJSON-RL" -> "J"
    else -> "?"
  }

  /** A small rounded square in the color of [type], with its letter. */
  fun icon(type: String): Icon = TypeIcon(letter(type), of(type))

  private class TypeIcon(private val letter: String, private val color: Color) : Icon {
    override fun getIconWidth() = JBUI.scale(16)
    override fun getIconHeight() = JBUI.scale(16)

    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
      val g2 = g.create() as Graphics2D
      try {
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        val inset = JBUI.scale(1)
        val size = iconWidth - 2 * inset
        g2.color = color
        g2.fillRoundRect(x + inset, y + inset, size, size, JBUI.scale(4), JBUI.scale(4))
        g2.color = Color.WHITE
        g2.font = JBUI.Fonts.miniFont().asBold()
        val metrics = g2.fontMetrics
        val tx = x + (iconWidth - metrics.stringWidth(letter)) / 2
        val ty = y + (iconHeight - metrics.height) / 2 + metrics.ascent
        g2.drawString(letter, tx, ty)
      }
      finally {
        g2.dispose()
      }
    }
  }
}
