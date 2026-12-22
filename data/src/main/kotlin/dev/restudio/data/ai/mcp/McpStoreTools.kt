package dev.restudio.data.ai.mcp

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import dev.restudio.data.api.DataSession
import dev.restudio.data.api.QueryResult
import dev.restudio.data.elastic.ElasticSession
import dev.restudio.data.graylog.GraylogSession
import dev.restudio.data.kafka.KafkaBrowse
import dev.restudio.data.kafka.KafkaData
import dev.restudio.data.kafka.KafkaSession
import dev.restudio.data.kafka.KafkaStart
import dev.restudio.data.rabbitmq.RabbitSession
import dev.restudio.data.redis.RedisKeyData
import dev.restudio.data.redis.RedisSession
import java.util.Base64
import java.util.concurrent.TimeUnit
import org.apache.kafka.clients.admin.ListTopicsOptions
import org.apache.kafka.clients.admin.OffsetSpec
import org.apache.kafka.common.TopicPartition

/**
 * The MCP tools of Redis and Kafka. They only read: the keys and their values, the topics, the messages and the lag of
 * the consumer groups. A Kafka read uses no consumer group, so it commits no offset. A long value is cut, unless the
 * call asks for full values.
 */
object McpStoreTools {
  const val MAX_VALUE_TEXT = 2000
  private const val DEFAULT_KEYS = 100
  private const val MAX_KEYS = 1000
  private const val DEFAULT_ITEMS = 100
  private const val MAX_ITEMS = 1000
  private const val DEFAULT_MESSAGES = 20
  private const val MAX_MESSAGES = 200
  private const val MAX_FULL = 20
  private const val MAX_WIDGET_ROWS = 100
  private const val TIMEOUT = 30L

  val REDIS = setOf("redis_scan_keys", "redis_read_key")
  val KAFKA = setOf("kafka_topics", "kafka_consume", "kafka_groups", "kafka_group")
  val ELASTIC = setOf("es_indices", "es_mapping", "rabbitmq_queues", "graylog_dashboards")
  val RABBIT = setOf("rabbitmq_queues", "rabbitmq_peek", "rabbitmq_overview", "rabbitmq_queue", "rabbitmq_exchanges", "rabbitmq_connections")
  val GRAYLOG = setOf("graylog_dashboards", "graylog_dashboard")
  val ALL = REDIS + KAFKA + ELASTIC + RABBIT + GRAYLOG
  private const val MAX_INDICES = 500
  private const val MAX_FIELDS = 2000

  /** The tools that give only names and counts, not stored values. */
  val NAME_TOOLS = setOf("redis_scan_keys", "kafka_topics", "kafka_groups", "kafka_group", "es_indices", "es_mapping", "rabbitmq_queues", "rabbitmq_overview",
                         "rabbitmq_queue", "rabbitmq_exchanges", "rabbitmq_connections")

