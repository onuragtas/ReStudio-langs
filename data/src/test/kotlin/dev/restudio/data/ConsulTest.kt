package dev.restudio.data

import com.google.gson.JsonObject
import com.intellij.ide.util.PropertiesComponent
import com.intellij.testFramework.HeavyPlatformTestCase
import com.sun.net.httpserver.HttpServer
import dev.restudio.data.ai.AiAccess
import dev.restudio.data.ai.mcp.McpToolError
import dev.restudio.data.ai.mcp.McpTools
import dev.restudio.data.api.NodeKind
import dev.restudio.data.consul.ApplyTargets
import dev.restudio.data.consul.ConsulAddress
import dev.restudio.data.consul.ConsulFile
import dev.restudio.data.consul.ConsulLayout
import dev.restudio.data.consul.ConsulSession
import dev.restudio.data.consul.EnvironmentFile
import dev.restudio.data.consul.EnvironmentWriter
import dev.restudio.data.consul.FileChange
import dev.restudio.data.consul.GitIgnore
import dev.restudio.data.consul.consul
import dev.restudio.data.model.ConnectionConfig
import dev.restudio.data.model.DataKind
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** The Consul connection against a small HTTP server, and the files of an environment. */
class ConsulTest : HeavyPlatformTestCase() {
  fun `test the address of a UI page gives the server and the datacenter`() {
    assertEquals(ConsulAddress("https://consul.example.com", "dc1"), ConsulAddress.of("https://consul.example.com/ui/dc1/kv/team/app/test/a.json", 8500, false))
    assertEquals(ConsulAddress("https://consul.example.com/consul", ""), ConsulAddress.of("https://consul.example.com/consul/", 8500, false))
    assertEquals(ConsulAddress("http://localhost:8500", ""), ConsulAddress.of("localhost", 8500, false))
    assertEquals(ConsulAddress("https://consul.lan:8501", ""), ConsulAddress.of(" consul.lan:8501 ", 8500, true))
  }

  fun `test the environment is after the team and the project`() {
    assertEquals(ConsulFile("team/app", "test", "appsettings.json"), ConsulLayout.parse("team/app/test/appsettings.json"))
    assertEquals(ConsulFile("team/app", "test", "config/dev/a.yml"), ConsulLayout.parse("team/app/test/config/dev/a.yml"))
    // An unknown name at the usual place.
    assertEquals(ConsulFile("team/app", "tr-west", "a.json"), ConsulLayout.parse("team/app/tr-west/a.json"))
    assertEquals(ConsulFile("team/test-api", "qa", "a.json"), ConsulLayout.parse("team/test-api/qa/a.json"))
    // Other layouts with a known name.
    assertEquals(ConsulFile("app", "prod", "a.json"), ConsulLayout.parse("app/prod/a.json"))
    assertEquals(ConsulFile("company/team/app", "dev", "a.json"), ConsulLayout.parse("company/team/app/dev/a.json"))
    assertNull(ConsulLayout.parse("team/app/a.json"))
    assertNull(ConsulLayout.parse("team/app/test/"))
  }

  fun `test a key cannot leave the target folder`() {
    for (path in listOf("../a", "a/../../b", ".git/hooks/post-checkout", "x/.GIT/config", "a\\..\\b", "C:/a", "./a")) {
      assertNull(path, ConsulLayout.parse("team/app/test/$path"))
    }
  }

  fun `test the project and the folder come from the open project`() {
    val projects = listOf("team/payment-api", "team/orders")
    assertEquals("team/payment-api", ConsulLayout.guess(projects, listOf("PaymentApi")))
    assertNull(ConsulLayout.guess(projects + "other/orders", listOf("orders")))
    val files = listOf("/p/src/Api/appsettings.json", "/p/src/Api/bin/Debug/appsettings.json", "/q/appsettings.json")
    assertEquals("/p/src/Api", ConsulLayout.targetFolder("/p", listOf("appsettings.json"), files))
    assertEquals("/p", ConsulLayout.targetFolder("/p", listOf("appsettings.json"), files + "/p/appsettings.json"))
    assertEquals("/p", ConsulLayout.targetFolder("/p", listOf("appsettings.json"), files + "/p/src/Jobs/appsettings.json"))
    assertEquals("/p", ConsulLayout.targetFolder("/p", listOf("new.json"), emptyList()))
  }

