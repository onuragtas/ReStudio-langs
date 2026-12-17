package dev.restudio.gitflow

import java.net.URI
import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.Path

/** The page of the Git server that makes a merge request. The user writes and sends the request there. */
object MergeRequest {
  private enum class Server { GITHUB, GITLAB, BITBUCKET, AZURE, GITEA }

  /** The address of the project on the web, for a [remote] as Git writes it. It has no user name. Null for a local folder. */
  fun project(remote: String): String? {
    val text = remote.trim().removeSuffix("/").removeSuffix(".git")
    val short = Regex("""(?:[^@/]+@)?([^:/]{2,}):(?!//)(.+)""").matchEntire(text)
    val (host, path) = if (short != null) short.groupValues[1] to short.groupValues[2] else {
      val uri = runCatching { URI(text) }.getOrNull()?.takeIf { it.scheme in listOf("http", "https", "ssh", "git") && it.host != null } ?: return null
      // The port of SSH is not the port of the web pages.
      val host = if (uri.scheme.startsWith("http") && uri.port > 0) "${uri.host}:${uri.port}" else uri.host
      if (uri.scheme == "http") return "http://$host/${uri.rawPath.trim('/')}"
      host to uri.rawPath
    }
    val azure = path.trim('/').removePrefix("v3/").split('/')
    if (host == "ssh.dev.azure.com" && azure.size == 3) return "https://dev.azure.com/${azure[0]}/${azure[1]}/_git/${azure[2]}"
    return "https://$host/${path.trim('/')}"
  }

  /** The page for a merge of [source] into [target]. The files in [root] tell the server type when its name does not. */
  fun page(remote: String, root: Path, source: String, target: String): String? {
    val project = project(remote) ?: return null
    fun encode(text: String) = URLEncoder.encode(text, Charsets.UTF_8).replace("+", "%20")
    fun path(text: String) = text.split('/').joinToString("/", transform = ::encode)
    return when (server(URI(project).host.lowercase(), root)) {
      Server.GITHUB -> "$project/compare/${path(target)}...${path(source)}?expand=1"
      Server.GITEA -> "$project/compare/${path(target)}...${path(source)}"
      Server.GITLAB -> "$project/-/merge_requests/new?merge_request%5Bsource_branch%5D=${encode(source)}&merge_request%5Btarget_branch%5D=${encode(target)}"
      Server.BITBUCKET -> "$project/pull-requests/new?source=${encode(source)}&dest=${encode(target)}"
      Server.AZURE -> "$project/pullrequestcreate?sourceRef=${encode(source)}&targetRef=${encode(target)}"
    }
  }

  private fun server(host: String, root: Path): Server = when {
    "github" in host -> Server.GITHUB
    "gitlab" in host -> Server.GITLAB
    "bitbucket" in host -> Server.BITBUCKET
    "azure" in host || host.endsWith("visualstudio.com") -> Server.AZURE
    "gitea" in host || "forgejo" in host || host == "codeberg.org" || Files.isDirectory(root.resolve(".gitea")) -> Server.GITEA
    Files.exists(root.resolve(".gitlab-ci.yml")) -> Server.GITLAB
    Files.isDirectory(root.resolve(".github")) -> Server.GITHUB
    // Most companies with an own server use GitLab.
    else -> Server.GITLAB
  }
}