  fun definitions(tool: (String, String, JsonObject, Array<String>) -> JsonObject): List<JsonObject> {
    val redis = string("The id or the name of a Redis connection.")
    val kafka = string("The id or the name of a Kafka connection.")
    val graylog = string("The id or the name of a Graylog connection.")
    val rabbit = string("The id or the name of a RabbitMQ connection.")
    val elastic = string("The id or the name of an Elasticsearch, OpenSearch or Kibana connection.")
    val database = integer("The Redis database number. The default is the database of the connection.")
    val full = JsonObject().apply {
      addProperty("type", "boolean")
      addProperty("description", "Gives the long values in full. Then the limit is at most $MAX_FULL.")
    }
    return listOf(
      tool("redis_scan_keys", "Finds Redis keys that match a glob pattern with SCAN, with their types and memory. It never uses KEYS.",
           props("connection" to redis, "pattern" to string("A glob such as user:* or *session*. The default is *."), "database" to database,
                 "limit" to integer("The number of keys. The default is $DEFAULT_KEYS, the maximum $MAX_KEYS.")),
           arrayOf("connection")),
      tool("redis_read_key", "Reads one Redis key: its type, TTL, size and value. A hash, list, set, sorted set or stream comes in pages. " +
           "A long value is cut at $MAX_VALUE_TEXT characters, and a binary value comes as base64.",
           props("connection" to redis, "key" to string("The key."), "database" to database,
                 "limit" to integer("The items of a collection. The default is $DEFAULT_ITEMS, the maximum $MAX_ITEMS."),
                 "cursor" to string("The cursor of the last answer, for the next page."),
                 "match" to string("A glob for the fields of a hash or the members of a set or sorted set."),
                 "full_values" to full),
           arrayOf("connection", "key")),
      tool("kafka_topics", "Lists the Kafka topics with their partitions and the number of messages that the brokers keep.",
           props("connection" to kafka, "internal" to JsonObject().apply {
             addProperty("type", "boolean")
             addProperty("description", "Also lists the internal topics, such as __consumer_offsets.")
           }),
           arrayOf("connection")),
      tool("kafka_consume", "Reads messages of a Kafka topic without a consumer group, so no offset changes. " +
           "A long value is cut at $MAX_VALUE_TEXT characters.",
           props("connection" to kafka, "topic" to string("The topic."),
                 "start" to string("latest (the default: the newest messages), beginning, offset or time."),
                 "offset" to integer("The first offset, with start offset."),
                 "time" to string("The first time, with start time: an ISO time such as 2026-12-18T09:30:00Z."),
                 "partition" to integer("Reads only this partition. The default is all partitions."),
                 "limit" to integer("The number of messages. The default is $DEFAULT_MESSAGES, the maximum $MAX_MESSAGES."),
                 "full_values" to full),
           arrayOf("connection", "topic")),
      tool("kafka_groups", "Lists the Kafka consumer groups and their states.", props("connection" to kafka), arrayOf("connection")),
      tool("kafka_group", "Describes a Kafka consumer group: its state, members, and the committed offset, end offset and lag of each partition.",
           props("connection" to kafka, "group" to string("The group id.")),
           arrayOf("connection", "group")),
      tool("es_indices", "Lists the Elasticsearch or OpenSearch indices with their health, document count and size, and the data streams and aliases. " +
           "A Kibana connection works when its console proxy is on.",
           props("connection" to elastic, "pattern" to string("An index pattern such as logs-*. The default is all."),
                 "hidden" to JsonObject().apply {
                   addProperty("type", "boolean")
                   addProperty("description", "Also lists the hidden and system indices, whose names start with a dot.")
                 }),
           arrayOf("connection")),
      tool("es_mapping", "Gives the fields of an index or a pattern with their types, as flat names such as user.address.city. " +
           "A field with other types in other indices shows all its types.",
           props("connection" to elastic, "index" to string("An index, an alias, a data stream or a pattern.")),
           arrayOf("connection", "index")),
      tool("graylog_dashboards", "Lists the Graylog dashboards with their ids and descriptions.", props("connection" to graylog), arrayOf("connection")),
      tool("graylog_dashboard", "Runs a Graylog dashboard and gives each widget as a table: the group values and the series, such as " +
           "count() or avg(took_ms). A message table widget gives its newest messages. A long table is cut at $MAX_WIDGET_ROWS rows.",
           props("connection" to graylog, "dashboard" to string("The id or the title of the dashboard."),
                 "last" to string("One time range for all widgets, such as 15m, 1h or 7d. Without it, each widget uses its own range.")),
           arrayOf("connection", "dashboard")),
      tool("rabbitmq_queues", "Lists the RabbitMQ queues of a virtual host with their messages (ready and unacknowledged) and consumers.",
           props("connection" to rabbit, "vhost" to string("The virtual host. The default is the virtual host of the connection, or /."),
                 "pattern" to string("A glob for the queue names, such as order*.")),
           arrayOf("connection")),
      tool("rabbitmq_peek", "Reads the first messages of a RabbitMQ queue and puts them back, as the \"Get messages\" button of the " +
           "management UI. RabbitMQ then marks them as redelivered. A long payload is cut at $MAX_VALUE_TEXT characters.",
           props("connection" to rabbit, "queue" to string("The queue."), "vhost" to string("The virtual host."),
                 "count" to integer("The number of messages. The default is 10, the maximum ${dev.restudio.data.rabbitmq.RabbitSession.MAX_PEEK}."),
                 "full_values" to full),
           arrayOf("connection", "queue")),
      tool("rabbitmq_overview", "Gives the overview of a RabbitMQ broker as the management UI shows it: the queued messages (ready, unacknowledged, " +
           "total), the message rates per second, the counts of connections, channels, exchanges, queues and consumers, the alarms, and the " +
           "nodes with their memory, disk, file descriptors, sockets and processes.",
           props("connection" to rabbit), arrayOf("connection")),
      tool("rabbitmq_queue", "Describes one RabbitMQ queue: its type, state, features (such as durable, TTL or dead-letter exchange), arguments " +
           "and policy, its messages, the rates of the last ten minutes (incoming, deliver/get, ack), its consumers with their prefetch, and " +
           "its bindings. It reads no message.",
           props("connection" to rabbit, "queue" to string("The queue."), "vhost" to string("The virtual host.")),
           arrayOf("connection", "queue")),
      tool("rabbitmq_exchanges", "Lists the RabbitMQ exchanges of a virtual host with their types and rates. With exchange, it gives the bindings " +
           "from that exchange and to it.",
           props("connection" to rabbit, "vhost" to string("The virtual host."), "exchange" to string("One exchange, for its bindings.")),
           arrayOf("connection")),
      tool("rabbitmq_connections", "Lists the client connections of a RabbitMQ broker (user, virtual host, state, client, channels, traffic), " +
           "or with channels true the channels (mode, prefetch, unacknowledged and unconfirmed messages, rates).",
           props("connection" to rabbit, "channels" to JsonObject().apply {
             addProperty("type", "boolean")
             addProperty("description", "Lists the channels instead of the connections.")
           }),
           arrayOf("connection")),
    )
  }

