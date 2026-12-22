package dev.restudio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.DockerSupport.cleanup
import dev.restudio.data.DockerSupport.docker
import dev.restudio.data.DockerSupport.freePort
import dev.restudio.data.DockerSupport.retry
import dev.restudio.data.DockerSupport.run
import dev.restudio.data.DockerSupport.waitForPort
import dev.restudio.data.api.DataNode
import dev.restudio.data.api.NodeKind
import dev.restudio.data.api.QueryResult
import dev.restudio.data.api.RowEdit
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataConnector
import dev.restudio.data.model.DataKind
import dev.restudio.data.model.TlsMode
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.clients.consumer.OffsetAndMetadata
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.serialization.StringDeserializer
import java.nio.file.Files
import java.nio.file.Path
import dev.restudio.data.ui.SourceTab

/** Kafka, Elasticsearch, TLS and the SSH jump host against real servers in Docker. */
class DockerSourcesTest : BasePlatformTestCase() {
  fun `test Kafka`() {
    if (!DockerSupport.enabled) return
    val name = "restudio-data-kafka"
    val port = freePort()
    cleanup(listOf(name)) {
      // The broker gives its advertised address to the client, so the address has the mapped port.
      docker("run", "-d", "--name", name, "-p", "127.0.0.1:$port:9092",
             "-e", "KAFKA_NODE_ID=1", "-e", "KAFKA_PROCESS_ROLES=broker,controller",
             "-e", "KAFKA_LISTENERS=PLAINTEXT://:9092,CONTROLLER://:9093",
             "-e", "KAFKA_ADVERTISED_LISTENERS=PLAINTEXT://localhost:$port",
             "-e", "KAFKA_CONTROLLER_LISTENER_NAMES=CONTROLLER",
             "-e", "KAFKA_LISTENER_SECURITY_PROTOCOL_MAP=CONTROLLER:PLAINTEXT,PLAINTEXT:PLAINTEXT",
             "-e", "KAFKA_CONTROLLER_QUORUM_VOTERS=1@localhost:9093",
             "-e", "KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR=1", "-e", "KAFKA_TRANSACTION_STATE_LOG_REPLICATION_FACTOR=1",
             "-e", "KAFKA_TRANSACTION_STATE_LOG_MIN_ISR=1", "-e", "KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS=0",
             "apache/kafka:4.4.0")
      waitForPort(port)
      val config = ConnectionConfig().apply { kind = DataKind.KAFKA; host = "localhost"; this.port = port }
      retry { DataConnector.connect(config, null, null) }.use { session ->
        assertEquals("The topic \"orders\" is created.", (session.execute("create-topic orders --partitions 2") as QueryResult.Message).text)
        for (i in 1..3) session.execute("produce orders --key k$i --header source=test \"{\\\"n\\\": $i}\"")
        val all = retry(30) {
          (session.execute("consume orders --from-beginning") as QueryResult.Table).also { check(it.rows.size == 3) }
        }
        assertEquals(listOf("partition", "offset", "timestamp", "key", "value", "headers"), all.columns)
        assertEquals(listOf("{\"n\": 1}", "{\"n\": 2}", "{\"n\": 3}"), all.rows.map { it[4] })
        assertEquals("source=test", all.rows[0][5])
        assertEquals(listOf("{\"n\": 3}"), (session.execute("consume orders --last 1") as QueryResult.Table).rows.map { it[4] })
        TreeWalk.check(session)
        IndexScenario.check(session, mapOf("orders" to NodeKind.COLLECTION))

        val folders = session.children(null)
        val orders = session.children(folders[0]).single { it.name == "orders" }
        assertEquals(NodeKind.COLLECTION, orders.kind)
        assertEquals("2 partitions", orders.detail)
        assertEquals(2, session.children(orders).size)
        assertEquals("consume orders --last 100", session.previewQuery(orders))

        // A consumer group with a committed offset gives a lag.
        commit(port, "billing", TopicPartition("orders", 0), 0)
        assertTrue(session.children(folders[1]).any { it.name == "billing" })
        val lag = session.execute("lag billing") as QueryResult.Table
        assertEquals(listOf("topic", "partition", "committed", "end", "lag"), lag.columns)
        val row = lag.rows.single()
        assertEquals(row[3], row[4])
        assertTrue((session.execute("describe orders") as QueryResult.Table).rows.any { it[0] == "retention.ms" })
        assertTrue(session.completionModel().tables.any { it.name == "orders" })
        checkKafkaEditors(session) { group, partition, offset -> commit(port, group, partition, offset) }
        val billing = DataNode(NodeKind.OTHER, "billing", mapOf("group" to "billing"))
        checkSourceEditorUi(project, testRootDisposable, config, null, listOf(SourceTab.KAFKA_TOPIC to orders, SourceTab.KAFKA_GROUP to billing))

        // The MCP tools read the topics, the messages and the lag, and change no offset.
        fun mcp(name: String, json: String) = dev.restudio.data.ai.mcp.McpStoreTools.call(name, session, com.google.gson.JsonParser.parseString(json).asJsonObject).asJsonObject
        val topics = mcp("kafka_topics", "{}").getAsJsonArray("topics").map { it.asJsonObject }
        val ordersTopic = topics.single { it.get("topic").asString == "orders" }
        assertEquals(2, ordersTopic.get("partitions").asInt)
        assertEquals(3L, ordersTopic.get("messages").asLong)
        val newest = mcp("kafka_consume", """{"topic":"orders","limit":2}""").getAsJsonArray("messages").map { it.asJsonObject }
        assertEquals(listOf("{\"n\": 2}", "{\"n\": 3}"), newest.map { it.get("value").asString })
        val first = mcp("kafka_consume", """{"topic":"orders","start":"beginning","limit":1}""").getAsJsonArray("messages")[0].asJsonObject
        assertEquals("{\"n\": 1}", first.get("value").asString)
        assertEquals("source=test", first.get("headers").asString)
        assertTrue(mcp("kafka_groups", "{}").getAsJsonArray("groups").any { it.asJsonObject.get("group").asString == "billing" })
        val group = mcp("kafka_group", """{"group":"billing"}""")
        val lagBefore = group.get("total_lag").asLong
        assertTrue(group.toString(), group.getAsJsonArray("partitions").size() >= 1)
        mcp("kafka_consume", """{"topic":"orders","start":"beginning","limit":3}""")
        assertEquals(lagBefore, mcp("kafka_group", """{"group":"billing"}""").get("total_lag").asLong)
        session.execute("delete-topic orders")
      }
    }
  }

