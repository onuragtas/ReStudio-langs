package dev.restudio.data

import com.google.gson.JsonObject
import dev.restudio.data.ai.mcp.McpToolError
import dev.restudio.data.ai.mcp.McpLogTools
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import dev.restudio.data.elastic.ElasticSession
import dev.restudio.data.graylog.GraylogSession
import dev.restudio.data.kibana.KibanaLogs
import dev.restudio.data.kibana.KibanaSession
import dev.restudio.data.logs.LogFilter
import dev.restudio.data.logs.LogQuery
import dev.restudio.data.logs.LogSource
import dev.restudio.data.logs.LogStream
import dev.restudio.data.logs.QueryLanguage
import dev.restudio.data.logs.TimeRange
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataKind
import junit.framework.TestCase
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URI
import java.time.Instant
import java.util.Base64

/**
 * The log sources against real Graylog, Elasticsearch, Kibana, OpenSearch and OpenSearch Dashboards servers in Docker.
 * It runs only with `-Prestudio.data.docker=true`.
 */
class DockerLogsTest : TestCase() {
  private val now = Instant.now()

  fun `test Graylog 7`() = graylog("graylog/graylog:7.0")

  fun `test Graylog 6`() = graylog("graylog/graylog:6.3")

  // The aggregation API of these versions has no time group, so the histogram uses the views search API.
  fun `test Graylog 7_0_0`() = graylog("graylog/graylog:7.0.0")

  fun `test Graylog 6_3_6`() = graylog("graylog/graylog:6.3.6")

  // Graylog 5.1 has no aggregation API at all.
  fun `test Graylog 5_1`() = graylog("graylog/graylog:5.1")