  fun call(name: String, session: DataSession, arguments: JsonObject): JsonElement = when (name) {
    in REDIS -> redis(name, session as? RedisSession ?: throw McpToolError("$name needs a Redis connection."), arguments)
    in KAFKA -> kafka(name, session as? KafkaSession ?: throw McpToolError("$name needs a Kafka connection."), arguments)
    in GRAYLOG -> graylog(name, session as? GraylogSession ?: throw McpToolError("$name needs a Graylog connection."), arguments)
    in RABBIT -> rabbit(name, session as? RabbitSession ?: throw McpToolError("$name needs a RabbitMQ connection."), arguments)
    in ELASTIC -> elastic(name, session as? ElasticSession ?: throw McpToolError("$name needs an Elasticsearch connection."), arguments)
    else -> throw McpToolError("Unknown tool: $name")
  }

  private fun redis(name: String, connection: RedisSession, arguments: JsonObject): JsonElement {
    val session = arguments.get("database")?.asInt?.let(connection::database) ?: connection
    return when (name) {
      "redis_scan_keys" -> {
        val limit = (arguments.get("limit")?.asInt ?: DEFAULT_KEYS).coerceIn(1, MAX_KEYS)
        val keys = session.scanKeys(text(arguments, "pattern") ?: "*", limit + 1)
        val shown = keys.take(limit)
        JsonObject().apply {
          add("keys", JsonArray().apply {
            shown.zip(session.typesAndMemory(shown)).forEach { (key, info) ->
              add(JsonObject().apply {
                addProperty("key", key)
                addProperty("type", info.first)
                info.second?.let { addProperty("memory", it) }
              })
            }
          })
          addProperty("truncated", keys.size > limit)
        }
      }
      else -> {
        val key = text(arguments, "key") ?: throw McpToolError("key is required.")
        val full = arguments.get("full_values")?.asBoolean == true
        val limit = (arguments.get("limit")?.asInt ?: DEFAULT_ITEMS).coerceIn(1, if (full) MAX_FULL else MAX_ITEMS)
        val data = RedisKeyData(session, key)
        val info = runCatching { data.info() }.getOrElse { throw McpToolError("No key \"$key\".") }
        JsonObject().apply {
          addProperty("key", key)
          addProperty("type", info.type)
          addProperty("ttl", info.ttl)
          addProperty("size", info.size)
          info.memory?.let { addProperty("memory", it) }
          if (info.type == "string" || info.type == RedisSession.JSON_TYPE) {
            value(this, "value", data.value(info.type), full)
          }
          else {
            val page = data.page(info.type, text(arguments, "cursor") ?: "0", text(arguments, "match"), limit)
            add("items", JsonArray().apply {
              for (item in page.items) {
                add(JsonObject().apply {
                  item.id?.let { addProperty("id", it) }
                  item.score?.let { addProperty("score", it) }
                  if (item.fields.isNotEmpty()) add("fields", JsonObject().apply { item.fields.forEach { (field, bytes) -> value(this, field, bytes, full) } })
                  else value(this, "value", item.value, full)
                })
              }
            })
            page.next?.let { addProperty("cursor", it) }
          }
        }
      }
    }
  }

