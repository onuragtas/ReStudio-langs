package dev.restudio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.DockerSupport.cleanup
import dev.restudio.data.DockerSupport.docker
import dev.restudio.data.DockerSupport.freePort
import dev.restudio.data.DockerSupport.retry
import dev.restudio.data.DockerSupport.waitForPort
import dev.restudio.data.api.DataSession
import dev.restudio.data.api.QueryResult
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataConnections
import dev.restudio.data.model.DataConnector
import dev.restudio.data.model.DataKind
import dev.restudio.data.model.DataPasswords
import dev.restudio.data.net.Credentials
import dev.restudio.data.net.Kerberos
import dev.restudio.data.net.LoginSource
import dev.restudio.data.net.NetworkRoute
import java.nio.file.Files

/** A real SOCKS proxy, HTTP proxy, SSH server, Kubernetes cluster, Vault and Kerberos server. Only with `-Prestudio.data.docker=true`. */
class DockerNetworkTest : BasePlatformTestCase() {
  private fun value(session: DataSession, query: String) = (session.execute(query) as QueryResult.Table).rows.single().single()

  fun `test proxies and SSH behind a proxy`() {
    if (!DockerSupport.enabled) return
    val net = "restudio-net"
    val names = listOf("restudio-net-pg", "restudio-net-redis", "restudio-net-tools")
    cleanup(names, listOf(net)) {
      docker("network", "create", net)
      // The databases have no port on this computer, so only the proxy reaches them.
      docker("run", "-d", "--name", names[0], "--network", net, "-e", "POSTGRES_PASSWORD=secret", "postgres:17-alpine")
      docker("run", "-d", "--name", names[1], "--network", net, "redis:8-alpine")
      val (socks, open, http, ssh) = List(4) { freePort() }
      docker("run", "-d", "--name", names[2], "--network", net, "-p", "127.0.0.1:$socks:1080", "-p", "127.0.0.1:$open:1081", "-p", "127.0.0.1:$http:8888", "-p", "127.0.0.1:$ssh:22",
             "debian:trixie-slim", "sh", "-c", """
        apt-get update -q && apt-get install -qy --no-install-recommends microsocks tinyproxy-bin openssh-server &&
        useradd tunnel && echo tunnel:sshpass | chpasswd && mkdir -p /run/sshd && /usr/sbin/sshd &&
        (microsocks -u ada -P 'p w' -p 1080 & microsocks -p 1081 &) &&
        printf 'User nobody\nGroup nogroup\nPort 8888\nTimeout 600\nBasicAuth ada secret1\n' > /tmp/tiny.conf && tinyproxy -d -c /tmp/tiny.conf
      """.trimIndent())
      listOf(socks, open, http, ssh).forEach { waitForPort(it, 120) }
      fun pg(change: ConnectionConfig.() -> Unit) = ConnectionConfig().apply { host = names[0]; user = "postgres"; proxyHost = "127.0.0.1" }.apply(change)

      val withLogin = pg { route = NetworkRoute.SOCKS; proxyPort = socks; proxyUser = "ada" }
      retry { DataConnector.connect(withLogin, "secret", null, "p w") }.use { session ->
        // A large answer goes through in both directions.
        assertEquals("3000000", value(session, "SELECT length(repeat('x', 3000000))"))
        assertEquals(1_000_000, value(session, "SELECT repeat('y', 1000000)")!!.length)
      }
      val wrong = runCatching { DataConnector.connect(withLogin, "secret", null, "no") }.exceptionOrNull()!!.message!!
      assertTrue(wrong, "does not accept the user and the password" in wrong)
      val unknown = runCatching { DataConnector.connect(withLogin.copy().also { it.host = "no-such-host" }, "secret", null, "p w") }.exceptionOrNull()!!.message!!
      assertTrue(unknown, "cannot reach no-such-host:5432" in unknown)

      DataConnector.connect(pg { route = NetworkRoute.HTTP; proxyPort = http; proxyUser = "ada" }, "secret", null, "secret1").use { assertEquals("1", value(it, "SELECT 1")) }
      val denied = runCatching { DataConnector.connect(pg { route = NetworkRoute.HTTP; proxyPort = http }, "secret", null, "") }.exceptionOrNull()!!.message!!
      assertTrue(denied, "The proxy" in denied)

      // Another driver, without a login of the proxy.
      val redis = ConnectionConfig().apply { kind = DataKind.REDIS; host = names[1]; port = 6379; route = NetworkRoute.SOCKS; proxyHost = "127.0.0.1"; proxyPort = open }
      retry { DataConnector.connect(redis, null, null) }.use { assertEquals("PONG", (it.execute("PING") as QueryResult.Message).text) }

      // The SSH server is behind each proxy, and it sees itself as localhost.
      for ((kind, port) in listOf(NetworkRoute.SOCKS to open, NetworkRoute.HTTP to http)) {
        val both = pg { route = kind; proxyPort = port; sshEnabled = true; sshHost = names[2]; sshUser = "tunnel"; if (kind == NetworkRoute.HTTP) proxyUser = "ada" }
        DataConnector.connect(both, "secret", "sshpass", "secret1").use { assertEquals("1", value(it, "SELECT 1")) }
      }

      // A second connection uses the network of the first one, with its password.
      val connections = DataConnections.getInstance()
      val first = withLogin.copy().also { it.name = "first" }
      val second = ConnectionConfig().apply { name = "second"; host = names[0]; user = "postgres" }
      try {
        connections.save(first)
        DataPasswords.setProxy(first.id, "p w")
        second.networkOf = first.id
        connections.save(second)
        DataConnector.connect(connections.find(second.id)!!, "secret", null).use { assertEquals("1", value(it, "SELECT 1")) }
      }
      finally {
        listOf(first, second).filter { it.id.isNotEmpty() }.forEach { connections.remove(it.id) }
      }
    }
  }

