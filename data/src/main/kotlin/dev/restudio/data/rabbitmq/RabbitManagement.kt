package dev.restudio.data.rabbitmq

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import dev.restudio.data.elastic.ElasticTransport
import dev.restudio.data.grafana.MetricPoint
import dev.restudio.data.grafana.MetricSeries
import java.net.URLEncoder
import java.time.Instant

/** The totals of the overview: the messages in the queues and the message rates of the whole broker. */
data class RabbitOverview(
  val version: String,
  val erlang: String,
  val cluster: String,
  val node: String,
  val ready: Long,
  val unacked: Long,
  val total: Long,
  /** The rates per second: publish, confirm, deliver, redeliver, ack, get. */
  val rates: Map<String, Double>,
  /** The counts: connections, channels, exchanges, queues, consumers. */
  val objects: Map<String, Long>,
  /** The queued messages over the last minutes: ready, unacked and total. */
  val lengths: List<MetricSeries>,
  /** The message rates over the last minutes. */
  val rateSeries: List<MetricSeries>,
  /** The alarms of the nodes, such as the memory or disk alarm. */
  val alarms: List<String>,
)

/** A node of the cluster with the use of its resources, as the overview of the management UI shows it. */
data class RabbitNode(
  val name: String,
  val running: Boolean,
  val memoryUsed: Long,
  val memoryLimit: Long,
  val memoryAlarm: Boolean,
  val diskFree: Long,
  val diskLimit: Long,
  val diskAlarm: Boolean,
  val fdUsed: Long,
  val fdTotal: Long,
  val socketsUsed: Long,
  val socketsTotal: Long,
  val processesUsed: Long,
  val processesTotal: Long,
  val uptimeMillis: Long,
)

/** A row of the queue list: the features are the short marks of the management UI, such as D for durable. */
data class RabbitQueueRow(
  val vhost: String,
  val name: String,
  val type: String,
  val features: List<String>,
  val state: String,
  val ready: Long,
  val unacked: Long,
  val total: Long,
  val incoming: Double,
  val deliver: Double,
  val ack: Double,
  val consumers: Long,
  val policy: String?,
)

data class RabbitExchangeRow(val vhost: String, val name: String, val type: String, val features: List<String>, val rateIn: Double, val rateOut: Double)

data class RabbitBinding(val source: String, val destination: String, val destinationType: String, val routingKey: String, val arguments: String)

/** One exchange in detail: its fields, the bindings from it and to it, and its message rates. */
data class RabbitExchangeDetail(
  val row: RabbitExchangeRow,
  val fields: List<Pair<String, String>>,
  val from: List<RabbitBinding>,
  val to: List<RabbitBinding>,
  val rateSeries: List<MetricSeries>,
)

data class RabbitConsumer(val tag: String, val channel: String, val ackRequired: Boolean, val prefetch: Long, val active: Boolean, val arguments: String)

/** One queue in detail: its fields, its consumers, its bindings and its charts. */
data class RabbitQueueDetail(
  val row: RabbitQueueRow,
  val fields: List<Pair<String, String>>,
  val consumers: List<RabbitConsumer>,
  val bindings: List<RabbitBinding>,
  val lengths: List<MetricSeries>,
  val rateSeries: List<MetricSeries>,
)

/**
 * The reads of the management HTTP API that the views of the IDE need. The charts use the samples of the API: the
 * lengths are values, and the rates come from the sample counters, as the management UI computes them.
 */
class RabbitManagement(private val client: ElasticTransport) {
  private fun get(path: String): JsonElement = client.request("GET", path, null)

  fun overview(): RabbitOverview {
    val json = get("/api/overview?$SAMPLES").asJsonObject
    val totals = json.obj("queue_totals")
    val stats = json.obj("message_stats")
    val objects = json.obj("object_totals")
    val alarms = runCatching { nodes() }.getOrDefault(emptyList()).flatMap { node ->
      listOfNotNull("memory alarm on ${node.name}".takeIf { node.memoryAlarm }, "disk alarm on ${node.name}".takeIf { node.diskAlarm },
                    "${node.name} is not running".takeIf { !node.running })
    }
    return RabbitOverview(json.str("rabbitmq_version"), json.str("erlang_version"), json.str("cluster_name"), json.str("node"),
                          totals.long("messages_ready"), totals.long("messages_unacknowledged"), totals.long("messages"),
                          RATES.associateWith { stats.obj("${it}_details").double("rate") },
                          OBJECTS.associateWith { objects.long(it) },
                          lengths(totals), rates(stats), alarms)
  }

