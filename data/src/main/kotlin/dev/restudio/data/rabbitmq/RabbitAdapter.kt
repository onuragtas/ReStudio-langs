package dev.restudio.data.rabbitmq

import com.google.gson.JsonObject
import dev.restudio.data.DataBundle
import dev.restudio.data.api.CompletionModel
import dev.restudio.data.api.DataAdapter
import dev.restudio.data.api.DataNode
import dev.restudio.data.api.DataSession
import dev.restudio.data.api.NodeKind
import dev.restudio.data.api.QueryResult
import dev.restudio.data.elastic.ElasticAdapter
import dev.restudio.data.elastic.ElasticClient
import dev.restudio.data.kafka.KafkaCommand
import dev.restudio.data.model.ConnectionConfig
import java.net.URLEncoder

/**
 * Connects to RabbitMQ through the HTTP API of its management plugin. The host field takes a host name or the URL of
 * the management UI. The database field is the virtual host of the console. Empty means "/".
 */
class RabbitAdapter : DataAdapter {
  override fun connect(config: ConnectionConfig, password: String?): DataSession {
    val bases = ElasticAdapter.bases(config).map { it.removeSuffix("/api") }
    val client = ElasticClient(bases, ElasticAdapter.authorization(config.user.ifEmpty { "guest" }, password ?: "guest"), config.tlsMode, config.tlsCaFile,
                              // RabbitMQ answers a purge without a body, and gives 406 for it with "Accept: application/json".
                              mapOf("Accept" to "*/*"))
    val overview = client.request("GET", "/api/overview", null).asJsonObject
    return RabbitSession(client, overview.get("rabbitmq_version")?.asString.orEmpty(), config.database.trim().ifEmpty { "/" })
  }
}

/**
 * The tree shows the virtual hosts with their queues and exchanges. The console takes one command on each line:
 *
 * ```
 * queues
 * peek orders --count 5
 * publish amq.default orders "{\"id\": 1}"
 * purge orders
 * ```
 *
 * `peek` takes the messages and puts them back into the queue, as the "Get messages" button of the management UI. Then
 * RabbitMQ marks them as redelivered.
 */
class RabbitSession(private val client: ElasticClient, val version: String, private val defaultVhost: String) : DataSession {
  /** The virtual host of the console. */
  val consoleVhost: String get() = defaultVhost

  /** The reads and the changes of the views, as the management UI makes them. */
  val management = RabbitManagement(client)

  override val consoleExtension: String = "rabbitmq"

  override fun children(parent: DataNode?): List<DataNode> = when {
    parent == null -> listOf(
      DataNode(NodeKind.VIEW, DataBundle.message("rabbit.node.overview"), mapOf(FOLDER to OVERVIEW), detail = version, leaf = true),
      DataNode(NodeKind.VIEW, DataBundle.message("rabbit.node.connections"), mapOf(FOLDER to CONNECTIONS), leaf = true),
      DataNode(NodeKind.VIEW, DataBundle.message("rabbit.node.channels"), mapOf(FOLDER to CHANNELS), leaf = true),
    ) + vhosts().map { DataNode(NodeKind.DATABASE, it, mapOf(VHOST to it), detail = if (it == defaultVhost) DataBundle.message("rabbit.console.vhost") else null) }
    // The folders of a virtual host are views too: a double-click opens the list of the management UI.
    parent.kind == NodeKind.DATABASE -> listOf(
      DataNode(NodeKind.VIEW, DataBundle.message("rabbit.node.queues"), parent.path + (FOLDER to QUEUES)),
      DataNode(NodeKind.VIEW, DataBundle.message("rabbit.node.exchanges"), parent.path + (FOLDER to EXCHANGES)),
    )
    parent.path[FOLDER] == QUEUES -> queues(parent.path.getValue(VHOST)).map { queue ->
      DataNode(NodeKind.COLLECTION, queue.name, parent.path - FOLDER + (QUEUE to queue.name),
               detail = DataBundle.message("rabbit.queue.detail", queue.messages, queue.consumers), leaf = true)
    }
    parent.path[FOLDER] == EXCHANGES -> exchanges(parent.path.getValue(VHOST)).map { (name, type) ->
      DataNode(NodeKind.VIEW, name.ifEmpty { DEFAULT_EXCHANGE }, parent.path - FOLDER + (EXCHANGE to name), detail = type, leaf = true)
    }
    else -> emptyList()
  }