  private fun kafka(name: String, session: KafkaSession, arguments: JsonObject): JsonElement {
    val admin = session.admin
    return when (name) {
      "kafka_topics" -> {
        val internal = arguments.get("internal")?.asBoolean == true
        val names = admin.listTopics(ListTopicsOptions().listInternal(internal)).names().get(TIMEOUT, TimeUnit.SECONDS).sorted()
        val descriptions = admin.describeTopics(names).allTopicNames().get(TIMEOUT, TimeUnit.SECONDS)
        val partitions = descriptions.values.flatMap { topic -> topic.partitions().map { TopicPartition(topic.name(), it.partition()) } }
        val earliest = session.offsets(partitions, OffsetSpec.earliest())
        val latest = session.offsets(partitions, OffsetSpec.latest())
        JsonObject().apply {
          add("topics", JsonArray().apply {
            for (topic in names) {
              val parts = partitions.filter { it.topic() == topic }
              add(JsonObject().apply {
                addProperty("topic", topic)
                addProperty("partitions", parts.size)
                addProperty("messages", parts.sumOf { (latest[it] ?: 0) - (earliest[it] ?: 0) })
              })
            }
          })
        }
      }
      "kafka_consume" -> {
        val topic = text(arguments, "topic") ?: throw McpToolError("topic is required.")
        val full = arguments.get("full_values")?.asBoolean == true
        val limit = (arguments.get("limit")?.asInt ?: DEFAULT_MESSAGES).coerceIn(1, if (full) MAX_FULL else MAX_MESSAGES)
        val start = when (text(arguments, "start")?.lowercase()) {
          null, "latest" -> KafkaStart.LATEST
          "beginning" -> KafkaStart.BEGINNING
          "offset" -> KafkaStart.OFFSET
          "time" -> KafkaStart.TIMESTAMP
          else -> throw McpToolError("start is latest, beginning, offset or time.")
        }
        val browse = KafkaBrowse(topic, start, limit, arguments.get("partition")?.asInt, arguments.get("offset")?.asLong, text(arguments, "time"))
        val table = KafkaData(session).browse(browse)
        JsonObject().apply {
          add("messages", JsonArray().apply {
            for (row in table.rows) {
              add(JsonObject().apply {
                table.columns.zip(row).forEach { (column, cell) ->
                  when {
                    cell == null -> Unit
                    column == "partition" || column == "offset" -> addProperty(column, cell.toLong())
                    else -> addProperty(column, if (full) cell else cut(cell))
                  }
                }
              })
            }
          })
          addProperty("truncated", table.truncated)
        }
      }
      "kafka_groups" -> {
        val table = session.execute("groups") as QueryResult.Table
        JsonObject().apply {
          add("groups", JsonArray().apply {
            table.rows.forEach { row -> add(JsonObject().apply { addProperty("group", row[0]); row[1]?.let { addProperty("state", it) } }) }
          })
        }
      }
      else -> {
        val id = text(arguments, "group") ?: throw McpToolError("group is required.")
        val group = runCatching { KafkaData(session).group(id) }.getOrElse { throw McpToolError("No consumer group \"$id\": ${it.message}") }
        JsonObject().apply {
          addProperty("group", group.id)
          addProperty("state", group.state)
          addProperty("coordinator", group.coordinator)
          add("members", JsonArray().apply {
            group.members.forEach { member ->
              add(JsonObject().apply {
                addProperty("client_id", member.clientId)
                addProperty("host", member.host)
                addProperty("partitions", member.partitions)
              })
            }
          })
          add("partitions", JsonArray().apply {
            group.lag.forEach { row ->
              add(JsonObject().apply {
                addProperty("topic", row[0])
                addProperty("partition", row[1]?.toLongOrNull())
                addProperty("committed", row[2]?.toLongOrNull())
                addProperty("end", row[3]?.toLongOrNull())
                addProperty("lag", row[4]?.toLongOrNull())
              })
            }
          })
          addProperty("total_lag", group.lag.sumOf { it[4]?.toLongOrNull() ?: 0 })
        }
      }
    }
  }