  fun nodes(): List<RabbitNode> = get("/api/nodes").asJsonArray.map { it.asJsonObject }.map { node ->
    RabbitNode(node.str("name"), node.bool("running"), node.long("mem_used"), node.long("mem_limit"), node.bool("mem_alarm"),
               node.long("disk_free"), node.long("disk_free_limit"), node.bool("disk_free_alarm"), node.long("fd_used"), node.long("fd_total"),
               node.long("sockets_used"), node.long("sockets_total"), node.long("proc_used"), node.long("proc_total"), node.long("uptime"))
  }

  fun vhosts(): List<String> = get("/api/vhosts").asJsonArray.map { it.asJsonObject.str("name") }.sorted()

  /** The queues of [vhost], or of all virtual hosts when it is null, whose name contains [filter]. */
  fun queues(vhost: String?, filter: String? = null): List<RabbitQueueRow> {
    val path = if (vhost == null) "/api/queues" else "/api/queues/${encode(vhost)}"
    return get(path).asJsonArray.map { it.asJsonObject }.map(::queueRow)
      .filter { filter.isNullOrBlank() || it.name.contains(filter, ignoreCase = true) }.sortedWith(compareBy({ it.vhost }, { it.name }))
  }

  fun queue(vhost: String, name: String): RabbitQueueDetail {
    val json = get("/api/queues/${encode(vhost)}/${encode(name)}?$SAMPLES").asJsonObject
    val row = queueRow(json)
    val arguments = json.obj("arguments")
    val fields = buildList {
      add("Virtual host" to vhost)
      add("Type" to row.type)
      add("State" to row.state)
      add("Features" to row.features.joinToString(" ").ifEmpty { "-" })
      row.policy?.let { add("Policy" to it) }
      json.str("node").takeIf { it.isNotEmpty() }?.let { add("Node" to it) }
      add("Messages" to "${row.total} total · ${row.ready} ready · ${row.unacked} unacked")
      json.long("message_bytes").takeIf { it > 0 }?.let { add("Message bytes" to it.toString()) }
      add("Consumers" to "${row.consumers}" + (json.get("consumer_capacity")?.takeIf { it is JsonPrimitive }?.asDouble?.let { " · capacity ${(it * 100).toInt()}%" } ?: ""))
      json.long("memory").takeIf { it > 0 }?.let { add("Memory" to "$it bytes") }
      add("Rates" to "in ${rate(row.incoming)} · deliver ${rate(row.deliver)} · ack ${rate(row.ack)}")
      arguments.entrySet().forEach { (key, value) -> add("Argument $key" to value.toString().trim('"')) }
      json.str("idle_since").takeIf { it.isNotEmpty() }?.let { add("Idle since" to it) }
    }
    val consumers = json.getAsJsonArray("consumer_details").orEmpty().map { it.asJsonObject }.map { consumer ->
      RabbitConsumer(consumer.str("consumer_tag"), consumer.obj("channel_details").str("name"), consumer.bool("ack_required"),
                     consumer.long("prefetch_count"), consumer.get("active")?.takeIf { it is JsonPrimitive }?.asBoolean ?: true, consumer.obj("arguments").toString())
    }
    val bindings = get("/api/queues/${encode(vhost)}/${encode(name)}/bindings").asJsonArray.map { binding(it.asJsonObject) }
    return RabbitQueueDetail(row, fields, consumers, bindings, lengths(json), rates(json.obj("message_stats")))
  }

  fun exchanges(vhost: String?): List<RabbitExchangeRow> {
    val path = if (vhost == null) "/api/exchanges" else "/api/exchanges/${encode(vhost)}"
    return get(path).asJsonArray.map { it.asJsonObject }.map { json ->
      val stats = json.obj("message_stats")
      RabbitExchangeRow(json.str("vhost"), json.str("name"), json.str("type"), features(json), stats.obj("publish_in_details").double("rate"),
                        stats.obj("publish_out_details").double("rate"))
    }.sortedWith(compareBy({ it.vhost }, { it.name }))
  }

  /** The bindings whose source is the exchange [name]. */
  fun exchangeBindings(vhost: String, name: String): List<RabbitBinding> =
    get("/api/exchanges/${encode(vhost)}/${encode(name.ifEmpty { RabbitSession.DEFAULT_EXCHANGE })}/bindings/source").asJsonArray.map { binding(it.asJsonObject) }

