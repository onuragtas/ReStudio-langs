package dev.restudio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.xmlb.XmlSerializer
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataConnections
import dev.restudio.data.model.DataConnector
import dev.restudio.data.model.DataKind
import dev.restudio.data.net.CommandTool
import dev.restudio.data.net.Credentials
import dev.restudio.data.net.Login
import dev.restudio.data.net.LoginSource
import dev.restudio.data.net.NetworkRoute
import dev.restudio.data.net.ProcessTunnel
import dev.restudio.data.net.ProxyAddress
import dev.restudio.data.net.ProxyForward
import java.net.ServerSocket
import kotlin.concurrent.thread

/** The proxy, the tunnels and the login sources, without a server. DockerNetworkTest uses real ones. */
class NetworkTest : BasePlatformTestCase() {
  private fun config(change: ConnectionConfig.() -> Unit) = ConnectionConfig().apply { host = "db.example.com"; user = "ada" }.apply(change)

  fun `test the tools get their arguments`() {
    val kube = config { kubeResource = "postgres"; kubeNamespace = "shop"; kubeContext = "test" }
    assertEquals(listOf("kubectl", "--context=test", "--namespace=shop", "port-forward", "--address=127.0.0.1", "service/postgres", ":5432"), ProcessTunnel.kubernetesArgs(kube))
    assertEquals(listOf("kubectl", "port-forward", "--address=127.0.0.1", "pod/db-0", ":5432"), ProcessTunnel.kubernetesArgs(config { kubeResource = "pod/db-0" }))
    assertEquals(
      listOf("aws", "ssm", "start-session", "--target", "i-1", "--document-name", "AWS-StartPortForwardingSessionToRemoteHost",
             "--parameters", "host=db.example.com,portNumber=5432,localPortNumber=7000", "--profile", "test"),
      ProcessTunnel.ssmArgs(config { awsTarget = "i-1"; awsProfile = "test" }, 7000),
    )
    assertEquals(listOf("vault", "kv", "get", "-format=json", "secret/shop"), Credentials.vaultArgs("secret/shop"))
    assertEquals(listOf("vault", "read", "-format=json", "database/creds/reader"), Credentials.vaultArgs("database/creds/reader"))
    assertEquals(listOf("--region", "eu-west-1"), Credentials.awsArgs("arn:aws:secretsmanager:eu-west-1:123:secret:shop-a1", config {}).takeLast(2))
    assertEquals(listOf("gcloud", "secrets", "versions", "access", "3", "--secret=db", "--project=shop"), Credentials.gcpArgs("projects/shop/secrets/db/versions/3"))
    assertEquals(listOf("gcloud", "secrets", "versions", "access", "latest", "--secret=db"), Credentials.gcpArgs("db"))
    assertEquals(listOf("--vault-name", "shop", "--name", "db"), Credentials.azureArgs("shop/db").slice(4..7))
    assertEquals(listOf("--hostname", "db.example.com", "--port", "5432", "--username", "ada"), Credentials.iamArgs(config {}).drop(3))
  }

  fun `test a secret is a text or a JSON object`() {
    assertEquals(Login(null, "a{b"), Credentials.secret("a{b", ""))
    assertEquals(Login(null, "12345"), Credentials.secret("12345", ""))
    assertEquals(Login("app", "pw"), Credentials.secret("""{"username":"app","password":"pw","port":5432}""", ""))
    assertEquals(Login(null, "key"), Credentials.secret("""{"token":"key"}""", "token"))
    assertEquals("The secret has no field \"password\". Type the JSON field in the connection settings.",
                 runCatching { Credentials.secret("""{"token":"key"}""", "") }.exceptionOrNull()?.message)
    assertEquals(Login("v-app", "pw"), Credentials.vault("""{"data":{"username":"v-app","password":"pw"}}""", ""))
    assertEquals(Login(null, "pw"), Credentials.vault("""{"data":{"data":{"password":"pw"},"metadata":{"version":1}}}""", ""))
  }

  fun `test the pgpass file`() {
    val lines = listOf("# comment", "other:5432:*:ada:no", "db.example.com:*:shop:ada:a\\:b\\\\c:d", "*:*:*:*:last")
    assertEquals("a:b\\c:d", Credentials.pgpass(lines, "db.example.com", 5432, "shop", "ada"))
    assertEquals("last", Credentials.pgpass(lines, "db.example.com", 5432, "test", "ada"))
    assertNull(Credentials.pgpass(lines.take(3), "db.example.com", 5432, "test", "ada"))
  }