  private fun elastic(name: String, session: ElasticSession, arguments: JsonObject): JsonElement {
    val client = session.client
    fun path(text: String) = java.net.URLEncoder.encode(text, Charsets.UTF_8).replace("+", "%20").replace("%2A", "*").replace("%2C", ",")
    return when (name) {
      "es_indices" -> {
        val pattern = text(arguments, "pattern") ?: "*"
        val hidden = arguments.get("hidden")?.asBoolean == true
        val expand = if (hidden) "all" else "open"
        val indices = client.request("GET", "/_cat/indices/${path(pattern)}?format=json&bytes=b&s=index&expand_wildcards=$expand&h=index,health,status,docs.count,store.size,pri,rep", null)
          .asJsonArray.map { it.asJsonObject }.filter { hidden || !it.get("index").asString.startsWith(".") }
        val streams = runCatching { client.request("GET", "/_data_stream/${path(pattern)}", null).asJsonObject.getAsJsonArray("data_streams") }.getOrNull()
        val aliases = runCatching { client.request("GET", "/_cat/aliases/${path(pattern)}?format=json&h=alias,index", null).asJsonArray }.getOrNull()
        JsonObject().apply {
          add("indices", JsonArray().apply {
            indices.take(MAX_INDICES).forEach { index ->
              add(JsonObject().apply {
                addProperty("index", index.get("index").asString)
                index.get("health")?.takeIf { !it.isJsonNull }?.let { addProperty("health", it.asString) }
                index.get("status")?.takeIf { !it.isJsonNull }?.let { addProperty("status", it.asString) }
                index.get("docs.count")?.takeIf { !it.isJsonNull }?.asString?.toLongOrNull()?.let { addProperty("documents", it) }
                index.get("store.size")?.takeIf { !it.isJsonNull }?.asString?.toLongOrNull()?.let { addProperty("bytes", it) }
                index.get("pri")?.takeIf { !it.isJsonNull }?.asString?.toIntOrNull()?.let { addProperty("shards", it) }
                index.get("rep")?.takeIf { !it.isJsonNull }?.asString?.toIntOrNull()?.let { addProperty("replicas", it) }
              })
            }
          })
          addProperty("truncated", indices.size > MAX_INDICES)
          streams?.let { list ->
            add("data_streams", JsonArray().apply {
              list.map { it.asJsonObject }.filter { hidden || !it.get("name").asString.startsWith(".") }.forEach { stream ->
                add(JsonObject().apply {
                  addProperty("name", stream.get("name").asString)
                  stream.get("status")?.let { addProperty("health", it.asString.lowercase()) }
                  stream.getAsJsonArray("indices")?.let { addProperty("backing_indices", it.size()) }
                })
              }
            })
          }
          aliases?.let { list ->
            add("aliases", JsonArray().apply {
              list.map { it.asJsonObject }.filter { hidden || !it.get("alias").asString.startsWith(".") }.forEach { alias ->
                add(JsonObject().apply { addProperty("alias", alias.get("alias").asString); addProperty("index", alias.get("index").asString) })
              }
            })
          }
        }
      }
      else -> {
        val index = text(arguments, "index") ?: throw McpToolError("index is required.")
        val response = client.request("GET", "/${path(index)}/_mapping", null).asJsonObject
        val types = sortedMapOf<String, MutableSet<String>>()
        fun walk(properties: JsonObject?, prefix: String) {
          for ((field, value) in properties?.entrySet().orEmpty()) {
            val spec = value.asJsonObject
            val full = prefix + field
            spec.get("type")?.asString?.let { types.getOrPut(full) { sortedSetOf() } += it }
            walk(spec.getAsJsonObject("properties"), "$full.")
            spec.getAsJsonObject("fields")?.entrySet()?.forEach { (sub, subSpec) ->
              subSpec.asJsonObject.get("type")?.asString?.let { types.getOrPut("$full.$sub") { sortedSetOf() } += it }
            }
          }
        }
        for ((_, mapping) in response.entrySet()) walk(mapping.asJsonObject.getAsJsonObject("mappings")?.getAsJsonObject("properties"), "")
        JsonObject().apply {
          addProperty("indices", response.size())
          add("fields", JsonArray().apply {
            types.entries.take(MAX_FIELDS).forEach { (field, kinds) ->
              add(JsonObject().apply {
                addProperty("name", field)
                addProperty("type", kinds.joinToString(", "))
                if (kinds.size > 1) addProperty("conflict", true)
              })
            }
          })
          addProperty("truncated", types.size > MAX_FIELDS)
        }
      }
    }
  }