  fun `test the search for the files skips the build folders`() {
    val base = Files.createDirectories(tempDir.newPath("search"))
    for (folder in listOf("src/Api", "src/Api/bin/Debug", "node_modules/x", ".cache")) {
      Files.createDirectories(base.resolve(folder)).resolve("appsettings.json").writeText("{}")
    }
    base.resolve("src/Api/other.json").writeText("{}")
    assertEquals(listOf("$base/src/Api/appsettings.json"), ConsulLayout.findFiles(base, listOf("config/appsettings.json")))
  }

  fun `test the session reads the tree and the values with the token`() {
    val value = Base64.getEncoder().encodeToString("""{"a": "ş"}""".toByteArray())
    val requests = mutableListOf<String>()
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/") { exchange ->
      val request = exchange.requestURI.rawPath + "?" + exchange.requestURI.rawQuery
      requests += request
      val answer = when {
        exchange.requestHeaders.getFirst("X-Consul-Token") != "secret" -> 403 to "ACL not found"
        request == "/v1/kv/?keys&separator=%2F&dc=dc2" -> 200 to """["team/"]"""
        request == "/v1/kv/team/my%20app/?keys&separator=%2F&dc=dc2" -> 200 to """["team/my app/", "team/my app/b.json", "team/my app/test/"]"""
        request == "/v1/kv/team/my%20app/test/?recurse&dc=dc2" ->
          200 to """[{"Key": "team/my app/test/", "Value": null}, {"Key": "team/my app/test/a.json", "Value": "$value"}, {"Key": "team/my app/test/empty", "Value": null}]"""
        request == "/v1/kv/moved?raw&dc=dc2" -> 302 to ""
        else -> 404 to ""
      }
      val bytes = answer.second.toByteArray()
      if (answer.first == 302) exchange.responseHeaders.add("Location", "http://127.0.0.1:${server.address.port}/login")
      exchange.sendResponseHeaders(answer.first, if (bytes.isEmpty()) -1 else bytes.size.toLong())
      exchange.responseBody.use { it.write(bytes) }
    }
    server.start()
    try {
      val config = ConnectionConfig().apply { kind = DataKind.CONSUL; host = "http://127.0.0.1:${server.address.port}/ui/dc2/kv" }
      assertTrue(runCatching { config.kind.adapter().connect(config, "wrong") }.exceptionOrNull()!!.message!!.contains("ACL not found"))
      config.kind.adapter().connect(config, "secret").use { session ->
        val consul = session.consul()!!
        assertEquals(listOf("team"), session.children(null).map { it.name })
        val rows = session.children(session.children(null).single().copy(path = mapOf(ConsulSession.PREFIX to "team/my app/")))
        assertEquals(listOf("test" to NodeKind.FOLDER, "b.json" to NodeKind.KEY), rows.map { it.name to it.kind })
        val values = consul.values("team/my app/test/").mapValues { it.value.decodeToString() }
        assertEquals(mapOf("team/my app/test/a.json" to """{"a": "ş"}""", "team/my app/test/empty" to ""), values)
        assertTrue(runCatching { consul.value("nothing") }.isFailure)
        // The token does not go to the target of a redirect.
        assertTrue(runCatching { consul.value("moved") }.isFailure)
        assertTrue(requests.none { "login" in it })
      }
    }
    finally {
      server.stop(0)
    }
  }

  fun `test the write changes only the selected files and keeps the line ends`() {
    val folder = Files.createDirectories(tempDir.newPath("app"))
    folder.resolve("a.json").writeText("{\r\n  \"a\": 1\r\n}")
    folder.resolve("same.json").writeText("x\r\ny")
    fun file(path: String, text: String) = EnvironmentFile(path, folder.resolve(path), text.toByteArray())
    val files = listOf(file("a.json", "{\n  \"a\": 2\n}"), file("same.json", "x\ny"), file("config/new.yml", "b: 1\n"))
    assertEquals(listOf(FileChange.CHANGED, FileChange.SAME, FileChange.NEW), files.map { it.change })
    assertEquals(listOf(true, false, true), files.map { it.selected })
    EnvironmentWriter.write(project, "test", files.filter { it.selected })
    assertEquals("{\r\n  \"a\": 2\r\n}", folder.resolve("a.json").readText())
    assertEquals("x\r\ny", folder.resolve("same.json").readText())
    assertEquals("b: 1\n", folder.resolve("config/new.yml").readText())
  }

  fun `test the files that a commit can take`() {
    val folder = Files.createDirectories(tempDir.newPath("repo"))
    val paths = listOf(folder.resolve("config/new/secret.json"), folder.resolve("appsettings.json"))
    assertEquals(emptyList<Path>(), GitIgnore.notIgnored(paths))
    assertEquals(0, ProcessBuilder("git", "init", "-q", folder.toString()).start().waitFor())
    assertEquals(paths, GitIgnore.notIgnored(paths))
    folder.resolve(".gitignore").writeText("secret.json\n")
    assertEquals(listOf(folder.resolve("appsettings.json")), GitIgnore.notIgnored(paths))
  }

  fun `test each Consul project keeps its targets`() {
    val properties = PropertiesComponent.getInstance(project)
    val targets = ApplyTargets("src/Api", mapOf("appsettings.json" to "src/Jobs/local.json", "a b.yml" to "/etc/app/a.yml"))
    targets.save(properties, "team/app")
    assertEquals(targets, ApplyTargets.load(properties, "team/app"))
    assertEquals(ApplyTargets(), ApplyTargets.load(properties, "team/other"))
    // The project folder itself is also a choice.
    ApplyTargets("").save(properties, "team/app")
    assertEquals(ApplyTargets(""), ApplyTargets.load(properties, "team/app"))
  }

  fun `test a target is relative to the project folder`() {
    val base = Files.createDirectories(tempDir.newPath("targets"))
    Files.createDirectories(base.resolve("src"))
    assertEquals(base, ApplyTargets.resolve(base, ""))
    assertEquals("", ApplyTargets.show(base, base))
    assertEquals(base.resolve("x/b.json"), ApplyTargets.resolveFile(base, "x/b.json", "a.json"))
    // A folder gets the name of the file.
    assertEquals(base.resolve("src/a.json"), ApplyTargets.resolveFile(base, "src", "a.json"))
    assertEquals(base.resolve("new/a.json"), ApplyTargets.resolveFile(base, "new/", "a.json"))
    val outside = base.resolveSibling("outside.json")
    assertEquals(outside, ApplyTargets.resolveFile(base, outside.toString(), "a.json"))
    assertEquals("src/a.json", ApplyTargets.show(base, base.resolve("src/a.json")))
    assertEquals(outside.toString(), ApplyTargets.show(base, outside))
  }

  fun `test the MCP server reads the keys of Consul`() {
    val store = mapOf("app/test/a.json" to "ş".toByteArray(), "app/test/b.bin" to byteArrayOf(-1, 0))
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/v1/kv/") { exchange ->
      val prefix = exchange.requestURI.path.removePrefix("/v1/kv/")
      val query = exchange.requestURI.rawQuery
      val found = store.filterKeys { it.startsWith(prefix) }
      val answer = when {
        query == "raw" -> store[prefix]
        found.isEmpty() -> null
        query == "recurse" -> found.entries.joinToString(",", "[", "]") { """{"Key": "${it.key}", "Value": "${Base64.getEncoder().encodeToString(it.value)}"}""" }.toByteArray()
        query.startsWith("keys&") -> """["app/"]""".toByteArray()
        else -> found.keys.joinToString(",", "[", "]") { "\"$it\"" }.toByteArray()
      }
      exchange.sendResponseHeaders(if (answer == null) 404 else 200, answer?.size?.toLong() ?: -1)
      exchange.responseBody.use { if (answer != null) it.write(answer) }
    }
    server.start()
    try {
      val config = ConnectionConfig().apply { name = "settings"; kind = DataKind.CONSUL; host = "http://127.0.0.1:${server.address.port}" }
      McpTools({ listOf(config) }, { false }, { null }, { null }).use { tools ->
        fun call(tool: String, key: String) = tools.call(tool, JsonObject().apply { addProperty("connection", "settings"); addProperty("key", key); addProperty("sql", "x") }).toString()
        assertTrue(call("list_objects", "").contains("\"app\""))
        assertEquals("""[{"key":"app/test/a.json","value":"ş"}]""", call("read_key", "app/test/a.json"))
        assertEquals("""[{"key":"app/test/a.json","value":"ş"},{"key":"app/test/b.bin","base64":"/wA="}]""", call("read_key", "app/"))
        assertTrue(runCatching { call("read_key", "none") }.exceptionOrNull() is McpToolError)
        assertTrue(runCatching { call("run_query", "") }.exceptionOrNull()!!.message!!.contains("read_key"))
        // Only the highest level gives the values.
        config.aiAccess = AiAccess.COLUMNS
        assertTrue(runCatching { call("read_key", "app/test/a.json") }.exceptionOrNull() is McpToolError)
        config.aiAccess = AiAccess.NONE
        assertTrue(tools.call("list_connections", JsonObject()).toString().contains("\"hidden\":1"))
      }
    }
    finally {
      server.stop(0)
    }
  }
}
