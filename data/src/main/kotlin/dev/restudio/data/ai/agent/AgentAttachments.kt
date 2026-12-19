package dev.restudio.data.ai.agent

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile

/**
 * Puts the files that the user attached into the task. A small text file goes into the message. For a large or
 * binary file, such as a packet capture, the message gives only the path and the size, and the agent works with the
 * file through the tools: read_file, search or a command such as scp.
 */
object AgentAttachments {
  /** A text file up to this size goes into the message. */
  const val MAX_INLINE_BYTES = 64_000L

  /**
   * The task with the attached [files]. [inlineChars] is the most characters of all inline files together. Keep it at
   * a part of the context, so the conversation still fits.
   */
  fun message(task: String, files: List<Path>, inlineChars: Int = 120_000): String {
    if (files.isEmpty()) return task
    var room = inlineChars.toLong()
    val parts = files.map { file ->
      val path = file.toAbsolutePath().normalize()
      when {
        path.isDirectory() -> "Attached folder $path. Use list_files, read_file or search with the full path."
        !path.isRegularFile() -> "Attached file $path does not exist."
        imageType(path) != null && Files.size(path) <= MAX_IMAGE_BYTES -> "Attached image $path. The image is in this message."
        else -> {
          val size = Files.size(path)
          val text = if (size <= MAX_INLINE_BYTES && size <= room) textOf(path) else null
          if (text != null) {
            room -= text.length
            "Attached file $path (${text.lines().size} lines):\n```\n$text\n```"
          }
          else {
            val kind = if (size > MAX_INLINE_BYTES || size > room) "large" else "binary"
            "Attached file $path ($kind, ${readableSize(size)}). It is not in this message. " +
            "Use read_file or search with the full path for a text file, or run_command with a tool for the file, for example scp to copy it to the server."
          }
        }
      }
    }
    return task.trim() + "\n\n" + parts.joinToString("\n\n")
  }

  /** An image up to this size goes into the message. */
  const val MAX_IMAGE_BYTES = 5L * 1024 * 1024

  /** The media type of an image file that the models read, from its name. Null for another file. */
  fun imageType(path: Path): String? = when (path.fileName?.toString()?.substringAfterLast('.', "")?.lowercase()) {
    "png" -> "image/png"
    "jpg", "jpeg" -> "image/jpeg"
    "gif" -> "image/gif"
    "webp" -> "image/webp"
    else -> null
  }

  /** The images among the attached [files], for a model that reads images. */
  fun images(files: List<Path>): List<AgentImage> = files.mapNotNull { file ->
    val type = imageType(file) ?: return@mapNotNull null
    if (!file.isRegularFile() || Files.size(file) > MAX_IMAGE_BYTES) return@mapNotNull null
    AgentImage(type, java.util.Base64.getEncoder().encodeToString(Files.readAllBytes(file)))
  }

  /** The text of a UTF-8 file, or null for a binary file. */
  fun textOf(path: Path): String? {
    val bytes = Files.readAllBytes(path)
    if (bytes.any { it == 0.toByte() }) return null
    return try {
      Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes)).toString()
    }
    catch (_: CharacterCodingException) {
      null
    }
  }

  fun readableSize(bytes: Long): String = when {
    bytes >= 1L shl 30 -> "%.1f GB".format(bytes / (1L shl 30).toDouble())
    bytes >= 1L shl 20 -> "%.1f MB".format(bytes / (1L shl 20).toDouble())
    bytes >= 1L shl 10 -> "%.1f KB".format(bytes / (1L shl 10).toDouble())
    else -> "$bytes bytes"
  }
}