  private fun graylog(image: String) {
    if (!DockerSupport.enabled) return
    val tag = image.substringAfter(':').replace(".", "")
    val network = "restudio-logs-graylog-$tag"
    val names = listOf("restudio-logs-gl-os-$tag", "restudio-logs-gl-mongo-$tag", "restudio-logs-gl-$tag")
    DockerSupport.cleanup(names, listOf(network)) {
      DockerSupport.docker("network", "create", network)
      DockerSupport.docker("run", "-d", "--name", names[0], "--network", network, "-e", "discovery.type=single-node", "-e", "DISABLE_SECURITY_PLUGIN=true",
                           "-e", "DISABLE_INSTALL_DEMO_CONFIG=true", "-e", "OPENSEARCH_JAVA_OPTS=-Xms512m -Xmx512m", "opensearchproject/opensearch:2.19.2")
      DockerSupport.docker("run", "-d", "--name", names[1], "--network", network, "mongo:7.0")
      val web = DockerSupport.freePort()
      val gelf = DockerSupport.freePort()
      val sha = java.security.MessageDigest.getInstance("SHA-256").digest("admin".toByteArray()).joinToString("") { "%02x".format(it) }
      DockerSupport.docker("run", "-d", "--name", names[2], "--network", network, "-p", "127.0.0.1:$web:9000", "-p", "127.0.0.1:$gelf:12201",
                           "-e", "GRAYLOG_PASSWORD_SECRET=somepasswordpepper1234", "-e", "GRAYLOG_ROOT_PASSWORD_SHA2=$sha",
                           "-e", "GRAYLOG_HTTP_EXTERNAL_URI=http://127.0.0.1:$web/", "-e", "GRAYLOG_ELASTICSEARCH_HOSTS=http://${names[0]}:9200",
                           "-e", "GRAYLOG_MONGODB_URI=mongodb://${names[1]}:27017/graylog", image)
      val config = ConnectionConfig().apply { kind = DataKind.GRAYLOG; host = "127.0.0.1"; port = web; user = "admin" }
      val session = DockerSupport.retry(240) { config.kind.adapter().connect(config, "admin") } as GraylogSession
      DockerSupport.retry(120) {
        http("POST", "http://127.0.0.1:$web/api/system/inputs", "admin:admin",
             """{"title":"gelf","type":"org.graylog2.inputs.gelf.tcp.GELFTCPInput","global":true,"configuration":{"bind_address":"0.0.0.0","port":12201,"recv_buffer_size":1048576,"number_worker_threads":2,"use_null_delimiter":true,"max_message_size":2097152}}""",
             mapOf("X-Requested-By" to "test", "Content-Type" to "application/json"))
      }
      // Docker accepts a connection to a published port before the input listens, and then drops the data.
      DockerSupport.retry(120) {
        check("RUNNING" in http("GET", "http://127.0.0.1:$web/api/system/inputstates", "admin:admin", null, mapOf("Accept" to "application/json")))
      }
      val logs = session.logs
      val all = logs.streams().first()
      assertEquals("All messages", all.title)
      assertTrue(logs.streams().any { it.title == "Default Stream" })
      val stream = logs.streams().first { it.title == "Default Stream" }
      val range = TimeRange.Relative(3 * 3600)
      Socket("127.0.0.1", gelf).use { socket -> socket.getOutputStream().write(gelfMessages(120)) }
      DockerSupport.retry(90) {
        val count = logs.search(LogQuery(stream, "", QueryLanguage.GRAYLOG, range, size = 1)).total
        check(count == 120L) { "Graylog has $count messages" }
      }
      checkSource(logs, stream, QueryLanguage.GRAYLOG, "level:3", levelField = "level", serviceField = "service", traceField = "trace_id", total = 120)
      // Without a stream, the MCP tools search all messages.
      val found = McpLogTools.call("search_logs", logs, JsonObject().apply { addProperty("last", "3h"); addProperty("limit", 1) }).asJsonObject
      assertTrue(found.toString(), found.get("total").asLong >= 120)
      val bars = McpLogTools.call("log_histogram", logs, JsonObject().apply { addProperty("last", "3h"); addProperty("level_field", "level") }).asJsonObject
      assertTrue(bars.toString(), bars.get("total").asLong >= 120)
      // Graylog refuses a leading wildcard by default. The error tells what to do.
      val wildcard = runCatching {
        McpLogTools.call("search_logs", logs, JsonObject().apply { addProperty("last", "3h"); addProperty("query", "service:*ders") })
      }.exceptionOrNull()
      assertTrue(wildcard.toString(), wildcard is McpToolError && "quoted value" in wildcard.message.orEmpty())
      // Graylog makes the "Sources" dashboard. Its widgets come as tables, and the counts match the messages.
      val sources = session.dashboards.find("Sources")
      assertNotNull(session.dashboards.list().toString(), sources)
      val widgets = session.dashboards.run(sources!!.id, 3 * 3600)
      val perSource = widgets.first { it.title == "Messages per Source" }
      assertEquals(perSource.toString(), "source", perSource.columns.first())
      assertTrue(perSource.toString(), perSource.rows.sumOf { it.last()?.toLong() ?: 0 } >= 120)
      val dashboardNode = session.children(session.children(null).single { it.kind == dev.restudio.data.api.NodeKind.FOLDER }).single { it.name == "Sources" }
      assertEquals(sources.id, dashboardNode.path[GraylogSession.DASHBOARD])
      val viaMcp = dev.restudio.data.ai.mcp.McpStoreTools.call("graylog_dashboard", session, JsonObject().apply {
        addProperty("dashboard", "sources"); addProperty("last", "3h")
      }).asJsonObject
      assertTrue(viaMcp.toString(), viaMcp.getAsJsonArray("widgets").any { it.asJsonObject.get("title").asString == "Messages per Source" && it.asJsonObject.has("rows") })
      // The access token of a user works without the user name.
      // Graylog gives no token to the root user, so the test makes a user.
      val graylogHeaders = mapOf("X-Requested-By" to "test", "Content-Type" to "application/json", "Accept" to "application/json")
      http("POST", "http://127.0.0.1:$web/api/users", "admin:admin",
           """{"username":"reader","password":"reader-password-1","email":"reader@example.com","first_name":"Log","last_name":"Reader","roles":["Reader"],"permissions":["streams:read:${stream.id}"]}""",
           graylogHeaders)
      val userId = JsonParser.parseString(http("GET", "http://127.0.0.1:$web/api/users/reader", "admin:admin", null, graylogHeaders)).asJsonObject.get("id").asString
      val token = JsonParser.parseString(http("POST", "http://127.0.0.1:$web/api/users/$userId/tokens/restudio", "admin:admin", "{}", graylogHeaders))
        .asJsonObject.get("token").asString
      val tokenSession = config.copy().apply { user = "" }.let { it.kind.adapter().connect(it, token) } as GraylogSession
      assertEquals(120L, tokenSession.logs.search(LogQuery(stream, "", QueryLanguage.GRAYLOG, range, size = 1)).total)
      // A bad query gives the reason of Graylog.
      val error = runCatching { logs.search(LogQuery(stream, "level:(", QueryLanguage.GRAYLOG, range)) }.exceptionOrNull()
      assertNotNull(error)
      assertTrue(logs.browserUrl(LogQuery(stream, "level:3", QueryLanguage.GRAYLOG, range)).startsWith("http://127.0.0.1:$web/streams/${stream.id}/search?q=level%3A3"))
    }
  }

