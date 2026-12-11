package dev.restudio.data.ssh

import com.intellij.openapi.application.PathManager
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.jcraft.jsch.UserInfo
import dev.restudio.data.api.DataSession
import dev.restudio.data.model.ConnectionConfig
import java.nio.file.Files
import java.nio.file.Path

/**
 * A local port forward through an SSH server: `127.0.0.1:<localPort>` → the database host and port, as the SSH server sees them.
 *
 * Host keys: the first connection to an SSH server stores its key; a later connection with another key fails. This is
 * the `accept-new` rule of OpenSSH. The keys are in the IDE config folder, not in `~/.ssh/known_hosts`.
 */
class SshTunnel private constructor(private val session: Session, val localPort: Int) : AutoCloseable {
  override fun close() {
    session.disconnect()
  }

  companion object {
    private const val TIMEOUT_MILLIS = 15_000

    /** The file of the stored host keys. */
    fun knownHostsFile(): Path = PathManager.getConfigDir().resolve("restudio-data").resolve("known_hosts")

    /** [secret] is the SSH password, or the passphrase of the key file. */
    fun open(config: ConnectionConfig, secret: String?, targetHost: String, targetPort: Int): SshTunnel {
      val jsch = JSch()
      val knownHosts = knownHostsFile()
      Files.createDirectories(knownHosts.parent)
      // JSch saves a new key only into a file that exists.
      if (!Files.exists(knownHosts)) Files.createFile(knownHosts)
      jsch.setKnownHosts(knownHosts.toString())
      jsch.hostKeyRepository = AcceptNewHostKeys(jsch.hostKeyRepository)
      if (config.sshKeyFile.isNotEmpty()) {
        jsch.addIdentity(expandHome(config.sshKeyFile), secret?.ifEmpty { null }?.toByteArray())
      }
      val session = jsch.getSession(config.sshUser.ifEmpty { System.getProperty("user.name") }, config.sshHost, config.sshPort)
      if (config.sshKeyFile.isEmpty() && secret != null) session.setPassword(secret.toByteArray())
      session.setConfig("StrictHostKeyChecking", "yes")
      session.setConfig("PreferredAuthentications", if (config.sshKeyFile.isEmpty()) "password,keyboard-interactive" else "publickey")
      session.userInfo = PasswordOnly(secret)
      session.setServerAliveInterval(30_000)
      session.connect(TIMEOUT_MILLIS)
      try {
        val port = session.setPortForwardingL("127.0.0.1", 0, targetHost, targetPort)
        return SshTunnel(session, port)
      }
      catch (e: Exception) {
        session.disconnect()
        throw e
      }
    }

    private fun expandHome(path: String) =
      if (path.startsWith("~/")) System.getProperty("user.home") + path.substring(1) else path
  }

  /** Stores the key of an unknown host. A changed key stays [HostKeyRepository.CHANGED], so the connection fails. */
  private class AcceptNewHostKeys(private val delegate: HostKeyRepository) : HostKeyRepository by delegate {
    override fun check(host: String, key: ByteArray): Int {
      val result = delegate.check(host, key)
      if (result != HostKeyRepository.NOT_INCLUDED) return result
      delegate.add(HostKey(host, key), null)
      return HostKeyRepository.OK
    }
  }

  /** Answers the keyboard-interactive password prompt with the stored password. It accepts no other question. */
  private class PasswordOnly(private val secret: String?) : UserInfo, com.jcraft.jsch.UIKeyboardInteractive {
    override fun getPassphrase(): String? = secret
    override fun getPassword(): String? = secret
    // Each prompt gets the secret once. A second prompt means the secret is wrong; a repeat gives only a less clear error.
    private var passwordAsked = false
    private var passphraseAsked = false
    private var keyboardAsked = false

    override fun promptPassword(message: String?): Boolean = secret != null && !passwordAsked.also { passwordAsked = true }
    override fun promptPassphrase(message: String?): Boolean = secret != null && !passphraseAsked.also { passphraseAsked = true }
    override fun promptYesNo(message: String?): Boolean = false
    override fun showMessage(message: String?) = Unit
    override fun promptKeyboardInteractive(
      destination: String?, name: String?, instruction: String?, prompt: Array<out String>?, echo: BooleanArray?,
    ): Array<String>? {
      if (secret == null || prompt?.size != 1 || keyboardAsked) return null
      keyboardAsked = true
      return arrayOf(secret)
    }
  }
}

/** A session through an SSH tunnel. Its close also closes the tunnel. */
class TunneledSession(private val delegate: DataSession, private val tunnel: SshTunnel) : DataSession by delegate {
  override fun close() {
    try {
      delegate.close()
    }
    finally {
      tunnel.close()
    }
  }
}