  private fun commit(port: Int, group: String, partition: TopicPartition, offset: Long) {
    val properties = mapOf<String, Any>(
      ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG to "localhost:$port",
      ConsumerConfig.GROUP_ID_CONFIG to group,
      ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG to StringDeserializer::class.java,
      ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG to StringDeserializer::class.java,
    )
    KafkaConsumer<String, String>(properties).use { it.commitSync(mapOf(partition to OffsetAndMetadata(offset))) }
  }

  fun `test RabbitMQ`() {
    if (!DockerSupport.enabled) return
    val name = "restudio-data-rabbitmq"
    val port = freePort()
    cleanup(listOf(name)) {
      docker("run", "-d", "--name", name, "-p", "127.0.0.1:$port:15672", "-e", "RABBITMQ_DEFAULT_USER=admin", "-e", "RABBITMQ_DEFAULT_PASS=secret",
             "rabbitmq:4-management")
      val config = ConnectionConfig().apply { kind = DataKind.RABBITMQ; host = "localhost"; this.port = port; user = "admin" }
      retry(120) { DataConnector.connect(config, "secret", null) }.use { session ->
        val rabbit = session as dev.restudio.data.rabbitmq.RabbitSession
        // The management API makes the queue and the binding. The console has no command for them.
        val api = dev.restudio.data.elastic.ElasticClient(listOf("http://localhost:$port"), dev.restudio.data.elastic.ElasticAdapter.authorization("admin", "secret"),
                                                          dev.restudio.data.model.TlsMode.DISABLE, "")
        api.request("PUT", "/api/queues/%2F/orders", """{"durable": true}""")
        api.request("PUT", "/api/exchanges/%2F/shop", """{"type": "topic"}""")
        api.request("POST", "/api/bindings/%2F/e/shop/q/orders", """{"routing_key": "order.*"}""")

        assertEquals("The message is routed to a queue.",
                     (session.execute("publish shop order.paid \"{\\\"id\\\": 1}\" --header source=test") as QueryResult.Message).text)
        session.execute("publish amq.default orders second")
        assertTrue((session.execute("publish shop nothing.here x") as QueryResult.Message).text.startsWith("No queue"))
        val queues = retry(30) { (session.execute("queues") as QueryResult.Table).also { check(it.rows.single { r -> r[0] == "orders" }[3] == "2") } }
        assertEquals(listOf("queue", "type", "state", "messages", "ready", "unacked", "consumers"), queues.columns)

        val peeked = session.execute("peek orders --count 5") as QueryResult.Table
        assertEquals(listOf("{\"id\": 1}", "second"), peeked.rows.map { it[3] })
        assertEquals("shop", peeked.rows[0][0])
        assertTrue(peeked.rows[0][4].orEmpty().contains("\"source\":\"test\""))
        // The peek puts the messages back.
        assertEquals("2", (session.execute("queues") as QueryResult.Table).rows.single { it[0] == "orders" }[3])
        assertEquals(listOf("amq.default", "shop"), (session.execute("bindings orders") as QueryResult.Table).rows.map { it[0] })

        TreeWalk.check(session)
        val vhost = session.children(null).single { it.name == "/" }
        val folders = session.children(vhost)
        val orders = session.children(folders[0]).single { it.name == "orders" }
        assertEquals("2 messages, 0 consumers", orders.detail)
        assertEquals("peek orders --count 10", session.previewQuery(orders))
        assertTrue(session.children(folders[1]).any { it.name == "shop" && it.detail == "topic" })
        assertTrue(dev.restudio.data.model.WriteGuard.isWrite("rabbitmq", "purge orders"))
        assertFalse(dev.restudio.data.model.WriteGuard.isWrite("rabbitmq", "peek orders"))

        fun mcp(tool: String, json: String) =
          dev.restudio.data.ai.mcp.McpStoreTools.call(tool, session, com.google.gson.JsonParser.parseString(json).asJsonObject).asJsonObject
        val listed = mcp("rabbitmq_queues", """{"pattern":"ord*"}""").getAsJsonArray("queues").single().asJsonObject
        assertEquals(2L, listed.get("ready").asLong)
        val message = mcp("rabbitmq_peek", """{"queue":"orders","count":1}""").getAsJsonArray("messages")[0].asJsonObject
        assertEquals("order.paid", message.get("routing_key").asString)
        assertEquals("test", message.getAsJsonObject("properties").getAsJsonObject("headers").get("source").asString)

        // The views of the management UI.
        val roots = session.children(null)
        assertEquals(listOf("Overview", "Connections", "Channels"), roots.take(3).map { it.name })
        assertEquals(dev.restudio.data.api.NodeKind.VIEW, folders[0].kind)
        assertEquals(dev.restudio.data.api.NodeKind.VIEW, session.children(folders[1]).single { it.name == "shop" }.kind)
        val management = rabbit.management
        val overview = retry(30) { management.overview().also { check(it.total == 2L) } }
        assertEquals(1L, overview.objects["queues"])
        assertTrue(overview.version.startsWith("4."))
        assertTrue(management.nodes().single().running)
        val row = management.queues("/", "ord").single()
        assertEquals(listOf("D"), row.features)
        assertEquals(2L, row.ready)
        val detail = management.queue("/", "orders")
        assertEquals(listOf("amq.default", "shop"), detail.bindings.map { it.source })
        assertEquals("order.*", detail.bindings[1].routingKey)
        assertTrue(detail.lengths.isNotEmpty())
        val shop = management.exchange("/", "shop")
        assertEquals("topic", shop.row.type)
        assertEquals(listOf("orders"), shop.from.map { it.destination })
        assertTrue(management.exchanges("/").any { it.name == "amq.topic" && "D" in it.features })
        assertTrue(management.publish("/", "", "orders", "third"))
        assertTrue(management.connections().isEmpty())
        assertEquals("topic", mcp("rabbitmq_exchanges", """{"exchange":"shop"}""").get("type").asString)
        assertEquals("orders", mcp("rabbitmq_queue", """{"queue":"orders"}""").getAsJsonArray("bindings")[1].asJsonObject.get("destination").asString)
        assertEquals(1L, mcp("rabbitmq_overview", "{}").getAsJsonObject("objects").get("queues").asLong)
        assertEquals(0, mcp("rabbitmq_connections", """{"channels":true}""").getAsJsonArray("channels").size())

        assertEquals("The queue \"orders\" is empty.", (session.execute("purge orders") as QueryResult.Message).text)
        assertTrue(rabbit.queues("/").single { it.name == "orders" }.messages == 0L || retry(10) { check(rabbit.queues("/").single { it.name == "orders" }.messages == 0L) } == Unit)
      }
    }
  }