  fun `test Elasticsearch and Kibana`() {
    if (!DockerSupport.enabled) return
    val network = "restudio-logs-kibana"
    val names = listOf("restudio-logs-es", "restudio-logs-kibana")
    DockerSupport.cleanup(names, listOf(network)) {
      DockerSupport.docker("network", "create", network)
      val esPort = DockerSupport.freePort()
      val kibanaPort = DockerSupport.freePort()
      DockerSupport.docker("run", "-d", "--name", names[0], "--network", network, "-p", "127.0.0.1:$esPort:9200", "-e", "discovery.type=single-node",
                           "-e", "xpack.security.enabled=true", "-e", "ELASTIC_PASSWORD=elastic123", "-e", "xpack.security.http.ssl.enabled=false",
                           "-e", "ES_JAVA_OPTS=-Xms512m -Xmx512m", "elasticsearch:9.5.7")
      val es = "http://127.0.0.1:$esPort"
      val token = DockerSupport.retry(180) {
        JsonParser.parseString(http("POST", "$es/_security/service/elastic/kibana/credential/token/restudio", "elastic:elastic123", null))
          .asJsonObject.getAsJsonObject("token").get("value").asString
      }
      DockerSupport.docker("run", "-d", "--name", names[1], "--network", network, "-p", "127.0.0.1:$kibanaPort:5601",
                           "-e", "ELASTICSEARCH_HOSTS=http://${names[0]}:9200", "-e", "ELASTICSEARCH_SERVICEACCOUNTTOKEN=$token", "kibana:9.5.7")
      http("POST", "$es/_bulk?refresh=true", "elastic:elastic123", elasticDocuments(150), mapOf("Content-Type" to "application/x-ndjson"))

      // Elasticsearch directly: the data stream is a stream of the view.
      val direct = ConnectionConfig().apply { kind = DataKind.ELASTICSEARCH; host = "127.0.0.1"; port = esPort; user = "elastic" }
      val elastic = direct.kind.adapter().connect(direct, "elastic123") as ElasticSession
      val dataStream = elastic.logs.streams().first { it.id == "logs-app-default" }
      assertEquals("@timestamp", dataStream.timeField)
      checkSource(elastic.logs, dataStream, QueryLanguage.KQL, "log.level: ERROR", levelField = "log.level", serviceField = "service.name", traceField = "trace.id", total = 150)
      // An API key in the password field, without a user.
      val key = JsonParser.parseString(http("POST", "$es/_security/api_key", "elastic:elastic123", """{"name":"restudio"}""")).asJsonObject.get("encoded").asString
      val keyed = direct.copy().apply { user = "" }.let { it.kind.adapter().connect(it, key) } as ElasticSession
      assertEquals(150L, keyed.logs.search(LogQuery(dataStream, "", QueryLanguage.KQL, TimeRange.Relative(3 * 3600), size = 1)).total)

      // Kibana: a data view and a saved search with a query, columns and a filter.
      val kibana = "http://127.0.0.1:$kibanaPort"
      val headers = mapOf("kbn-xsrf" to "true", "Content-Type" to "application/json")
      val viewId = DockerSupport.retry(240) {
        JsonParser.parseString(http("POST", "$kibana/api/data_views/data_view", "elastic:elastic123",
                                    """{"data_view":{"title":"logs-*","name":"App logs","timeFieldName":"@timestamp"}}""", headers))
          .asJsonObject.getAsJsonObject("data_view").get("id").asString
      }
      val searchSource = """{"query":{"query":"log.level:ERROR","language":"kuery"},"filter":[{"meta":{"key":"service.name","type":"phrase","negate":false,"disabled":false,"params":{"query":"orders"}},"query":{"match_phrase":{"service.name":"orders"}}}],"indexRefName":"kibanaSavedObjectMeta.searchSourceJSON.index"}"""
      http("POST", "$kibana/api/saved_objects/search", "elastic:elastic123", JsonObject().apply {
        add("attributes", JsonObject().apply {
          addProperty("title", "Order errors")
          add("columns", JsonParser.parseString("""["service.name","message"]"""))
          add("kibanaSavedObjectMeta", JsonObject().apply { addProperty("searchSourceJSON", searchSource) })
        })
        add("references", JsonParser.parseString("""[{"name":"kibanaSavedObjectMeta.searchSourceJSON.index","type":"index-pattern","id":"$viewId"}]"""))
      }.toString(), headers)
      val config = ConnectionConfig().apply { kind = DataKind.KIBANA; host = "127.0.0.1"; port = kibanaPort; user = "elastic" }
      val session = config.kind.adapter().connect(config, "elastic123") as KibanaSession
      assertEquals(listOf("Data Views", "Saved Searches", "Indices"), session.children(null).map { it.name })
      assertEquals(listOf("App logs"), session.children(session.children(null)[0]).map { it.name })
      val saved = session.logs.streams().first { it.kind == LogStream.Kind.SAVED_SEARCH }
      assertEquals("Order errors", saved.title)
      assertEquals("log.level:ERROR", saved.savedQuery)
      assertEquals(listOf("service.name", "message"), saved.savedColumns)
      assertEquals(listOf(LogFilter("service.name", "orders")), (session.logs as KibanaLogs).savedFilters(saved))
      val view = session.logs.streams().first { it.kind == LogStream.Kind.DATA_VIEW }
      checkSource(session.logs, view, QueryLanguage.KQL, "log.level: ERROR", levelField = "log.level", serviceField = "service.name", traceField = "trace.id", total = 150)
      assertTrue(session.children(session.children(null)[2]).any { it.name.contains("logs-app-default") })
      assertTrue(session.logs.browserUrl(LogQuery(view, "a:'b'", QueryLanguage.KQL, TimeRange.Relative(900)))!!
                   .contains("dataViewId:'$viewId'"))

      // A user without the Dev Tools privilege searches through the search API of Discover.
      http("PUT", "$kibana/api/security/role/discover_only", "elastic:elastic123",
           """{"elasticsearch":{"indices":[{"names":["logs-*"],"privileges":["read","view_index_metadata"]}]},"kibana":[{"base":[],"feature":{"discover":["read"]},"spaces":["*"]}]}""", headers)
      http("POST", "$es/_security/user/reader", "elastic:elastic123", """{"password":"reader123","roles":["discover_only"]}""")
      val reader = config.copy().apply { user = "reader" }.let { it.kind.adapter().connect(it, "reader123") } as KibanaSession
      val readerView = reader.logs.streams().first { it.kind == LogStream.Kind.DATA_VIEW }
      assertEquals(150L, reader.logs.search(LogQuery(readerView, "", QueryLanguage.KQL, TimeRange.Relative(3 * 3600), size = 5)).total)
    }
  }

