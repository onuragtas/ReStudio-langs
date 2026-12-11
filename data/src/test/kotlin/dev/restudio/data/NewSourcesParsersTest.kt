package dev.restudio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.restudio.data.api.CompletionModel
import dev.restudio.data.api.CompletionModel.TableInfo
import dev.restudio.data.completion.ConsoleCompletion
import dev.restudio.data.elastic.ElasticRequest
import dev.restudio.data.kafka.KafkaCommand
import dev.restudio.data.model.StatementSplitter
import dev.restudio.data.ssh.SshTunnel

/** The console parsers and the completion of Kafka and Elasticsearch, and the jump host form. */
class NewSourcesParsersTest : BasePlatformTestCase() {
  fun `test parses a kafka command`() {
    val command = KafkaCommand.parse("produce orders --key k1 --header a=1 --header b=2 \"{\\\"id\\\": 1}\"")
    assertEquals("produce", command.name)
    assertEquals("orders", command.argument(0))
    assertEquals("{\"id\": 1}", command.argument(1))
    assertEquals("k1", command.option("key"))
    assertEquals(listOf("a=1", "b=2"), command.options("header"))
    val consume = KafkaCommand.parse("consume orders --from-beginning --limit 5")
    assertTrue(consume.flag("from-beginning"))
    assertEquals("5", consume.option("limit"))
  }

  fun `test parses an elasticsearch request`() {
    assertEquals(ElasticRequest("GET", "/orders/_search", "{\"query\": {\"match_all\": {}}}"),
                 ElasticRequest.parse("get /orders/_search\n{\"query\": {\"match_all\": {}}}\n"))
    assertEquals(ElasticRequest("DELETE", "orders", null), ElasticRequest.parse("DELETE orders"))
    assertTrue(runCatching { ElasticRequest.parse("{\"a\": 1}") }.isFailure)
  }

  fun `test splits the elasticsearch requests`() {
    val text = "GET /a/_search\n{\n  \"size\": 1\n}\n\nPOST /b/_doc\n{\"x\": 1}\nGET _cat/indices"
    val requests = StatementSplitter.requests(text).map { it.substring(text) }
    assertEquals(listOf("GET /a/_search\n{\n  \"size\": 1\n}", "POST /b/_doc\n{\"x\": 1}", "GET _cat/indices"), requests)
    assertEquals("POST /b/_doc\n{\"x\": 1}", StatementSplitter.at(text, text.indexOf("\"x\""), requests = true)!!.substring(text))
  }

  fun `test parses a jump host`() {
    assertEquals(SshTunnel.JumpHost("ops", "bastion", 2222), SshTunnel.JumpHost.parse("ops@bastion:2222", "me"))
    assertEquals(SshTunnel.JumpHost("me", "bastion", 22), SshTunnel.JumpHost.parse(" bastion ", "me"))
  }

  fun `test completes kafka commands, topics and options`() {
    val model = CompletionModel(listOf(TableInfo(null, "orders", emptyList())), KafkaCommand.NAMES)
    fun at(text: String) = ConsoleCompletion.complete("kafka", model, text.replace("|", ""), text.indexOf('|'))
    assertTrue(at("con|").items.any { it.text == "consume" })
    assertEquals(listOf("orders"), at("consume or|").items.map { it.text })
    assertEquals("--la", at("consume orders --la|").prefix)
    assertTrue(at("consume orders --la|").items.any { it.text == "--last" })
  }

  fun `test completes elasticsearch indices and fields`() {
    val model = CompletionModel(listOf(TableInfo(null, "orders", listOf("customer", "address.city"))), emptyList())
    fun at(text: String) = ConsoleCompletion.complete("es", model, text.replace("|", ""), text.indexOf('|'))
    assertTrue(at("GET /or|").items.any { it.text == "orders" })
    assertEquals("or", at("GET /or|").prefix)
    val body = at("GET /orders/_search\n{\"query\": {\"term\": {\"cu|")
    assertEquals("cu", body.prefix)
    assertTrue(body.items.any { it.text == "customer" })
    assertTrue(body.items.any { it.text == "address.city" })
  }
}
