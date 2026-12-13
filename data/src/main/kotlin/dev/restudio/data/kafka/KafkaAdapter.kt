package dev.restudio.data.kafka

import dev.restudio.data.DataBundle
import dev.restudio.data.api.CompletionModel
import dev.restudio.data.api.DataAdapter
import dev.restudio.data.api.DataNode
import dev.restudio.data.api.DataSession
import dev.restudio.data.api.NodeKind
import dev.restudio.data.api.QueryResult
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.TlsMode
import dev.restudio.data.model.TlsSupport
import dev.restudio.data.redis.RedisCommandLine
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.AdminClientConfig
import org.apache.kafka.clients.admin.NewTopic
import org.apache.kafka.clients.admin.OffsetSpec
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerConfig
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.config.ConfigResource
import org.apache.kafka.common.config.SaslConfigs
import org.apache.kafka.common.config.SslConfigs
import org.apache.kafka.common.security.auth.SslEngineFactory
import org.apache.kafka.common.serialization.ByteArrayDeserializer
import org.apache.kafka.common.serialization.ByteArraySerializer
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.KeyStore
import java.time.Duration
import java.time.Instant
import java.util.Properties
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLEngine

/**
 * Connects to a Kafka cluster. The host field takes one broker or a comma-separated list. The database field is the
 * SASL mechanism (`PLAIN`, `SCRAM-SHA-256` or `SCRAM-SHA-512`); with a user and no mechanism, the mechanism is `PLAIN`.
 *
 * A broker gives its advertised address to the client. Thus an SSH tunnel works only if the advertised address is the
 * tunnel address.
 */
class KafkaAdapter : DataAdapter {
  override fun connect(config: ConnectionConfig, password: String?): DataSession {
    val properties = properties(config, password)
    val admin = KafkaClassLoader.use { Admin.create(properties) }
    try {
      admin.describeCluster().clusterId().get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
    }
    catch (e: Exception) {
      admin.close(Duration.ofSeconds(1))
      throw (e.cause as? Exception) ?: e
    }
    return KafkaSession(admin, properties)
  }

  companion object {
    const val TIMEOUT_SECONDS = 15L

    fun properties(config: ConnectionConfig, password: String?): Properties {
      val servers = config.endpoints().joinToString(",") { (host, port) -> if (host.contains(':')) "[$host]:$port" else "$host:$port" }
      val properties = Properties()
      properties[AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG] = servers
      properties[AdminClientConfig.CLIENT_ID_CONFIG] = "restudio"
      properties[AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG] = 15_000
      properties[AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG] = 20_000
      val sasl = config.user.isNotEmpty()
      val tls = config.tlsMode != TlsMode.DISABLE
      properties[AdminClientConfig.SECURITY_PROTOCOL_CONFIG] = when {
        sasl && tls -> "SASL_SSL"
        sasl -> "SASL_PLAINTEXT"
        tls -> "SSL"
        else -> "PLAINTEXT"
      }
      if (sasl) {
        val mechanism = config.database.ifEmpty { "PLAIN" }.uppercase()
        val module = if (mechanism == "PLAIN") "org.apache.kafka.common.security.plain.PlainLoginModule"
        else "org.apache.kafka.common.security.scram.ScramLoginModule"
        properties[SaslConfigs.SASL_MECHANISM] = mechanism
        properties[SaslConfigs.SASL_JAAS_CONFIG] = "$module required username=\"${jaas(config.user)}\" password=\"${jaas(password.orEmpty())}\";"
      }
      when (config.tlsMode) {
        TlsMode.DISABLE -> Unit
        TlsMode.REQUIRE -> {
          properties[SslConfigs.SSL_ENGINE_FACTORY_CLASS_CONFIG] = TrustAllEngineFactory::class.java
          properties[SslConfigs.SSL_ENDPOINT_IDENTIFICATION_ALGORITHM_CONFIG] = ""
        }
        TlsMode.VERIFY -> if (config.tlsCaFile.isNotEmpty()) {
          properties[SslConfigs.SSL_TRUSTSTORE_TYPE_CONFIG] = "PEM"
          properties[SslConfigs.SSL_TRUSTSTORE_LOCATION_CONFIG] = config.tlsCaFile
        }
      }
      return properties
    }

    private fun jaas(text: String) = text.replace("\\", "\\\\").replace("\"", "\\\"")
  }
}

/** For [TlsMode.REQUIRE]: Kafka has no setting that skips the certificate check, so this factory makes such engines. */
class TrustAllEngineFactory : SslEngineFactory {
  private val context = TlsSupport.sslContext(TlsMode.REQUIRE, "")

