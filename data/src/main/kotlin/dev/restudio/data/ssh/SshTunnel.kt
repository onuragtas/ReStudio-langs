package dev.restudio.data.ssh

import com.intellij.openapi.application.PathManager
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Proxy
import com.jcraft.jsch.ProxyHTTP
import com.jcraft.jsch.ProxySOCKS5
import com.jcraft.jsch.Session
import com.jcraft.jsch.UserInfo
import dev.restudio.data.api.DataSession
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.net.NetworkRoute
import dev.restudio.data.net.ProxyAddress
import dev.restudio.data.net.Tunnel
import java.nio.file.Files
import java.nio.file.Path

/**
 * A local port forward through an SSH server: `127.0.0.1:<localPort>` → the database host and port, as the SSH server sees them.
 *
 * Host keys: the first connection to an SSH server stores its key; a later connection with another key fails. This is
 * the `accept-new` rule of OpenSSH. The keys are in the IDE config folder, not in `~/.ssh/known_hosts`.
 */
class SshTunnel private constructor(private val sessions: List<Session>, override val localPort: Int) : Tunnel {
  override fun close() {
    sessions.asReversed().forEach { it.disconnect() }
  }

  companion object {
    private const val TIMEOUT_MILLIS = 15_000

    /** The file of the stored host keys. */
    fun knownHostsFile(): Path = PathManager.getConfigDir().resolve("restudio-data").resolve("known_hosts")

    /**
     * [secret] is the SSH password, or the passphrase of the key file. With a jump host, the tunnel first connects to the
     * jump host, forwards a local port to the SSH server, and connects to the SSH server through it. Both use the same
     * authentication. With a [proxy], the first SSH server is behind it.
     */
    fun open(config: ConnectionConfig, secret: String?, targetHost: String, targetPort: Int, proxy: ProxyAddress? = null): SshTunnel {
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
      val user = config.sshUser.ifEmpty { System.getProperty("user.name") }
      val sessions = mutableListOf<Session>()
      try {
        val server = if (config.sshJump.isBlank()) connect(jsch, config, secret, user, config.sshHost, config.sshPort, null, proxy).also { sessions += it }
        else {
          val jump = JumpHost.parse(config.sshJump, user)
          val first = connect(jsch, config, secret, jump.user, jump.host, jump.port, null, proxy).also { sessions += it }
          val forwarded = first.setPortForwardingL("127.0.0.1", 0, config.sshHost, config.sshPort)
          // The alias stores the key of the SSH server under its own name, not under the local forward.
          val alias = if (config.sshPort == 22) config.sshHost else "[${config.sshHost}]:${config.sshPort}"
          connect(jsch, config, secret, user, "127.0.0.1", forwarded, alias, null).also { sessions += it }
        }
        val port = server.setPortForwardingL("127.0.0.1", 0, targetHost, targetPort)
        return SshTunnel(sessions, port)
      }
      catch (e: Exception) {
        sessions.asReversed().forEach { it.disconnect() }
        throw e
      }
    }

    private fun connect(jsch: JSch, config: ConnectionConfig, secret: String?, user: String, host: String, port: Int, alias: String?, proxy: ProxyAddress?): Session {
      val session = jsch.getSession(user, host, port)
      proxy?.let { session.setProxy(proxy(it)) }
      if (config.sshKeyFile.isEmpty() && secret != null) session.setPassword(secret.toByteArray())
      alias?.let { session.hostKeyAlias = it }
      session.setConfig("StrictHostKeyChecking", "yes")
      session.setConfig("PreferredAuthentications", if (config.sshKeyFile.isEmpty()) "password,keyboard-interactive" else "publickey")
      session.userInfo = PasswordOnly(secret)
      session.setServerAliveInterval(30_000)
      session.connect(TIMEOUT_MILLIS)
      return session
    }

    private fun proxy(address: ProxyAddress): Proxy =
      if (address.route == NetworkRoute.SOCKS) ProxySOCKS5(address.host, address.port).apply { if (address.user.isNotEmpty()) setUserPasswd(address.user, address.password) }
      else ProxyHTTP(address.host, address.port).apply { if (address.user.isNotEmpty()) setUserPasswd(address.user, address.password) }

    private fun expandHome(path: String) =
      if (path.startsWith("~/")) System.getProperty("user.home") + path.substring(1) else path
  }

  /** A jump host in the `[user@]host[:port]` form. The user defaults to the SSH user, the port to 22. */
  data class JumpHost(val user: String, val host: String, val port: Int) {
    companion object {
      fun parse(text: String, defaultUser: String): JumpHost {
        val trimmed = text.trim()
        val user = trimmed.substringBefore('@', "").ifEmpty { defaultUser }
        val address = trimmed.substringAfter('@')
        val port = address.substringAfterLast(':', "").toIntOrNull()
        val host = if (port != null) address.substringBeforeLast(':') else address
        return JumpHost(user, host, port ?: 22)
      }
    }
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

/** A session through a tunnel. Its close also closes the tunnel. */
class TunneledSession(val delegate: DataSession, internal val tunnel: Tunnel) : DataSession by delegate {
  override fun close() {
    try {
      delegate.close()
    }
    finally {
      tunnel.close()
    }
  }
}
