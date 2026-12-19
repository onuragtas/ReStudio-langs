package dev.restudio.data

import com.google.gson.JsonObject
import com.sun.net.httpserver.HttpServer
import dev.restudio.data.ai.agent.AgentHost
import dev.restudio.data.ai.agent.AgentMcp
import dev.restudio.data.ai.agent.AgentMcpConfig
import dev.restudio.data.ai.agent.AgentMcpError
import dev.restudio.data.ai.agent.AgentMcpServer
import dev.restudio.data.ai.agent.AgentToolCall
import dev.restudio.data.ai.agent.AgentTools
import junit.framework.TestCase
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path

class AgentMcpTest : TestCase() {
  private lateinit var root: Path
  private val approvals = ArrayList<String>()
  private var approve = true

  private val host = object : AgentHost {
    override fun approveEdit(path: Path, before: String?, after: String) = true
    override fun approveCommand(command: String) = true
    override fun approveMcp(server: String, tool: String, arguments: String): Boolean {
      approvals.add("$server/$tool $arguments")
      return approve
    }
  }

  override fun setUp() {
    super.setUp()
    root = Files.createTempDirectory("agent-mcp")
  }

  override fun tearDown() {
    root.toFile().deleteRecursively()
    super.tearDown()
  }

  fun `test the settings use the format of Claude Desktop`() {
    val servers = AgentMcpConfig.parse("""
      {"mcpServers": {
        "github": {"command": "npx", "args": ["-y", "server-github"], "env": {"GITHUB_TOKEN": "${'$'}{env:TOKEN}"}},
        "docs": {"url": "https://example.org/mcp", "headers": {"Authorization": "Bearer ${'$'}{env:TOKEN}"}},
        "old": {"command": "x", "disabled": true}
      }}
    """) { name -> if (name == "TOKEN") "abc" else null }
    assertEquals(listOf("github", "docs"), servers.map { it.name })
    assertEquals(listOf("npx", "-y", "server-github"), servers[0].command)
    assertEquals(mapOf("GITHUB_TOKEN" to "abc"), servers[0].env)
    assertEquals("https://example.org/mcp", servers[1].url)
    assertEquals(mapOf("Authorization" to "Bearer abc"), servers[1].headers)
    assertTrue(AgentMcpConfig.parse("  ").isEmpty())
    assertThrows { AgentMcpConfig.parse("[1]") }
    assertThrows { AgentMcpConfig.parse("""{"mcpServers": {"a": {"args": []}}}""") }
  }

  fun `test the tool names fit the APIs`() {
    val used = HashSet<String>()
    assertEquals("mcp_my_server_get_issue", AgentMcp.uniqueName("my server", "get.issue", used))
    assertEquals("mcp_my_server_get_issue_2", AgentMcp.uniqueName("my-server".replace('-', ' '), "get issue", used))
    assertEquals(64, AgentMcp.uniqueName("s", "x".repeat(100), used).length)
  }

  fun `test the agent uses the tools of a stdio server`() {
    val server = Files.writeString(root.resolve("Fake.java"), FAKE_SERVER)
    val java = ProcessHandle.current().info().command().get()
    AgentMcp(listOf(AgentMcpServer("fake", listOf(java, server.toString()), mapOf("GREETING" to "Hello"))), root).use { mcp ->
      val tools = AgentTools(root, host, mcp = mcp)
      val names = tools.definitions().map { it.name }
      assertTrue(names.toString(), "mcp_fake_greet" in names && "mcp_fake_delete" in names)
      assertEquals("Hello, Ada", tools.call(AgentToolCall("1", "mcp_fake_greet", """{"name":"Ada"}""")).text)
      // A tool without readOnlyHint asks first.
      assertTrue(approvals.isEmpty())
      assertEquals("Deleted x", tools.call(AgentToolCall("2", "mcp_fake_delete", """{"id":"x"}""")).text)
      assertEquals(listOf("fake/delete {\"id\":\"x\"}"), approvals)
      approve = false
      assertEquals(AgentTools.REJECTED, tools.call(AgentToolCall("3", "mcp_fake_delete", """{"id":"y"}""")).text)
      // An error of the tool goes to the model as an error.
      val failed = tools.call(AgentToolCall("4", "mcp_fake_greet", """{}"""))
      assertTrue(failed.text, failed.isError && "name is missing" in failed.text)
      // The plan mode gives only the read-only tools.
      val plan = AgentTools(root, host, readOnly = { true }, mcp = mcp).definitions().map { it.name }
      assertTrue(plan.toString(), "mcp_fake_greet" in plan && "mcp_fake_delete" !in plan)
    }
  }

