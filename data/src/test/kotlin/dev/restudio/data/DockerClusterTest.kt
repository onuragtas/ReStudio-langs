package dev.restudio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.DockerSupport.cleanup
import dev.restudio.data.DockerSupport.docker
import dev.restudio.data.DockerSupport.freePort
import dev.restudio.data.DockerSupport.retry
import dev.restudio.data.DockerSupport.waitForPort
import dev.restudio.data.api.QueryResult
import dev.restudio.data.api.RowEdit
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataConnector
import dev.restudio.data.model.DataKind

/**
 * The connection URLs and the clusters: Redis Cluster, Redis Sentinel, a MongoDB replica set and a multi-host
 * PostgreSQL URL.
 *
 * A cluster gives the client the addresses of its nodes. Thus each container uses the same port inside and outside,
 * and the nodes announce 127.0.0.1. All nodes of one cluster run in one container.
 *
 * It runs only with `-Prestudio.data.docker=true`.
 */
class DockerClusterTest : BasePlatformTestCase() {
  fun `test Redis Cluster`() {
    if (!DockerSupport.enabled) return
    // The process id keeps two test runs at the same time from removing the container of each other.
    val name = "restudio-data-redis-cluster-${ProcessHandle.current().pid()}"
    val ports = List(3) { freePort() }
    cleanup(listOf(name)) {
      // Redis 8.12 refuses a cluster bus without TLS unless the bus port is marked as trusted.
      val start = ports.mapIndexed { i, port ->
        "redis-server --port $port --cluster-enabled yes --cluster-port ${17001 + i} --cluster-config-file n$port.conf " +
        "--cluster-announce-ip 127.0.0.1 --cluster-bus-port-protected-mode no --appendonly no --daemonize yes"
      }.joinToString(" && ")
      // A daemonized server can open its port after the start command returns. The create step waits for each node.
      val ready = ports.joinToString(" && ") { "until redis-cli -p $it ping; do sleep 0.2; done" }
      val create = "redis-cli --cluster create ${ports.joinToString(" ") { "127.0.0.1:$it" }} --cluster-yes"
      docker("run", "-d", "--name", name, *ports.flatMap { listOf("-p", "127.0.0.1:$it:$it") }.toTypedArray(),
             "redis:8", "sh", "-c", "$start && $ready && $create && sleep infinity")
      ports.forEach { waitForPort(it) }
      // Each node sets its own cluster state from the gossip, and a busy machine makes the gossip slow.
      // A node in the "fail" state refuses its slots with CLUSTERDOWN. Thus the test waits until all nodes are ok.
      retry(120) {
        for (port in ports) {
          val info = docker("exec", name, "redis-cli", "-p", "$port", "cluster", "info")
          check(info.contains("cluster_state:ok") && info.contains("cluster_slots_ok:16384")) { "The node $port is not ready: $info" }
        }
      }
      // The first node does not answer, so the client goes on to the next one.
      val config = ConnectionConfig().apply { kind = DataKind.REDIS; host = "127.0.0.1:${freePort()},127.0.0.1:${ports[1]}" }
      retry(60) {
        DataConnector.connect(config, null, null).use { check((it.execute("CLUSTER INFO") as QueryResult.Message).text.contains("cluster_state:ok")) }
      }
      DataConnector.connect(config, null, null).use { session ->
        // The keys go to the slots of all three nodes.
        for (i in 1..30) session.execute("SET user:$i name$i")
        session.execute("RPUSH queue a b c")
        val top = session.children(null)
        assertEquals(listOf("user", "queue"), top.map { it.name })
        assertEquals("30 keys", top[0].detail)
        assertEquals(30, session.children(top[0]).size)
        for (i in listOf(1, 17, 30)) assertEquals(listOf(listOf("name$i")), (session.execute("GET user:$i") as QueryResult.Table).rows)
        val list = session.execute("LRANGE queue 0 -1") as QueryResult.Table
        session.applyEdits(list.editTarget!!, listOf(RowEdit.Delete(mapOf("#" to "2"))))
        assertEquals(listOf("a", "c"), (session.execute("LRANGE queue 0 -1") as QueryResult.Table).rows.map { it[1] })
      }
    }
  }

