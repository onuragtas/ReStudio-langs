package dev.restudio.data

import com.google.gson.JsonElement
import com.google.gson.JsonParser
import dev.restudio.data.elastic.ElasticTransport
import dev.restudio.data.rabbitmq.RabbitManagement
import dev.restudio.data.ui.RabbitOverviewEditor
import junit.framework.TestCase

class RabbitManagementTest : TestCase() {
  /** Answers each path with the JSON of [answers], whose key is the path without the query. */
  private class FakeTransport(private val answers: Map<String, String>) : ElasticTransport {
    val requests = mutableListOf<Triple<String, String, String?>>()
    override fun request(method: String, path: String, body: String?): JsonElement {
      requests += Triple(method, path, body)
      val answer = answers[path.substringBefore('?')] ?: error("No answer for $path")
      return JsonParser.parseString(answer)
    }
  }

  private val queue = """{"name":"orders","vhost":"/","type":"quorum","state":"running","durable":true,"auto_delete":false,"exclusive":false,
    "arguments":{"x-queue-type":"quorum","x-dead-letter-exchange":"dlx","x-message-ttl":60000},"policy":"ha",
    "messages":7,"messages_ready":5,"messages_unacknowledged":2,"consumers":1,"node":"rabbit@one","message_bytes":120,
    "messages_details":{"rate":0.0,"samples":[{"sample":7,"timestamp":1700000020000},{"sample":4,"timestamp":1700000010000},{"sample":1,"timestamp":1700000000000}]},
    "messages_ready_details":{"rate":0.0,"samples":[{"sample":5,"timestamp":1700000010000},{"sample":1,"timestamp":1700000000000}]},
    "message_stats":{"publish_details":{"rate":0.6,"samples":[{"sample":30,"timestamp":1700000020000},{"sample":20,"timestamp":1700000010000},{"sample":0,"timestamp":1700000000000}]},
                     "deliver_get_details":{"rate":0.1},"ack_details":{"rate":0.1}},
    "consumer_details":[{"consumer_tag":"ctag-1","channel_details":{"name":"10.0.0.5:5000 -> 10.0.0.1:5672 (1)"},"ack_required":true,"prefetch_count":20,"active":true,"arguments":{}}]}"""

  fun `test the features and the row of a queue`() {
    val row = RabbitManagement.queueRow(JsonParser.parseString(queue).asJsonObject)
    assertEquals(listOf("D", "TTL", "DLX"), row.features)
    assertEquals("quorum", row.type)
    assertEquals(5L, row.ready)
    assertEquals(2L, row.unacked)
    assertEquals(0.6, row.incoming)
    assertEquals("ha", row.policy)
    val exclusive = RabbitManagement.features(JsonParser.parseString("""{"durable":false,"auto_delete":true,"exclusive":true,"arguments":{"x-max-priority":5}}""").asJsonObject)
    assertEquals(listOf("AD", "Excl", "Pri"), exclusive)
  }

  fun `test the rates come from the counters of the samples`() {
    val stats = JsonParser.parseString(queue).asJsonObject.getAsJsonObject("message_stats")
    val publish = RabbitManagement.rates(stats).single()
    assertEquals("publish", publish.title)
    // 0 -> 20 in 10 s, then 20 -> 30 in 10 s. The samples come newest first.
    assertEquals(listOf(2.0, 1.0), publish.points.map { it.value })
    val lengths = RabbitManagement.lengths(JsonParser.parseString(queue).asJsonObject)
    assertEquals(listOf("ready", "total"), lengths.map { it.title })
    assertEquals(listOf(1.0, 4.0, 7.0), lengths[1].points.map { it.value })
  }

  fun `test the detail of a queue`() {
    val transport = FakeTransport(mapOf(
      "/api/queues/%2F/orders" to queue,
      "/api/queues/%2F/orders/bindings" to """[{"source":"","destination":"orders","destination_type":"queue","routing_key":"orders","arguments":{}},
        {"source":"shop","destination":"orders","destination_type":"queue","routing_key":"order.*","arguments":{}}]""",
    ))
    val detail = RabbitManagement(transport).queue("/", "orders")
    assertEquals(listOf("amq.default", "shop"), detail.bindings.map { it.source })
    assertEquals("ctag-1", detail.consumers.single().tag)
    assertEquals(20L, detail.consumers.single().prefetch)
    val fields = detail.fields.toMap()
    assertEquals("7 total · 5 ready · 2 unacked", fields["Messages"])
    assertEquals("dlx", fields["Argument x-dead-letter-exchange"])
    assertEquals("rabbit@one", fields["Node"])
    assertTrue(transport.requests.first().second.endsWith("?" + RabbitManagement.SAMPLES))
  }

  fun `test the overview, the nodes and the alarms`() {
    val transport = FakeTransport(mapOf(
      "/api/overview" to """{"rabbitmq_version":"4.1.0","erlang_version":"27.3","cluster_name":"rabbit@one","node":"rabbit@one",
        "queue_totals":{"messages":9,"messages_ready":6,"messages_unacknowledged":3},
        "message_stats":{"publish_details":{"rate":1.5},"ack_details":{"rate":0.5}},
        "object_totals":{"connections":2,"channels":3,"exchanges":8,"queues":4,"consumers":1}}""",
      "/api/nodes" to """[{"name":"rabbit@one","running":true,"mem_used":104857600,"mem_limit":1073741824,"mem_alarm":true,"disk_free":5000000000,
        "disk_free_limit":50000000,"disk_free_alarm":false,"fd_used":40,"fd_total":1024,"sockets_used":2,"sockets_total":900,"proc_used":400,"proc_total":1048576,"uptime":90061000}]""",
    ))
    val management = RabbitManagement(transport)
    val overview = management.overview()
    assertEquals(9L, overview.total)
    assertEquals(1.5, overview.rates["publish"])
    assertEquals(0.0, overview.rates["deliver_get"])
    assertEquals(8L, overview.objects["exchanges"])
    assertEquals(listOf("memory alarm on rabbit@one"), overview.alarms)
    val node = management.nodes().single()
    assertEquals("100.0 MiB", RabbitOverviewEditor.size(node.memoryUsed))
    assertEquals("1d 1h", RabbitOverviewEditor.uptime(node.uptimeMillis))
    assertEquals("8.8 KiB/s", RabbitManagement.byteRate(9030.0))
    assertEquals("420 B/s", RabbitManagement.byteRate(420.0))
  }

  fun `test the default exchange, the publish and the purge`() {
    val transport = FakeTransport(mapOf(
      "/api/exchanges/%2F/amq.default" to """{"name":"","vhost":"/","type":"direct","durable":true,"arguments":{}}""",
      "/api/exchanges/%2F/amq.default/publish" to """{"routed":true}""",
      "/api/queues/%2F/my%20queue/contents" to "{}",
    ))
    val management = RabbitManagement(transport)
    val detail = management.exchange("/", "")
    assertEquals("direct", detail.row.type)
    // The default exchange has no bindings in the API, so the view asks for none.
    assertTrue(detail.from.isEmpty())
    assertEquals(1, transport.requests.size)
    assertTrue(management.publish("/", "", "orders", "{\"id\":1}", mapOf("source" to "ide")))
    val body = JsonParser.parseString(transport.requests.last().third).asJsonObject
    assertEquals("orders", body.get("routing_key").asString)
    assertEquals("ide", body.getAsJsonObject("properties").getAsJsonObject("headers").get("source").asString)
    management.purge("/", "my queue")
    assertEquals("DELETE" to "/api/queues/%2F/my%20queue/contents", transport.requests.last().let { it.first to it.second })
  }
}