  fun exchange(vhost: String, name: String): RabbitExchangeDetail {
    val path = "/api/exchanges/${encode(vhost)}/${encode(name.ifEmpty { RabbitSession.DEFAULT_EXCHANGE })}"
    val json = get("$path?$SAMPLES").asJsonObject
    val stats = json.obj("message_stats")
    val row = RabbitExchangeRow(vhost, name, json.str("type"), features(json), stats.obj("publish_in_details").double("rate"),
                                stats.obj("publish_out_details").double("rate"))
    val fields = buildList {
      add("Virtual host" to vhost)
      add("Type" to row.type)
      add("Features" to row.features.joinToString(" ").ifEmpty { "-" })
      json.str("policy").takeIf { it.isNotEmpty() }?.let { add("Policy" to it) }
      add("Rates" to "in ${rate(row.rateIn)} · out ${rate(row.rateOut)}")
      json.obj("arguments").entrySet().forEach { (key, value) -> add("Argument $key" to value.toString().trim('"')) }
    }
    // The default exchange has no bindings in the API: each queue has an implicit binding with its own name.
    val from = if (name.isEmpty()) emptyList() else get("$path/bindings/source").asJsonArray.map { binding(it.asJsonObject) }
    val to = if (name.isEmpty()) emptyList() else get("$path/bindings/destination").asJsonArray.map { binding(it.asJsonObject) }
    return RabbitExchangeDetail(row, fields, from, to, rates(stats, listOf("publish_in", "publish_out")))
  }

  /** Publishes [payload] through the exchange [exchange] and gives true when a queue takes the message. */
  fun publish(vhost: String, exchange: String, routingKey: String, payload: String, headers: Map<String, String> = emptyMap()): Boolean {
    val body = JsonObject().apply {
      add("properties", JsonObject().apply {
        if (headers.isNotEmpty()) add("headers", JsonObject().apply { headers.forEach { (key, value) -> addProperty(key, value) } })
      })
      addProperty("routing_key", routingKey)
      addProperty("payload", payload)
      addProperty("payload_encoding", "string")
    }
    val answer = client.request("POST", "/api/exchanges/${encode(vhost)}/${encode(exchange.ifEmpty { RabbitSession.DEFAULT_EXCHANGE })}/publish", body.toString())
    return (answer as? JsonObject)?.bool("routed") == true
  }

  /** Removes all ready messages of the queue. */
  fun purge(vhost: String, queue: String) {
    client.request("DELETE", "/api/queues/${encode(vhost)}/${encode(queue)}/contents", null)
  }

  fun deleteQueue(vhost: String, queue: String) {
    client.request("DELETE", "/api/queues/${encode(vhost)}/${encode(queue)}", null)
  }

  fun connections(): List<List<String>> = get("/api/connections").asJsonArray.map { it.asJsonObject }.map { json ->
    val client = json.obj("client_properties")
    listOf(json.str("name"), json.str("vhost"), json.str("user"), json.str("state"), if (json.bool("ssl")) "TLS" else "", json.str("protocol"),
           json.long("channels").toString(), client.str("product").ifEmpty { client.str("connection_name") },
           byteRate(json.obj("recv_oct_details").double("rate")), byteRate(json.obj("send_oct_details").double("rate")))
  }

  fun channels(): List<List<String>> = get("/api/channels").asJsonArray.map { it.asJsonObject }.map { json ->
    val stats = json.obj("message_stats")
    val mode = listOfNotNull("C".takeIf { json.bool("confirm") }, "T".takeIf { json.bool("transactional") }).joinToString("")
    listOf(json.str("name"), json.str("vhost"), json.str("user"), mode, json.str("state"), json.long("messages_unconfirmed").toString(),
           json.long("prefetch_count").toString(), json.long("messages_unacknowledged").toString(),
           rate(stats.obj("publish_details").double("rate")), rate(stats.obj("deliver_get_details").double("rate")), rate(stats.obj("ack_details").double("rate")))
  }