  fun `test OpenSearch Dashboards`() {
    if (!DockerSupport.enabled) return
    val network = "restudio-logs-osd"
    val names = listOf("restudio-logs-os", "restudio-logs-osd")
    DockerSupport.cleanup(names, listOf(network)) {
      DockerSupport.docker("network", "create", network)
      val osPort = DockerSupport.freePort()
      val dashboardsPort = DockerSupport.freePort()
      DockerSupport.docker("run", "-d", "--name", names[0], "--network", network, "-p", "127.0.0.1:$osPort:9200", "-e", "discovery.type=single-node",
                           "-e", "DISABLE_SECURITY_PLUGIN=true", "-e", "DISABLE_INSTALL_DEMO_CONFIG=true", "-e", "OPENSEARCH_JAVA_OPTS=-Xms512m -Xmx512m",
                           "opensearchproject/opensearch:2.19.2")
      DockerSupport.docker("run", "-d", "--name", names[1], "--network", network, "-p", "127.0.0.1:$dashboardsPort:5601",
                           "-e", "OPENSEARCH_HOSTS=[\"http://${names[0]}:9200\"]", "-e", "DISABLE_SECURITY_DASHBOARDS_PLUGIN=true",
                           "opensearchproject/opensearch-dashboards:2.19.2")
      val os = "http://127.0.0.1:$osPort"
      DockerSupport.retry(180) { http("PUT", "$os/logs-app-2026.12.18", null, """{"mappings":{"properties":{"@timestamp":{"type":"date"},"log":{"properties":{"level":{"type":"keyword"}}},"service":{"properties":{"name":{"type":"keyword"}}},"trace":{"properties":{"id":{"type":"keyword"}}}}}}""", mapOf("Content-Type" to "application/json")) }
      http("POST", "$os/_bulk?refresh=true", null, elasticDocuments(80, "logs-app-2026.12.18", "index"), mapOf("Content-Type" to "application/x-ndjson"))
      val dashboards = "http://127.0.0.1:$dashboardsPort"
      DockerSupport.retry(240) {
        http("POST", "$dashboards/api/saved_objects/index-pattern/app", null, """{"attributes":{"title":"logs-*","timeFieldName":"@timestamp"}}""",
             mapOf("osd-xsrf" to "true", "Content-Type" to "application/json"))
      }
      val config = ConnectionConfig().apply { kind = DataKind.KIBANA; host = "127.0.0.1"; port = dashboardsPort }
      val session = config.kind.adapter().connect(config, null) as KibanaSession
      val view = session.logs.streams().single { it.kind == LogStream.Kind.DATA_VIEW }
      assertEquals("logs-*", view.title)
      checkSource(session.logs, view, QueryLanguage.KQL, "log.level: ERROR", levelField = "log.level", serviceField = "service.name", traceField = "trace.id", total = 80)
      // The plain OpenSearch connection finds the index pattern of the dated index.
      val plain = ConnectionConfig().apply { kind = DataKind.ELASTICSEARCH; host = "127.0.0.1"; port = osPort }
      val direct = plain.kind.adapter().connect(plain, null) as ElasticSession
      assertTrue(direct.logs.streams().any { it.id == "logs-app-*" })
    }
  }

