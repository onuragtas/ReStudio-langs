package dev.restudio.data.ai.mcp

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.components.service
import com.intellij.openapi.project.ProjectManager
import dev.restudio.data.ai.mcp.McpToolProvider.Companion.props
import dev.restudio.data.ai.mcp.McpToolProvider.Companion.schema
import dev.restudio.data.ai.mcp.McpToolProvider.Companion.text
import dev.restudio.data.ai.mcp.McpToolProvider.Companion.tool
import kotlinx.coroutines.runBlocking
import org.jetbrains.plugins.gitlab.authentication.accounts.GitLabAccount
import org.jetbrains.plugins.gitlab.authentication.accounts.GitLabAccountManager
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder

/**
 * The GitLab tools of the MCP server: the merge requests, the pipelines, their jobs and the job logs. They use the
 * GitLab accounts of the IDE (Settings | Version Control | GitLab), so the agent needs no token. They only read.
 */
class McpGitLabTools(
  private val accounts: () -> List<Pair<String, () -> String>> = ::ideAccounts,
  private val remotes: () -> List<String> = ::openProjectRemotes,
) : McpToolProvider {
  override val names: Set<String> = setOf("gitlab_merge_requests", "gitlab_merge_request", "gitlab_pipelines", "gitlab_pipeline_jobs", "gitlab_job_log")

  override fun definitions(): List<JsonObject> {
    val project = schema("string", "The GitLab project as group/name or its web address. The default is the project of the Git remote " +
                                   "of an open IDE project.")
    return listOf(
      tool("gitlab_merge_requests", "Lists the merge requests of a GitLab project.",
           props("project" to project,
                 "state" to schema("string", "opened (the default), merged, closed or all."),
                 "author" to schema("string", "The user name of the author."),
                 "search" to schema("string", "Text in the title or the description."),
                 "limit" to schema("integer", "The number of merge requests. The default is 20, the maximum 100."))),
      tool("gitlab_merge_request", "Describes a merge request: its state, branches, merge status, pipeline, labels, description, " +
           "the changed files, and the open discussions.",
           props("project" to project, "iid" to schema("integer", "The number of the merge request in the project, as in !42."),
                 "diff" to schema("boolean", "Also gives the diff of each file, cut at $MAX_DIFF characters for each file.")),
           "iid"),
      tool("gitlab_pipelines", "Lists the newest pipelines of a GitLab project.",
           props("project" to project, "ref" to schema("string", "A branch or a tag."),
                 "status" to schema("string", "running, pending, success, failed, canceled or manual."),
                 "limit" to schema("integer", "The number of pipelines. The default is 20, the maximum 100."))),
      tool("gitlab_pipeline_jobs", "Lists the jobs of a pipeline with their stage, status, duration and failure reason.",
           props("project" to project, "pipeline" to schema("integer", "The pipeline id.")), "pipeline"),
      tool("gitlab_job_log", "Gives the last lines of the log of a job, without the color codes.",
           props("project" to project, "job" to schema("integer", "The job id."),
                 "tail" to schema("integer", "The number of last lines. The default is $DEFAULT_TAIL, the maximum $MAX_TAIL."),
                 "grep" to schema("string", "Gives only the lines that contain this text. The case is ignored.")),
           "job"),
    )
  }

  override fun call(name: String, arguments: JsonObject): JsonElement {
    val target = target(text(arguments, "project"))
    val project = "/projects/" + encode(target.path)
    return when (name) {
      "gitlab_merge_requests" -> {
        val query = mutableListOf("state=" + (text(arguments, "state") ?: "opened"), "per_page=" + limit(arguments), "order_by=updated_at")
        text(arguments, "author")?.let { query += "author_username=" + encode(it) }
        text(arguments, "search")?.let { query += "search=" + encode(it) }
        val items = target.get("$project/merge_requests?" + query.joinToString("&")).asJsonArray
        JsonObject().apply {
          addProperty("project", target.path)
          add("merge_requests", JsonArray().apply { items.forEach { add(mergeRequest(it.asJsonObject, brief = true)) } })
        }
      }
      "gitlab_merge_request" -> {
        val iid = arguments.get("iid")?.asLong ?: throw McpToolError("iid is required.")
        val request = target.get("$project/merge_requests/$iid").asJsonObject
        val changes = target.get("$project/merge_requests/$iid/changes").asJsonObject.getAsJsonArray("changes")
        val discussions = runCatching { target.get("$project/merge_requests/$iid/discussions?per_page=100").asJsonArray }.getOrNull()
        val diff = arguments.get("diff")?.asBoolean == true
        mergeRequest(request, brief = false).apply {
          add("files", JsonArray().apply {
            changes?.map { it.asJsonObject }?.forEach { change ->
              add(JsonObject().apply {
                addProperty("path", change.text("new_path"))
                change.text("old_path")?.takeIf { it != change.text("new_path") }?.let { addProperty("old_path", it) }
                when {
                  change.get("new_file")?.asBoolean == true -> addProperty("change", "added")
                  change.get("deleted_file")?.asBoolean == true -> addProperty("change", "deleted")
                  change.get("renamed_file")?.asBoolean == true -> addProperty("change", "renamed")
                }
                val text = change.text("diff").orEmpty()
                addProperty("added", text.lines().count { it.startsWith("+") && !it.startsWith("+++") })
                addProperty("removed", text.lines().count { it.startsWith("-") && !it.startsWith("---") })
                if (diff) addProperty("diff", if (text.length > MAX_DIFF) text.take(MAX_DIFF) + "\n… [cut]" else text)
              })
            }
          })
          discussions?.let { list ->
            val open = list.map { it.asJsonObject }.filter { discussion ->
              discussion.getAsJsonArray("notes")?.any { it.asJsonObject.get("resolvable")?.asBoolean == true && it.asJsonObject.get("resolved")?.asBoolean != true } == true
            }
            add("open_discussions", JsonArray().apply {
              open.forEach { discussion ->
                val first = discussion.getAsJsonArray("notes").first().asJsonObject
                add(JsonObject().apply {
                  addProperty("author", first.getAsJsonObject("author")?.text("username"))
                  first.getAsJsonObject("position")?.text("new_path")?.let { addProperty("path", it) }
                  first.getAsJsonObject("position")?.get("new_line")?.takeIf { !it.isJsonNull }?.let { addProperty("line", it.asInt) }
                  addProperty("text", first.text("body")?.take(MAX_NOTE))
                  addProperty("replies", discussion.getAsJsonArray("notes").size() - 1)
                })
              }
            })
          }
        }
      }
      "gitlab_pipelines" -> {
        val query = mutableListOf("per_page=" + limit(arguments), "order_by=id", "sort=desc")
        text(arguments, "ref")?.let { query += "ref=" + encode(it) }
        text(arguments, "status")?.let { query += "status=" + encode(it) }
        val items = target.get("$project/pipelines?" + query.joinToString("&")).asJsonArray
        JsonObject().apply {
          addProperty("project", target.path)
          add("pipelines", JsonArray().apply {
            items.map { it.asJsonObject }.forEach { pipeline ->
              add(JsonObject().apply {
                addProperty("id", pipeline.get("id").asLong)
                addProperty("status", pipeline.text("status"))
                addProperty("ref", pipeline.text("ref"))
                addProperty("sha", pipeline.text("sha")?.take(12))
                addProperty("source", pipeline.text("source"))
                addProperty("created_at", pipeline.text("created_at"))
                addProperty("web_url", pipeline.text("web_url"))
              })
            }
          })
        }
      }
      "gitlab_pipeline_jobs" -> {
        val pipeline = arguments.get("pipeline")?.asLong ?: throw McpToolError("pipeline is required.")
        val jobs = target.get("$project/pipelines/$pipeline/jobs?per_page=100").asJsonArray.map { it.asJsonObject }
        JsonObject().apply {
          addProperty("pipeline", pipeline)
          add("jobs", JsonArray().apply {
            jobs.sortedWith(compareBy({ it.text("stage") }, { it.text("name") })).forEach { job ->
              add(JsonObject().apply {
                addProperty("id", job.get("id").asLong)
                addProperty("name", job.text("name"))
                addProperty("stage", job.text("stage"))
                addProperty("status", job.text("status"))
                job.get("duration")?.takeIf { !it.isJsonNull }?.let { addProperty("seconds", it.asDouble.toLong()) }
                job.text("failure_reason")?.let { addProperty("failure_reason", it) }
                if (job.get("allow_failure")?.asBoolean == true) addProperty("allow_failure", true)
              })
            }
          })
        }
      }
      else -> {
        val job = arguments.get("job")?.asLong ?: throw McpToolError("job is required.")
        val tail = (arguments.get("tail")?.asInt ?: DEFAULT_TAIL).coerceIn(1, MAX_TAIL)
        val grep = text(arguments, "grep")
        val lines = target.text("$project/jobs/$job/trace").replace(ANSI, "").replace("\r\n", "\n").split('\n')
          .map { it.substringAfterLast('\r') }.filter { grep == null || it.contains(grep, ignoreCase = true) }
        val shown = lines.dropLastWhile { it.isEmpty() }.takeLast(tail)
        JsonObject().apply {
          addProperty("job", job)
          addProperty("lines", shown.size)
          addProperty("log", shown.joinToString("\n"))
        }
      }
    }
  }

  private fun mergeRequest(request: JsonObject, brief: Boolean) = JsonObject().apply {
    addProperty("iid", request.get("iid").asLong)
    addProperty("title", request.text("title"))
    addProperty("state", request.text("state"))
    if (request.get("draft")?.asBoolean == true) addProperty("draft", true)
    addProperty("author", request.getAsJsonObject("author")?.text("username"))
    addProperty("source_branch", request.text("source_branch"))
    addProperty("target_branch", request.text("target_branch"))
    (request.text("detailed_merge_status") ?: request.text("merge_status"))?.let { addProperty("merge_status", it) }
    if (request.get("has_conflicts")?.asBoolean == true) addProperty("has_conflicts", true)
    addProperty("updated_at", request.text("updated_at"))
    addProperty("web_url", request.text("web_url"))
    if (!brief) {
      (request.get("head_pipeline") as? JsonObject)?.let { pipeline ->
        add("pipeline", JsonObject().apply {
          addProperty("id", pipeline.get("id").asLong)
          addProperty("status", pipeline.text("status"))
        })
      }
      request.getAsJsonArray("labels")?.takeIf { it.size() > 0 }?.let { add("labels", it) }
      request.getAsJsonArray("reviewers")?.takeIf { it.size() > 0 }?.let { reviewers ->
        add("reviewers", JsonArray().apply { reviewers.forEach { add(it.asJsonObject.text("username")) } })
      }
      addProperty("description", request.text("description")?.take(MAX_DESCRIPTION))
    }
  }

  /** The GitLab server, the token and the project path for [project], or for the Git remote of an open project. */
  private fun target(project: String?): Target {
    val all = accounts()
    if (all.isEmpty()) throw McpToolError("The IDE has no GitLab account. Add one in Settings | Version Control | GitLab.")
    val candidates = if (project != null) listOf(project) else remotes()
    for (candidate in candidates) {
      val parsed = parse(candidate)
      val account = when {
        parsed?.first != null -> all.firstOrNull { URI(it.first).host.equals(parsed.first, ignoreCase = true) }
        else -> all.singleOrNull()
      }
      if (parsed != null && account != null) return Target(account.first, account.second, parsed.second)
    }
    if (project == null) throw McpToolError("No open project has a Git remote on a server of the GitLab accounts. Give the project as group/name.")
    throw McpToolError("No GitLab account of the IDE is on the server of \"$project\". The accounts are on: " +
                       all.joinToString(", ") { it.first } + ".")
  }

  private class Target(val server: String, val token: () -> String, val path: String) {
    fun get(path: String): JsonElement = JsonParser.parseString(text(path))

    fun text(path: String): String {
      val connection = URI.create(server.trimEnd('/') + "/api/v4" + path).toURL().openConnection() as HttpURLConnection
      try {
        connection.connectTimeout = 10_000
        connection.readTimeout = 60_000
        connection.setRequestProperty("Authorization", "Bearer " + token())
        val status = connection.responseCode
        val body = (if (status >= 400) connection.errorStream else connection.inputStream)?.use { it.readBytes().decodeToString() }.orEmpty()
        if (status == 404) throw McpToolError("GitLab: not found ($path). Check the project, the number, and the access of the account.")
        if (status >= 400) throw McpToolError("GitLab: HTTP $status: " + body.take(500))
        return body
      }
      finally {
        connection.disconnect()
      }
    }
  }

  companion object {
    private const val DEFAULT_TAIL = 200
    private const val MAX_TAIL = 5000
    private const val MAX_DIFF = 4000
    private const val MAX_NOTE = 1000
    private const val MAX_DESCRIPTION = 4000
    private val ANSI = Regex("\u001B\\[[0-9;]*[A-Za-z]|section_(start|end):\\d+:[\\w.-]+(\\[[^]]*])?")

    private fun limit(arguments: JsonObject) = (arguments.get("limit")?.asInt ?: 20).coerceIn(1, 100)

    private fun encode(text: String) = URLEncoder.encode(text, Charsets.UTF_8).replace("+", "%20")

    private fun JsonObject.text(name: String): String? = get(name)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString

    /**
     * The host and the project path of [text]: a web address, a Git remote such as `git@host:group/app.git`, or a
     * path such as `group/app`, which has no host.
     */
    fun parse(text: String): Pair<String?, String>? {
      val clean = text.trim().removeSuffix("/").removeSuffix(".git")
      Regex("""(?:[^@/]+@)?([^:/]{2,}):(?!//)(?:\d+/)?(.+)""").matchEntire(clean)?.let { return it.groupValues[1] to it.groupValues[2].trim('/') }
      if ("://" in clean) {
        val uri = runCatching { URI(clean) }.getOrNull() ?: return null
        val path = uri.rawPath.orEmpty().trim('/').substringBefore("/-/")
        return if (uri.host == null || path.isEmpty()) null else uri.host to path
      }
      return if ('/' in clean) null to clean.trim('/') else null
    }

    /** The server address and a token supplier of each GitLab account of the IDE. */
    fun ideAccounts(): List<Pair<String, () -> String>> {
      val manager = service<GitLabAccountManager>()
      return manager.accountsState.value.map { account: GitLabAccount ->
        account.server.uri to { runBlocking { manager.getAndRefreshCredentials(account).accessToken } }
      }
    }

    /** The remote addresses in `.git/config` of each open project. */
    fun openProjectRemotes(): List<String> = ProjectManager.getInstance().openProjects.mapNotNull { it.basePath }.flatMap { base ->
      val config = File(base, ".git/config").takeIf { it.isFile } ?: return@flatMap emptyList()
      config.readLines().map { it.trim() }.filter { it.startsWith("url") && '=' in it }.map { it.substringAfter('=').trim() }
    }
  }
}