  override fun previewQuery(node: DataNode): String? {
    val queue = node.path[QUEUE] ?: return null
    val vhost = node.path[VHOST]?.takeIf { it != defaultVhost }?.let { " --vhost ${quote(it)}" }.orEmpty()
    return "peek ${quote(queue)} --count $PREVIEW_COUNT$vhost"
  }

  override fun completionModel(): CompletionModel =
    CompletionModel(tables = queues(defaultVhost).map { CompletionModel.TableInfo(null, it.name, emptyList()) }, keywords = NAMES)

  override fun execute(text: String): QueryResult {
    val start = System.nanoTime()
    fun millis() = (System.nanoTime() - start) / 1_000_000
    val command = KafkaCommand.parse(text)
    val vhost = command.option("vhost") ?: defaultVhost
    return when (command.name) {
      "overview" -> {
        val overview = client.request("GET", "/api/overview", null).asJsonObject
        val totals = overview.getAsJsonObject("queue_totals")
        val objects = overview.getAsJsonObject("object_totals")
        val rows = listOf(
          listOf("version", version),
          listOf("cluster", overview.text("cluster_name")),
          listOf("messages", totals?.text("messages")),
          listOf("ready", totals?.text("messages_ready")),
          listOf("unacknowledged", totals?.text("messages_unacknowledged")),
          listOf("queues", objects?.text("queues")),
          listOf("connections", objects?.text("connections")),
          listOf("consumers", objects?.text("consumers")),
        )
        QueryResult.Table(listOf("name", "value"), rows, false, millis())
      }
      "vhosts" -> QueryResult.Table(listOf("vhost"), vhosts().map { listOf(it) }, false, millis())
      "queues" -> {
        val rows = queues(vhost).map { listOf(it.name, it.type, it.state, it.messages.toString(), it.ready.toString(), it.unacked.toString(), it.consumers.toString()) }
        QueryResult.Table(listOf("queue", "type", "state", "messages", "ready", "unacked", "consumers"), rows, false, millis())
      }
      "exchanges" -> QueryResult.Table(listOf("exchange", "type"), exchanges(vhost).map { (name, type) -> listOf(name.ifEmpty { DEFAULT_EXCHANGE }, type) }, false, millis())
      "bindings" -> {
        val rows = client.request("GET", "/api/queues/${path(vhost)}/${path(command.argument(0))}/bindings", null).asJsonArray.map { it.asJsonObject }.map {
          listOf(it.text("source")?.ifEmpty { DEFAULT_EXCHANGE }, it.text("routing_key"), it.get("arguments")?.toString())
        }
        QueryResult.Table(listOf("exchange", "routing key", "arguments"), rows, false, millis())
      }
      "connections" -> {
        val rows = client.request("GET", "/api/connections", null).asJsonArray.map { it.asJsonObject }.map {
          listOf(it.text("name"), it.text("user"), it.text("vhost"), it.text("state"), it.text("channels"))
        }
        QueryResult.Table(listOf("connection", "user", "vhost", "state", "channels"), rows, false, millis())
      }
      "peek" -> {
        val messages = peek(vhost, command.argument(0), command.option("count")?.toIntOrNull() ?: PREVIEW_COUNT)
        val rows = messages.map { listOf(it.exchange, it.routingKey, it.redelivered.toString(), it.payload, it.properties) }
        QueryResult.Table(listOf("exchange", "routing key", "redelivered", "payload", "properties"), rows, false, millis())
      }
      "publish" -> {
        val exchange = command.argument(0).takeIf { it != DEFAULT_EXCHANGE }.orEmpty()
        val headers = JsonObject().apply {
          command.options("header").forEach { addProperty(it.substringBefore('='), it.substringAfter('=', "")) }
        }
        val body = JsonObject().apply {
          add("properties", JsonObject().apply { if (headers.size() > 0) add("headers", headers) })
          addProperty("routing_key", command.argument(1))
          addProperty("payload", command.argument(2))
          addProperty("payload_encoding", "string")
        }
        val routed = client.request("POST", "/api/exchanges/${path(vhost)}/${path(exchange.ifEmpty { DEFAULT_EXCHANGE })}/publish", body.toString())
          .asJsonObject.get("routed")?.asBoolean == true
        QueryResult.Message(DataBundle.message(if (routed) "rabbit.published" else "rabbit.not.routed"), millis())
      }
      "purge" -> {
        client.request("DELETE", "/api/queues/${path(vhost)}/${path(command.argument(0))}/contents", null)
        QueryResult.Message(DataBundle.message("rabbit.purged", command.argument(0)), millis())
      }
      else -> throw IllegalArgumentException(DataBundle.message("rabbit.error.command", command.name))
    }
  }

