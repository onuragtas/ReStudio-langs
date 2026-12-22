package dev.restudio.data.k8s

import com.intellij.openapi.application.PathManager
import dev.restudio.data.DataBundle
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest

/**
 * The kubeconfig of a connection whose user pasted the content. The password safe keeps the content; `kubectl` needs a
 * file, so this object writes it into a file that only the user can read. A session deletes its file when it closes,
 * and the files go away when the IDE exits.
 */
object KubeconfigFiles {
  /** True when [text] looks like a kubeconfig. */
  fun looksLikeKubeconfig(text: String): Boolean = Regex("""(?m)^\s*clusters\s*:""").containsMatchIn(text) &&
                                                   Regex("""(?m)^\s*(contexts|users)\s*:""").containsMatchIn(text)

  /** A new private file with [content]. It throws a clear error when the content is no kubeconfig. */
  fun write(content: String): File {
    require(looksLikeKubeconfig(content)) { DataBundle.message("k8s.error.kubeconfig.content") }
    val dir = PathManager.getSystemDir().resolve("restudio-kubeconfig").also { Files.createDirectories(it) }
    val file = runCatching {
      Files.createTempFile(dir, "kubeconfig-", ".yaml", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
    }.getOrElse { Files.createTempFile(dir, "kubeconfig-", ".yaml") }.toFile()
    file.writeText(content)
    file.setReadable(false, false)
    file.setReadable(true, true)
    file.deleteOnExit()
    return file
  }

  private val shared = HashMap<String, Pair<String, File>>()

  /** One file for each connection and content, for the tools that run without a session. */
  @Synchronized
  fun forConnection(id: String, content: String): File {
    val hash = MessageDigest.getInstance("SHA-256").digest(content.toByteArray()).joinToString("") { "%02x".format(it) }
    shared[id]?.let { (known, file) -> if (known == hash && file.exists()) return file else file.delete() }
    return write(content).also { shared[id] = hash to it }
  }
}