  private fun graylog(name: String, session: GraylogSession, arguments: JsonObject): JsonElement {
    if (name == "graylog_dashboards") {
      return JsonObject().apply {
        add("dashboards", JsonArray().apply {
          session.dashboards.list().forEach { dashboard ->
            add(JsonObject().apply {
              addProperty("id", dashboard.id)
              addProperty("title", dashboard.title)
              if (dashboard.description.isNotBlank()) addProperty("description", dashboard.description)
            })
          }
        })
      }
    }
    val key = text(arguments, "dashboard") ?: throw McpToolError("dashboard is required.")
    val dashboard = session.dashboards.find(key) ?: throw McpToolError("No dashboard \"$key\". Use graylog_dashboards for the list.")
    val seconds = text(arguments, "last")?.let { last ->
      val match = Regex("(\\d+)\\s*([smhdw])").matchEntire(last.trim().lowercase()) ?: throw McpToolError("last is a number and a unit, such as 15m, 1h or 7d.")
      match.groupValues[1].toLong() * mapOf("s" to 1L, "m" to 60L, "h" to 3600L, "d" to 86400L, "w" to 604800L).getValue(match.groupValues[2])
    }
    val widgets = session.dashboards.run(dashboard.id, seconds)
    return JsonObject().apply {
      addProperty("dashboard", dashboard.title)
      add("widgets", JsonArray().apply {
        widgets.forEach { widget ->
          add(JsonObject().apply {
            if (widget.tab.isNotBlank()) addProperty("page", widget.tab)
            addProperty("title", widget.title)
            addProperty("type", widget.type)
            widget.total?.let { addProperty("total", it) }
            widget.error?.let { addProperty("error", it) }
            if (widget.columns.isNotEmpty()) {
              add("columns", JsonArray().apply { widget.columns.forEach(::add) })
              add("rows", JsonArray().apply {
                widget.rows.take(MAX_WIDGET_ROWS).forEach { row -> add(JsonArray().apply { row.forEach { add(it?.let(::cut)) } }) }
              })
              if (widget.rows.size > MAX_WIDGET_ROWS) addProperty("truncated", true)
            }
          })
        }
      })
    }
  }