  fun `test a Kubernetes port forward`() {
    if (!DockerSupport.enabled) return
    if (runCatching { dev.restudio.data.net.CommandTool.output(listOf("kubectl", "version", "--client")) }.isFailure) return
    val name = "restudio-net-k3s"
    cleanup(listOf(name)) {
      val api = freePort()
      docker("run", "-d", "--privileged", "--name", name, "-p", "127.0.0.1:$api:6443", "rancher/k3s:v1.34.2-k3s1", "server", "--disable=traefik,metrics-server,servicelb")
      val file = Files.createTempFile("restudio-kube", ".yaml")
      retry(180) { check("6443" in docker("exec", name, "cat", "/etc/rancher/k3s/k3s.yaml")) }
      Files.writeString(file, docker("exec", name, "cat", "/etc/rancher/k3s/k3s.yaml").replace("127.0.0.1:6443", "127.0.0.1:$api"))
      val kube = listOf("kubectl", "--kubeconfig=$file")
      retry(180) { DockerSupport.run(kube + listOf("get", "serviceaccount", "default")) }
      DockerSupport.run(kube + listOf("create", "namespace", "shop"))
      retry(60) { DockerSupport.run(kube + listOf("-n", "shop", "run", "db", "--image=postgres:17-alpine", "--port=5432", "--env=POSTGRES_PASSWORD=secret")) }
      DockerSupport.run(kube + listOf("-n", "shop", "expose", "pod", "db"))
      DockerSupport.run(kube + listOf("-n", "shop", "wait", "--for=condition=Ready", "pod/db", "--timeout=300s"))
      val config = ConnectionConfig().apply { user = "postgres"; route = NetworkRoute.KUBERNETES; kubeConfig = file.toString(); kubeNamespace = "shop"; kubeResource = "db" }
      val before = ProcessHandle.current().descendants().filter { it.info().command().orElse("").endsWith("kubectl") }.count()
      retry(60) { DataConnector.connect(config, "secret", null) }.use { assertEquals("1", value(it, "SELECT 1")) }
      DataConnector.connect(config.copy().also { it.kubeResource = "pod/db" }, "secret", null).use { assertEquals("1", value(it, "SELECT 1")) }
      val error = runCatching { DataConnector.connect(config.copy().also { it.kubeResource = "service/none" }, "secret", null) }.exceptionOrNull()!!.message!!
      assertTrue(error, "\"none\" not found" in error)
      retry(10) { check(ProcessHandle.current().descendants().filter { it.info().command().orElse("").endsWith("kubectl") }.count() == before) }
      Files.delete(file)
    }
  }

