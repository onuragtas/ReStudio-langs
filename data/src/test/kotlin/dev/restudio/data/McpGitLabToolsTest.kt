package dev.restudio.data

import com.google.gson.JsonParser
import com.intellij.openapi.components.service
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.sun.net.httpserver.HttpServer
import dev.restudio.data.ai.mcp.McpGitLabTools
import dev.restudio.data.ai.mcp.McpToolError
import kotlinx.coroutines.runBlocking
import org.jetbrains.plugins.gitlab.api.GitLabServerPath
import org.jetbrains.plugins.gitlab.authentication.GitLabCredentials
import org.jetbrains.plugins.gitlab.authentication.accounts.GitLabAccount
import org.jetbrains.plugins.gitlab.authentication.accounts.GitLabAccountManager
import java.net.InetSocketAddress

/** The GitLab tools of the MCP server against a small fake of the GitLab REST API. */
class McpGitLabToolsTest : BasePlatformTestCase() {
  private lateinit var server: HttpServer
  private val requests = mutableListOf<String>()

  override fun setUp() {
    super.setUp()
    server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/") { exchange ->
      val path = exchange.requestURI.rawPath + (exchange.requestURI.rawQuery?.let { "?$it" } ?: "")
      synchronized(requests) { requests += exchange.requestHeaders.getFirst("Authorization") + " " + path }
      val body = ROUTES.entries.firstOrNull { path.startsWith(it.key) }?.value
      val bytes = (body ?: """{"message":"404 Not Found"}""").toByteArray()
      exchange.sendResponseHeaders(if (body == null) 404 else 200, bytes.size.toLong())
      exchange.responseBody.use { it.write(bytes) }
    }
    server.start()
  }

  override fun tearDown() {
    try {
      server.stop(0)
    }
    finally {
      super.tearDown()
    }
  }

  private val base get() = "http://127.0.0.1:${server.address.port}"

  private fun tools(remotes: List<String> = listOf("git@127.0.0.1:shop/orders.git")) =
    McpGitLabTools(accounts = { listOf(base to { "secret-token" }) }, remotes = { remotes })

  private fun call(tools: McpGitLabTools, name: String, json: String) = tools.call(name, JsonParser.parseString(json).asJsonObject).asJsonObject

  fun `test the merge requests, the pipelines and the job log`() {
    val tools = tools()
    val list = call(tools, "gitlab_merge_requests", "{}")
    assertEquals("shop/orders", list.get("project").asString)
    assertEquals("Pay with points", list.getAsJsonArray("merge_requests")[0].asJsonObject.get("title").asString)
    assertTrue(requests.last(), requests.last().startsWith("Bearer secret-token /api/v4/projects/shop%2Forders/merge_requests?state=opened"))

    val request = call(tools, "gitlab_merge_request", """{"iid":7,"diff":true}""")
    assertEquals("failed", request.getAsJsonObject("pipeline").get("status").asString)
    val file = request.getAsJsonArray("files")[0].asJsonObject
    assertEquals(2, file.get("added").asInt)
    assertEquals(1, file.get("removed").asInt)
    assertTrue(file.has("diff"))
    val discussion = request.getAsJsonArray("open_discussions").single().asJsonObject
    assertEquals("Please add a test.", discussion.get("text").asString)
    assertEquals(12, discussion.get("line").asInt)

    assertEquals(901L, call(tools, "gitlab_pipelines", """{"project":"$base/shop/orders/-/pipelines","ref":"main"}""")
      .getAsJsonArray("pipelines")[0].asJsonObject.get("id").asLong)
    val job = call(tools, "gitlab_pipeline_jobs", """{"pipeline":901}""").getAsJsonArray("jobs").single { it.asJsonObject.get("status").asString == "failed" }.asJsonObject
    assertEquals("script_failure", job.get("failure_reason").asString)
    val log = call(tools, "gitlab_job_log", """{"job":55,"tail":2}""")
    assertEquals("FAILED OrderTest > pays\nERROR: Job failed: exit code 1", log.get("log").asString)
    assertEquals(1, call(tools, "gitlab_job_log", """{"job":55,"grep":"orderTEST"}""").get("lines").asInt)
  }

  fun `test the errors tell the agent what to do`() {
    val none = runCatching { McpGitLabTools(accounts = { emptyList() }, remotes = { emptyList() }).call("gitlab_pipelines", com.google.gson.JsonObject()) }
    assertTrue(none.exceptionOrNull()?.message.orEmpty().contains("Settings | Version Control | GitLab"))
    val noRemote = runCatching { call(tools(remotes = listOf("git@github.com:other/repo.git")), "gitlab_pipelines", "{}") }.exceptionOrNull()
    assertTrue(noRemote.toString(), noRemote is McpToolError && "group/name" in noRemote.message.orEmpty())
    val missing = runCatching { call(tools(), "gitlab_merge_request", """{"iid":404}""") }.exceptionOrNull()
    assertTrue(missing.toString(), missing is McpToolError && "not found" in missing.message.orEmpty())
  }

  fun `test the tools take the accounts and the tokens of the IDE`() {
    val manager = service<GitLabAccountManager>()
    val account = GitLabAccount(name = "tester", server = GitLabServerPath(base))
    runBlocking { manager.updateAccount(account, GitLabCredentials.Token("ide-token")) }
    try {
      val (server, token) = McpGitLabTools.ideAccounts().single { it.first == base }
      assertEquals(base, server)
      assertEquals("ide-token", token())
      // The provider is on, because the GitLab plugin is on.
      assertTrue(dev.restudio.data.ai.mcp.McpToolProvider.all().any { it is McpGitLabTools })
    }
    finally {
      runBlocking { manager.removeAccount(account) }
    }
  }

  fun `test the project of a remote or an address`() {
    assertEquals("gitlab.example.com" to "group/sub/app", McpGitLabTools.parse("git@gitlab.example.com:group/sub/app.git"))
    assertEquals("gitlab.example.com" to "group/app", McpGitLabTools.parse("https://gitlab.example.com/group/app/-/merge_requests/3"))
    assertEquals("gitlab.example.com" to "group/app", McpGitLabTools.parse("ssh://git@gitlab.example.com:2222/group/app.git"))
    assertEquals(null to "group/app", McpGitLabTools.parse("group/app"))
  }

  companion object {
    private val ROUTES = linkedMapOf(
      "/api/v4/projects/shop%2Forders/merge_requests/7/changes" to """{"changes":[{"old_path":"src/Order.kt","new_path":"src/Order.kt","diff":"@@ -1,2 +1,3 @@\n-old\n+new\n+more\n same"}]}""",
      "/api/v4/projects/shop%2Forders/merge_requests/7/discussions" to """[
        {"notes":[{"body":"Please add a test.","resolvable":true,"resolved":false,"author":{"username":"rev"},"position":{"new_path":"src/Order.kt","new_line":12}}]},
        {"notes":[{"body":"Done","resolvable":true,"resolved":true,"author":{"username":"rev"}}]}]""",
      "/api/v4/projects/shop%2Forders/merge_requests/7" to """{"iid":7,"title":"Pay with points","state":"opened","author":{"username":"dev"},
        "source_branch":"feature/points","target_branch":"main","detailed_merge_status":"ci_must_pass","head_pipeline":{"id":901,"status":"failed"},
        "labels":["payments"],"description":"Adds points.","web_url":"http://x/7"}""",
      "/api/v4/projects/shop%2Forders/merge_requests?" to """[{"iid":7,"title":"Pay with points","state":"opened","author":{"username":"dev"},"source_branch":"feature/points","target_branch":"main"}]""",
      "/api/v4/projects/shop%2Forders/pipelines/901/jobs" to """[{"id":54,"name":"build","stage":"build","status":"success","duration":12.5},
        {"id":55,"name":"test","stage":"test","status":"failed","duration":40.1,"failure_reason":"script_failure"}]""",
      "/api/v4/projects/shop%2Forders/pipelines?" to """[{"id":901,"status":"failed","ref":"main","sha":"0123456789abcdef","source":"push"}]""",
      "/api/v4/projects/shop%2Forders/jobs/55/trace" to "\u001B[0Ksection_start:1:step_script\r\u001B[0K\u001B[32;1mRunning tests\u001B[0;m\nFAILED OrderTest > pays\nERROR: Job failed: exit code 1\n",
    )
  }
}
