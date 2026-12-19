package dev.restudio.data.ai.agent

import java.awt.Image
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import javax.imageio.ImageIO

/** Saves the pasted images of the agent input as files, so they become attachments like other files. */
object AgentImages {
  /** The saved images older than this count of days go at the next save. */
  const val KEEP_DAYS = 14L

  /** Writes [image] as a PNG file into [folder] and gives the file. */
  fun save(image: Image, folder: Path): Path {
    Files.createDirectories(folder)
    clean(folder)
    val buffered = image as? BufferedImage ?: BufferedImage(image.getWidth(null), image.getHeight(null), BufferedImage.TYPE_INT_ARGB).also {
      val graphics = it.createGraphics()
      graphics.drawImage(image, 0, 0, null)
      graphics.dispose()
    }
    val name = "pasted-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS")) + ".png"
    val file = folder.resolve(name)
    ImageIO.write(buffered, "png", file.toFile())
    return file
  }

  private fun clean(folder: Path) {
    val limit = System.currentTimeMillis() - KEEP_DAYS * 24 * 60 * 60 * 1000
    runCatching {
      Files.list(folder).use { files ->
        files.filter { it.fileName.toString().startsWith("pasted-") && Files.getLastModifiedTime(it).toMillis() < limit }.forEach { Files.deleteIfExists(it) }
      }
    }
  }
}