  fun `test a command gives the password and its error`() {
    assertEquals("a b", CommandTool.shell("echo 'a b'"))
    val config = config { login = LoginSource.COMMAND; loginReference = "echo secret" }
    assertEquals("secret", DataConnector.credentials(config, "old").second)
    val named = config { user = ""; login = LoginSource.COMMAND; loginReference = """echo '{"username":"app","password":"pw"}'""" }
    assertEquals("app", DataConnector.credentials(named, null).first.user)
    val error = runCatching { CommandTool.shell("echo hidden; echo broken >&2; exit 3") }.exceptionOrNull()!!.message!!
    assertTrue(error, error.endsWith(": broken"))
    val missing = runCatching { CommandTool.output(listOf("restudio-no-such-tool")) }.exceptionOrNull()!!.message!!
    assertTrue(missing, "restudio-no-such-tool is not on this computer" in missing)
  }

  fun `test the settings survive a copy and the settings file`() {
    val config = config {
      route = NetworkRoute.HTTP; proxyHost = "proxy"; proxyPort = 3128; proxyUser = "p"; networkOf = "x"
      login = LoginSource.VAULT; loginReference = "secret/shop"; loginField = "pw"; awsProfile = "a"; awsRegion = "r"
      kubeResource = "service/db"; kubeNamespace = "n"; kubeContext = "c"; kubeConfig = "/k"; awsTarget = "i-1"
    }
    for (other in listOf(config.copy(), XmlSerializer.deserialize(XmlSerializer.serialize(config), ConnectionConfig::class.java))) {
      for (field in listOf<(ConnectionConfig) -> Any>({ it.route }, { it.proxyHost }, { it.proxyPort }, { it.proxyUser }, { it.networkOf }, { it.login }, { it.loginReference }, { it.loginField },
                                                     { it.awsProfile }, { it.awsRegion }, { it.kubeResource }, { it.kubeNamespace }, { it.kubeContext }, { it.kubeConfig }, { it.awsTarget })) {
        assertEquals(field(config), field(other))
      }
    }
    assertEquals("db.example.com:5432 via proxy", config.location())
  }

  fun `test a proxy that is not there or that says no`() {
    val closed = ServerSocket(0).use { it.localPort }
    val error = runCatching { ProxyForward(ProxyAddress(NetworkRoute.SOCKS, "127.0.0.1", closed, "", ""), "db", 5432) }.exceptionOrNull()!!.message!!
    assertTrue(error, error.startsWith("The proxy 127.0.0.1:"))
    ServerSocket(0).use { server ->
      thread(isDaemon = true) {
        server.accept().use {
          it.getOutputStream().write("HTTP/1.1 403 Forbidden\r\n\r\n".toByteArray())
          it.getInputStream().read(ByteArray(1000))
        }
      }
      val no = runCatching { ProxyForward(ProxyAddress(NetworkRoute.HTTP, "127.0.0.1", server.localPort, "", ""), "db", 5432) }.exceptionOrNull()!!.message!!
      assertTrue(no, "cannot reach db:5432 (HTTP/1.1 403 Forbidden)" in no)
    }
  }

  fun `test shared network settings need their connection`() {
    val connections = DataConnections.getInstance()
    val one = config { name = "one" }
    connections.save(one)
    try {
      // The two connections point to each other.
      one.networkOf = one.id
      connections.save(one)
      val error = runCatching { DataConnector.connect(connections.find(one.id)!!, null, null) }.exceptionOrNull()!!.message!!
      assertTrue(error, "shared network settings" in error)
    }
    finally {
      connections.remove(one.id)
    }
  }

  fun `test each kind has its own login sources`() {
    assertTrue(LoginSource.KERBEROS.fits(DataKind.SQLSERVER))
    assertFalse(LoginSource.KERBEROS.fits(DataKind.KAFKA))
    assertFalse(LoginSource.PGPASS.fits(DataKind.MYSQL))
    assertFalse(LoginSource.COMMAND.fits(DataKind.SQLITE))
    assertTrue(LoginSource.COMMAND.fits(DataKind.KAFKA))
  }
}