  fun `test Redis Sentinel and URL`() {
    if (!DockerSupport.enabled) return
    val name = "restudio-data-redis-sentinel"
    val master = freePort()
    val sentinel = freePort()
    cleanup(listOf(name)) {
      val script = "redis-server --port $master --requirepass secret --daemonize yes && " +
                   "printf 'port $sentinel\\nsentinel monitor main 127.0.0.1 $master 1\\nsentinel auth-pass main secret\\n' > /tmp/s.conf && " +
                   "exec redis-sentinel /tmp/s.conf"
      docker("run", "-d", "--name", name, "-p", "127.0.0.1:$master:$master", "-p", "127.0.0.1:$sentinel:$sentinel", "redis:8", "sh", "-c", script)
      waitForPort(master)
      waitForPort(sentinel)
      // The Sentinel node has no password, the master has one. The node knows one master, so the URL needs no name.
      val viaHost = ConnectionConfig().apply { kind = DataKind.REDIS; host = "127.0.0.1:$sentinel"; database = "2" }
      retry(60) { DataConnector.connect(viaHost, "secret", null) }.use { session ->
        session.execute("SET greeting hello")
        assertTrue((session.execute("CLIENT INFO") as QueryResult.Message).text.contains(" db=2 "))
      }
      val viaUrl = ConnectionConfig().apply { kind = DataKind.REDIS; url = "redis-sentinel://127.0.0.1:$sentinel/2#main" }
      DataConnector.connect(viaUrl, "secret", null).use { session ->
        assertEquals(listOf(listOf("hello")), (session.execute("GET greeting") as QueryResult.Table).rows)
      }
      val direct = ConnectionConfig().apply { kind = DataKind.REDIS; url = "redis://default:secret@127.0.0.1:$master/2" }
      DataConnector.connect(direct, null, null).use { session ->
        assertEquals(listOf(listOf("hello")), (session.execute("GET greeting") as QueryResult.Table).rows)
        // SELECT stays in effect, because a standalone session has one connection.
        session.execute("SELECT 0")
        assertEquals("(nil)", (session.execute("GET greeting") as QueryResult.Message).text)
      }
    }
  }

  fun `test MongoDB replica set URL`() {
    if (!DockerSupport.enabled) return
    val name = "restudio-data-mongo-rs"
    val port = freePort()
    cleanup(listOf(name)) {
      docker("run", "-d", "--name", name, "-p", "127.0.0.1:$port:$port", "mongo:8", "--replSet", "rs0", "--port", "$port", "--bind_ip_all")
      waitForPort(port)
      retry(60) {
        docker("exec", name, "mongosh", "--quiet", "--port", "$port", "--eval",
               "try { rs.status() } catch (e) { rs.initiate({_id: 'rs0', members: [{_id: 0, host: '127.0.0.1:$port'}]}) }")
      }
      val config = ConnectionConfig().apply { kind = DataKind.MONGODB; url = "mongodb://127.0.0.1:$port/shop?replicaSet=rs0" }
      retry(60) { DataConnector.connect(config, null, null).use { it.execute("db.orders.insertOne({customer: 'ada'})") } }
      DataConnector.connect(config, null, null).use { session ->
        val found = session.execute("db.orders.find({customer: 'ada'})") as QueryResult.Table
        assertTrue(found.rows.isNotEmpty())
      }
    }
  }

  fun `test PostgreSQL and MySQL URL`() {
    if (!DockerSupport.enabled) return
    val postgres = "restudio-data-pg-url"
    val mysql = "restudio-data-mysql-url"
    val pgPort = freePort()
    val myPort = freePort()
    cleanup(listOf(postgres, mysql)) {
      docker("run", "-d", "--name", postgres, "-p", "127.0.0.1:$pgPort:5432", "-e", "POSTGRES_PASSWORD=secret", "-e", "POSTGRES_DB=shop", "postgres:17")
      docker("run", "-d", "--name", mysql, "-p", "127.0.0.1:$myPort:3306", "-e", "MYSQL_ROOT_PASSWORD=secret", "-e", "MYSQL_DATABASE=sales", "mysql:8.4")
      // The first host does not answer, so the driver goes on to the second one.
      val pg = ConnectionConfig().apply {
        kind = DataKind.POSTGRESQL; user = "postgres"; host = "ignored"
        url = "jdbc:postgresql://127.0.0.1:${freePort()},127.0.0.1:$pgPort/shop?targetServerType=primary"
      }
      retry(120) { DataConnector.connect(pg, "secret", null) }.use { session ->
        assertEquals(listOf(listOf("shop")), (session.execute("SELECT current_database()") as QueryResult.Table).rows)
      }
      val my = ConnectionConfig().apply { kind = DataKind.MYSQL; user = "root"; url = "jdbc:mysql://127.0.0.1:$myPort/sales" }
      retry(180) { DataConnector.connect(my, "secret", null) }.use { session ->
        assertEquals(listOf(listOf("sales")), (session.execute("SELECT DATABASE()") as QueryResult.Table).rows)
      }
    }
  }

  fun `test SSH with a node list is rejected`() {
    val config = ConnectionConfig().apply {
      kind = DataKind.REDIS; host = "a:1,b:2"; sshEnabled = true; sshHost = "jump"
    }
    val error = runCatching { DataConnector.connect(config, null, null) }.exceptionOrNull()
    assertTrue(error?.message, error?.message?.contains("forwards one address") == true)
  }
}