  /** The search, the pages, the filters, the histogram and the field values of [stream]. */
  private fun checkSource(logs: LogSource, stream: LogStream, language: QueryLanguage, errorQuery: String, levelField: String, serviceField: String,
                          traceField: String, total: Long) {
    val range = TimeRange.Relative(3 * 3600)
    val fields = logs.fields(stream).map { it.name }
    assertTrue(fields.toString(), levelField in fields && serviceField in fields && traceField in fields)

    // All records in pages of 25, the newest first, without a record twice.
    val seen = LinkedHashSet<String>()
    var query = LogQuery(stream, "", language, range, size = 25)
    val times = ArrayList<Instant>()
    while (true) {
      val page = logs.search(query)
      assertEquals(total, page.total)
      page.records.forEach { record -> assertTrue("Twice: ${record.id}", seen.add(record.id)); times += record.time!! }
      query = query.copy(after = page.next ?: break)
    }
    assertEquals(total, seen.size.toLong())
    assertEquals(times.sortedDescending(), times)
    val oldest = logs.search(LogQuery(stream, "", language, range, size = 3, ascending = true)).records.map { it.time!! }
    assertEquals(times.takeLast(3).reversed(), oldest)

    // The query and the filters.
    val errors = logs.search(LogQuery(stream, errorQuery, language, range, size = 500))
    assertTrue(errors.records.isNotEmpty())
    assertTrue(errors.records.all { it.text(levelField) in setOf("3", "ERROR") })
    val orders = logs.search(LogQuery(stream, errorQuery, language, range, listOf(LogFilter(serviceField, "orders")), size = 500))
    val notOrders = logs.search(LogQuery(stream, errorQuery, language, range, listOf(LogFilter(serviceField, "orders", negate = true)), size = 500))
    assertEquals(errors.total, orders.total!! + notOrders.total!!)
    assertTrue(orders.records.all { it.text(serviceField) == "orders" })
    val withTrace = logs.search(LogQuery(stream, "", language, range, listOf(LogFilter(traceField, null)), size = 1))
    assertEquals(total, withTrace.total)
    val disabled = logs.search(LogQuery(stream, "", language, range, listOf(LogFilter(serviceField, "orders", enabled = false)), size = 1))
    assertEquals(total, disabled.total)

    // The histogram counts all records and splits them by level.
    val histogram = logs.histogram(LogQuery(stream, "", language, range), 60, levelField)
    assertEquals(total, histogram.buckets.sumOf { it.count })
    assertTrue(histogram.buckets.size in 30..200)
    assertEquals(total, histogram.buckets.sumOf { bucket -> bucket.levels.values.sum() })
    val emptyBuckets = histogram.buckets.count { it.count == 0L }
    assertTrue("The histogram needs the empty intervals too", emptyBuckets > 0)

    // The most frequent values.
    val values = logs.values(LogQuery(stream, "", language, range), serviceField, 5)
    assertEquals(setOf("orders", "payments"), values.values.map { it.first }.toSet())
    assertEquals(total, values.total)
    assertEquals(total, values.values.sumOf { it.second } + values.other)

    checkMcp(logs, stream, errorQuery, levelField, serviceField, total)
  }