  private fun rabbit(name: String, session: RabbitSession, arguments: JsonObject): JsonElement {
    val vhost = text(arguments, "vhost")
    return when (name) {
      "rabbitmq_queues" -> {
        val pattern = text(arguments, "pattern")?.let { glob -> Regex(glob.split('*').joinToString(".*") { Regex.escape(it) }) }
        val queues = session.queues(vhost ?: session.consoleVhost).filter { pattern == null || pattern.matches(it.name) }
        JsonObject().apply {
          add("queues", JsonArray().apply {
            queues.forEach { queue ->
              add(JsonObject().apply {
                addProperty("queue", queue.name)
                addProperty("type", queue.type)
                addProperty("state", queue.state)
                addProperty("messages", queue.messages)
                addProperty("ready", queue.ready)
                addProperty("unacknowledged", queue.unacked)
                addProperty("consumers", queue.consumers)
              })
            }
          })
        }
      }
      "rabbitmq_overview" -> {
        val overview = session.management.overview()
        JsonObject().apply {
          addProperty("version", overview.version)
          addProperty("erlang", overview.erlang)
          addProperty("cluster", overview.cluster)
          addProperty("ready", overview.ready)
          addProperty("unacknowledged", overview.unacked)
          addProperty("total", overview.total)
          add("rates_per_second", JsonObject().apply { overview.rates.forEach { (key, value) -> addProperty(key, value) } })
          add("objects", JsonObject().apply { overview.objects.forEach { (key, value) -> addProperty(key, value) } })
          add("alarms", JsonArray().apply { overview.alarms.forEach { add(it) } })
          add("nodes", JsonArray().apply {
            session.management.nodes().forEach { node ->
              add(JsonObject().apply {
                addProperty("name", node.name)
                addProperty("running", node.running)
                addProperty("memory_used", node.memoryUsed)
                addProperty("memory_limit", node.memoryLimit)
                addProperty("memory_alarm", node.memoryAlarm)
                addProperty("disk_free", node.diskFree)
                addProperty("disk_free_limit", node.diskLimit)
                addProperty("disk_alarm", node.diskAlarm)
                addProperty("file_descriptors", "${node.fdUsed}/${node.fdTotal}")
                addProperty("sockets", "${node.socketsUsed}/${node.socketsTotal}")
                addProperty("processes", "${node.processesUsed}/${node.processesTotal}")
                addProperty("uptime_ms", node.uptimeMillis)
              })
            }
          })
        }
      }
      "rabbitmq_queue" -> {
        val queue = text(arguments, "queue") ?: throw McpToolError("queue is required.")
        val detail = session.management.queue(vhost ?: session.consoleVhost, queue)
        JsonObject().apply {
          detail.fields.forEach { (key, value) -> addProperty(key.lowercase().replace(' ', '_'), value) }
          add("consumers", JsonArray().apply {
            detail.consumers.forEach { consumer ->
              add(JsonObject().apply {
                addProperty("tag", consumer.tag)
                addProperty("channel", consumer.channel)
                addProperty("ack_required", consumer.ackRequired)
                addProperty("prefetch", consumer.prefetch)
                addProperty("active", consumer.active)
              })
            }
          })
          add("bindings", bindings(detail.bindings))
        }
      }
      "rabbitmq_exchanges" -> {
        val host = vhost ?: session.consoleVhost
        val exchange = text(arguments, "exchange")
        if (exchange != null) {
          val detail = session.management.exchange(host, exchange.takeIf { it != dev.restudio.data.rabbitmq.RabbitSession.DEFAULT_EXCHANGE }.orEmpty())
          JsonObject().apply {
            detail.fields.forEach { (key, value) -> addProperty(key.lowercase().replace(' ', '_'), value) }
            add("bindings_from", bindings(detail.from))
            add("bindings_to", bindings(detail.to))
          }
        }
        else JsonObject().apply {
          add("exchanges", JsonArray().apply {
            session.management.exchanges(host).forEach { row ->
              add(JsonObject().apply {
                addProperty("exchange", row.name.ifEmpty { dev.restudio.data.rabbitmq.RabbitSession.DEFAULT_EXCHANGE })
                addProperty("type", row.type)
                addProperty("features", row.features.joinToString(" "))
                addProperty("rate_in", row.rateIn)
                addProperty("rate_out", row.rateOut)
              })
            }
          })
        }
      }
      "rabbitmq_connections" -> {
        val channels = arguments.get("channels")?.asBoolean == true
        val columns = if (channels) dev.restudio.data.rabbitmq.RabbitManagement.CHANNEL_COLUMNS else dev.restudio.data.rabbitmq.RabbitManagement.CONNECTION_COLUMNS
        val rows = if (channels) session.management.channels() else session.management.connections()
        JsonObject().apply {
          add(if (channels) "channels" else "connections", JsonArray().apply {
            rows.forEach { row ->
              add(JsonObject().apply { columns.zip(row).forEach { (key, value) -> addProperty(key.replace(' ', '_').replace('/', '_'), value) } })
            }
          })
        }
      }
      else -> {
        val queue = text(arguments, "queue") ?: throw McpToolError("queue is required.")
        val full = arguments.get("full_values")?.asBoolean == true
        val count = (arguments.get("count")?.asInt ?: 10).coerceIn(1, if (full) MAX_FULL else dev.restudio.data.rabbitmq.RabbitSession.MAX_PEEK)
        val messages = session.peek(vhost ?: session.consoleVhost, queue, count)
        JsonObject().apply {
          add("messages", JsonArray().apply {
            messages.forEach { message ->
              add(JsonObject().apply {
                message.exchange?.let { addProperty("exchange", it) }
                message.routingKey?.let { addProperty("routing_key", it) }
                addProperty("redelivered", message.redelivered)
                addProperty("payload", if (full) message.payload else cut(message.payload))
                message.properties?.let { add("properties", com.google.gson.JsonParser.parseString(it)) }
              })
            }
          })
        }
      }
    }
  }

