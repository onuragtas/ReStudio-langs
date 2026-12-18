package dev.restudio.data.ai.agent

import com.google.gson.JsonParser
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** The search service of the tool web_search. */
enum class AgentSearchProvider { OFF, DUCKDUCKGO, SEARXNG }

/** One result of a web search. */
data class AgentSearchResult(val title: String, val url: String, val snippet: String)

/**
 * The web tools of the agent: a search and the text of a page. DuckDuckGo needs no key. SearXNG is a search service
 * that the user can run on an own server, so the queries stay with the user.
 */
class AgentWeb(
  private val provider: () -> AgentSearchProvider,
  private val searxngUrl: () -> String = { "" },
  private val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).connectTimeout(Duration.ofSeconds(15)).build(),
  private val githubApi: String = "https://api.github.com",
  /** The GitHub token. Null means none. */
  private val githubToken: () -> String? = AgentGithubToken::find,
) {
  val enabled: Boolean get() = provider() != AgentSearchProvider.OFF

  fun search(query: String, count: Int = MAX_RESULTS): List<AgentSearchResult> {
    val encoded = URLEncoder.encode(query, Charsets.UTF_8)
    return when (provider()) {
      AgentSearchProvider.OFF -> throw AgentToolError("The web tools are off. The user can turn them on in the AI settings.")
      AgentSearchProvider.DUCKDUCKGO -> parseDuckDuckGo(get("https://html.duckduckgo.com/html/?q=$encoded").body)
      AgentSearchProvider.SEARXNG -> {
        val base = searxngUrl().trim().trimEnd('/')
        if (base.isEmpty()) throw AgentToolError("The SearXNG address is empty. The user can set it in the AI settings.")
        parseSearxng(get("$base/search?q=$encoded&format=json").body)
      }
    }.take(count)
  }

  /** The address as a URI. Only http and https addresses are allowed. */
  fun checkUrl(url: String): URI {
    val uri = runCatching { URI(url.trim()) }.getOrNull()
    if (uri == null || uri.scheme?.lowercase() !in setOf("http", "https") || uri.host.isNullOrEmpty()) throw AgentToolError("Give a full http or https address.")
    return uri
  }

  /** The text of the page at [url]. An HTML page becomes plain text. */
  fun fetch(url: String): String {
    val page = get(checkUrl(url).toString())
    val text = if (page.type.contains("html", ignoreCase = true) || page.body.trimStart().startsWith("<")) htmlText(page.body) else page.body
    return "Page ${page.url}\n\n$text"
  }

  /**
   * Searches the code of GitHub. [query] uses the GitHub search syntax, for example `repo:owner/name` or
   * `language:kotlin`. The search needs a GitHub token.
   */
  fun searchGithubCode(query: String, language: String?, repository: String?): String {
    val token = githubToken()?.takeIf { it.isNotBlank() }
      ?: throw AgentToolError("GitHub code search needs a GitHub login. The user can add a GitHub account in Settings | Version Control | GitHub.")
    val full = listOfNotNull(query.trim(), language?.takeIf { it.isNotBlank() }?.let { "language:$it" }, repository?.takeIf { it.isNotBlank() }?.let { "repo:$it" }).joinToString(" ")
    val page = get("$githubApi/search/code?per_page=$MAX_CODE_RESULTS&q=" + URLEncoder.encode(full, Charsets.UTF_8), mapOf(
      "Accept" to "application/vnd.github.text-match+json",
      "Authorization" to "Bearer $token",
      "X-GitHub-Api-Version" to "2022-11-28",
    ))
    return formatGithubCode(full, page.body)
  }

  private class Page(val url: String, val type: String, val body: String)

  private fun get(url: String, headers: Map<String, String> = emptyMap()): Page {
    val builder = HttpRequest.newBuilder(URI(url)).timeout(Duration.ofSeconds(30))
      .header("User-Agent", "Mozilla/5.0 (compatible; ReStudio)")
      .header("Accept", headers["Accept"] ?: "text/html,application/json,text/plain;q=0.9,*/*;q=0.5")
    headers.filterKeys { it != "Accept" }.forEach { (name, value) -> builder.header(name, value) }
    val request = builder.GET().build()
    val response = try {
      http.send(request, HttpResponse.BodyHandlers.ofInputStream())
    }
    catch (e: java.io.IOException) {
      throw AgentToolError("Cannot open $url: ${e.message ?: e.javaClass.simpleName}")
    }
    val bytes = response.body().use { it.readNBytes(MAX_BYTES) }
    if (response.statusCode() !in 200..299) {
      val message = runCatching { JsonParser.parseString(String(bytes, Charsets.UTF_8)).asJsonObject.get("message")?.asString }.getOrNull()
      throw AgentToolError("${url.substringBefore('?')} answered with HTTP ${response.statusCode()}" + (message?.let { ": $it" } ?: ""))
    }
    val type = response.headers().firstValue("Content-Type").orElse("")
    if (type.startsWith("image/") || type.startsWith("audio/") || type.startsWith("video/") || type.contains("octet-stream")) {
      throw AgentToolError("$url is not a text page ($type)")
    }
    return Page(response.uri().toString(), type, String(bytes, Charsets.UTF_8))
  }

  companion object {
    const val MAX_RESULTS = 8
    const val MAX_CODE_RESULTS = 10

    /** The token from GH_TOKEN, GITHUB_TOKEN or the login of the GitHub CLI. */
    fun defaultGithubToken(): String? {
      System.getenv("GH_TOKEN")?.takeIf { it.isNotBlank() }?.let { return it }
      System.getenv("GITHUB_TOKEN")?.takeIf { it.isNotBlank() }?.let { return it }
      val gh = listOf("/opt/homebrew/bin/gh", "/usr/local/bin/gh", "/usr/bin/gh").firstOrNull { java.io.File(it).canExecute() } ?: "gh"
      return runCatching {
        val process = ProcessBuilder(gh, "auth", "token").redirectErrorStream(false).start()
        val text = process.inputStream.bufferedReader().readText().trim()
        if (process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS) && process.exitValue() == 0) text.takeIf { it.isNotEmpty() } else null
      }.getOrNull()
    }

    fun formatGithubCode(query: String, json: String): String {
      val root = JsonParser.parseString(json).asJsonObject
      val items = root.getAsJsonArray("items") ?: return "No results for \"$query\"."
      if (items.isEmpty) return "No results for \"$query\"."
      val total = root.get("total_count")?.asInt ?: items.size()
      val lines = items.mapIndexed { index, element ->
        val item = element.asJsonObject
        val repository = item.getAsJsonObject("repository")?.get("full_name")?.asString.orEmpty()
        val path = item.get("path")?.asString.orEmpty()
        val url = item.get("html_url")?.asString.orEmpty()
        val fragments = item.getAsJsonArray("text_matches")?.mapNotNull { it.asJsonObject.get("fragment")?.asString?.trim() }.orEmpty()
        buildString {
          append("${index + 1}. $repository: $path\n   $url")
          fragments.take(2).forEach { fragment -> append("\n   ").append(fragment.lines().take(8).joinToString("\n   ")) }
        }
      }
      return "$total results for \"$query\". Use web_fetch with the raw address (raw.githubusercontent.com) to read a file.\n\n" + lines.joinToString("\n\n")
    }
    const val MAX_BYTES = 2_000_000

    fun parseDuckDuckGo(html: String): List<AgentSearchResult> {
      val links = Regex("""<a[^>]+class="result__a"[^>]+href="([^"]+)"[^>]*>(.*?)</a>""", RegexOption.DOT_MATCHES_ALL).findAll(html).toList()
      val snippets = Regex("""<a[^>]+class="result__snippet"[^>]*>(.*?)</a>""", RegexOption.DOT_MATCHES_ALL).findAll(html).map { inline(it.groupValues[1]) }.toList()
      return links.mapIndexedNotNull { index, match ->
        val url = duckDuckGoTarget(entities(match.groupValues[1]))
        if (url.contains("duckduckgo.com/y.js")) return@mapIndexedNotNull null // an advertisement
        AgentSearchResult(inline(match.groupValues[2]), url, snippets.getOrElse(index) { "" })
      }
    }

    /** DuckDuckGo links go through a redirect. The target is in the parameter uddg. */
    private fun duckDuckGoTarget(href: String): String {
      val target = Regex("""[?&]uddg=([^&]+)""").find(href)?.groupValues?.get(1) ?: return if (href.startsWith("//")) "https:$href" else href
      return URLDecoder.decode(target, Charsets.UTF_8)
    }

    fun parseSearxng(json: String): List<AgentSearchResult> {
      val results = runCatching { JsonParser.parseString(json).asJsonObject.getAsJsonArray("results") }.getOrNull()
        ?: throw AgentToolError("SearXNG did not give JSON. Turn on the json format in its settings.yml (search.formats).")
      return results.mapNotNull { element ->
        val result = element.asJsonObject
        val url = result.get("url")?.asString ?: return@mapNotNull null
        AgentSearchResult(result.get("title")?.asString.orEmpty(), url, result.get("content")?.asString.orEmpty())
      }
    }

    fun format(query: String, results: List<AgentSearchResult>): String {
      if (results.isEmpty()) return "No results for \"$query\"."
      return results.mapIndexed { index, result ->
        "${index + 1}. ${result.title}\n   ${result.url}" + if (result.snippet.isBlank()) "" else "\n   ${result.snippet}"
      }.joinToString("\n")
    }

    /** The readable text of an HTML page: no scripts and styles, a line for each block, and links as "text (url)". */
    fun htmlText(html: String): String {
      var text = html
      text = Regex("""<(script|style|noscript|svg|head|template)\b.*?</\1>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)).replace(text, " ")
      text = Regex("""<!--.*?-->""", RegexOption.DOT_MATCHES_ALL).replace(text, " ")
      text = Regex("""<a\b[^>]*href="(https?://[^"]+)"[^>]*>(.*?)</a>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)).replace(text) { match ->
        val label = match.groupValues[2]
        if (Regex("<[^>]+>").replace(label, "").isBlank()) " " else "$label (${match.groupValues[1]})"
      }
      text = Regex("""<(br|/p|/div|/ul|/ol|/tr|/h[1-6]|/pre|/blockquote|/section|/article|/table)\b[^>]*>""", RegexOption.IGNORE_CASE).replace(text, "\n")
      text = Regex("""<li\b[^>]*>""", RegexOption.IGNORE_CASE).replace(text, "\n- ")
      text = Regex("""<h([1-6])\b[^>]*>""", RegexOption.IGNORE_CASE).replace(text) { "\n" + "#".repeat(it.groupValues[1].toInt()) + " " }
      text = Regex("""<[^>]+>""").replace(text, "")
      text = entities(text)
      return text.lines().map { it.replace(Regex("""[ \t ]+"""), " ").trim() }
        .fold(mutableListOf<String>()) { lines, line -> if (line.isNotEmpty() || lines.lastOrNull()?.isNotEmpty() == true) lines.add(line); lines }
        .joinToString("\n").trim()
    }

    private fun inline(html: String): String = entities(Regex("<[^>]+>").replace(html, "")).replace(Regex("""\s+"""), " ").trim()

    private fun entities(text: String): String =
      Regex("""&(#x[0-9a-fA-F]+|#\d+|amp|lt|gt|quot|apos|nbsp|#39);""").replace(text) { match ->
        when (val name = match.groupValues[1]) {
          "amp" -> "&"
          "lt" -> "<"
          "gt" -> ">"
          "quot" -> "\""
          "apos", "#39" -> "'"
          "nbsp" -> " "
          else -> runCatching {
            val code = if (name.startsWith("#x")) name.substring(2).toInt(16) else name.substring(1).toInt()
            String(Character.toChars(code))
          }.getOrDefault(match.value)
        }
      }
  }
}
