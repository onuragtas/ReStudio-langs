package dev.restudio.data.kafka

import dev.restudio.data.DataBundle
import dev.restudio.data.api.DataSession
import dev.restudio.data.api.QueryResult
import dev.restudio.data.redis.RedisCommandLine
import org.apache.kafka.clients.admin.OffsetSpec
import org.apache.kafka.clients.consumer.OffsetAndMetadata
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.TopicPartition
import java.util.concurrent.TimeUnit

/** One message for the produce dialog. A null [partition] lets the producer choose it from the key. */
data class KafkaMessage(
  val topic: String,
  val value: String?,
  val key: String? = null,
  val headers: List<Pair<String, String>> = emptyList(),
  val partition: Int? = null,
) {
  companion object {
    /** Reads the headers of the produce dialog: one `name=value` or `name: value` on each line. Empty lines are skipped. */
    fun parseHeaders(text: String): List<Pair<String, String>> = text.lines().map { it.trim() }.filter { it.isNotEmpty() }.map { line ->
      val at = listOf(line.indexOf('='), line.indexOf(':')).filter { it > 0 }.minOrNull()
      require(at != null) { DataBundle.message("kafka.error.header", line) }
      line.substring(0, at).trim() to line.substring(at + 1).trim()
    }
  }
}

/** Where the message browser starts to read. */
enum class KafkaStart { LATEST, BEGINNING, OFFSET, TIMESTAMP }

/**
 * A read of the message browser. [offset] goes with [KafkaStart.OFFSET], [timestamp] (an ISO time) with
 * [KafkaStart.TIMESTAMP]. A null [partition] reads all partitions.
 */
data class KafkaBrowse(
  val topic: String,
  val start: KafkaStart,
  val limit: Int,
  val partition: Int? = null,
  val offset: Long? = null,
  val timestamp: String? = null,
) {
  /** The `consume` command of the console for this read. */
  fun command(): String = buildString {
    append("consume ").append(RedisCommandLine.quote(topic))
    when (start) {
      KafkaStart.LATEST -> append(" --last ").append(limit)
      KafkaStart.BEGINNING -> append(" --from-beginning --limit ").append(limit)
      KafkaStart.OFFSET -> append(" --offset ").append(requireNotNull(offset) { DataBundle.message("kafka.error.offset") }).append(" --limit ").append(limit)
      KafkaStart.TIMESTAMP -> append(" --since ").append(RedisCommandLine.quote(requireNotNull(timestamp?.takeIf { it.isNotBlank() }) {
        DataBundle.message("kafka.error.timestamp")
      }.trim())).append(" --limit ").append(limit)
    }
    partition?.let { append(" --partition ").append(it) }
  }
}

/** The target of an offset reset. [value] is the offset for [OFFSET] and the epoch milliseconds for [TIMESTAMP]. */
enum class ResetTarget { EARLIEST, LATEST, OFFSET, TIMESTAMP }

/** One partition of a reset plan: the committed offset (null when none) and the new offset. */
data class OffsetChange(val partition: TopicPartition, val current: Long?, val target: Long)

/** The topics, the messages and the consumer groups of a Kafka session, for the editors. All calls block. */
class KafkaData(session: DataSession) {
  private val kafka = session as? KafkaSession ?: error(DataBundle.message("kafka.error.session"))
  private val admin get() = kafka.admin

  fun partitions(topic: String): List<Int> =
    admin.describeTopics(listOf(topic)).allTopicNames().get(TIMEOUT, TimeUnit.SECONDS).getValue(topic).partitions().map { it.partition() }

  /** Sends [message] and gives the partition and the offset that the broker gave it. */
  fun produce(message: KafkaMessage): Pair<Int, Long> {
    val record = ProducerRecord(message.topic, message.partition, message.key?.toByteArray(), message.value?.toByteArray())
    message.headers.forEach { (name, value) -> record.headers().add(name, value.toByteArray()) }
    val metadata = kafka.producer().send(record).get(TIMEOUT, TimeUnit.SECONDS)
    return metadata.partition() to metadata.offset()
  }

  /** The messages of [browse], as the console `consume` command gives them. */
  fun browse(browse: KafkaBrowse): QueryResult.Table = kafka.execute(browse.command()) as QueryResult.Table

  data class Member(val memberId: String, val clientId: String, val host: String, val partitions: String)

  /** A consumer group: its state, its coordinator broker, its members and the lag of each partition. */
  data class Group(val id: String, val state: String, val coordinator: String, val members: List<Member>, val lag: List<List<String?>>)

  fun group(id: String): Group {
    val description = admin.describeConsumerGroups(listOf(id)).all().get(TIMEOUT, TimeUnit.SECONDS).getValue(id)
    val members = description.members().map { member ->
      val partitions = member.assignment().topicPartitions().sortedWith(compareBy({ it.topic() }, { it.partition() }))
        .joinToString(", ") { "${it.topic()}[${it.partition()}]" }
      Member(member.consumerId(), member.clientId(), member.host(), partitions)
    }
    val coordinator = description.coordinator()?.let { "${it.host()}:${it.port()} (${it.id()})" }.orEmpty()
    return Group(id, description.groupState().toString().lowercase(), coordinator, members, kafka.lag(id))
  }

  /**
   * The new offsets of a reset of [group]. With a [topic], all its partitions change, or only [partition]; without a
   * topic, the partitions with a committed offset change. An offset is kept between the first and the end offset.
   */
  fun resetPlan(group: String, target: ResetTarget, value: Long?, topic: String?, partition: Int?): List<OffsetChange> {
    val committed = admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata().get(TIMEOUT, TimeUnit.SECONDS)
      .filterValues { it != null }
    val partitions = if (topic.isNullOrBlank()) committed.keys.toList()
    else partitions(topic).filter { partition == null || it == partition }.map { TopicPartition(topic, it) }
    require(partitions.isNotEmpty()) { DataBundle.message("kafka.error.reset.none", group) }
    val earliest = kafka.offsets(partitions, OffsetSpec.earliest())
    val latest = kafka.offsets(partitions, OffsetSpec.latest())
    val found = when (target) {
      ResetTarget.EARLIEST -> earliest
      ResetTarget.LATEST -> latest
      ResetTarget.OFFSET -> partitions.associateWith { requireNotNull(value) { DataBundle.message("kafka.error.offset") } }
      ResetTarget.TIMESTAMP -> {
        val time = requireNotNull(value) { DataBundle.message("kafka.error.timestamp") }
        // A time after the last message gives -1: the group then starts at the end.
        kafka.offsets(partitions, OffsetSpec.forTimestamp(time)).mapValues { (p, offset) -> if (offset < 0) latest.getValue(p) else offset }
      }
    }
    return partitions.sortedWith(compareBy({ it.topic() }, { it.partition() })).map { p ->
      val offset = found.getValue(p).coerceIn(earliest.getValue(p), latest.getValue(p))
      OffsetChange(p, committed[p]?.offset(), offset)
    }
  }

  /** Writes the offsets of [plan]. Kafka refuses it while the group has active members. */
  fun reset(group: String, plan: List<OffsetChange>) {
    admin.alterConsumerGroupOffsets(group, plan.associate { it.partition to OffsetAndMetadata(it.target) }).all().get(TIMEOUT, TimeUnit.SECONDS)
  }

  companion object {
    private const val TIMEOUT = KafkaAdapter.TIMEOUT_SECONDS
  }
}