  companion object {
    /** The samples of the last ten minutes, one every ten seconds. */
    const val SAMPLES = "lengths_age=600&lengths_incr=10&msg_rates_age=600&msg_rates_incr=10"
    private val RATES = listOf("publish", "confirm", "deliver_get", "redeliver", "ack", "get_empty", "return_unroutable", "drop_unroutable")
    private val OBJECTS = listOf("connections", "channels", "exchanges", "queues", "consumers")
    /** The columns of [connections], as the management UI shows them. */
    val CONNECTION_COLUMNS = listOf("name", "vhost", "user", "state", "TLS", "protocol", "channels", "client", "from client", "to client")
    /** The columns of [channels]. The mode is C for confirm and T for transactional. */
    val CHANNEL_COLUMNS = listOf("channel", "vhost", "user", "mode", "state", "unconfirmed", "prefetch", "unacked", "publish", "deliver/get", "ack")

    fun encode(text: String): String = URLEncoder.encode(text, Charsets.UTF_8).replace("+", "%20")

    fun queueRow(json: JsonObject): RabbitQueueRow {
      val stats = json.obj("message_stats")
      return RabbitQueueRow(json.str("vhost"), json.str("name"), json.str("type").ifEmpty { "classic" }, features(json), json.str("state"),
                            json.long("messages_ready"), json.long("messages_unacknowledged"), json.long("messages"),
                            stats.obj("publish_details").double("rate"), stats.obj("deliver_get_details").double("rate"),
                            stats.obj("ack_details").double("rate"), json.long("consumers"), json.str("policy").ifEmpty { null })
    }

    /** The marks of the management UI: D durable, AD auto-delete, Excl exclusive, I internal, and the main arguments. */
    fun features(json: JsonObject): List<String> = buildList {
      if (json.bool("durable")) add("D")
      if (json.bool("auto_delete")) add("AD")
      if (json.bool("exclusive")) add("Excl")
      if (json.bool("internal")) add("I")
      val arguments = json.obj("arguments")
      mapOf("x-message-ttl" to "TTL", "x-expires" to "Exp", "x-max-length" to "Lim", "x-max-length-bytes" to "Lim B", "x-dead-letter-exchange" to "DLX",
            "x-dead-letter-routing-key" to "DLK", "x-max-priority" to "Pri", "x-single-active-consumer" to "SAC", "x-queue-mode" to "Lazy")
        .forEach { (key, mark) -> if (arguments.has(key)) add(mark) }
    }

    private fun binding(json: JsonObject) = RabbitBinding(json.str("source").ifEmpty { RabbitSession.DEFAULT_EXCHANGE }, json.str("destination"),
                                                          json.str("destination_type"), json.str("routing_key"), json.obj("arguments").toString())

    /** The queued messages from the samples: ready, unacked and total. */
    fun lengths(json: JsonObject): List<MetricSeries> = listOf("messages_ready" to "ready", "messages_unacknowledged" to "unacked", "messages" to "total").mapNotNull { (field, name) ->
      samples(json.obj("${field}_details"))?.let { points -> MetricSeries(mapOf("__name__" to name), points) }
    }

    /** The message rates from the counters of the samples, per second. */
    fun rates(stats: JsonObject, names: List<String> = listOf("publish", "deliver_get", "ack", "redeliver", "confirm")): List<MetricSeries> = names.mapNotNull { name ->
      val counters = samples(stats.obj("${name}_details")) ?: return@mapNotNull null
      val points = counters.zipWithNext { earlier, later ->
        val seconds = (later.time.toEpochMilli() - earlier.time.toEpochMilli()) / 1000.0
        MetricPoint(later.time, if (seconds > 0) ((later.value - earlier.value) / seconds).coerceAtLeast(0.0) else 0.0)
      }
      points.takeIf { it.isNotEmpty() }?.let { MetricSeries(mapOf("__name__" to name.replace("deliver_get", "deliver/get").replace('_', ' ')), it) }
    }

    /** The samples of a details object, oldest first. */
    private fun samples(details: JsonObject): List<MetricPoint>? = details.getAsJsonArray("samples")?.map { it.asJsonObject }?.map { sample ->
      MetricPoint(Instant.ofEpochMilli(sample.long("timestamp")), sample.double("sample"))
    }?.sortedBy { it.time }?.takeIf { it.isNotEmpty() }

    /** A traffic rate in bytes per second, with binary units as in the management UI. */
    fun byteRate(bytes: Double): String = when {
      bytes >= 1 shl 20 -> String.format(java.util.Locale.ROOT, "%.1f MiB/s", bytes / (1 shl 20))
      bytes >= 1 shl 10 -> String.format(java.util.Locale.ROOT, "%.1f KiB/s", bytes / (1 shl 10))
      else -> String.format(java.util.Locale.ROOT, "%.0f B/s", bytes)
    }

    fun rate(value: Double, unit: String = "/s"): String = dev.restudio.data.grafana.ui.MetricChart.format(value) + unit

    private fun JsonObject.obj(name: String): JsonObject = get(name) as? JsonObject ?: JsonObject()
    private fun JsonObject.str(name: String): String = (get(name) as? JsonPrimitive)?.asString.orEmpty()
    private fun JsonObject.long(name: String): Long = (get(name) as? JsonPrimitive)?.let { runCatching { it.asLong }.getOrNull() } ?: 0
    private fun JsonObject.double(name: String): Double = (get(name) as? JsonPrimitive)?.let { runCatching { it.asDouble }.getOrNull() } ?: 0.0
    private fun JsonObject.bool(name: String): Boolean = (get(name) as? JsonPrimitive)?.let { runCatching { it.asBoolean }.getOrNull() } ?: false
    private fun JsonArray?.orEmpty(): List<JsonElement> = this?.toList().orEmpty()
  }
}