  override fun createClientSslEngine(peerHost: String?, peerPort: Int, endpointIdentification: String?): SSLEngine =
    context.createSSLEngine(peerHost, peerPort).apply { useClientMode = true }

  override fun createServerSslEngine(peerHost: String?, peerPort: Int): SSLEngine = throw UnsupportedOperationException()
  override fun shouldBeRebuilt(nextConfigs: MutableMap<String, Any>?): Boolean = false
  override fun reconfigurableConfigs(): MutableSet<String> = mutableSetOf()
  override fun keystore(): KeyStore? = null
  override fun truststore(): KeyStore? = null
  override fun configure(configs: MutableMap<String, *>?) = Unit
  override fun close() = Unit
}

/**
 * The tree has the topics with their partitions, and the consumer groups with their lag.
 *
 * The console takes one command for each line:
 * `topics`, `describe <topic>`, `consume <topic> [--last N | --from-beginning | --offset N | --since <ISO time>]
 * [--partition N] [--limit N]`, `produce <topic> [--key K] [--header k=v] [--partition N] <value>`, `groups`, `lag <group>`,
 * `create-topic <name> [--partitions N] [--replication N]`, `delete-topic <name>`.
 */
class KafkaSession(internal val admin: Admin, internal val properties: Properties) : DataSession {
  override val consoleExtension: String = "kafka"
  private var producer: KafkaProducer<ByteArray, ByteArray>? = null

  override fun children(parent: DataNode?): List<DataNode> = when {
    parent == null -> listOf(
      DataNode(NodeKind.FOLDER, DataBundle.message("kafka.node.topics"), mapOf(FOLDER to TOPICS)),
      DataNode(NodeKind.FOLDER, DataBundle.message("kafka.node.groups"), mapOf(FOLDER to GROUPS)),
    )
    parent.path[FOLDER] == TOPICS -> {
      val names = admin.listTopics(org.apache.kafka.clients.admin.ListTopicsOptions().listInternal(true)).names().get(TIMEOUT, TimeUnit.SECONDS)
      val descriptions = admin.describeTopics(names).allTopicNames().get(TIMEOUT, TimeUnit.SECONDS)
      names.sortedWith(compareBy({ it.startsWith("__") }, { it })).map { name ->
        DataNode(NodeKind.COLLECTION, name, mapOf(TOPIC to name), DataBundle.message("kafka.partitions", descriptions.getValue(name).partitions().size))
      }
    }
    parent.path[FOLDER] == GROUPS -> groups().map { (id, state) -> DataNode(NodeKind.OTHER, id, mapOf(GROUP to id), state) }
    parent.kind == NodeKind.COLLECTION -> {
      val topic = parent.path.getValue(TOPIC)
      val description = admin.describeTopics(listOf(topic)).allTopicNames().get(TIMEOUT, TimeUnit.SECONDS).getValue(topic)
      val partitions = description.partitions().map { TopicPartition(topic, it.partition()) }
      val earliest = offsets(partitions, OffsetSpec.earliest())
      val latest = offsets(partitions, OffsetSpec.latest())
      description.partitions().map { info ->
        val partition = TopicPartition(topic, info.partition())
        val detail = DataBundle.message("kafka.partition.detail", info.leader()?.id() ?: -1, earliest.getValue(partition), latest.getValue(partition))
        DataNode(NodeKind.OTHER, DataBundle.message("kafka.partition", info.partition()), parent.path, detail, leaf = true)
      }
    }
    parent.path.containsKey(GROUP) -> lag(parent.path.getValue(GROUP)).map { row ->
      DataNode(NodeKind.OTHER, "${row[0]}[${row[1]}]", parent.path, DataBundle.message("kafka.lag", row[4] ?: "?"), leaf = true)
    }
    else -> emptyList()
  }

  override fun previewQuery(node: DataNode): String? =
    node.path[TOPIC]?.takeIf { node.kind == NodeKind.COLLECTION }?.let { "consume ${RedisCommandLine.quote(it)} --last $PREVIEW" }

