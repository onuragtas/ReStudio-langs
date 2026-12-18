package dev.restudio.data.ai.agent

import com.intellij.openapi.extensions.ExtensionPointName

/** Gives a GitHub token for the agent tool code_search. */
interface AgentGithubToken {
  /** The token, or null when this source has none. The call can block, so do not call it on the EDT. */
  fun token(): String?

  companion object {
    val EP_NAME: ExtensionPointName<AgentGithubToken> = ExtensionPointName.create("dev.restudio.data.agentGithubToken")

    /**
     * The token from the GitHub account of the IDE (Settings | Version Control | GitHub), then from the
     * environment or the GitHub CLI.
     */
    fun find(): String? =
      EP_NAME.extensionList.firstNotNullOfOrNull { runCatching { it.token() }.getOrNull()?.takeIf { token -> token.isNotBlank() } }
      ?: AgentWeb.defaultGithubToken()
  }
}
