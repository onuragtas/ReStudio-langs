package dev.restudio.data.grid

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import dev.restudio.data.DataBundle
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.util.Base64
import javax.imageio.ImageIO
import javax.swing.ImageIcon
import javax.swing.JComponent

/**
 * Reads an image from the text of a binary cell. PostgreSQL gives `bytea` as `\x` and hex digits. A text with `0x`
 * and hex digits, or Base64, also works. The other drivers give a binary value as a text that lost its bytes, so
 * their images do not show.
 */
object ImageValues {
  private val HEX = Regex("""(?i)(?:\\x|0x)?([0-9a-f]{2})+""")

  /** The bytes of the cell text, or null when the text is not hex or Base64. */
  fun bytes(text: String): ByteArray? {
    val trimmed = text.trim()
    if (trimmed.length >= 8 && HEX.matches(trimmed)) {
      val digits = trimmed.removePrefix("\\x").removePrefix("0x").removePrefix("0X")
      return ByteArray(digits.length / 2) { digits.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
    return runCatching { Base64.getMimeDecoder().decode(trimmed) }.getOrNull()?.takeIf { it.isNotEmpty() }
  }

  /** The image of the cell text, or null. */
  fun image(text: String): BufferedImage? = bytes(text)?.let { runCatching { ImageIO.read(ByteArrayInputStream(it)) }.getOrNull() }
}

/** Shows the image of a cell. */
class ImageDialog(project: Project, private val image: BufferedImage) : DialogWrapper(project) {
  init {
    title = DataBundle.message("grid.image.title", image.width, image.height)
    isModal = false
    init()
  }

  override fun createCenterPanel(): JComponent = JBScrollPane(JBLabel(ImageIcon(image))).apply {
    preferredSize = JBUI.size(minOf(image.width + 20, 900), minOf(image.height + 20, 700))
  }

  override fun createActions() = arrayOf(okAction)
}