  override fun execute(text: String): QueryResult {
    val start = System.nanoTime()
    fun millis() = (System.nanoTime() - start) / 1_000_000
    val command = KafkaCommand.parse(text)
    return when (command.name) {
      "topics" -> {
        val rows = children(DataNode(NodeKind.FOLDER, "", mapOf(FOLDER to TOPICS))).map { listOf(it.name, it.detail) }
        QueryResult.Table(listOf("topic", "partitions"), rows, false, millis())
      }
      "describe" -> {
        val topic = command.argument(0)
        val resource = ConfigResource(ConfigResource.Type.TOPIC, topic)
        val config = admin.describeConfigs(listOf(resource)).all().get(TIMEOUT, TimeUnit.SECONDS).getValue(resource)
        val rows = config.entries().sortedBy { it.name() }.map { listOf(it.name(), it.value(), it.source().name.lowercase()) }
        QueryResult.Table(listOf("config", "value", "source"), rows, false, millis())
      }
      "consume" -> consume(command, ::millis)
      "produce" -> produce(command, millis())
      "groups" -> QueryResult.Table(listOf("group", "state"), groups().map { listOf(it.first, it.second) }, false, millis())
      "lag" -> QueryResult.Table(listOf("topic", "partition", "committed", "end", "lag"), lag(command.argument(0)), false, millis())
      "create-topic" -> {
        val partitions = command.option("partitions")?.toInt() ?: 1
        val replication = command.option("replication")?.toShort() ?: 1
        admin.createTopics(listOf(NewTopic(command.argument(0), partitions, replication))).all().get(TIMEOUT, TimeUnit.SECONDS)
        QueryResult.Message(DataBundle.message("kafka.created", command.argument(0)), millis())
      }
      "delete-topic" -> {
        admin.deleteTopics(listOf(command.argument(0))).all().get(TIMEOUT, TimeUnit.SECONDS)
        QueryResult.Message(DataBundle.message("kafka.deleted", command.argument(0)), millis())
      }
      else -> throw IllegalArgumentException(DataBundle.message("kafka.error.command", command.name))
    }
  }

  private fun groups(): List<Pair<String, String?>> =
    admin.listGroups().all().get(TIMEOUT, TimeUnit.SECONDS)
      .filter { listing -> listing.type().map { it.name == "CONSUMER" || it.name == "CLASSIC" }.orElse(true) }
      .map { it.groupId() to it.groupState().map { state -> state.toString().lowercase() }.orElse(null) }
      .sortedBy { it.first }

  /** One row for each partition of the group: topic, partition, committed offset, end offset, lag. */
  internal fun lag(group: String): List<List<String?>> {
    val committed = admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata().get(TIMEOUT, TimeUnit.SECONDS)
      .filterValues { it != null }
    val ends = offsets(committed.keys, OffsetSpec.latest())
    return committed.entries.sortedWith(compareBy({ it.key.topic() }, { it.key.partition() })).map { (partition, offset) ->
      val end = ends.getValue(partition)
      listOf(partition.topic(), partition.partition().toString(), offset.offset().toString(), end.toString(), (end - offset.offset()).toString())
    }
  }

  internal fun offsets(partitions: Collection<TopicPartition>, spec: OffsetSpec): Map<TopicPartition, Long> {
    if (partitions.isEmpty()) return emptyMap()
    return admin.listOffsets(partitions.associateWith { spec }).all().get(TIMEOUT, TimeUnit.SECONDS).mapValues { it.value.offset() }
  }