  fun `test Elasticsearch`() {
    if (!DockerSupport.enabled) return
    val name = "restudio-data-elastic"
    val port = freePort()
    cleanup(listOf(name)) {
      docker("run", "-d", "--name", name, "-p", "127.0.0.1:$port:9200", "-e", "discovery.type=single-node",
             "-e", "xpack.security.enabled=false", "-e", "ES_JAVA_OPTS=-Xms512m -Xmx512m", "elasticsearch:9.5.7")
      // The first node does not answer, so the client goes on to the next one.
      val config = ConnectionConfig().apply { kind = DataKind.ELASTICSEARCH; host = "127.0.0.1:${freePort()}, localhost"; this.port = port }
      retry(180) { DataConnector.connect(config, null, null) }.use { session ->
        session.execute("PUT /orders\n{\"mappings\": {\"properties\": {\"customer\": {\"type\": \"keyword\"}, \"total\": {\"type\": \"integer\"}, " +
                        "\"address\": {\"properties\": {\"city\": {\"type\": \"keyword\"}}}}}}")
        session.execute("PUT /orders/_doc/1?refresh=true\n{\"customer\": \"ada\", \"total\": 120, \"address\": {\"city\": \"London\"}}")
        session.execute("PUT /orders/_doc/2?refresh=true\n{\"customer\": \"bob\", \"total\": 30}")
        TreeWalk.check(session)
        IndexScenario.check(session, mapOf("orders" to NodeKind.COLLECTION))

        val orders = session.children(null).single { it.name == "orders" }
        assertTrue(orders.detail, orders.detail!!.startsWith("2 docs"))
        assertEquals(listOf("address" to "object", "address.city" to "keyword", "customer" to "keyword", "total" to "integer"),
                     session.children(orders).map { it.name to it.detail })
        val preview = session.execute(session.previewQuery(orders)!!) as QueryResult.Table
        assertEquals(listOf("_index", "_id", "_score", "customer", "total", "address"), preview.columns)
        assertEquals(2, preview.rows.size)
        val ada = session.execute("GET /orders/_search\n{\"query\": {\"term\": {\"customer\": \"ada\"}}}") as QueryResult.Table
        assertEquals("{\"city\":\"London\"}", ada.rows.single()[5])

        session.applyEdits(ada.editTarget!!, listOf(RowEdit.Update(mapOf("_index" to "orders", "_id" to "1"), mapOf("total" to "99"))))
        session.applyEdits(ada.editTarget, listOf(RowEdit.Delete(mapOf("_index" to "orders", "_id" to "2"))))
        val after = session.execute("GET /orders/_search") as QueryResult.Table
        assertEquals(listOf("99"), after.rows.map { it[4] })

        val cat = session.execute("GET /_cat/indices?format=json") as QueryResult.Table
        assertTrue(cat.rows.any { it.contains("orders") })
        val error = runCatching { session.execute("GET /missing/_search") }.exceptionOrNull()
        assertTrue(error?.message, error?.message?.contains("index_not_found_exception") == true)
        assertEquals(listOf("address", "address.city", "customer", "total"), session.completionModel().tables.single { it.name == "orders" }.columns)
        checkElasticEditors(session)
        checkSourceEditorUi(project, testRootDisposable, config, null, listOf(SourceTab.ELASTIC_INDEX to orders))

        // The MCP tools list the index and give its fields as flat names.
        fun mcp(name: String, json: String) = dev.restudio.data.ai.mcp.McpStoreTools.call(name, session, com.google.gson.JsonParser.parseString(json).asJsonObject).asJsonObject
        val listed = mcp("es_indices", """{"pattern":"ord*"}""").getAsJsonArray("indices").map { it.asJsonObject }
        assertEquals(listOf("orders"), listed.map { it.get("index").asString })
        assertEquals(1L, listed.single().get("documents").asLong)
        val mapped = mcp("es_mapping", """{"index":"orders"}""").getAsJsonArray("fields").associate { it.asJsonObject.get("name").asString to it.asJsonObject.get("type").asString }
        assertEquals(mapOf("address.city" to "keyword", "customer" to "keyword", "total" to "integer"), mapped)
      }
    }
  }

