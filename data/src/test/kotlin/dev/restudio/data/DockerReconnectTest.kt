package dev.restudio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.api.QueryResult
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.ConnectionErrors
import dev.restudio.data.model.DataConnections
import dev.restudio.data.model.DataKind
import dev.restudio.data.model.DataPasswords
import dev.restudio.data.model.DataSessions
import dev.restudio.data.model.Transactions
import kotlinx.coroutines.runBlocking
import java.sql.SQLNonTransientConnectionException

/**
 * A session after the server closed its connection, against real servers in Docker. The server closes an idle
 * connection after its timeout, or an administrator kills it. The next call must connect again.
 */
class DockerReconnectTest : BasePlatformTestCase() {
  fun `test errors of a broken connection`() {
    assertTrue(ConnectionErrors.isLost(SQLNonTransientConnectionException("(conn=1351067) Connection is closed", "08000")))
    assertTrue(ConnectionErrors.isClosedBefore(SQLNonTransientConnectionException("(conn=1351067) Connection is closed", "08000")))
    assertTrue(ConnectionErrors.isLost(RuntimeException(java.net.SocketException("Connection reset"))))
    assertFalse(ConnectionErrors.isClosedBefore(java.net.SocketException("Connection reset")))
    assertFalse(ConnectionErrors.isLost(java.sql.SQLSyntaxErrorException("You have an error in your SQL syntax", "42000")))
  }

  fun `test MariaDB`() = check("mariadb:11.8", 3306, DataKind.MYSQL, "root", "SELECT CONNECTION_ID()", { "KILL $it" }, "SET SESSION wait_timeout = 2",
                               "MARIADB_ROOT_PASSWORD=secret", "MARIADB_DATABASE=shop")

  fun `test MySQL`() = check("mysql:8.4", 3306, DataKind.MYSQL, "root", "SELECT CONNECTION_ID()", { "KILL $it" }, "SET SESSION wait_timeout = 2",
                             "MYSQL_ROOT_PASSWORD=secret", "MYSQL_DATABASE=shop")

  fun `test PostgreSQL`() = check("postgres:17", 5432, DataKind.POSTGRESQL, "postgres", "SELECT pg_backend_pid()", { "SELECT pg_terminate_backend($it)" },
                                  "SET idle_session_timeout = '2s'", "POSTGRES_PASSWORD=secret", "POSTGRES_DB=shop")

  private fun check(image: String, port: Int, kind: DataKind, user: String, idQuery: String, kill: (String) -> String, idleTimeout: String, vararg env: String) {
    if (!DockerSupport.enabled) return
    val name = "restudio-data-reconnect-${kind.name.lowercase()}"
    val hostPort = DockerSupport.freePort()
    DockerSupport.cleanup(listOf(name)) {
      DockerSupport.docker("run", "-d", "--name", name, "-p", "127.0.0.1:$hostPort:$port", *env.flatMap { listOf("-e", it) }.toTypedArray(), image)
      val config = ConnectionConfig().apply { this.name = "reconnect"; this.kind = kind; this.port = hostPort; database = "shop"; this.user = user }
      DataConnections.getInstance().save(config)
      DataPasswords.set(config.id, "secret")
      val sessions = DataSessions.getInstance(project)
      // The admin session kills the connection of the tested session, as a server or an administrator does.
      val admin = DockerSupport.retry { kind.adapter().connect(config, "secret") }
      try {
        fun id(): String = runBlocking { sessions.use(config.id) { (it.execute(idQuery) as QueryResult.Table).rows.single().single()!! } }
        fun killSession(id: String) {
          admin.execute(kill(id))
          Thread.sleep(500)
        }

        // 1. The session was idle, and the server killed it. The next call checks it and connects again without an error.
        val first = id()
        killSession(first)
        sessions.idleCheckMillis = 0
        val second = id()
        assertFalse(first == second)

        // 2. The server killed the session during a short pause, so the session is not checked. The call can fail once
        // with a clear message, but the next call connects again. Before the fix, each call failed with "Connection is closed".
        sessions.idleCheckMillis = 60_000
        killSession(second)
        val retried = runCatching { id() }
        retried.exceptionOrNull()?.let { assertTrue(it.toString(), it is ConnectionErrors.LostException) }
        val third = retried.getOrNull() ?: id()
        assertFalse(third == second)

        // 3. The server closes an idle session after its timeout.
        runBlocking { sessions.use(config.id) { it.execute(idleTimeout) } }
        Thread.sleep(4_000)
        sessions.idleCheckMillis = 1_000
        assertFalse(id() == third)

        // 4. A lost transaction is not hidden: the user hears that the changes are lost, then the next call works.
        runBlocking {
          sessions.use(config.id) { it.execute("CREATE TABLE IF NOT EXISTS notes (id int)") }
          assertTrue(Transactions.getInstance(project).setManual(config.id, true))
          sessions.use(config.id) { it.execute("INSERT INTO notes VALUES (1)") }
        }
        Transactions.getInstance(project).markWrite(config.id)
        val inTransaction = id()
        killSession(inTransaction)
        val lost = runCatching { id() }.exceptionOrNull()
        assertTrue(lost.toString(), lost is ConnectionErrors.LostException && lost.message!!.contains("not commit"))
        assertFalse(id() == inTransaction)
        assertFalse(Transactions.getInstance(project).isPending(config.id))
        runBlocking { Transactions.getInstance(project).setManual(config.id, false) }
      }
      finally {
        admin.close()
        runBlocking { sessions.disconnect(config.id) }
        DataConnections.getInstance().remove(config.id)
      }
    }
  }
}