  fun `test the answer of a real Vault`() {
    if (!DockerSupport.enabled) return
    val name = "restudio-net-vault"
    cleanup(listOf(name)) {
      docker("run", "-d", "--name", name, "--cap-add=IPC_LOCK", "-e", "VAULT_DEV_ROOT_TOKEN_ID=root", "-e", "VAULT_ADDR=http://127.0.0.1:8200", "-e", "VAULT_TOKEN=root", "hashicorp/vault:1.21")
      retry { docker("exec", name, "vault", "kv", "put", "secret/shop/db", "username=app", "password=pw", "reader=other") }
      val answer = docker("exec", name, *Credentials.vaultArgs("secret/shop/db").toTypedArray())
      assertEquals("app" to "pw", Credentials.vault(answer, "").let { it.user to it.password })
      assertEquals("other", Credentials.vault(answer, "reader").password)
    }
  }

  fun `test a Kerberos ticket`() {
    if (!DockerSupport.enabled) return
    val name = "restudio-net-kerberos"
    cleanup(listOf(name)) {
      val (kdc, port) = List(2) { freePort() }
      docker("run", "-d", "--name", name, "-p", "127.0.0.1:$kdc:88/tcp", "-p", "127.0.0.1:$port:5432", "-e", "POSTGRES_PASSWORD=secret", "postgres:17")
      retry { docker("exec", name, "pg_isready", "-h", "127.0.0.1", "-U", "postgres") }
      fun sh(text: String) = docker("exec", name, "sh", "-ec", text)
      sh("""
        export DEBIAN_FRONTEND=noninteractive; apt-get update -q; apt-get install -qy krb5-kdc krb5-admin-server krb5-user
        printf '[libdefaults]\n default_realm = SHOP.TEST\n dns_lookup_kdc = false\n[realms]\n SHOP.TEST = {\n  kdc = 127.0.0.1:88\n }\n' > /etc/krb5.conf
        kdb5_util create -s -P master
        kadmin.local addprinc -pw adapass ada; kadmin.local addprinc -randkey postgres/localhost
        kadmin.local ktadd -k /tmp/pg.keytab postgres/localhost; chown postgres /tmp/pg.keytab
        krb5kdc; sleep 1; echo adapass | kinit -c FILE:/tmp/ticket ada
        psql -U postgres -c 'CREATE ROLE ada LOGIN' -c "ALTER SYSTEM SET krb_server_keyfile='/tmp/pg.keytab'"
        printf 'local all all trust\nhost all ada all gss include_realm=0\n' > /var/lib/postgresql/data/pg_hba.conf
      """.trimIndent())
      docker("exec", "-u", "postgres", name, "pg_ctl", "reload", "-D", "/var/lib/postgresql/data")
      val folder = Files.createTempDirectory("restudio-krb")
      docker("cp", "$name:/tmp/ticket", folder.resolve("ticket").toString())
      val settings = folder.resolve("krb5.conf")
      Files.writeString(settings, "[libdefaults]\n default_realm = SHOP.TEST\n udp_preference_limit = 1\n dns_lookup_kdc = false\n[realms]\n SHOP.TEST = {\n  kdc = 127.0.0.1:$kdc\n }\n")
      System.setProperty("java.security.krb5.conf", settings.toString())
      try {
        val subject = Kerberos.login(folder.resolve("ticket").toString())
        assertEquals("ada", Kerberos.user(subject))
        val config = ConnectionConfig().apply { host = "localhost"; this.port = port; user = "ada"; database = "postgres"; login = LoginSource.KERBEROS }
        retry(20) { Kerberos.run(subject) { config.kind.adapter().connect(config, null) } }.use { assertEquals("ada", value(it, "SELECT current_user")) }
      }
      finally {
        System.clearProperty("java.security.krb5.conf")
        folder.toFile().deleteRecursively()
      }
      val none = runCatching { Kerberos.login(folder.resolve("none").toString()) }.exceptionOrNull()!!.message!!
      assertTrue(none, "There is no Kerberos ticket" in none)
    }
  }
}
