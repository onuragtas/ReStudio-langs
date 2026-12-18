package dev.restudio.data.ai.agent

import com.intellij.openapi.components.service
import kotlinx.coroutines.runBlocking
import org.jetbrains.plugins.github.authentication.accounts.GHAccountManager

/** The token of the github.com account that the user added in Settings | Version Control | GitHub. */
class AgentGithubAccountToken : AgentGithubToken {
  override fun token(): String? {
    val manager = service<GHAccountManager>()
    val account = manager.accountsState.value.firstOrNull { it.server.isGithubDotCom } ?: return null
    return runBlocking { manager.findCredentials(account) }
  }
}