  private fun bindings(list: List<dev.restudio.data.rabbitmq.RabbitBinding>) = JsonArray().apply {
    list.forEach { binding ->
      add(JsonObject().apply {
        addProperty("source", binding.source)
        addProperty("destination", binding.destination)
        addProperty("destination_type", binding.destinationType)
        addProperty("routing_key", binding.routingKey)
        if (binding.arguments != "{}") addProperty("arguments", binding.arguments)
      })
    }
  }

  /** Adds [bytes] as text, or as base64 when they are not UTF-8. */
  private fun value(target: JsonObject, name: String, bytes: ByteArray, full: Boolean) {
    val text = runCatching { bytes.decodeToString(throwOnInvalidSequence = true) }.getOrNull()
    if (text != null) target.addProperty(name, if (full) text else cut(text))
    else target.addProperty("${name}_base64", Base64.getEncoder().encodeToString(if (full) bytes else bytes.copyOf(minOf(bytes.size, MAX_VALUE_TEXT))))
  }

  private fun cut(text: String) = if (text.length <= MAX_VALUE_TEXT) text else text.take(MAX_VALUE_TEXT) + "… [${text.length - MAX_VALUE_TEXT} more characters]"

  private fun text(arguments: JsonObject, name: String): String? = arguments.get(name)?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() }

  private fun props(vararg entries: Pair<String, JsonObject>) = JsonObject().apply { entries.forEach { (name, schema) -> add(name, schema) } }

  private fun string(description: String) = JsonObject().apply {
    addProperty("type", "string")
    addProperty("description", description)
  }

  private fun integer(description: String) = JsonObject().apply {
    addProperty("type", "integer")
    addProperty("description", description)
  }
}