  /** The MCP log tools on the same source: the pages with a cursor, the counts, the values and the records around a time. */
  private fun checkMcp(logs: LogSource, stream: LogStream, errorQuery: String, levelField: String, serviceField: String, total: Long) {
    fun call(name: String, vararg arguments: Pair<String, Any>): JsonObject {
      val json = JsonObject()
      json.addProperty("stream", stream.id.ifEmpty { stream.title })
      for ((key, value) in arguments) when (value) {
        is String -> json.addProperty(key, value)
        is Number -> json.addProperty(key, value)
        is JsonElement -> json.add(key, value)
        else -> error(value)
      }
      return McpLogTools.call(name, logs, json).asJsonObject
    }
    val streams = McpLogTools.call("list_log_streams", logs, JsonObject()).asJsonObject.getAsJsonArray("streams")
    assertTrue(streams.toString(), streams.any { it.asJsonObject.get("title").asString == stream.title })
    val fieldNames = call("list_log_fields").getAsJsonArray("fields").map { it.asJsonObject.get("name").asString }
    assertTrue(serviceField in fieldNames)

    val first = call("search_logs", "last" to "3h", "limit" to 40)
    assertEquals(total, first.get("total").asLong)
    assertEquals(40, first.getAsJsonArray("records").size())
    val second = call("search_logs", "last" to "3h", "limit" to 40, "cursor" to first.get("cursor").asString)
    val ids = (first.getAsJsonArray("records") + second.getAsJsonArray("records")).map { it.asJsonObject.get("id").asString }
    assertEquals(80, ids.toSet().size)
    val only = call("search_logs", "last" to "3h", "limit" to 1, "fields" to JsonParser.parseString("[\"$serviceField\"]"))
    assertEquals(setOf(serviceField), only.getAsJsonArray("records")[0].asJsonObject.getAsJsonObject("fields").keySet())
    val filtered = call("search_logs", "last" to "3h", "limit" to 1, "query" to errorQuery,
                        "filters" to JsonParser.parseString("""[{"field":"$serviceField","value":"orders"}]"""))
    assertTrue(filtered.get("total").asLong in 1 until total)
    val missingRange = runCatching { McpLogTools.call("search_logs", logs, JsonObject().apply { addProperty("stream", stream.id.ifEmpty { stream.title }) }) }
    assertTrue(missingRange.exceptionOrNull() is McpToolError)

    val histogram = call("log_histogram", "last" to "3h", "buckets" to 20, "level_field" to levelField)
    assertEquals(total, histogram.get("total").asLong)
    val values = call("log_field_values", "last" to "3h", "field" to serviceField)
    assertEquals(setOf("orders", "payments"), values.getAsJsonArray("values").map { it.asJsonObject.get("value").asString }.toSet())

    // The records around the tenth newest record: the older side ends with it, the newer side starts after it.
    val middle = call("search_logs", "last" to "3h", "limit" to 10).getAsJsonArray("records").last().asJsonObject
    val context = call("log_context", "time" to middle.get("time").asString, "before" to 3, "after" to 4)
    val before = context.getAsJsonArray("before").map { Instant.parse(it.asJsonObject.get("time").asString) }
    val after = context.getAsJsonArray("after").map { Instant.parse(it.asJsonObject.get("time").asString) }
    val time = Instant.parse(middle.get("time").asString)
    assertEquals(3, before.size)
    assertEquals(4, after.size)
    assertEquals(before.sorted(), before)
    assertEquals(after.sorted(), after)
    assertTrue(before.all { !it.isAfter(time) } && after.all { it.isAfter(time) })
  }