  /** A CA and a server certificate for `localhost` and 127.0.0.1, made with openssl. */
  private fun certificates(dir: Path) {
    fun openssl(vararg args: String) = run(listOf("openssl") + args)
    val d = dir.toString()
    openssl("req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "2", "-subj", "/CN=ReStudio Test CA",
            "-keyout", "$d/ca.key", "-out", "$d/ca.crt")
    openssl("req", "-newkey", "rsa:2048", "-nodes", "-subj", "/CN=localhost", "-keyout", "$d/server.key", "-out", "$d/server.csr")
    Files.writeString(dir.resolve("san.ext"), "subjectAltName=DNS:localhost,IP:127.0.0.1\n")
    openssl("x509", "-req", "-in", "$d/server.csr", "-CA", "$d/ca.crt", "-CAkey", "$d/ca.key", "-CAcreateserial", "-days", "2",
            "-extfile", "$d/san.ext", "-out", "$d/server.crt")
    dir.toFile().listFiles()!!.forEach { it.setReadable(true, false) }
    // A temporary folder is open only to its owner. On Linux, the user of the Redis container must also read it.
    dir.toFile().setReadable(true, false)
    dir.toFile().setExecutable(true, false)
  }

  fun `test TLS for PostgreSQL and Redis`() {
    if (!DockerSupport.enabled) return
    val dir = Files.createTempDirectory("restudio-tls")
    certificates(dir)
    val postgres = "restudio-data-tls-pg"
    val redis = "restudio-data-tls-redis"
    val pgPort = freePort()
    val redisPort = freePort()
    try {
      cleanup(listOf(postgres, redis)) {
        // PostgreSQL wants its key file to belong to its own user, so the container copies the files first.
        docker("run", "-d", "--name", postgres, "-p", "127.0.0.1:$pgPort:5432", "-e", "POSTGRES_PASSWORD=secret", "-v", "$dir:/certs:ro",
               "--entrypoint", "sh", "postgres:17", "-c",
               "cp /certs/server.* /tmp/ && chown postgres /tmp/server.* && chmod 600 /tmp/server.key && " +
               "exec docker-entrypoint.sh postgres -c ssl=on -c ssl_cert_file=/tmp/server.crt -c ssl_key_file=/tmp/server.key")
        docker("run", "-d", "--name", redis, "-p", "127.0.0.1:$redisPort:6379", "-v", "$dir:/certs:ro", "redis:8",
               "redis-server", "--port", "0", "--tls-port", "6379", "--tls-cert-file", "/certs/server.crt",
               "--tls-key-file", "/certs/server.key", "--tls-ca-cert-file", "/certs/ca.crt", "--tls-auth-clients", "no")
        waitForPort(pgPort)
        waitForPort(redisPort)

        val pg = ConnectionConfig().apply { kind = DataKind.POSTGRESQL; host = "localhost"; port = pgPort; user = "postgres" }
        fun pgSsl(config: ConnectionConfig) = DataConnector.connect(config, "secret", null).use {
          (it.execute("SELECT ssl FROM pg_stat_ssl WHERE pid = pg_backend_pid()") as QueryResult.Table).rows.single().single()
        }
        assertEquals("t", retry { pgSsl(pg.copy().also { it.tlsMode = TlsMode.REQUIRE }) })
        assertEquals("t", pgSsl(pg.copy().also { it.tlsMode = TlsMode.VERIFY; it.tlsCaFile = "$dir/ca.crt" }))
        assertEquals("f", pgSsl(pg.copy().also { it.tlsMode = TlsMode.DISABLE }))
        // The test CA is not a system CA, so the check fails without the CA file.
        assertTrue(runCatching { pgSsl(pg.copy().also { it.tlsMode = TlsMode.VERIFY }) }.isFailure)

        val rd = ConnectionConfig().apply { kind = DataKind.REDIS; host = "localhost"; port = redisPort }
        fun ping(config: ConnectionConfig) = DataConnector.connect(config, null, null).use { (it.execute("PING") as QueryResult.Message).text }
        assertEquals("PONG", retry(30) { ping(rd.copy().also { it.tlsMode = TlsMode.REQUIRE }) })
        assertEquals("PONG", ping(rd.copy().also { it.tlsMode = TlsMode.VERIFY; it.tlsCaFile = "$dir/ca.crt" }))
        assertTrue(runCatching { ping(rd.copy().also { it.tlsMode = TlsMode.VERIFY }) }.isFailure)
        assertTrue(runCatching { ping(rd.copy().also { it.tlsMode = TlsMode.DISABLE }) }.isFailure)
      }
    }
    finally {
      dir.toFile().deleteRecursively()
    }
  }