  private fun consume(command: KafkaCommand, millis: () -> Long): QueryResult {
    val topic = command.argument(0)
    val limit = (command.option("limit") ?: command.option("last"))?.toInt()?.coerceIn(1, MAX_ROWS) ?: PREVIEW
    val consumerProperties = Properties().apply {
      putAll(properties)
      put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer::class.java)
      put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer::class.java)
      put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false)
      put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, MAX_ROWS)
    }
    KafkaClassLoader.use { KafkaConsumer<ByteArray, ByteArray>(consumerProperties) }.use { consumer ->
      val all = consumer.partitionsFor(topic, Duration.ofSeconds(TIMEOUT)).map { TopicPartition(topic, it.partition()) }
      require(all.isNotEmpty()) { DataBundle.message("kafka.error.topic", topic) }
      val partitions = command.option("partition")?.toInt()?.let { p -> all.filter { it.partition() == p } } ?: all
      consumer.assign(partitions)
      val begin = consumer.beginningOffsets(partitions)
      val end = consumer.endOffsets(partitions)
      when {
        command.flag("from-beginning") -> consumer.seekToBeginning(partitions)
        command.option("offset") != null -> partitions.forEach { consumer.seek(it, command.option("offset")!!.toLong()) }
        command.option("since") != null -> {
          val time = Instant.parse(command.option("since")).toEpochMilli()
          val found = consumer.offsetsForTimes(partitions.associateWith { time })
          partitions.forEach { consumer.seek(it, found[it]?.offset() ?: end.getValue(it)) }
        }
        // The default: the last messages of each partition.
        else -> partitions.forEach { consumer.seek(it, maxOf(begin.getValue(it), end.getValue(it) - limit)) }
      }
      val records = mutableListOf<ConsumerRecord<ByteArray, ByteArray>>()
      val deadline = System.currentTimeMillis() + POLL_MILLIS
      while (records.size < limit * partitions.size && System.currentTimeMillis() < deadline) {
        if (partitions.all { consumer.position(it) >= end.getValue(it) }) break
        records += consumer.poll(Duration.ofMillis(500))
      }
      val chosen = if (command.flag("from-beginning") || command.option("offset") != null || command.option("since") != null) {
        records.sortedWith(compareBy({ it.timestamp() }, { it.partition() }, { it.offset() })).take(limit)
      }
      else records.sortedWith(compareBy({ it.timestamp() }, { it.partition() }, { it.offset() })).takeLast(limit)
      val rows = chosen.map { record ->
        listOf(
          record.partition().toString(), record.offset().toString(), Instant.ofEpochMilli(record.timestamp()).toString(),
          record.key()?.let(::text), record.value()?.let(::text),
          record.headers().joinToString(", ") { "${it.key()}=${it.value()?.let(::text)}" }.ifEmpty { null },
        )
      }
      return QueryResult.Table(listOf("partition", "offset", "timestamp", "key", "value", "headers"), rows, records.size > limit, millis())
    }
  }

  private fun produce(command: KafkaCommand, millis: Long): QueryResult {
    val topic = command.argument(0)
    val value = command.argument(1)
    val record = ProducerRecord(topic, command.option("partition")?.toInt(), command.option("key")?.toByteArray(), value.toByteArray())
    for (header in command.options("header")) {
      val (name, headerValue) = header.split('=', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
      record.headers().add(name, headerValue.toByteArray())
    }
    val metadata = producer().send(record).get(TIMEOUT, TimeUnit.SECONDS)
    return QueryResult.Message(DataBundle.message("kafka.sent", metadata.partition(), metadata.offset()), millis)
  }

  internal fun producer(): KafkaProducer<ByteArray, ByteArray> = producer ?: Properties().apply {
    putAll(properties)
    put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, ByteArraySerializer::class.java)
    put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer::class.java)
    put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, 30_000)
  }.let { settings -> KafkaClassLoader.use { KafkaProducer<ByteArray, ByteArray>(settings) } }.also { producer = it }

  /** UTF-8 text, or `0x…` hex for binary data. */
  internal fun text(bytes: ByteArray): String = try {
    Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
  }
  catch (_: CharacterCodingException) {
    "0x" + bytes.joinToString("") { "%02x".format(it) }
  }

  override fun completionModel(): CompletionModel {
    val topics = admin.listTopics().names().get(TIMEOUT, TimeUnit.SECONDS).sorted().map { CompletionModel.TableInfo(null, it, emptyList()) }
    return CompletionModel(topics, KafkaCommand.NAMES)
  }

  override fun close() {
    producer?.close(Duration.ofSeconds(2))
    admin.close(Duration.ofSeconds(2))
  }

  companion object {
    private const val TIMEOUT = KafkaAdapter.TIMEOUT_SECONDS
    private const val MAX_ROWS = 500
    private const val PREVIEW = 100
    private const val POLL_MILLIS = 8_000L
    internal const val FOLDER = "folder"
    internal const val TOPICS = "topics"
    internal const val GROUPS = "groups"
    internal const val TOPIC = "topic"
    internal const val GROUP = "group"
  }
}

/** One console line: a command name, its arguments and its `--name value` options. */
class KafkaCommand(val name: String, private val arguments: List<String>, private val options: List<Pair<String, String?>>) {
  fun argument(i: Int): String = arguments.getOrNull(i) ?: throw IllegalArgumentException(DataBundle.message("kafka.error.argument", name))
  fun option(key: String): String? = options.lastOrNull { it.first == key }?.second
  fun options(key: String): List<String> = options.filter { it.first == key }.mapNotNull { it.second }
  fun flag(key: String): Boolean = options.any { it.first == key }

  companion object {
    val NAMES = listOf("topics", "describe", "consume", "produce", "groups", "lag", "create-topic", "delete-topic")
    val OPTIONS = listOf("--last", "--from-beginning", "--offset", "--since", "--partition", "--limit", "--key", "--header", "--partitions", "--replication")
    private val FLAGS = setOf("from-beginning")

    fun parse(text: String): KafkaCommand {
      val words = RedisCommandLine.parse(text)
      require(words.isNotEmpty()) { DataBundle.message("kafka.error.command", "") }
      val arguments = mutableListOf<String>()
      val options = mutableListOf<Pair<String, String?>>()
      var i = 1
      while (i < words.size) {
        val word = words[i]
        if (word.startsWith("--") && word.length > 2) {
          val key = word.removePrefix("--")
          if (key in FLAGS) options += key to null
          else {
            options += key to words.getOrNull(i + 1)
            i++
          }
        }
        else arguments += word
        i++
      }
      return KafkaCommand(words[0].lowercase(), arguments, options)
    }
  }
}