  fun vhosts(): List<String> = client.request("GET", "/api/vhosts", null).asJsonArray.map { it.asJsonObject.get("name").asString }.sorted()

  fun queues(vhost: String): List<RabbitQueue> =
    client.request("GET", "/api/queues/${path(vhost)}", null).asJsonArray.map { it.asJsonObject }.map {
      RabbitQueue(it.get("name").asString, vhost, it.text("type") ?: "classic", it.text("state") ?: "",
                  it.long("messages"), it.long("messages_ready"), it.long("messages_unacknowledged"), it.long("consumers"))
    }.sortedBy { it.name }

  /** The name and the type of each exchange of [vhost]. The default exchange has an empty name. */
  fun exchanges(vhost: String): List<Pair<String, String>> =
    client.request("GET", "/api/exchanges/${path(vhost)}", null).asJsonArray.map { it.asJsonObject }.map { it.get("name").asString to (it.text("type") ?: "") }

  /** Takes up to [count] messages of [queue] and puts them back. RabbitMQ then marks them as redelivered. */
  fun peek(vhost: String, queue: String, count: Int): List<RabbitMessage> {
    val body = JsonObject().apply {
      addProperty("count", count.coerceIn(1, MAX_PEEK))
      addProperty("ackmode", "ack_requeue_true")
      addProperty("encoding", "auto")
    }
    return client.request("POST", "/api/queues/${path(vhost)}/${path(queue)}/get", body.toString()).asJsonArray.map { it.asJsonObject }.map {
      val encoding = it.text("payload_encoding")
      val payload = it.text("payload").orEmpty()
      RabbitMessage(it.text("exchange")?.ifEmpty { DEFAULT_EXCHANGE }, it.text("routing_key"), it.get("redelivered")?.asBoolean == true,
                    if (encoding == "base64") "base64:$payload" else payload,
                    // RabbitMQ gives [] for a message without properties.
                    (it.get("properties") as? JsonObject)?.takeIf { properties -> properties.size() > 0 }?.toString())
    }
  }

  override fun cancel() = client.cancel()

  override fun close() = Unit

  companion object {
    const val VHOST = "vhost"
    const val QUEUE = "queue"
    const val EXCHANGE = "exchange"
    /** The path key of the views: [OVERVIEW], [CONNECTIONS], [CHANNELS], [QUEUES] or [EXCHANGES]. */
    const val FOLDER = "rabbitFolder"
    const val OVERVIEW = "overview"
    const val CONNECTIONS = "connections"
    const val CHANNELS = "channels"
    const val QUEUES = "queues"
    const val EXCHANGES = "exchanges"
    const val DEFAULT_EXCHANGE = "amq.default"
    private const val PREVIEW_COUNT = 10
    const val MAX_PEEK = 100
    val NAMES = listOf("overview", "vhosts", "queues", "exchanges", "bindings", "connections", "peek", "publish", "purge")
    val READS = setOf("overview", "vhosts", "queues", "exchanges", "bindings", "connections", "peek")
    val OPTIONS = listOf("--vhost", "--count", "--header")

    private fun path(text: String) = URLEncoder.encode(text, Charsets.UTF_8).replace("+", "%20")

    private fun quote(text: String) = if (text.any { it.isWhitespace() || it == '"' }) "\"" + text.replace("\"", "\\\"") + "\"" else text

    private fun JsonObject.text(name: String): String? = get(name)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString

    private fun JsonObject.long(name: String): Long = get(name)?.takeIf { !it.isJsonNull }?.asLong ?: 0
  }
}

data class RabbitQueue(val name: String, val vhost: String, val type: String, val state: String,
                       val messages: Long, val ready: Long, val unacked: Long, val consumers: Long)

data class RabbitMessage(val exchange: String?, val routingKey: String?, val redelivered: Boolean, val payload: String, val properties: String?)