  /** The database and the SSH server are only on a Docker network. Only the jump host has a port on this machine. */
  fun `test SSH jump host`() {
    if (!DockerSupport.enabled) return
    val network = "restudio-data-jump"
    val database = "restudio-data-jump-pg"
    val server = "restudio-data-jump-server"
    val jump = "restudio-data-jump-bastion"
    val jumpPort = freePort()
    val sshd = "apk add --no-cache openssh >/dev/null && ssh-keygen -A && echo root:sshpass | chpasswd && " +
               "exec /usr/sbin/sshd -D -e -o PermitRootLogin=yes -o PasswordAuthentication=yes -o AllowTcpForwarding=yes"
    // Each run makes new SSH servers with new host keys under the same names.
    Files.deleteIfExists(dev.restudio.data.ssh.SshTunnel.knownHostsFile())
    cleanup(listOf(database, server, jump), listOf(network)) {
      docker("network", "create", network)
      docker("run", "-d", "--name", database, "--network", network, "-e", "POSTGRES_PASSWORD=secret", "postgres:17")
      docker("run", "-d", "--name", server, "--network", network, "alpine:3", "sh", "-c", sshd)
      docker("run", "-d", "--name", jump, "--network", network, "-p", "127.0.0.1:$jumpPort:22", "alpine:3", "sh", "-c", sshd)
      val config = ConnectionConfig().apply {
        kind = DataKind.POSTGRESQL; host = database; port = 5432; user = "postgres"
        sshEnabled = true; sshHost = server; sshPort = 22; sshUser = "root"; sshJump = "root@127.0.0.1:$jumpPort"
      }
      retry { DataConnector.connect(config, "secret", "sshpass") }.use { session ->
        assertEquals("1", (session.execute("SELECT 1 AS one") as QueryResult.Table).rows.single().single())
      }
      // The key of the SSH server is stored under its own name, not under the local forward.
      val knownHosts = Files.readString(dev.restudio.data.ssh.SshTunnel.knownHostsFile())
      assertTrue(knownHosts, knownHosts.lines().any { it.startsWith("$server ") })
    }
  }
}