  /** GELF messages over the last two hours, with the null byte after each, for a GELF TCP input. */
  private fun gelfMessages(count: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    for (i in 0 until count) {
      val message = JsonObject().apply {
        addProperty("version", "1.1")
        addProperty("host", listOf("api-1", "api-2", "worker-1")[i % 3])
        addProperty("short_message", "order ${1000 + i} done")
        addProperty("level", listOf(3, 4, 6, 6, 7)[i % 5])
        addProperty("_service", if (i % 2 == 0) "orders" else "payments")
        addProperty("_trace_id", "t${i % 20}")
        addProperty("timestamp", (now.toEpochMilli() - i * 50_000L) / 1000.0)
      }
      out.write(message.toString().toByteArray())
      out.write(0)
    }
    return out.toByteArray()
  }

  private fun elasticDocuments(count: Int, index: String = "logs-app-default", action: String = "create"): String = buildString {
    for (i in 0 until count) {
      append("""{"$action":{"_index":"$index"}}""").append('\n')
      val time = now.minusSeconds(i * 60L)
      append(JsonObject().apply {
        addProperty("@timestamp", time.toString())
        add("log", JsonObject().apply { addProperty("level", listOf("ERROR", "WARN", "INFO", "INFO", "DEBUG")[i % 5]) })
        addProperty("message", "GET /api/orders/$i")
        add("service", JsonObject().apply { addProperty("name", if (i % 2 == 0) "orders" else "payments") })
        add("trace", JsonObject().apply { addProperty("id", "tr${i % 20}") })
      }.toString()).append('\n')
    }
  }

  private fun http(method: String, url: String, auth: String?, body: String?, headers: Map<String, String> = mapOf("Content-Type" to "application/json")): String {
    val connection = URI.create(url).toURL().openConnection() as HttpURLConnection
    connection.requestMethod = method
    auth?.let { connection.setRequestProperty("Authorization", "Basic " + Base64.getEncoder().encodeToString(it.toByteArray())) }
    headers.forEach(connection::setRequestProperty)
    if (body != null) {
      connection.doOutput = true
      connection.outputStream.use { it.write(body.toByteArray()) }
    }
    val status = connection.responseCode
    val text = (if (status >= 400) connection.errorStream else connection.inputStream)?.use { it.readBytes().decodeToString() }.orEmpty()
    check(status < 400) { "$method $url: HTTP $status $text" }
    return text
  }
}