  fun `test a server that does not start gives an error and the others still work`() {
    val server = Files.writeString(root.resolve("Fake.java"), FAKE_SERVER)
    val java = ProcessHandle.current().info().command().get()
    AgentMcp(listOf(AgentMcpServer("missing", listOf(root.resolve("no-such-command").toString())), AgentMcpServer("fake", listOf(java, server.toString()))), root).use { mcp ->
      assertEquals(2, mcp.tools().size)
      assertTrue(mcp.errors.toString(), mcp.errors.single().startsWith("missing: Cannot start"))
    }
  }

  fun `test the agent uses the tools of an HTTP server with an event stream`() {
    val sessions = ArrayList<String?>()
    val http = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    http.createContext("/mcp") { exchange ->
      val request = com.google.gson.JsonParser.parseString(exchange.requestBody.readAllBytes().decodeToString()).asJsonObject
      sessions.add(exchange.requestHeaders.getFirst("Mcp-Session-Id"))
      val method = request.get("method").asString
      if (!request.has("id")) {
        exchange.sendResponseHeaders(202, -1)
        exchange.close()
        return@createContext
      }
      val result = when (method) {
        "initialize" -> """{"protocolVersion":"2025-06-18","capabilities":{"tools":{}},"serverInfo":{"name":"t","version":"1"}}"""
        "tools/list" -> """{"tools":[{"name":"time","description":"The time.","inputSchema":{"type":"object"},"annotations":{"readOnlyHint":true}}]}"""
        else -> """{"content":[{"type":"text","text":"12:00"}]}"""
      }
      val id = request.get("id")
      val body = "event: message\ndata: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{}}\n\n" +
                 "event: message\ndata: {\"jsonrpc\":\"2.0\",\"id\":$id,\"result\":$result}\n\n"
      exchange.responseHeaders.add("Content-Type", "text/event-stream")
      if (method == "initialize") exchange.responseHeaders.add("Mcp-Session-Id", "s1")
      val bytes = body.toByteArray()
      exchange.sendResponseHeaders(200, bytes.size.toLong())
      exchange.responseBody.use { it.write(bytes) }
    }
    http.start()
    try {
      val url = "http://127.0.0.1:${http.address.port}/mcp"
      AgentMcp(listOf(AgentMcpServer("clock", url = url)), root).use { mcp ->
        val tools = AgentTools(root, host, mcp = mcp)
        assertEquals("12:00", tools.call(AgentToolCall("1", "mcp_clock_time", "{}")).text)
        assertTrue(approvals.isEmpty())
        assertEquals(listOf(null, "s1", "s1", "s1"), sessions)
      }
    }
    finally {
      http.stop(0)
    }
  }

  private fun assertThrows(block: () -> Unit) {
    try {
      block()
      fail("No AgentMcpError")
    }
    catch (_: AgentMcpError) {
    }
  }

  private companion object {
    /** A small MCP server on stdio, as one Java source file. The Java launcher runs it without a build. */
    val FAKE_SERVER = """
      import java.io.*;
      import java.util.regex.*;
      public class Fake {
        public static void main(String[] args) throws Exception {
          BufferedReader in = new BufferedReader(new InputStreamReader(System.in, "UTF-8"));
          PrintStream out = new PrintStream(System.out, true, "UTF-8");
          String line;
          while ((line = in.readLine()) != null) {
            Matcher id = Pattern.compile("\"id\":(\\d+)").matcher(line);
            if (!id.find()) continue;
            String result;
            if (line.contains("\"initialize\"")) result = "{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{\"tools\":{}},\"serverInfo\":{\"name\":\"fake\",\"version\":\"1\"}}";
            else if (line.contains("\"tools/list\"")) result = "{\"tools\":[" +
              "{\"name\":\"greet\",\"description\":\"Greets.\",\"inputSchema\":{\"type\":\"object\",\"properties\":{\"name\":{\"type\":\"string\"}}},\"annotations\":{\"readOnlyHint\":true}}," +
              "{\"name\":\"delete\",\"description\":\"Deletes.\",\"inputSchema\":{\"type\":\"object\"}}]}";
            else {
              Matcher name = Pattern.compile("\"name\":\"([^\"]*)\"\\}").matcher(line);
              Matcher value = Pattern.compile("\"(?:name|id)\":\"([^\"]*)\"\\}").matcher(line);
              if (line.contains("\"greet\"") && !line.contains("\"arguments\":{\"name\"")) result = "{\"content\":[{\"type\":\"text\",\"text\":\"name is missing\"}],\"isError\":true}";
              else if (line.contains("\"greet\"") && value.find()) result = "{\"content\":[{\"type\":\"text\",\"text\":\"" + System.getenv("GREETING") + ", " + value.group(1) + "\"}]}";
              else if (value.find()) result = "{\"content\":[{\"type\":\"text\",\"text\":\"Deleted " + value.group(1) + "\"}]}";
              else result = "{\"content\":[]}";
            }
            out.println("{\"jsonrpc\":\"2.0\",\"id\":" + id.group(1) + ",\"result\":" + result + "}");
          }
        }
      }
    """.trimIndent()
  }
}
